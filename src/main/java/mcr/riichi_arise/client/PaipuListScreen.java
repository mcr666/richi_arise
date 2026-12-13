package mcr.riichi_arise.client;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import mcr.riichi_arise.fabric.PacketDistributor;

import mcr.riichi_arise.network.PaipuPayload;

/**
 * 牌谱列表界面：打开时向服务端请求 data/mahjong/*.log 清单（按修改时间倒序）。
 * 支持筛选框（匹配桌坐标/日期等清单文本）。点击条目 → 请求该桌牌谱全文 → 打开
 * {@link PaipuDetailScreen} 详情界面（不直接回放）。Esc 返回时重新请求列表。
 * 条目格式 "x_y_z|局序|开始毫秒"（服务端 list() 按对局生成，一桌多局各成条目）。
 */
public class PaipuListScreen extends Screen {
	/** 最近一次服务端清单（apply 写入，屏幕 tick 读取） */
	private static volatile String[] latest = null;

	/** 滚动偏移（条目行数） */
	private int scroll;

	/** 雀魂牌谱输入框（链接/uuid，回车载入） */
	private EditBox majsoulInput;

	/** 牌谱筛选框（匹配桌坐标/日期） */
	private EditBox filterInput;

	public PaipuListScreen() {
		super(Component.translatable("gui.riichi_arise.paipu.list_title"));
	}

	public static void open() {
		Minecraft.getInstance().gui.setScreen(new PaipuListScreen());
	}

	/** 服务端清单到达 */
	public static void apply(String[] entries) {
		latest = entries;
		if (Minecraft.getInstance().gui.screen() instanceof PaipuListScreen s)
			s.scroll = 0;
	}

	@Override
	protected void init() {
		latest = null;
		PacketDistributor.sendToServer(new PaipuPayload.ListRequest());
		// 筛选框：列表标题下方
		filterInput = new EditBox(this.font, this.width / 2 - 100, this.height - 76, 200, 16,
				Component.translatable("gui.riichi_arise.paipu.filter"));
		filterInput.setMaxLength(64);
		filterInput.setHint(Component.translatable("gui.riichi_arise.paipu.filter_hint"));
		filterInput.setResponder(s -> scroll = 0);
		addRenderableWidget(filterInput);
		// 雀魂牌谱载入行：输入框（链接/uuid）+ 按钮，位于列表与"本地牌谱"按钮之间
		majsoulInput = new EditBox(this.font, this.width / 2 - 120, this.height - 54, 160, 18,
				Component.translatable("gui.riichi_arise.paipu.majsoul_btn"));
		majsoulInput.setMaxLength(300);
		majsoulInput.setHint(Component.translatable("gui.riichi_arise.paipu.majsoul_hint"));
		addRenderableWidget(majsoulInput);
	}

	private static final int ROW_H = 22;
	private static final int PANEL_W = 240;

	private int rowsVisible() {
		return Math.max(1, (this.height - 116) / ROW_H);
	}

	/** 筛选后的清单下标（筛选框文本（不区分大小写）匹配条目文本 = 桌坐标 + 日期） */
	private List<Integer> filtered() {
		List<Integer> out = new ArrayList<>();
		String q = filterInput == null ? "" : filterInput.getValue().trim().toLowerCase();
		if (latest == null)
			return out;
		SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm");
		for (int i = 0; i < latest.length; i++) {
			if (q.isEmpty()) {
				out.add(i);
				continue;
			}
			String[] p = latest[i].split("\\|");
			String text = p.length > 0 ? p[0].replace("_", ", ") : "";
			if (p.length > 2) {
				try {
					text += " " + fmt.format(new Date(Long.parseLong(p[2])));
				} catch (Exception ignored) {
				}
			}
			if (text.toLowerCase().contains(q))
				out.add(i);
		}
		return out;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor gfx) {
		int mouseX = gfx.mouseX();
		int mouseY = gfx.mouseY();
		float partialTick = gfx.partialTicks();
		super.extractRenderState(gfx);
		var font = this.font;
		int left = this.width / 2 - PANEL_W / 2;
		int top = 30;
		gfx.centeredText(font, this.title, this.width / 2, top - 16, 0xFFFFFF);

		List<Integer> rows = filtered();
		if (latest == null) {
			gfx.centeredText(font, "...", this.width / 2, top + 20, 0xAAAAAA);
			return;
		}
		if (rows.isEmpty()) {
			gfx.centeredText(font, Component.translatable("gui.riichi_arise.paipu.filter_none").getString(),
					this.width / 2, top + 20, 0xFFCC66);
			return;
		}
		SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm");
		int max = Math.min(rows.size(), scroll + rowsVisible());
		for (int vi = scroll; vi < max; vi++) {
			int i = rows.get(vi);
			String[] p = latest[i].split("\\|");
			int y = top + (vi - scroll) * ROW_H;
			boolean hovRow = mouseX >= left && mouseX < left + PANEL_W && mouseY >= y && mouseY < y + ROW_H - 2;
			gfx.fill(left, y, left + PANEL_W, y + ROW_H - 2, hovRow ? 0x509090C0 : 0x30A0A0A0);
			// 对局序号 + 桌坐标
			String label = "对局 " + (p.length > 1 ? (safeInt(p[1]) + 1) : 1) + " · 风盘 ("
					+ (p.length > 0 ? p[0].replace("_", ", ") : "?") + ")";
			gfx.text(font, label, left + 6, y + 4, 0xFFFFA0, false);
			// 开始时间
			String info = "";
			try {
				info = fmt.format(new Date(Long.parseLong(p[2])));
			} catch (Exception ignored) {
			}
			gfx.text(font, info, left + PANEL_W - 8 - font.width(info), y + 4, 0xAAAAAA, false);
		}
		// 底部提示
		gfx.centeredText(font, Component.translatable("gui.riichi_arise.paipu.list_hint").getString(),
				this.width / 2, this.height - 30, 0x909090);
		// "本地牌谱"按钮
		int btnW = 120, btnH = 20;
		int bx = this.width / 2 - btnW / 2, by = this.height - 24;
		boolean hovBtn = mouseX >= bx && mouseX < bx + btnW && mouseY >= by && mouseY < by + btnH;
		gfx.fill(bx, by, bx + btnW, by + btnH, hovBtn ? 0x5060A0C0 : 0x30406080);
		gfx.centeredText(font, Component.translatable("gui.riichi_arise.paipu.btn_local").getString(),
				this.width / 2, by + 6, 0xFFFFFF);
		// "雀魂牌谱"载入按钮（输入框右侧）
		int mw = 72, mh = 18;
		int mx = this.width / 2 - 120 + 168, my = this.height - 54;
		boolean hovM = mouseX >= mx && mouseX < mx + mw && mouseY >= my && mouseY < my + mh;
		gfx.fill(mx, my, mx + mw, my + mh, hovM ? 0x5060A0C0 : 0x30406080);
		gfx.centeredText(font, Component.translatable("gui.riichi_arise.paipu.majsoul_btn").getString(),
				mx + mw / 2, my + 5, 0xFFFFFF);
	}

