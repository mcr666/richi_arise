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
	/** 本模组实际处理的 GLFW 键位白名单：避免轮询非法键位触发 GLFW "Invalid key" 刷屏 */
	private static final int[] POLL_KEYS = {
			com.mojang.blaze3d.platform.InputConstants.KEY_0, com.mojang.blaze3d.platform.InputConstants.KEY_1,
			com.mojang.blaze3d.platform.InputConstants.KEY_2, com.mojang.blaze3d.platform.InputConstants.KEY_3,
			com.mojang.blaze3d.platform.InputConstants.KEY_4, com.mojang.blaze3d.platform.InputConstants.KEY_5,
			com.mojang.blaze3d.platform.InputConstants.KEY_6, com.mojang.blaze3d.platform.InputConstants.KEY_7,
			com.mojang.blaze3d.platform.InputConstants.KEY_8, com.mojang.blaze3d.platform.InputConstants.KEY_9,
			com.mojang.blaze3d.platform.InputConstants.KEY_NUMPAD0, com.mojang.blaze3d.platform.InputConstants.KEY_NUMPAD1,
			com.mojang.blaze3d.platform.InputConstants.KEY_NUMPAD2, com.mojang.blaze3d.platform.InputConstants.KEY_NUMPAD3,
			com.mojang.blaze3d.platform.InputConstants.KEY_NUMPAD4, com.mojang.blaze3d.platform.InputConstants.KEY_NUMPAD5,
			com.mojang.blaze3d.platform.InputConstants.KEY_NUMPAD6, com.mojang.blaze3d.platform.InputConstants.KEY_NUMPAD7,
			com.mojang.blaze3d.platform.InputConstants.KEY_NUMPAD8, com.mojang.blaze3d.platform.InputConstants.KEY_NUMPAD9,
			com.mojang.blaze3d.platform.InputConstants.KEY_UP, com.mojang.blaze3d.platform.InputConstants.KEY_DOWN,
			com.mojang.blaze3d.platform.InputConstants.KEY_LEFT, com.mojang.blaze3d.platform.InputConstants.KEY_RIGHT,
			com.mojang.blaze3d.platform.InputConstants.KEY_PAGEUP, com.mojang.blaze3d.platform.InputConstants.KEY_PAGEDOWN,
			com.mojang.blaze3d.platform.InputConstants.KEY_PAUSE, com.mojang.blaze3d.platform.InputConstants.KEY_P,
			com.mojang.blaze3d.platform.InputConstants.KEY_END, com.mojang.blaze3d.platform.InputConstants.KEY_ESCAPE
	};
	private static final boolean[] KEY_DOWN = new boolean[POLL_KEYS.length];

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
			// 源项目 InputEvent.Key 在 Fabric 无直接对应：只轮询本模组关心的 GLFW 按键并构造按下/松开事件。
			for (int i = 0; i < POLL_KEYS.length; i++) {
				int key = POLL_KEYS[i];
				boolean down = InputConstants.isKeyDown(key);
				if (down == KEY_DOWN[i])
					continue;
				KEY_DOWN[i] = down;
				int action = down ? com.mojang.blaze3d.platform.InputConstants.PRESS : com.mojang.blaze3d.platform.InputConstants.RELEASE;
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

		// 结算悬浮面板：世界渲染末段（对应源项目 RenderLevelStageEvent.AFTER_PARTICLES）
		net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents.LAST.register(
				MahjongWorldPanels::onRenderLevelLast);
	}
}
