package mcr.riichi_arise.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import mcr.riichi_arise.fabric.PacketDistributor;

import mcr.riichi_arise.network.PaipuPayload;

/**
 * 牌谱详情界面：牌谱列表点击条目后先进入本界面（不直接回放），
 * 显示所选对局每名玩家的立直/荣和/自摸/放铳数与终局顺位点数，
 * 下方提供"播放回放"与"下载牌谱"按钮。Esc 返回牌谱列表。
 */
public class PaipuDetailScreen extends Screen {
	/** 详情数据（对局级） */
	private static final class Detail {
		final String[] names = new String[] { "P1", "P2", "P3", "P4" };
		final int[] riichi = new int[4];
		final int[] ron = new int[4];
		final int[] tsumo = new int[4];
		final int[] houjuu = new int[4];
		final long[] points = new long[4];
		final int[] rank = { 1, 1, 1, 1 };
		boolean hasEnd;
		int playerCount = 4;
		String content = ""; // 所选对局所在桌的牌谱全文（播放回放用）
	}

	/** 待展示的对局数据（Data 包到达 → {@link #apply}） */
	private final long originPacked;
	private final int gameIdx;
	private final Detail detail;
	/** 回放退出后返回本界面 */
	private Runnable replayReturn;

	public PaipuDetailScreen(long originPacked, int gameIdx, Detail detail) {
		super(Component.translatable("gui.riichi_arise.paipu.detail_title"));
		this.originPacked = originPacked;
		this.gameIdx = gameIdx;
		this.detail = detail;
	}

	/** 牌谱列表点击条目时置位：下一次收到牌谱全文进入详情界面而非直接回放 */
	public static int pendingGameIdx = -1;

	public static boolean consumePending() {
		return pendingGameIdx >= 0;
	}

	/** 详情请求的牌谱全文到达：解析统计并打开详情界面 */
	public static void apply(long originPacked, String content, int gameIdx) {
		pendingGameIdx = -1;
		Detail d = parse(content, gameIdx);
		d.content = content == null ? "" : content;
		Minecraft.getInstance().gui.setScreen(new PaipuDetailScreen(originPacked, gameIdx, d));
	}

	// ==================================================================
	// 统计解析（仅所选对局段：第 gameIdx 个 G…E 段）
	// ==================================================================

	private static Detail parse(String content, int gameIdx) {
		Detail d = new Detail();
		if (content == null || content.isEmpty())
			return d;
		int g = -1;
		boolean inTarget = false;
		for (String line : content.split("\n")) {
			line = line.trim();
			if (line.isEmpty())
				continue;
			String[] t = line.split("\\|", -1);
			if (t[0].equals("G")) {
				g++;
				inTarget = g == gameIdx;
				if (inTarget) {
					for (int i = 0; i < 4 && 3 + i < t.length; i++)
						if (!t[3 + i].isBlank())
							d.names[i] = t[3 + i];
					d.playerCount = "-".equals(d.names[3]) ? 3 : 4;
				}
			} else if (!inTarget) {
				continue;
			} else if (t[0].equals("T")) {
				// T|席|d|牌记法|旗（旗 r = 立直宣言）
				int seat = parseInt(t.length > 1 ? t[1] : "0");
				if (t.length > 4 && t[2].equals("d") && t[4].trim().equals("r")
						&& seat >= 0 && seat < 4)
					d.riichi[seat]++;
			} else if (t[0].equals("H")) {
				int win = parseInt(t.length > 3 ? t[3] : "0");
				boolean ron = t.length > 2 && t[2].equals("r");
				if (t.length > 2 && (t[2].equals("r") || t[2].equals("t"))
						&& win >= 0 && win < 4) {
					if (ron) {
						d.ron[win]++;
						int from = parseInt(t.length > 4 ? t[4] : "0");
						if (from >= 0 && from < 4)
							d.houjuu[from]++;
					} else {
						d.tsumo[win]++;
					}
				}
			} else if (t[0].equals("E")) {
				String[] pts = (t.length > 1 ? t[1] : "").split(",");
				for (int i = 0; i < 4 && i < pts.length; i++)
					d.points[i] = parseLong(pts[i]);
				d.hasEnd = true;
			}
		}
		// 顺位（点数降序，同点同顺位）
		for (int i = 0; i < 4; i++) {
			int r = 1;
			for (int j = 0; j < 4; j++)
				if (d.points[j] > d.points[i])
					r++;
			d.rank[i] = r;
		}
		return d;
	}

	private static long parseLong(String str) {
		try {
			return Long.parseLong(str.trim());
		} catch (RuntimeException e) {
			return 0L;
		}
	}

	private static int parseInt(String str) {
		try {
			return Integer.parseInt(str.trim());
		} catch (Exception e) {
			return 0;
		}
	}

	// ==================================================================
	// 界面
	// ==================================================================

	private static final int PANEL_W = 300;

