package mcr.riichi_arise.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;

/**
 * 结算/点数面板的「世界固定位置立牌」（客户端设置「结算界面悬浮牌桌上空」= FLOAT）。
 *
 * <p>恢复 1.21.1 的观感：面板固定悬浮在牌桌上空（锚点 = 桌心上方 0.3 格，底边贴锚点），
 * 竖直立牌水平朝向玩家，尺寸 100 像素 = 1 格。26.4 两段式渲染无立即绘制入口，
 * 无法像旧版那样离屏 FBO 贴图；改为把同一套面板布局代码
 * （{@link PanelPainter} 抽象）翻译成 submit-node 原语：
 * fill → {@code submitTextBackground}，text → {@code submitText}，
 * 牌面贴图 → {@code submitCustomGeometry + RenderTypes.text(贴图)}。</p>
 *
 * <p>由 {@code LevelRendererMixin} 在每帧方块实体提交阶段调用（该阶段 pose 已含相机旋转，
 * 位移需自行换算为「世界坐标 − 相机坐标」，与 BER 约定一致）。</p>
 */
public final class WorldPanelSubmit {
	private WorldPanelSubmit() {
	}

	/** 像素→世界换算：100 px = 1 格（与 1.21.1 原实现 PIXELS_PER_BLOCK 一致） */
	static final float PXB = 100f;

	/** 左键点击的视线是否命中世界立牌矩形（供「点桌心面板方向 = 点确定」）。
	 *  与 {@link #submit} 同一套锚点/尺寸来源：立牌底边贴锚点、水平居中、朝向相机。 */
	public static boolean hitTest() {
		Minecraft mc = Minecraft.getInstance();
		boolean settle = MahjongSettlementScreen.worldActive;
		boolean delta = MahjongPointDeltaScreen.isActiveWorld();
		if ((!settle && !delta) || mc.player == null || mc.level == null)
			return false;
		Vec3 anchor = MahjongTableClient.floatingPanelAnchor();
		if (anchor == null)
			return false;
		int pw, ph;
		if (settle) {
			int[] sz = MahjongSettlementScreen.panelSize(Integer.MAX_VALUE / 2);
			pw = sz[0];
			ph = sz[1];
		} else {
			int[] sz = MahjongPointDeltaScreen.measurePanel();
			if (sz == null)
				return false;
			pw = sz[0];
			ph = sz[1];
		}
		if (pw <= 0 || ph <= 0)
			return false;
		Vec3 eye = mc.player.getEyePosition();
		Vec3 look = mc.player.getViewVector(1.0f);
		// 面板法线 = 锚点→相机的水平方向（竖直立牌水平朝向玩家，无俯仰）
		double nx = eye.x - anchor.x, nz = eye.z - anchor.z;
		double nl = Math.sqrt(nx * nx + nz * nz);
		if (nl < 1e-4)
			return false;
		nx /= nl;
		nz /= nl;
		double denom = look.x * nx + look.z * nz;
		if (denom > -1e-4)
			return false; // 视线平行/背向面板
		double t = ((anchor.x - eye.x) * nx + (anchor.z - eye.z) * nz) / denom;
		if (t <= 0)
			return false;
		Vec3 hit = eye.add(look.scale(t));
		// 横向：面板水平轴 = 法线的水平垂直向量（方向无所谓，取绝对值）
		double du = (hit.x - anchor.x) * -nz + (hit.z - anchor.z) * nx;
		double margin = 0.1; // 10px 宽容，准星贴边也能点中
		if (Math.abs(du) > pw / 2f / PXB + margin)
			return false;
		double dv = hit.y - anchor.y; // 底边贴锚点，向上为面板高度
		return dv >= -margin && dv <= ph / PXB + margin;
	}

	/** 上一帧面板是否激活（驱动桌心信息文本隐藏/恢复） */
	private static boolean panelActiveLast;

