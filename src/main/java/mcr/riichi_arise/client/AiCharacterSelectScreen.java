package mcr.riichi_arise.client;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import mcr.riichi_arise.game.MahjongLobby;
import mcr.riichi_arise.game.riichi.AiCharacters;
import mcr.riichi_arise.game.riichi.AiRoster;
import mcr.riichi_arise.network.MahjongLobbyPayloads;
import mcr.riichi_arise.voice.VoiceCache;
import mcr.riichi_arise.voice.VoiceCharacters;

/**
 * 「选择角色」界面（大厅管理界面座位右键菜单 →「选择角色…」）。
 * <p>列出全部可选 AI 形象角色（mod 内置名册 + 各资源包名册 + 有 act 语音的角色 id），
 * 每行含皮肤预览、本地化显示名、来源标识（内置/资源包）与 AI 流派；点击即预约为
 * 该座位 AI 角色（新协议：角色 id 直传）。完全资源包驱动：F3+T 重载后列表/皮肤/名称
 * 随索引重建即时生效。风格与大厅管理界面一致（灰色半透明行、悬停/选中高亮、滚动）。</p>
 */
public class AiCharacterSelectScreen extends Screen {
	private static final int PANEL_W = 250;
	private static final int VISIBLE = 12;
	private static final int ROW_H = 20;
	private static final int ROW_GAP = 22;
	private static final int PREVIEW = 16;

	private final BlockPos origin;
	/** 目标座位（服务端按座位写入 aiAvatarModes） */
	private final int seat;
	/** 可选角色列表（default 置顶 + 名册/语音角色按字母序），打开界面时扫描一次 */
	private final List<String> ids;
	private int scroll;

	public AiCharacterSelectScreen(BlockPos origin, int seat) {
		super(Component.translatable("gui.riichi_arise.ch_select.title"));
		this.origin = origin;
		this.seat = seat;
		this.ids = scanIds();
	}

	/**
	 * 可选角色列表：默认置顶 > 内置 6 人（固定顺序）> 其余角色按字母序。
	 * 只显示资源包中实际存在资源的角色（有 act 语音或皮肤贴图）；
	 * 仅在名册登记、但无任何语音/皮肤资源的 id 不显示。
	 */
	private static List<String> scanIds() {
		java.util.Set<String> withVoice = new java.util.HashSet<>();
		try {
			withVoice.addAll(VoiceCache.voiceIds());
		} catch (Throwable ignored) {
		}
		TreeSet<String> rest = new TreeSet<>();
		for (String id : withVoice)
			rest.add(id);
		try {
			for (String id : AiRoster.ids())
				if (!withVoice.contains(id) && AiSkins.skin(id) != null)
					rest.add(id);
		} catch (Throwable ignored) {
		}
		List<String> out = new ArrayList<>();
		out.add(AiCharacters.DEFAULT);
		// 内置角色固定顺序置前（仍要求资源存在：mod 内置 act 语音/贴图随包提供）
		for (String id : VoiceCharacters.BUILTIN_IDS)
			if (rest.remove(id))
				out.add(id);
		out.addAll(rest);
		return out;
	}

	public static void open(BlockPos origin, int seat) {
		Minecraft.getInstance().gui.setScreen(new AiCharacterSelectScreen(origin, seat));
	}

	private int left() {
		return this.width / 2 - PANEL_W / 2;
	}

	private int top() {
		return Math.max(24, this.height / 2 - 150);
	}

	private int maxScroll() {
		return Math.max(0, ids.size() - VISIBLE);
	}

	private int rowY(int row) {
		return top() + 30 + row * ROW_GAP;
	}