	@Override
	public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean doubleClick) {
		double mouseX = event.x();
		double mouseY = event.y();
		int button = event.button();
		if (button == 0) {
			// "雀魂牌谱"载入按钮
			int mw = 72, mh = 18;
			int mx = this.width / 2 - 120 + 168, my = this.height - 54;
			if (mouseX >= mx && mouseX < mx + mw && mouseY >= my && mouseY < my + mh) {
				if (majsoulInput != null)
					MajsoulPaipu.load(majsoulInput.getValue());
				return true;
			}
			// "本地牌谱"按钮
			int btnW = 120, btnH = 20;
			int bx = this.width / 2 - btnW / 2, by = this.height - 24;
			if (mouseX >= bx && mouseX < bx + btnW && mouseY >= by && mouseY < by + btnH) {
				PaipuLocalScreen.open();
				return true;
			}
		}
		if (button == 0 && latest != null) {
			int left = this.width / 2 - PANEL_W / 2;
			int top = 30;
			List<Integer> rows = filtered();
			int max = Math.min(rows.size(), scroll + rowsVisible());
			for (int vi = scroll; vi < max; vi++) {
				int i = rows.get(vi);
				int y = top + (vi - scroll) * ROW_H;
				if (mouseX >= left && mouseX < left + PANEL_W && mouseY >= y && mouseY < y + ROW_H - 2) {
					try {
						String[] p = latest[i].split("\\|");
						String[] xyz = p[0].split("_");
						long packed = net.minecraft.core.BlockPos
								.asLong(Integer.parseInt(xyz[0]), Integer.parseInt(xyz[1]),
										Integer.parseInt(xyz[2]));
						int gameIdx = p.length > 1 ? safeInt(p[1]) : 0;
						// 点击 → 详情界面（统计 + 播放/下载），不直接回放
						PaipuDetailScreen.pendingGameIdx = gameIdx;
						PacketDistributor.sendToServer(new PaipuPayload.Request(packed, gameIdx));
						return true;
					} catch (Exception ignored) {
					}
				}
			}
		}
		return super.mouseClicked(mouseX, mouseY, button);
	}

	@Override
	public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
		int keyCode = event.key();
		int scanCode = event.keycode();
		int modifiers = event.modifiers();
		// 输入框内回车 = 载入雀魂牌谱
		if ((keyCode == com.mojang.blaze3d.platform.InputConstants.KEY_RETURN
				|| keyCode == com.mojang.blaze3d.platform.InputConstants.KEY_NUMPADENTER)
				&& majsoulInput != null && !majsoulInput.getValue().isBlank()) {
			MajsoulPaipu.load(majsoulInput.getValue());
			return true;
		}
		return super.keyPressed(keyCode, scanCode, modifiers);
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double xDelta, double yDelta) {
		scroll = Math.max(0, Math.min(scroll - (int) yDelta, Math.max(0, filtered().size() - rowsVisible())));
		return true;
	}

	private static int safeInt(String s) {
		try {
			return Integer.parseInt(s);
		} catch (Exception e) {
			return 0;
		}
	}

	@Override
	public void tick() {
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
