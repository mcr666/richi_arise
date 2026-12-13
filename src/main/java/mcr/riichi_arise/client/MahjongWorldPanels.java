package mcr.riichi_arise.client;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

import mcr.riichi_arise.RichiiAriseMod;

/**
 * 结算面板显示（客户端设置「结算界面悬浮牌桌上空」）：
 * 把 {@link MahjongSettlementScreen} 与 {@link MahjongPointDeltaScreen} 的面板内容绘制为
 * 屏幕居中的叠加层。面板不接管鼠标键盘，确认走原有自动倒计时（与「停靠左侧」叠加层一致）。
 *
 * <p><b>26.4 实现变更</b>：原实现把 GUI 画进离屏 FBO（TextureTarget + RenderSystem 矩阵栈 +
 * Tesselator/BufferUploader），再在世界末段当竖直立牌贴着桌心绘制。26.4 起
 * GUI 改为「提取到 GuiRenderState → 由 GuiRenderer 提交」的两段式，不再有立即绘制入口，
 * {@code MultiBufferSource}/{@code Tesselator}/{@code BufferUploader} 也已移除，
 * 因此离屏 GUI 渲染这条路已不可行；世界渲染事件也由 {@code WorldRenderEvents}
 * 换成 submit-node（{@code LevelRenderEvents.COLLECT_SUBMITS}）。
 * 折中方案：面板改由 HUD 层居中绘制——内容与交互行为不变，仅失去"贴在牌桌上空"的立体位置。</p>
 */
public final class MahjongWorldPanels {
	private MahjongWorldPanels() {
	}

	/** 上一帧面板是否激活（驱动桌心信息文本隐藏/恢复） */
	private static boolean panelActiveLast;

	/** 注册为 HUD 层（由 RichiiAriseClient 调用） */
	public static void register() {
		HudElementRegistry.addLast(
				Identifier.fromNamespaceAndPath(RichiiAriseMod.MODID, "floating_world_panel"),
				(HudElement) MahjongWorldPanels::renderHud);
	}

	private static void renderHud(GuiGraphicsExtractor g) {
		Minecraft mc = Minecraft.getInstance();
		boolean settle = MahjongSettlementScreen.worldActive;
		boolean delta = MahjongPointDeltaScreen.isActiveWorld();
		// 面板激活期间隐藏桌心信息文本（与面板重叠）；关闭后恢复
		boolean active = settle || delta;
		if (active != panelActiveLast) {
			panelActiveLast = active;
			MahjongTableClient.setCenterInfoVisible(!active);
		}
		if (!active || mc.level == null || mc.player == null)
			return;

		// 先按内容测量面板尺寸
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

		// 屏幕居中：面板内容以 (0,0) 为左上角绘制，这里平移到居中位置
		float x = (g.guiWidth() - pw) / 2f;
		float y = (g.guiHeight() - ph) / 2f;
		g.pose().pushMatrix();
		g.pose().translate(x, y);
		if (settle)
			MahjongSettlementScreen.renderWorldPanel(g);
		else
			MahjongPointDeltaScreen.renderWorldPanel(g);
		g.pose().popMatrix();
	}
}
