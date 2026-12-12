package mcr.riichi_arise.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

/**
 * 报番语音资源包缺失提示叠加层：对局期间常驻显示在屏幕右下角的一行半透明小字
 * （取代旧的聊天框一次性提示）。是否缺失由 {@link MahjongClient#fanVoiceMissing()} 维护
 * （进世界后延迟复查，避免"装了却提示没装"）。
 */
public final class FanVoiceMissingOverlay {
	/** 距屏幕边缘的留白 */
	private static final int MARGIN = 6;

	private FanVoiceMissingOverlay() {
	}

	public static void render(GuiGraphics g) {
		if (!MahjongClient.fanVoiceMissing())
			return;
		Minecraft mc = Minecraft.getInstance();
		// 打开任何界面时不叠加，避免遮挡面板
		if (mc.screen != null)
			return;
		// 仅对局（参战视角）期间显示，平时世界探索不打扰
		if (MahjongTableClient.participatingView() == null)
			return;
		String text = Component.translatable("message.riichi_arise.fan_voice_missing").getString();
		int w = mc.font.width(text);
		int x = g.guiWidth() - w - MARGIN;
		int y = g.guiHeight() - 10 - MARGIN;
		g.fill(x - 3, y - 2, g.guiWidth() - MARGIN, y + 9, 0x66000000);
		g.drawString(mc.font, text, x, y, 0xFFD0D0D0, true);
	}
}
