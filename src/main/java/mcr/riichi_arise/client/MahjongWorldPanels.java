package mcr.riichi_arise.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;

import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Quaternionf;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

/**
 * 结算面板世界悬浮渲染（客户端设置「结算界面悬浮牌桌上空」）：
 * 把 {@link MahjongSettlementScreen} 与 {@link MahjongPointDeltaScreen} 的面板内容原封不动地
 * 绘制到一张离屏帧缓冲纹理（FBO）上，再在 RenderLevelStageEvent 中作为竖直立牌
 * 绘制在参战牌桌桌心正上方，始终水平面向玩家（不随俯仰翻转，文字保持竖直可读）。
 * <p>面板不接管鼠标键盘，确认走原有自动倒计时（与「停靠左侧」叠加层一致）。</p>
 */
@EventBusSubscriber(Dist.CLIENT)
public class MahjongWorldPanels {
	/** 面板像素 → 世界格子的换算（100 px = 1 格）：400px 宽的面板约 4 格宽 */
	private static final int PIXELS_PER_BLOCK = 100;
	/** FBO 超采样倍率：纹理分辨率按此放大（绘制坐标不变），世界采样时缩小回 1:1，消除文字模糊 */
	private static final int SUPERSCALE = 4;

	/** 上一帧面板是否激活（驱动桌心信息文本隐藏/恢复） */
	private static boolean panelActiveLast;
	/** 面板专用批处理缓冲：世界渲染共用的 bufferSource 在该阶段可能还有未冲刷批次，
	 *  若用它画面板会把世界残留几何画进 FBO（重影/变色）， flush 也可能污染世界渲染 */
	private static final com.mojang.blaze3d.vertex.ByteBufferBuilder PANEL_BUF =
			new com.mojang.blaze3d.vertex.ByteBufferBuilder(65536);
	private static final net.minecraft.client.renderer.MultiBufferSource.BufferSource PANEL_SOURCE =
			net.minecraft.client.renderer.MultiBufferSource.immediate(PANEL_BUF);

	/** 面板离屏帧缓冲（尺寸随面板内容变化重建） */
	private static TextureTarget fbo;
	private static int fboW, fboH;

	/** 世界渲染阶段（RenderLevelStageEvent.AFTER_PARTICLES）：把当前激活面板画成桌上立牌 */
	@SubscribeEvent
	public static void onRenderLevelStage(RenderLevelStageEvent event) {
		if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES)
			return;
		Minecraft mc = Minecraft.getInstance();
		boolean settle = MahjongSettlementScreen.worldActive;
		boolean delta = MahjongPointDeltaScreen.isActiveWorld();
		// 面板激活期间隐藏桌心信息文本（与立牌重叠）；关闭后恢复
		boolean active = settle || delta;
		if (active != panelActiveLast) {
			panelActiveLast = active;
			MahjongTableClient.setCenterInfoVisible(!active);
		}
		if (!active || mc.level == null || mc.player == null) {
			release();
			return;
		}
		Vec3 anchor = MahjongTableClient.floatingPanelAnchor();
		if (anchor == null)
			return;

		// 1) 先按内容测量面板尺寸（与绘制布局一致的纯计算，不产生绘制批次）
		int pw, ph;
		if (settle) {
			int[] sz = MahjongSettlementScreen.panelSize(Integer.MAX_VALUE / 2);
			pw = sz[0];
			ph = sz[1];
		} else {
			int[] sz = MahjongPointDeltaScreen.measurePanel();
			if (sz == null)
				return;
			pw = sz[0];
			ph = sz[1];
		}
		if (pw <= 0 || ph <= 0)
			return;
		TextureTarget target = ensureFbo(pw * SUPERSCALE, ph * SUPERSCALE);
		RenderTarget main = mc.getMainRenderTarget();

		// 2) 面板绘制进 FBO（正交投影 + 与屏幕 GUI 完全相同的绘制代码）
		Matrix4f prevProj = new Matrix4f(RenderSystem.getProjectionMatrix());
		VertexSorting prevSort = RenderSystem.getVertexSorting();
		target.setClearColor(0f, 0f, 0f, 0f);
		target.clear(Minecraft.ON_OSX);
		target.bindWrite(true);
		RenderSystem.setProjectionMatrix(new Matrix4f().setOrtho(0f, pw, ph, 0f, 1000f, 21000f),
				VertexSorting.ORTHOGRAPHIC_Z);
		RenderSystem.setShaderColor(1f, 1f, 1f, 1f); // 复位世界渲染可能残留的染色
		Matrix4fStack mv = RenderSystem.getModelViewStack();
		mv.pushMatrix();
		// 与原版 GUI 相同：正交投影用 near=1000/far=21000，模型视图先推进 z=-11000 使 z≈0 的面板落在可视区间内
		mv.translation(0f, 0f, -11000f);
		RenderSystem.applyModelViewMatrix();
		GuiGraphics g = new GuiGraphics(mc, PANEL_SOURCE);
		if (settle)
			MahjongSettlementScreen.renderWorldPanel(g);
		else
			MahjongPointDeltaScreen.renderWorldPanel(g);
		g.flush();
		if (!dumped) {
			dumped = true;
			dumpFbo(target);
		}
		mv.popMatrix();
		RenderSystem.applyModelViewMatrix();
		RenderSystem.setProjectionMatrix(prevProj, prevSort);
		main.bindWrite(true);

