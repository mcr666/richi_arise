package mcr.riichi_arise.client;

import net.minecraft.network.chat.Component;

import mcr.riichi_arise.voice.VoiceCache;

/**
 * 角色显示名（客户端）：三层回退——
 * <ol>
 * <li>语言键 {@code gui.riichi_arise.ch.<id>}（内置角色的多语言名，zh_cn/en_us/ja_jp）；</li>
 * <li>资源包名册名（{@code characters.json}，含第三方资源包角色）；</li>
 * <li>原 id。</li>
 * </ol>
 * <p>语言键是否存在不依赖 Language 类：{@code Component.translatable} 对缺失键
 * {@code getString()} 会原样返回键名，据此判定回退。</p>
 */
public final class CharacterNames {
	private CharacterNames() {
	}

	private static final String KEY_PREFIX = "gui.riichi_arise.ch.";

	/** 角色 id → 显示名（已按当前游戏语言本地化；未收录回退名册名 / 原 id） */
	public static String displayName(String id) {
		if (id == null || id.isEmpty())
			return id;
		try {
			String key = KEY_PREFIX + id;
			String translated = Component.translatable(key).getString();
			if (!translated.equals(key))
				return translated;
		} catch (Throwable ignored) {
		}
		return VoiceCache.displayName(id);
	}

	/** 角色是否登记了多语言键（选角界面「内置」标识参考之一） */
	public static boolean hasLangKey(String id) {
		try {
			if (id == null || id.isEmpty())
				return false;
			String key = KEY_PREFIX + id;
			return !Component.translatable(key).getString().equals(key);
		} catch (Throwable ignored) {
			return false;
		}
	}
}
