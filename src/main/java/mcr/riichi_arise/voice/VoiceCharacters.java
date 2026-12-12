package mcr.riichi_arise.voice;

import java.util.List;

import mcr.riichi_arise.game.riichi.AiRoster;

/**
 * 天凤式角色语音名册（兼容层）。
 * <p>角色语音、「可选角色名册」与显示名均由资源包 + mod 内置名册提供：
 * 语音为 {@code assets/<命名空间>/sounds/voice/<id>/act_<event>.mp3}，
 * 名册为 {@code assets/<命名空间>/sounds/voice/characters.json}（见 {@link AiRoster}）。
 * 客户端界面请用 {@link VoiceCache#displayName(String)}（资源包名册 + 语言键优先）；
 * 本类只保留 id 校验、内置角色 id 判定与服务端显示名兜底。</p>
 */
public final class VoiceCharacters {
	private VoiceCharacters() {
	}

	/** 内置角色 id（act 语音随 mod 打包；报番兜底只借用这些角色） */
	public static final List<String> BUILTIN_IDS = List.of(
			"linlang", "yiji", "fuji", "bamuwei", "akagi", "washizu");

	/** id 是否为内置角色（null 安全） */
	public static boolean isBuiltin(String id) {
		return id != null && BUILTIN_IDS.contains(id);
	}

	/** id 是否合法（名册/资源包目录名格式） */
	public static boolean isValidId(String id) {
		return mcr.riichi_arise.game.riichi.AiCharacters.isValidId(id);
	}

	/** 显示名兜底：取 mod 内置名册，未收录回退原 id（客户端请用 {@link VoiceCache#displayName}） */
	public static String displayName(String id) {
		String name = AiRoster.name(id);
		return name != null ? name : id;
	}
}
