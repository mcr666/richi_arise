package mcr.riichi_arise.event.client;

import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.gui.LayeredDraw;
import net.minecraft.resources.ResourceLocation;

/**
 * 兼容 NeoForge RegisterGuiLayersEvent：Fabric 1.21.1 对应 HudRenderCallback，
 * 每次 registerAboveAll 直接挂一个 HUD 回调，渲染顺序与调用顺序一致。
 */
public final class RegisterGuiLayersEvent {
	public void registerAboveAll(ResourceLocation id, LayeredDraw.Layer layer) {
		HudRenderCallback.EVENT.register((guiGraphics, deltaTracker) -> layer.render(guiGraphics, deltaTracker));
	}
}