	@Override
	protected void init() {
		replayReturn = () -> Minecraft.getInstance().gui.setScreen(
				new PaipuDetailScreen(originPacked, gameIdx, detail));
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor gfx) {
		int mouseX = gfx.mouseX();
		int mouseY = gfx.mouseY();
		float partialTick = gfx.partialTicks();
		super.extractRenderState(gfx);
		var font = this.font;
		int left = this.width / 2 - PANEL_W / 2;
		int top = 34;
		gfx.centeredText(font, this.title, this.width / 2, top - 20, 0xFFFFFFFF);

		// 表头：玩家 | 立直 | 荣和 | 自摸 | 放铳 | 顺位 | 终局点数
		int[] colX = { 10, 130, 172, 214, 256, 292, 340 };
		String[] head = { "gui.riichi_arise.paipu.detail_player", "gui.riichi_arise.paipu.detail_riichi",
				"gui.riichi_arise.paipu.detail_ron", "gui.riichi_arise.paipu.detail_tsumo",
				"gui.riichi_arise.paipu.detail_houjuu", "gui.riichi_arise.paipu.detail_rank",
				"gui.riichi_arise.paipu.detail_points" };
		for (int i = 0; i < head.length; i++)
			gfx.text(font, Component.translatable(head[i]).getString(), left + colX[i], top, 0xFF99CCFF, false);
		int rowH = 18;
		for (int seat = 0; seat < detail.playerCount; seat++) {
			int y = top + 14 + seat * rowH;
			gfx.fill(left + 4, y - 2, left + PANEL_W - 4, y + rowH - 4,
					seat % 2 == 0 ? 0x30A0A0A0 : 0x20808080);
			gfx.text(font, detail.names[seat], left + colX[0], y, 0xFFFFFFFF, false);
			gfx.text(font, String.valueOf(detail.riichi[seat]), left + colX[1], y, 0xFFFFFFFF, false);
			gfx.text(font, String.valueOf(detail.ron[seat]), left + colX[2], y, 0xFFFFFFFF, false);
			gfx.text(font, String.valueOf(detail.tsumo[seat]), left + colX[3], y, 0xFFFFFFFF, false);
			gfx.text(font, String.valueOf(detail.houjuu[seat]), left + colX[4], y, 0xFFFFFFFF, false);
			int r = detail.rank[seat];
			int rankColor = r == 1 ? 0xFFFFD700 : r == 2 ? 0xFFC0C0C0 : r == 3 ? 0xFFCD7F32 : 0xFFAAAAAA;
			gfx.text(font, String.valueOf(r), left + colX[5], y, rankColor, false);
			gfx.text(font, String.valueOf(detail.points[seat]), left + colX[6], y, 0xFFFFFFFF, false);
		}
		if (!detail.hasEnd) {
			gfx.centeredText(font,
					Component.translatable("gui.riichi_arise.paipu.detail_no_end").getString(),
					this.width / 2, top + 14 + 4 * 18 + 4, 0xFFFFCC66);
		}

		// 底部按钮：播放回放 / 下载牌谱
		int bw = 100, bh = 20;
		int gap = 16;
		int total = bw * 2 + gap;
		int by = this.height - 40;
		int bx = this.width / 2 - total / 2;
		drawButton(gfx, bx, by, bw, bh, mouseX, mouseY,
				Component.translatable("gui.riichi_arise.paipu.detail_play").getString());
		drawButton(gfx, bx + bw + gap, by, bw, bh, mouseX, mouseY,
				Component.translatable("gui.riichi_arise.paipu.download").getString());
		// 记录按钮区域供点击判定
		playRect = new int[] { bx, by, bx + bw, by + bh };
		dlRect = new int[] { bx + bw + gap, by, bx + bw + gap + bw, by + bh };
	}

	private int[] playRect, dlRect;

	private void drawButton(GuiGraphicsExtractor gfx, int x, int y, int w, int h, int mx, int my, String text) {
		boolean hov = mx >= x && mx < x + w && my >= y && my < y + h;
		gfx.fill(x, y, x + w, y + h, hov ? 0x5060A0C0 : 0x30406080);
		gfx.centeredText(this.font, text, x + w / 2, y + 6, 0xFFFFFFFF);
	}

	@Override
	public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean doubleClick) {
		double mouseX = event.x();
		double mouseY = event.y();
		int button = event.button();
		if (button == 1) {
			if (inRect(playRect, mouseX, mouseY)) {
				PaipuReplay.open(originPacked, detail.content, true, gameIdx, replayReturn);
				return true;
			}
			if (inRect(dlRect, mouseX, mouseY)) {
				PacketDistributor.sendToServer(new PaipuPayload.DownloadRequest(originPacked));
				return true;
			}
		}
		return super.mouseClicked(event, doubleClick);
	}

	private static boolean inRect(int[] r, double x, double y) {
		return r != null && x >= r[0] && x < r[2] && y >= r[1] && y < r[3];
	}

	@Override
	public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
		int keyCode = event.key();
		int scanCode = event.keycode();
		int modifiers = event.modifiers();
		if (keyCode == com.mojang.blaze3d.platform.InputConstants.KEY_ESCAPE) {
			PaipuListScreen.open();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public void tick() {
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
