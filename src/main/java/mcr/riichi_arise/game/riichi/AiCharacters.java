package mcr.riichi_arise.game.riichi;

import java.util.regex.Pattern;

/**
 * AI 座位角色入口（薄兼容层；实际数据全部来自统一名册 {@link AiRoster}）。
 * <p>
 * 角色决定三件事：
 * <ul>
 * <li><b>AI 流派</b>（名册 {@code flow} 字段，索引见 {@link RiichiBot#FLOW_NAMES}）；</li>
 * <li><b>语音</b>（角色 id 即语音离线角色 id，act 语音由资源包提供）；</li>
 * <li><b>外观</b>（皮肤贴图 {@code textures/entity/ai/<id>.png} 由客户端
 * {@code AiSkins} 从已加载资源包扫描，贴图缺失时回退玩家档案皮肤）。</li>
 * </ul>
 * <p>内置角色以 mod 内置资源形式登记在 mod jar 的名册 JSON 中；第三方资源包角色
 * 在各自的 {@code characters.json} 登记，选角、语音、皮肤走同一套加载逻辑。</p>
 */
public final class AiCharacters {
	private AiCharacters() {
	}

	/** 默认（未选角色）：一般流；随机名 + 在线玩家皮肤；无语音 */
	public static final String DEFAULT = "default";

	/**
	 * 旧协议的角色 id 顺序（大厅 ActionMessage 以「座位&lt;&lt;16 | 下标」切换时使用）：
	 * 默认 + 内置 6 人。新代码应直接传角色 id 字符串（extra 高 16 位座位 + text）。
	 */
	public static final String[] IDS = { DEFAULT, "bamuwei", "linlang", "fuji", "washizu", "akagi", "yiji" };

	/** 鬼神境流派索引（与 {@link RiichiBot#FLOW_NAMES} 对应；瓦西子/赤木与 NPC 参战者共用） */
	public static final int FLOW_ONIGAMI = 5;

	/** 合法角色 id：小写字母/数字/下划线，1~32 位 */
	private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9_]{1,32}");

	/** 旧协议下标 → 角色 id（越界 = 默认） */
	public static String byIndex(int index) {
		return index >= 0 && index < IDS.length ? IDS[index] : DEFAULT;
	}

	/** 角色 id → 旧协议下标；未知 id 返回 -1（仅旧协议兼容用） */
	public static int index(String id) {
		if (id == null)
			return -1;
		for (int i = 0; i < IDS.length; i++)
			if (IDS[i].equals(id))
				return i;
		return -1;
	}

	/** id 是否合法（名册/资源包目录名格式） */
	public static boolean isValidId(String id) {
		return id != null && ID_PATTERN.matcher(id).matches();
	}

	/**
	 * 该 id 是否可作为 AI 座位角色：合法格式 + 非 default + 名册登记可选（或名册未收录的
	 * 资源包新角色——名册缺失视为可选，由 {@link AiRoster#isAiCandidate} 决定）。
	 */
	public static boolean isKnown(String id) {
		return isValidId(id) && !DEFAULT.equals(id) && AiRoster.isAiCandidate(id);
	}

	/** 该 id 是否为「有角色」（不含默认）；与 {@link #isKnown} 等价，保留旧命名 */
	public static boolean isCharacter(String id) {
		return isKnown(id);
	}

	/** 角色对应的 AI 流派索引（默认/未知 = 一般流 0） */
	public static int flow(String id) {
		if (!isCharacter(id))
			return 0;
		return AiRoster.flow(id);
	}

	/** 角色语音 id（默认/未知 = 空串，即不播报语音） */
	public static String voice(String id) {
		return isCharacter(id) ? id : "";
	}

	/** 服务端座位显示名（默认 = 空串，由随机名填充；名册未收录回退原 id） */
	public static String displayName(String id) {
		if (!isCharacter(id))
			return "";
		String name = AiRoster.name(id);
		return name != null ? name : id;
	}

	/**
	 * 座位角色协议解析：优先取新格式（text = 角色 id，非法回退默认），否则按旧格式
	 * 「座位&lt;&lt;16 | 内置角色下标」。纯函数，供网络层与单元测试使用。
	 *
	 * @return 归一化后的角色 id（含 {@link #DEFAULT}）
	 */
	public static String resolveSeatAvatar(int legacyIndexExtra, String idText) {
		if (idText != null && !idText.isEmpty())
			return isKnown(idText) ? idText : DEFAULT;
		return byIndex(legacyIndexExtra & 0xFFFF);
	}
}
