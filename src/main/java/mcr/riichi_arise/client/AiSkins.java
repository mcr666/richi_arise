package mcr.riichi_arise.client;

import java.util.HashMap;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;

/**
 * AI 角色皮肤索引（客户端）：扫描所有已加载资源包（含 mod 内置资源）的
 * {@code assets/<命名空间>/textures/entity/ai/<角色id>.png}，主命名空间
 * {@code riichi_arise} 优先（资源包沿用该路径即可覆盖内置皮肤）。
 * <p>完全资源包驱动：mod 内置 6 张贴图与第三方包贴图走同一套扫描逻辑；
 * 资源包重载（F3+T / 启用新包）由 {@link VoicePackReloadHandler} 调
 * {@link #invalidate()} 重建索引，热重载即时生效。</p>
 */
public final class AiSkins {
	private AiSkins() {
	}

	private static final String DIR = "textures/entity/ai";
	private static final String MAIN_NS = "riichi_arise";

	/** 角色 id → 皮肤贴图定位符（主命名空间优先） */
	private static volatile Map<String, ResourceLocation> index = Map.of();

	/** 某角色的皮肤贴图；未提供贴图（默认角色/第三方未画）返回 null，由玩家档案皮肤兜底 */
	public static ResourceLocation skin(String id) {
		if (id == null || id.isEmpty())
			return null;
		ResourceLocation loc = index.get(id);
		if (loc == null)
			rebuild();
		loc = index.get(id);
		if (loc == null)
			return null;
		// 索引可能过期（包被禁用）：渲染前再确认资源可达
		try {
			var rm = Minecraft.getInstance().getResourceManager();
			if (rm != null && rm.getResource(loc).isPresent())
				return loc;
		} catch (Throwable ignored) {
		}
		return null;
	}

	/** 清空索引；下次访问时重建（资源包重载监听器调用） */
	public static void invalidate() {
		index = Map.of();
	}

	private static synchronized void rebuild() {
		Map<String, ResourceLocation> out = new HashMap<>();
		try {
			var rm = Minecraft.getInstance().getResourceManager();
			if (rm == null)
				return;
			for (ResourceLocation loc : rm.listResources(DIR, l -> l.getPath().endsWith(".png")).keySet()) {
				String ns = loc.getNamespace();
				if ("minecraft".equals(ns) || !loc.getPath().startsWith(DIR + "/"))
					continue;
				String rest = loc.getPath().substring(DIR.length() + 1, loc.getPath().length() - ".png".length());
				if (rest.contains("/") || rest.isEmpty())
					continue;
				ResourceLocation prev = out.get(rest);
				if (prev == null || (!MAIN_NS.equals(prev.getNamespace()) && MAIN_NS.equals(ns)))
					out.put(rest, loc);
			}
		} catch (Throwable ignored) {
		}
		index = Map.copyOf(out);
	}
}
