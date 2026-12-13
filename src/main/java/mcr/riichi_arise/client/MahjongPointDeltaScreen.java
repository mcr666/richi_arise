package mcr.riichi_arise.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import mcr.riichi_arise.network.MahjongPointDeltaPayload;

/**
 * 点数变化界面（和牌结算界面关闭后展示）：四家点数 局前 → 局后，带结算动画：
 * 出现即显示原点数 + 右侧红/绿增减数 → 1s 后点数 1s 内快速浮动到最终点数 →
 * 四家名字从变动前点数排名按变动后点数排名上下滑动 → 最后 3s 自动确认（回 settle_confirm 推进服务端）。
 * 点击/回车确认后进入"等待其他玩家"状态（省略号点数循环变动）：界面可继续关闭，
 * 关闭后在动作栏持续提示，直到全员确认、服务端推进下一局。
 */
public class MahjongPointDeltaScreen extends Screen {
	// 结算动画时间轴（tick，1/20s）：
	//   0s    界面出现：四家按变动前点数排名排列，显示原点数，右侧红/绿点数增减数
	//   1s    点数变动家的点数开始快速浮动，1s 内（即 2s 时）变到最终点数
	//   2s    点数落定 → 四家名字从变动前排名滑动到变动后点数排名（1~n 位）
	//   3s    排序完成 → 开始 3s 自动确认倒计时，超时回传推进
	// 精简版（fast，修罗之战中盘和牌）：整体时间轴压缩，自动确认 2.5s（共约 3.5s）
	private static final int FAST_POINTS_DELAY_TICKS = 4;    // 0.2s：点数开始浮动前
	private static final int FAST_POINTS_DURATION_TICKS = 8; // 0.4s：浮动到最终点数
	private static final int FAST_REORDER_DURATION_TICKS = 8; // 0.4s：名字按排名滑动
	private static final int FAST_COUNTDOWN_TICKS = 50;      // 2.5s：自动确认倒计时（留足看清本次收支的时间）

	private MahjongPointDeltaPayload.PointDeltaMessage data;
	private int age;
	/** 已确认、正在等其他玩家（确认包已发出） */
	private boolean waiting;
	/** 全局"等待其他玩家"状态：界面关闭后仍继续在动作栏提示，直到服务端推进（closeIfOpen） */
	private static boolean waitingForOthers;
	/** 等待计时（tick）：驱动省略号点数 1→6 循环与确认包周期重发 */
	private static int waitTicks;
	/** 本界面是否已发过 settle_confirm（避免重复发包） */
	private boolean confirmSent;
	/** 本次时间轴（普通结算 / 精简快速结算各一套，构造时确定） */
	private final int pointsDelay, pointsDuration, reorderStart, reorderDuration, countdownStart, countdownTicks,
			autoConfirm;

	private MahjongPointDeltaScreen(MahjongPointDeltaPayload.PointDeltaMessage data) {
		super(Component.translatable("gui.riichi_arise.settlement.title"));
		this.data = data;
		if (data.fast()) {
			pointsDelay = FAST_POINTS_DELAY_TICKS;
			pointsDuration = FAST_POINTS_DURATION_TICKS;
			reorderStart = pointsDelay + pointsDuration;
			reorderDuration = FAST_REORDER_DURATION_TICKS;
			countdownStart = reorderStart + reorderDuration;
			countdownTicks = FAST_COUNTDOWN_TICKS;
		} else {
			pointsDelay = 20;      // 1s：点数开始浮动前
			pointsDuration = 20;   // 1s：浮动到最终点数
			reorderStart = pointsDelay + pointsDuration;
			reorderDuration = 20;  // 1s：名字按排名滑动
			countdownStart = reorderStart + reorderDuration;
			countdownTicks = 60;   // 3s：自动确认倒计时
		}
		autoConfirm = countdownStart + countdownTicks;
	}

	/** 世界悬浮模式（设置「结算界面悬浮牌桌上空」）下的活体实例：不 setScreen，由 MahjongWorldPanels 手动驱动 tick 与渲染 */
	private static MahjongPointDeltaScreen worldInstance;

	/** 世界悬浮面板是否正在展示 */
	public static boolean isActiveWorld() {
		return worldInstance != null;
	}
	/** 世界模式面板尺寸（最近一次计算，供 FBO 与世界四边形取尺寸） */
	static int panelW, panelH;