		// 3) FBO 纹理作为立牌绘制在世界中（桌心上方，水平面向玩家）
		renderQuad(event, mc, anchor, target, pw, ph);
	}

	/** 把 FBO 纹理按立牌（竖直 billboard）绘制在锚点上方：底边贴锚点，水平朝向玩家 */
	private static void renderQuad(RenderLevelStageEvent event, Minecraft mc, Vec3 anchor,
			TextureTarget target, int pw, int ph) {
		float worldW = pw / (float) PIXELS_PER_BLOCK;
		float worldH = ph / (float) PIXELS_PER_BLOCK;
		float hw = worldW / 2f;
		Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
		// 水平朝向玩家：quad 法线 (0,0,1) 绕 Y 旋到"面板→相机"的水平方向
		double dx = cam.x - anchor.x;
		double dz = cam.z - anchor.z;
		float yaw = (float) Math.toDegrees(Math.atan2(dx, dz));
		// 立牌底边贴锚点：quad 中心在锚点上方半个面板高
		double cy = anchor.y + worldH / 2f;

		PoseStack pose = event.getPoseStack();
		pose.pushPose();
		// 相机旋转已由渲染管线的隐式模型视图（RenderSystem 栈）处理，这里只按世界坐标平移到锚点、
		// 再绕世界 Y 轴朝向玩家（顶点：M_mv(隐式) · T · R_yaw · v）；不要再乘 modelViewMatrix（会转两遍）
		pose.translate(anchor.x - cam.x, cy - cam.y, anchor.z - cam.z);
		pose.mulPose(new Quaternionf().rotationY((float) Math.toRadians(yaw)));

		RenderSystem.enableBlend();
		RenderSystem.defaultBlendFunc();
		RenderSystem.enableDepthTest();
		RenderSystem.disableCull();
		RenderSystem.setShaderColor(1f, 1f, 1f, 1f); // quad 采样不染色
		RenderSystem.setShader(net.minecraft.client.renderer.GameRenderer::getPositionTexShader);
		RenderSystem.setShaderTexture(0, target.getColorTextureId());

		float hh = worldH / 2f;
		// FBO 纹理 v 轴自下而上：quad 顶边对应面板 y=0（v=1），底边对应面板底（v=0）
		BufferBuilder bb = Tesselator.getInstance().begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
		bb.addVertex(pose.last().pose(), -hw, hh, 0f).setUv(0f, 1f);
		bb.addVertex(pose.last().pose(), hw, hh, 0f).setUv(1f, 1f);
		bb.addVertex(pose.last().pose(), hw, -hh, 0f).setUv(1f, 0f);
		bb.addVertex(pose.last().pose(), -hw, -hh, 0f).setUv(0f, 0f);
		BufferUploader.drawWithShader(bb.build());

		RenderSystem.enableCull();
		RenderSystem.disableBlend();
		pose.popPose();
	}

	/** 一次性 FBO 内容诊断导出（写 run/panel_dump.png 后关闭） */
	private static boolean dumped;

	private static void dumpFbo(TextureTarget target) {
		try {
			com.mojang.blaze3d.platform.NativeImage img =
					new com.mojang.blaze3d.platform.NativeImage(fboW, fboH, false);
			com.mojang.blaze3d.systems.RenderSystem.bindTexture(target.getColorTextureId());
			img.downloadTexture(0, false);
			img.flipY();
			img.writeToFile(java.nio.file.Path.of("panel_dump.png"));
			img.close();
		} catch (Exception e) {
			e.printStackTrace();
		}
	}

	/** 取（必要时重建）面板 FBO */
	private static TextureTarget ensureFbo(int w, int h) {
		if (fbo == null || fboW != w || fboH != h) {
			release();
			fbo = new TextureTarget(w, h, true, Minecraft.ON_OSX);
			fbo.setFilterMode(com.mojang.blaze3d.platform.GlConst.GL_LINEAR);
			fboW = w;
			fboH = h;
		}
		return fbo;
	}

	/** 释放离屏帧缓冲 */
	private static void release() {
		if (fbo != null) {
			fbo.destroyBuffers();
			fbo = null;
			fboW = 0;
			fboH = 0;
		}
	}
}
