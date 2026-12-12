package mcr.riichi_arise.client;

import com.mojang.blaze3d.platform.InputConstants;
import mcr.riichi_arise.MahjongParticles;
import mcr.riichi_arise.event.client.ClientTickEvent;
import mcr.riichi_arise.event.client.EntityRenderersEvent;
import mcr.riichi_arise.event.client.FMLClientSetupEvent;
import mcr.riichi_arise.event.client.InputEvent;
import mcr.riichi_arise.event.client.RegisterClientReloadListenersEvent;
import mcr.riichi_arise.event.client.RegisterGuiLayersEvent;
import mcr.riichi_arise.event.client.RegisterParticleProvidersEvent;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;

/** Fabric 客户端入口：集中注册 GUI 层、按键、BER、粒子工厂、资源重载监听与 tick。 */
public final class RichiiAriseClient implements ClientModInitializer {
	private static final boolean[] KEY_DOWN = new boolean[348];

	@Override
	public void onInitializeClient() {
		MahjongClient.onClientSetup(new FMLClientSetupEvent());

		RegisterGuiLayersEvent layers = new RegisterGuiLayersEvent();
		MahjongClient.onRegisterGuiLayers(layers);
		MahjongHud.onRegisterGuiLayers(layers);
		RoomTitleOverlay.onRegisterGuiLayers(layers);
		PaipuReplay.onRegisterGuiLayers(layers);

		MahjongClient.onRegisterRenderers(new EntityRenderersEvent.RegisterRenderers());
		MahjongParticles.registerParticles(new RegisterParticleProvidersEvent());
		new RegisterClientReloadListenersEvent().registerReloadListener(VoicePackReloadHandler.INSTANCE);
		ClientNetworkReceivers.register();

		ClientTickEvents.START_CLIENT_TICK.register(minecraft -> {
			// 源项目 InputEvent.Key 在 Fabric 无直接对应：逐 tick 轮询 GLFW 按键并构造按下/松开事件。
			var window = minecraft.getWindow().getWindow();
			for (int key = 0; key < KEY_DOWN.length; key++) {
				boolean down = InputConstants.isKeyDown(window, key);
				if (down == KEY_DOWN[key])
					continue;
				KEY_DOWN[key] = down;
				int action = down ? org.lwjgl.glfw.GLFW.GLFW_PRESS : org.lwjgl.glfw.GLFW.GLFW_RELEASE;
				InputEvent.Key event = new InputEvent.Key(key, action);
				MahjongHud.onKey(event);
				MahjongTableOverlay.onKey(event);
				PaipuReplay.onKey(event);
			}
			MahjongHud.onClientTick(new ClientTickEvent.Pre());
			MahjongTableOverlay.onClientTick(new ClientTickEvent.Pre());
		});

		ClientTickEvents.END_CLIENT_TICK.register(minecraft -> {
			MahjongClient.onClientTick(new ClientTickEvent.Post());
			PaipuReplay.onClientTick(new ClientTickEvent.Post());
		});
	}
}