	/** 当前该座位已选角色（来自最近一次大厅 Sync；无 Sync = default） */
	private String currentMode() {
		MahjongLobbyPayloads.LobbySync s = MahjongLobbyPayloads.CLIENT_SYNC.get(origin.asLong());
		if (s == null || seat < 0 || seat >= s.seatAvatarModes().length)
			return AiCharacters.DEFAULT;
		String m = s.seatAvatarModes()[seat];
		return m == null || m.isEmpty() ? AiCharacters.DEFAULT : m;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		int mouseX = graphics.mouseX();
		int mouseY = graphics.mouseY();
		float partialTick = graphics.partialTicks();
		this.renderBackground(graphics, mouseX, mouseY, partialTick);
		int left = left();
		var font = this.font;
		graphics.centeredText(font, this.title, this.width / 2, top() - 12, 0xFFFFFF);
		graphics.centeredText(font,
				Component.translatable("gui.riichi_arise.ch_select.current",
						seat + 1, CharacterNames.displayName(currentMode())).getString(),
				this.width / 2, top() + 2, 0xAAAAAA);
		// 顶部返回按钮
		drawBtn(graphics, left, top() + 16, PANEL_W, 16,
				Component.translatable("gui.riichi_arise.ch_select.back").getString(), mouseX, mouseY, true);
		if (scroll > maxScroll())
			scroll = maxScroll();
		for (int i = 0; i < VISIBLE; i++) {
			int idx = scroll + i;
			if (idx >= ids.size())
				break;
			String id = ids.get(idx);
			int y = rowY(i);
			boolean selected = id.equals(currentMode());
			boolean hovered = mouseX >= left && mouseX < left + PANEL_W && mouseY >= y && mouseY < y + ROW_H;
			graphics.fill(left, y, left + PANEL_W, y + ROW_H, hovered ? 0x509090C0 : 0x30A0A0A0);
			drawPreview(graphics, id, left + 4, y + 2);
			// 名称 + 来源标签 + 流派
			StringBuilder label = new StringBuilder(selected ? "✔ " : "  ");
			label.append(CharacterNames.displayName(id));
			label.append(Component.translatable(
					VoiceCharacters.isBuiltin(id) ? "gui.riichi_arise.voice.tag_offline"
							: "gui.riichi_arise.voice.tag_pack")
					.getString());
			int color = selected ? 0xFFCC66 : 0xFFFFFF;
			graphics.text(font, label.toString(), left + 4 + PREVIEW + 4, y + 3, color, false);
			String flow = flowLabel(id);
			if (!flow.isEmpty())
				graphics.text(font, flow, left + 4 + PREVIEW + 4, y + 12, 0x8899AA, false);
		}
		// 底部提示
		graphics.centeredText(font,
				Component.translatable("gui.riichi_arise.ch_select.hint").getString(),
				this.width / 2, rowY(VISIBLE) + 6, 0x808080);
	}

	/** 角色的 AI 流派名（默认角色无流派） */
	private String flowLabel(String id) {
		if (AiCharacters.DEFAULT.equals(id))
			return "";
		int flow = AiCharacters.flow(id);
		String[] names = mcr.riichi_arise.game.riichi.RiichiBot.FLOW_NAMES;
		return flow >= 0 && flow < names.length
				? Component.translatable("gui.riichi_arise.ch_select.flow", names[flow]).getString()
				: "";
	}

	/** 皮肤预览：脸部 8×8（+ 头饰层）放大为 16×16；无皮肤贴图时画灰框 */
	private void drawPreview(GuiGraphicsExtractor graphics, String id, int x, int y) {
		Identifier tex = AiSkins.skin(id);
		if (tex == null) {
			graphics.fill(x, y, x + PREVIEW, y + PREVIEW, 0x50607080);
			graphics.outline(x, y, PREVIEW, PREVIEW, 0x80808080);
			return;
		}
		// 脸部 8×8 → 16×16（含头饰层）
		graphics.blit(net.minecraft.client.gui.GuiPipeline.TEXTURED, tex, x, y, PREVIEW, PREVIEW, 8f, 8f, 8, 8, 64, 64);
		graphics.blit(net.minecraft.client.gui.GuiPipeline.TEXTURED, tex, x, y, PREVIEW, PREVIEW, 40f, 8f, 8, 8, 64, 64);
	}

	/** 灰色半透明按钮（与大厅同款） */
	private void drawBtn(GuiGraphicsExtractor graphics, int x, int y, int w, int h, String label, int mouseX, int mouseY,
			boolean enabled) {
		boolean hov = enabled && mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
		graphics.fill(x, y, x + w, y + h, hov ? 0x509090C0 : 0x30A0A0A0);
		graphics.text(this.font, label, x + (w - this.font.width(label)) / 2, y + 4,
				enabled ? 0xFFFFFF : 0x808080, false);
	}

	@Override
	public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean doubleClick) {
		double mouseX = event.x();
		double mouseY = event.y();
		int button = event.button();
		if (button != 0)
			return super.mouseClicked(mouseX, mouseY, button);
		int left = left();
		int top = top();
		// 返回
		if (mouseX >= left && mouseX < left + PANEL_W && mouseY >= top + 16 && mouseY < top + 32) {
			onClose();
			return true;
		}
		// 角色行：点击立即预约（新协议：角色 id 直传）
		for (int i = 0; i < VISIBLE; i++) {
			int idx = scroll + i;
			if (idx >= ids.size())
				break;
			int y = rowY(i);
			if (mouseY < y || mouseY >= y + ROW_H || mouseX < left || mouseX >= left + PANEL_W)
				continue;
			String id = ids.get(idx);
			mcr.riichi_arise.fabric.PacketDistributor.sendToServer(new MahjongLobbyPayloads.ActionMessage(
					origin.asLong(), MahjongLobbyPayloads.ACT_SET_AVATAR_SEAT, seat << 16, id));
			return true;
		}
		return super.mouseClicked(mouseX, mouseY, button);
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double dx, double dy) {
		if (dy < 0)
			scroll = Math.min(maxScroll(), scroll + 1);
		else
			scroll = Math.max(0, scroll - 1);
		return true;
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