	public static void open(MahjongPointDeltaPayload.PointDeltaMessage data) {
		mcr.riichi_arise.client.MahjongSettlementScreen.discardPendingOpen();
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null)
			return;
		// 已在等待其他玩家（界面可关）或本界面已打开：不重复打开/重置动画
		if (waitingForOthers || mc.gui.screen() instanceof MahjongPointDeltaScreen || worldInstance != null)
			return;
		// 设置「结算界面样式」= FLOAT：不开 GUI，面板渲染在参战桌上空（确认仍走倒计时/键盘确认包重发）
		if (mcr.riichi_arise.RichiConfig.SETTLEMENT_DISPLAY.get() == mcr.riichi_arise.RichiConfig.SettlementDisplay.FLOAT) {
			worldInstance = new MahjongPointDeltaScreen(data);
			return;
		}
		mc.gui.setScreen(new MahjongPointDeltaScreen(data));
	}

	/** 世界悬浮面板每 tick（MahjongClient 转发）：驱动动画计时与自动确认 */
	public static void tickWorld() {
		if (worldInstance == null) {
			attackWasDown = false;
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || mc.level == null) {
			worldInstance = null;
			return;
		}
		// 左键点击桌心面板方向 = 点「确认」（按下沿触发；已在等待其他玩家时忽略，避免重置提示动画）
		boolean attackDown = mc.options.keyAttack.isDown();
		if (attackDown && !attackWasDown && WorldPanelSubmit.hitTest() && !worldInstance.waiting)
			worldInstance.confirm();
		attackWasDown = attackDown;
		worldInstance.tick();
	}

	/** 上一 tick 左键是否按着（沿检测用） */
	private static boolean attackWasDown;

	/** 面板尺寸（宽固定 210）：世界模式 FBO 尺寸用；无活体实例返回 null */
	static int[] measurePanel() {
		if (worldInstance == null)
			return null;
		int n = worldInstance.seats();
		int h = 14 * 2 + 14 + 12 + n * 20 + 14;
		return new int[] { 210, h };
	}

	/** 世界立牌渲染（WorldPanelSubmit 调用）：面板原样绘制在 (0,0) */
	public static void renderWorldInto(PanelPainter g) {
		if (worldInstance == null || worldInstance.data == null)
			return;
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || mc.level == null) {
			worldInstance = null;
			return;
		}
		int pad = 14;
		int rowH = 20;
		int n = worldInstance.seats();
		int h = pad * 2 + 14 + 12 + n * rowH + 14;
		int w = 210;
		panelW = w;
		panelH = h;
		worldInstance.renderPanelInto(g, mc.font, 0, 0, w, h);
	}

	/** 服务端推进下一局：关闭已打开的点数变化界面，并清掉等待提示 */
	public static void closeIfOpen() {
		waitingForOthers = false;
		waitTicks = 0;
		worldInstance = null;
		Minecraft mc = Minecraft.getInstance();
		if (mc.gui.screen() instanceof MahjongPointDeltaScreen)
			mc.gui.setScreen(null);
	}

	/** 客户端每 tick（MahjongClient 转发）：等待其他玩家时驱动省略号动画、周期重发确认并在动作栏提示 */
	public static void tickWaiting() {
		if (!waitingForOthers)
			return;
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || mc.level == null) {
			// 退出世界/断线：清掉等待状态，避免残留动作栏提示
			waitingForOthers = false;
			waitTicks = 0;
			return;
		}
		waitTicks++;
		// 已不是该桌参战者（切维度/被移出座位/换桌）：不再后台重发确认，清掉等待状态
		MahjongPointDeltaPayload.PointDeltaMessage prepared = MahjongPointDeltaPayload.prepared;
		mcr.riichi_arise.network.MahjongTablePayload.ViewMessage view =
				MahjongTableClient.participatingView();
		if (prepared == null || view == null || view.viewerSeat() < 0
				|| view.originPacked() != prepared.originPacked()) {
			waitingForOthers = false;
			waitTicks = 0;
			return;
		}
		// 每 20 tick 重发一次确认：服务端可能还处于结算阶段（确认会被并入下一阶段），重发保证最终生效
		if (waitTicks % 20 == 1)
			sendConfirm(prepared.originPacked());
		// 界面已关闭时在动作栏继续提示，直到全员确认、服务端推进
		if (!(mc.gui.screen() instanceof MahjongPointDeltaScreen))
			mc.gui.hud.setOverlayMessage(Component.literal(waitingText()), false);
	}

	/** "正在等待其他玩家" + 1~6 个点循环变动 */
	private static String waitingText() {
		int dots = waitTicks / 5 % 6 + 1;
		return Component.translatable("gui.riichi_arise.points.waiting").getString() + ".".repeat(dots);
	}

	private static void sendConfirm(long originPacked) {
		mcr.riichi_arise.fabric.PacketDistributor.sendToServer(
				new mcr.riichi_arise.network.MahjongGamePayloads.ActionMessage(originPacked, "settle_confirm", ""));
	}

	@Override
	public void tick() {
		if (waiting)
			return;
		if (++age >= autoConfirm)
			confirm();
	}

	/** 确认：回传服务端（阶段 2 全员确认即续局），进入等待其他玩家状态（界面保留，可自行关闭）。
	 *  观战者确认不参与服务端推进（纯 AI 对局旁观时尤其不能卡在等待），直接关闭界面。 */
	private void confirm() {
		if (this.data == null)
			return;
		// 确认包不依赖参战者判定：判定只是"界面归属"的辅助，
		// 一旦误判会让真正的参战者发不出确认，只能干等到服务端兜底倒计时
		if (!confirmSent) {
			confirmSent = true;
			sendConfirm(this.data.originPacked());
		}
		if (!isParticipant()) {
			// 观战者：确认不会推进服务端结算，直接关闭界面；
			// 世界悬浮实例不经过 Screen.init()（this.minecraft 为 null），不能走 onClose()，直接清实例
			if (worldInstance == this) {
				worldInstance = null;
				return;
			}
			onClose();
			return;
		}
		waiting = true;
		waitingForOthers = true;
		waitTicks = 0;
	}

	/** 本地玩家是否为该桌参战者（观战者的确认不会推进服务端结算） */
	private boolean isParticipant() {
		mcr.riichi_arise.network.MahjongTablePayload.ViewMessage view = MahjongTableClient.participatingView();
		return view != null && view.viewerSeat() >= 0 && view.originPacked() == this.data.originPacked();
	}

	@Override
	public void onClose() {
		// 世界悬浮实例不经过 Screen.init()（this.minecraft 为 null），super.onClose() 会 NPE：只清实例
		if (worldInstance == this) {
			worldInstance = null;
			return;
		}
		// ESC/任意方式关闭 = 确认：tick 停止后不会再自动确认，只靠服务端长兜底会表现为"对局卡住"。
		// 观战者不参与推进（confirm 内部也会跳过），已确认/正在等待的不重复发包。
		if (!this.waiting && this.data != null && isParticipant())
			confirm();
		// 界面关闭不取消等待：动作栏继续提示，直到服务端推进
		super.onClose();
	}

	/** 参战人数（三麻 3 / 四麻 4）：第 4 席在三麻不存在，不显示 */
	private int seats() {
		return Math.max(1, Math.min(4, this.data == null ? 4 : this.data.playerCount()));
	}

	/** 排名行：按给定点数高→低排 1~n 位；同分保持座位序（Arrays.sort 稳定排序） */
	private int[] rankOrder(java.util.List<Integer> points) {
		int n = seats();
		Integer[] order = new Integer[n];
		for (int i = 0; i < n; i++)
			order[i] = i;
		java.util.Arrays.sort(order, (a, b) -> Integer.compare(points.get(b), points.get(a)));
		int[] out = new int[n];
		for (int i = 0; i < n; i++)
			out[i] = order[i];
		return out;
	}

	/** 某座位在排名数组中的行号（1~n 位，越界回退 0） */
	private static int indexOf(int[] order, int seat) {
		for (int i = 0; i < order.length; i++)
			if (order[i] == seat)
				return i;
		return 0;
	}

	/** 点数动画：1s 延迟后 1s 内从原点数快速浮动到最终点数（缓出：先快后落定） */
	private int animatedPoints(int before, int after) {
		if (age < pointsDelay)
			return before;
		double p = (age - pointsDelay) / (double) pointsDuration;
		p = Math.max(0.0, Math.min(1.0, p));
		double e = 1 - Math.pow(1 - p, 3); // ease-out：快速起跳、末尾落定
		return (int) Math.round(before + (after - before) * e);
	}

	@Override
	public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
		int keyCode = event.key();
		int scanCode = event.keycode();
		int modifiers = event.modifiers();
		if (keyCode == com.mojang.blaze3d.platform.InputConstants.KEY_RETURN
				|| keyCode == com.mojang.blaze3d.platform.InputConstants.KEY_SPACE
				|| keyCode == com.mojang.blaze3d.platform.InputConstants.KEY_E) {
			confirm();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean doubleClick) {
		double mouseX = event.x();
		double mouseY = event.y();
		int button = event.button();
		confirm();
		return true;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g) {
		int mouseX = g.mouseX();
		int mouseY = g.mouseY();
		float partialTick = g.partialTicks();
		super.extractRenderState(g);
		if (this.data == null)
			return;
		int pad = 14;
		int rowH = 20;
		int n = seats();
		int h = pad * 2 + 14 + 12 + n * rowH + 14;
		int w = 210;
		int left = this.width / 2 - w / 2;
		int top = this.height / 2 - h / 2 - 8;
		renderPanelInto(PanelPainter.gui(g), this.font, left, top, w, h);
	}

	/** 面板绘制主体（GUI 与世界悬浮共用）：以 (left,top) 为左上角绘制动画面板。
	 *  font 由调用方显式传入（世界悬浮实例不经过 Screen.init()，this.font 为 null）。 */
	private void renderPanelInto(PanelPainter g, Font font, int left, int top, int w, int h) {
		int pad = 14;
		int rowH = 20;
		int n = seats();
		g.fill(left, top, left + w, top + h, 0xE0000000);
		int border = 0xFFB8860B;
		g.fill(left, top, left + w, top + 1, border);
		g.fill(left, top + h - 1, left + w, top + h, border);
		g.fill(left, top, left + 1, top + h, border);
		g.fill(left + w - 1, top, left + w, top + h, border);

		int y = top + 6;
		g.centeredText(font,
				Component.translatable("gui.riichi_arise.points.title").getString(), left + w / 2, y, 0xFFFFFF55);
		y += 16;
		String pt = Component.translatable("gui.riichi_arise.settlement.pt").getString();
		// 变动前/变动后两套排名口径一致：各自按对应的点数高→低排（同分按座位序）
		int[] beforeOrder = rankOrder(this.data.before());
		int[] afterOrder = rankOrder(this.data.after());
		for (int seat = 0; seat < n; seat++) {
			int before = this.data.before().get(seat);
			int after = this.data.after().get(seat);
			int delta = after - before;
			// 当前显示点数：原点数 → 1s 后 1s 内快速浮动到最终点数（未变动的家恒为原点数）
			int shown = animatedPoints(before, after);
			// 行位置：先按变动前点数排名，点数落定后按变动后点数排名上下滑动到 1~n 位
			int initialRow = indexOf(beforeOrder, seat);
			int targetRow = indexOf(afterOrder, seat);
			double rowF = initialRow;
			if (age >= reorderStart) {
				double p = Math.min(1.0, (age - reorderStart) / (double) reorderDuration);
				double e = p * p * (3 - 2 * p); // smoothstep
				rowF = initialRow + (targetRow - initialRow) * e;
			}
			int rowY = (int) Math.round(y + rowF * rowH);
			g.text(font, this.data.names().get(seat), left + pad, rowY, 0xFFFFFFFF, true);
			g.text(font, String.valueOf(shown), left + pad + 70, rowY, 0xFFCCCCCC, false);
			String deltaStr = (delta >= 0 ? "+" : "") + delta;
			int color = delta > 0 ? 0xFF7FFF7F : delta < 0 ? 0xFFFF7F7F : 0xFFFFFFFF;
			String line = deltaStr + pt;
			g.text(font, line, left + w - pad - font.width(line), rowY, color, true);
		}
		// 3s 自动确认倒计时：名字排序完成后才开始（正在等待其他玩家时改为显示等待提示）
		if (waitingForOthers) {
			g.centeredText(font, waitingText(), left + w / 2, y + n * rowH + 2, 0xFFFFAA55);
		} else if (age >= countdownStart) {
			int remain = Math.max(0, (autoConfirm - age + 19) / 20);
			String cd = Component.translatable("gui.riichi_arise.points.confirm_in", remain).getString();
			g.centeredText(font, cd, left + w / 2, y + n * rowH + 2, 0xFFFFAA55);
		}
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