	/** 由 Mixin 每帧调用（LevelRenderer.submitBlockEntities 尾部） */
	public static void submit(PoseStack pose, LevelRenderState state, SubmitNodeCollector collector) {
		Minecraft mc = Minecraft.getInstance();
		boolean settle = MahjongSettlementScreen.worldActive;
		boolean delta = MahjongPointDeltaScreen.isActiveWorld();
		boolean active = settle || delta;
		// 面板激活期间隐藏桌心信息文本（与面板重叠）；关闭后恢复
		if (active != panelActiveLast) {
			panelActiveLast = active;
			MahjongTableClient.setCenterInfoVisible(!active);
		}
		if (!active || mc.level == null || mc.player == null)
			return;

		Vec3 anchor = MahjongTableClient.floatingPanelAnchor();
		if (anchor == null)
			return;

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

		Vec3 cam = state.cameraRenderState.pos;
		pose.pushPose();
		try {
			// 与 BER 相同约定：pose 已含相机旋转，这里换算到锚点（相机相对位移）
			pose.translate(anchor.x - cam.x, anchor.y - cam.y, anchor.z - cam.z);
			// 水平朝向玩家：绕世界 Y 轴旋转，面板法线 (+Z) 指向相机水平方向
			double dx = cam.x - anchor.x;
			double dz = cam.z - anchor.z;
			pose.rotateDegrees(Axis.YP, (float) Math.toDegrees(Math.atan2(dx, dz)));
			// 像素空间（y 向下）→ 世界空间（y 向上）：水平居中（面板中央对准桌心），
			// 底边贴锚点，再翻转 y
			pose.translate(-pw / 2f / PXB, ph / PXB, 0);
			pose.scale(1f / PXB, -1f / PXB, 1f / PXB);

			PanelPainter p = new World(pose, collector);
			if (settle)
				MahjongSettlementScreen.renderWorldInto(p);
			else
				MahjongPointDeltaScreen.renderWorldInto(p);
		} finally {
			pose.popPose();
		}
	}

	/** 世界后端绘制器：把面板原语翻译成 submit-node */
	private static final class World implements PanelPainter {
		/** 与 vanilla text_display 一致：非透视模式用 POLYGON_OFFSET 防 z-fighting */
		private static final Font.DisplayMode MODE = Font.DisplayMode.POLYGON_OFFSET;
		/** 全亮：结算面板是 UI 性质内容，不受环境光照影响（packed light 15|15） */
		private static final int FULL_BRIGHT = 0xF000F0;

		private final PoseStack pose;
		private final SubmitNodeCollector collector;

		World(PoseStack pose, SubmitNodeCollector collector) {
			this.pose = pose;
			this.collector = collector;
		}

		@Override
		public void fill(int x0, int y0, int x1, int y1, int argb) {
			if ((argb >>> 24) == 0)
				return;
			collector.submitTextBackground(pose, x0, y0, x1, y1, argb, MODE, FULL_BRIGHT);
		}

		@Override
		public void text(Font font, String s, int x, int y, int argb, boolean shadow) {
			collector.submitText(pose, x, y, Component.literal(s).getVisualOrderText(),
					shadow, MODE, FULL_BRIGHT, argb, 0, 0);
		}

		@Override
		public void centeredText(Font font, String s, int cx, int y, int argb) {
			collector.submitText(pose, cx - font.width(s) / 2f, y, Component.literal(s).getVisualOrderText(),
					false, MODE, FULL_BRIGHT, argb, 0, 0);
		}

		@Override
		public void blit(Identifier tex, int x, int y, float u, float v, int w, int h,
				int regionW, int regionH, int texW, int texH) {
			float u0 = u / texW, u1 = (u + regionW) / texW;
			float v0 = v / texH, v1 = (v + regionH) / texH;
			// 必须用 textPolygonOffset：面板背景/文字走 POLYGON_OFFSET 管线（向相机拉近，
			// vanilla Font.prepareBackground 还在 z=-0.01）。无偏移的 text 变体与背景同平面
			// 会输掉深度测试 → 牌面被背景盖住只剩色块。
			collector.submitCustomGeometry(pose, RenderTypes.textPolygonOffset(tex), (pp, vc) -> {
				// 顶点顺序与 GUI blit 一致：左上 → 左下 → 右下 → 右上（v0 = 贴图顶部）。
				// text 管线顶点格式 = POSITION+COLOR+UV0+UV2(lightmap)，缺 light 会崩
				// （Missing elements in vertex），必须写满四项。
				vc.addVertex(pp, x, y, 0).setUv(u0, v0).setColor(0xFFFFFFFF).setLight(FULL_BRIGHT);
				vc.addVertex(pp, x, y + h, 0).setUv(u0, v1).setColor(0xFFFFFFFF).setLight(FULL_BRIGHT);
				vc.addVertex(pp, x + w, y + h, 0).setUv(u1, v1).setColor(0xFFFFFFFF).setLight(FULL_BRIGHT);
				vc.addVertex(pp, x + w, y, 0).setUv(u1, v0).setColor(0xFFFFFFFF).setLight(FULL_BRIGHT);
			});
		}

		@Override
		public void pushTransform(float tx, float ty, float sx, float sy) {
			pose.pushPose();
			pose.translate(tx, ty, 0);
			pose.scale(sx, sy, 1);
		}

		@Override
		public void popTransform() {
			pose.popPose();
		}
	}
}
