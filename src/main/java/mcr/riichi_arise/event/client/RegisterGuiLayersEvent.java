package mcr.riichi_arise.event.client;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.resources.Identifier;

/**
 * 兼容 源项目加载器 RegisterGuiLayersEvent：26.4 中 LayeredDraw 已移除，
 * 原版 HUD 改为可插拔的 HudElement 层。registerAboveAll 对应 addLast（追加到最后，即画在最上层），
 * 渲染顺序与调用顺序一致。
 */
public final class RegisterGuiLayersEvent {
	public void registerAboveAll(Identifier id, HudElement layer) {
		HudElementRegistry.addLast(id, layer);
	}
}
