package mcr.riichi_arise.game.riichi;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import com.google.gson.JsonParser;

/**
 * 统一角色名册（mod 内置资源 + 资源包覆盖，客户端与服务端共用同一 schema）。
 * <p>
 * 数据源：{@code assets/<命名空间>/sounds/voice/characters.json}，JSON 对象
 * 「角色 id → 显示名」，值为两种形式之一：
 * <ul>
 * <li>字符串：仅显示名（语音包角色的最小写法）；</li>
 * <li>对象：{@code {"name": 显示名, "flow": 流派索引, "ai": 是否可选为 AI 形象}}
 * （flow 缺省 0 = 一般流，ai 缺省 true）。</li>
 * </ul>
 * <p>服务端（无法访问玩家资源包）只读 mod jar 内置的那份
 * {@code /assets/riichi_arise/sounds/voice/characters.json}——内置角色以 mod 内置资源
 * 形式随包提供；客户端再叠加资源包名册（见 {@code VoiceCache}），同名条目资源包覆盖。
 * 第三方 mod / 资源包角色只要在名册中登记 id 即可参与 AI 选角、语音与皮肤渲染。</p>
 */
public final class AiRoster {
	private AiRoster() {
	}

	/** 名册中的一条角色定义 */
	public record Entry(String id, String name, int flow, boolean ai) {
	}

	/** mod jar 内置名册（服务端 / 单测可读；客户端的资源包合并结果在 VoiceCache） */
	private static Map<String, Entry> ROSTER;

	private static Map<String, Entry> roster() {
		if (ROSTER == null)
			ROSTER = load("/assets/riichi_arise/sounds/voice/characters.json");
		return ROSTER;
	}

	/** 解析名册 JSON（单测直接注入字符串用）；格式非法的条目跳过 */
	public static Map<String, Entry> parse(String json) {
		Map<String, Entry> out = new HashMap<>();
		if (json == null || json.isBlank())
			return Map.of();
		try {
			var obj = JsonParser.parseString(json).getAsJsonObject();
			for (var e : obj.entrySet()) {
				String id = e.getKey();
				if (!AiCharacters.isValidId(id))
					continue;
				var v = e.getValue();
				if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
					out.put(id, new Entry(id, v.getAsString(), 0, true));
				} else if (v.isJsonObject()) {
					var o = v.getAsJsonObject();
					String name = o.has("name") && o.get("name").isJsonPrimitive()
							? o.get("name").getAsString()
							: id;
					int flow = o.has("flow") && o.get("flow").isJsonPrimitive()
							? Math.max(0, o.get("flow").getAsInt())
							: 0;
					boolean ai = !o.has("ai") || !o.get("ai").isJsonPrimitive() || o.get("ai").getAsBoolean();
					out.put(id, new Entry(id, name, flow, ai));
				}
			}
		} catch (Throwable ignored) {
		}
		return Map.copyOf(out);
	}

	private static Map<String, Entry> load(String path) {
		try (InputStream in = AiRoster.class.getResourceAsStream(path)) {
			if (in == null)
				return Map.of();
			return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
		} catch (Throwable ignored) {
			return Map.of();
		}
	}

	/** 名册条目（未知 id 返回 null） */
	public static Entry get(String id) {
		return id == null ? null : roster().get(id);
	}

	/** 全部已登记角色 id（内置 + mod 内置名册；无序） */
	public static java.util.Set<String> ids() {
		return roster().keySet();
	}

	/** 显示名（未收录返回 null，由调用方决定兜底） */
	public static String name(String id) {
		Entry e = get(id);
		return e == null ? null : e.name();
	}

	/** AI 流派索引（未收录 = 0 一般流） */
	public static int flow(String id) {
		Entry e = get(id);
		return e == null ? 0 : e.flow();
	}

	/** 该 id 是否登记为可选 AI 形象（名册缺省视为可选） */
	public static boolean isAiCandidate(String id) {
		Entry e = get(id);
		return e == null || e.ai();
	}
}
