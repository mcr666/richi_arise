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
			org.lwjgl.glfw.GLFW.GLFW_KEY_0, org.lwjgl.glfw.GLFW.GLFW_KEY_1,
			org.lwjgl.glfw.GLFW.GLFW_KEY_2, org.lwjgl.glfw.GLFW.GLFW_KEY_3,
			org.lwjgl.glfw.GLFW.GLFW_KEY_4, org.lwjgl.glfw.GLFW.GLFW_KEY_5,
			org.lwjgl.glfw.GLFW.GLFW_KEY_6, org.lwjgl.glfw.GLFW.GLFW_KEY_7,
			org.lwjgl.glfw.GLFW.GLFW_KEY_8, org.lwjgl.glfw.GLFW.GLFW_KEY_9,
			org.lwjgl.glfw.GLFW.GLFW_KEY_KP_0, org.lwjgl.glfw.GLFW.GLFW_KEY_KP_1,
			org.lwjgl.glfw.GLFW.GLFW_KEY_KP_2, org.lwjgl.glfw.GLFW.GLFW_KEY_KP_3,
			org.lwjgl.glfw.GLFW.GLFW_KEY_KP_4, org.lwjgl.glfw.GLFW.GLFW_KEY_KP_5,
			org.lwjgl.glfw.GLFW.GLFW_KEY_KP_6, org.lwjgl.glfw.GLFW.GLFW_KEY_KP_7,
			org.lwjgl.glfw.GLFW.GLFW_KEY_KP_8, org.lwjgl.glfw.GLFW.GLFW_KEY_KP_9,
			org.lwjgl.glfw.GLFW.GLFW_KEY_UP, org.lwjgl.glfw.GLFW.GLFW_KEY_DOWN,
			org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT, org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT,
			org.lwjgl.glfw.GLFW.GLFW_KEY_PAGE_UP, org.lwjgl.glfw.GLFW.GLFW_KEY_PAGE_DOWN,
			org.lwjgl.glfw.GLFW.GLFW_KEY_PAUSE, org.lwjgl.glfw.GLFW.GLFW_KEY_P,
			org.lwjgl.glfw.GLFW.GLFW_KEY_END, org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE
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
			var window = minecraft.getWindow().getWindow();
			for (int i = 0; i < POLL_KEYS.length; i++) {
				int key = POLL_KEYS[i];
				boolean down = InputConstants.isKeyDown(window, key);
				if (down == KEY_DOWN[i])
					continue;
				KEY_DOWN[i] = down;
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

		// 结算悬浮面板：世界渲染末段（对应源项目 RenderLevelStageEvent.AFTER_PARTICLES）
		net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents.LAST.register(
				MahjongWorldPanels::onRenderLevelLast);
	}
}
