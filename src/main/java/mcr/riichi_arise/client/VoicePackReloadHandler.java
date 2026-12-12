package mcr.riichi_arise.client;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import net.fabricmc.fabric.api.resource.IdentifiableResourceReloadListener;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.profiling.ProfilerFiller;

import mcr.riichi_arise.RichiiAriseMod;
import mcr.riichi_arise.voice.VoiceCache;

/**
 * 客户端资源包重载监听：F3+T 或启用新资源包后清空语音/皮肤索引。
 * Fabric 版实现 IdentifiableResourceReloadListener 并由 client 入口注册。
 */
public final class VoicePackReloadHandler implements IdentifiableResourceReloadListener {
	public static final VoicePackReloadHandler INSTANCE = new VoicePackReloadHandler();
	private static final ResourceLocation ID =
			ResourceLocation.fromNamespaceAndPath(RichiiAriseMod.MODID, "voice_reload");

	private VoicePackReloadHandler() {
	}

	@Override
	public ResourceLocation getFabricId() {
		return ID;
	}

	@Override
	public CompletableFuture<Void> reload(PreparationBarrier barrier, ResourceManager resourceManager,
			ProfilerFiller prepareProfiler, ProfilerFiller reloadProfiler, Executor backgroundExecutor,
			Executor gameExecutor) {
		// 只失效缓存，不在这里扫描：重载完成后首次访问再重建索引
		VoiceCache.invalidate();
		AiSkins.invalidate();
		return barrier.wait(null);
	}
}
