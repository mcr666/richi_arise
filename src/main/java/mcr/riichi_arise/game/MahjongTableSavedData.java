package mcr.riichi_arise.game;

import java.util.HashMap;
import java.util.Map;

import com.mojang.serialization.Codec;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/**
 * 风盘设置持久化（按维度存储）：记录每张风盘（桌角原点）的"上一次配置"——对局类型/思考时限/明牌/
 * AI 预约座位/各座位独立 AI 形象。存于世界数据 data/mahjong_tables.dat，服务器重启后恢复。
 * 写入时机：大厅设置动作变更时（MahjongLobby.saveSettings）；读取时机：新建 RichiTableState
 * （getOrCreate / reset）时应用，让每张桌子记住上次的配置。
 */
public final class MahjongTableSavedData extends SavedData {
	private static final String DATA_NAME = "mahjong_tables";

	/** 26.4 起 SavedData 由 Codec 驱动（不再有 save(CompoundTag)/load(CompoundTag) 覆写） */
	public static final SavedDataType<MahjongTableSavedData> TYPE = new SavedDataType<>(
			Identifier.fromNamespaceAndPath("riichi_arise", DATA_NAME),
			MahjongTableSavedData::new,
			CompoundTag.CODEC.xmap(MahjongTableSavedData::fromTag, MahjongTableSavedData::toTag),
			null);

	/** 原点 "x,y,z" → 该桌设置 */
	private final Map<String, Entry> tables = new HashMap<>();

	/** 每玩家角色语音（UUID → voiceId；全局跨桌持久化，空串 = 关闭） */
	private final Map<String, String> playerVoices = new HashMap<>();

	private static final String VOICES_KEY = "player_voices";

	/** 每玩家和牌特效风格（UUID → 0..8；0 = 关闭，1 = 随机，2..7 依次为光环/星环/光柱/星陨/金阁/极光，8 = 默认；缺省 = 光环） */
	private final Map<String, Integer> playerWinEffects = new HashMap<>();

	private static final String WIN_EFFECTS_KEY = "player_win_effects";

	/** 每玩家立直特效风格（UUID → 0..8；0 = 关闭，1 = 随机，缺省 = 光环）。显式关闭也要落盘，故不省略 0 */
	private final Map<String, Integer> playerRiichiEffects = new HashMap<>();

	private static final String RIICHI_EFFECTS_KEY = "player_riichi_effects";

	/** 一张风盘的可持久化设置（RichiTableState 中对应字段的快照） */
	public record Entry(int gameType, int playerCount, int thinkIdx, int aiSpeedIdx, boolean openHand,
			int roomType, boolean tobi, boolean kuikae, boolean swap, boolean[] reservedAI, String[] avatarModes,
			int chaosMask, boolean aotenjou) {
	}

	public MahjongTableSavedData() {
	}

	public static MahjongTableSavedData get(ServerLevel level) {
		return level.getDataStorage().computeIfAbsent(TYPE);
	}

	private static String key(BlockPos pos) {
		return pos.getX() + "," + pos.getY() + "," + pos.getZ();
	}

	/** 快照当前设置（设置变更后调用；只落盘等待阶段的配置字段） */
	public void set(ServerLevel level, BlockPos origin, RichiTableState st) {
		boolean[] reserved = new boolean[4];
		String[] modes = new String[4];
		for (int i = 0; i < 4; i++) {
			reserved[i] = st.reservedAI[i];
			String m = st.aiAvatarModes[i];
			modes[i] = m == null ? "" : m;
		}
		tables.put(key(origin), new Entry(st.gameType, st.playerCount, st.thinkIdx, st.aiSpeedIdx, st.openHand,
				st.roomType, st.tobi, st.kuikae, st.swap, reserved, modes, st.chaosMask, st.aotenjou));
		setDirty();
	}

	/** 新建状态时应用持久化设置（等待阶段字段，幂等） */
	public void applyTo(BlockPos origin, RichiTableState st) {
		Entry e = tables.get(key(origin));
		if (e == null)
			return;
		st.gameType = e.gameType();
		st.playerCount = e.playerCount() == 3 ? 3 : 4;
		st.thinkIdx = e.thinkIdx();
		st.aiSpeedIdx = e.aiSpeedIdx();
		st.openHand = e.openHand();
		st.roomType = (e.roomType() == RichiTableState.ROOM_GLASS || e.roomType() == RichiTableState.ROOM_AMETHYST
				|| e.roomType() == RichiTableState.ROOM_DIAMOND
				|| e.roomType() == RichiTableState.ROOM_LAZURITE
				|| e.roomType() == RichiTableState.ROOM_CHAOS
				|| e.roomType() == RichiTableState.ROOM_DUALBLADE) ? e.roomType() : RichiTableState.ROOM_TIE;
		st.tobi = e.tobi();
		st.kuikae = e.kuikae();
		st.swap = e.swap();
		st.chaosMask = e.chaosMask() & RichiTableState.CHAOS_ALL;
		st.aotenjou = e.aotenjou();
		for (int i = 0; i < 4; i++) {
			st.reservedAI[i] = e.reservedAI()[i];
			st.aiAvatarModes[i] = e.avatarModes()[i];
		}
	}

	/** 玩家当前角色语音 id（无则 null） */
	public String getVoice(String uuid) {
		return playerVoices.get(uuid);
	}

	/** 设置玩家角色语音（空串 = 关闭）；跨桌全局持久化 */
	public void setVoice(String uuid, String voiceId) {
		if (voiceId == null || voiceId.isEmpty())
			playerVoices.remove(uuid);
		else
			playerVoices.put(uuid, voiceId);
		setDirty();
	}

	/** 玩家当前和牌特效风格（0..8，1 = 随机）；未设置时返回 fallback */
	public int getWinEffect(String uuid, int fallback) {
		Integer v = playerWinEffects.get(uuid);
		return v == null ? fallback : v;
	}

	/** 设置玩家和牌特效风格（0..8，1 = 随机；0 = 关闭也要持久化，与未设置的缺省值区分） */
	public void setWinEffect(String uuid, int style) {
		playerWinEffects.put(uuid, style);
		setDirty();
	}

	/** 玩家当前立直特效风格（0..8，0 = 关闭，1 = 随机）；未设置时返回 fallback */
	public int getRiichiEffect(String uuid, int fallback) {
		Integer v = playerRiichiEffects.get(uuid);
		return v == null ? fallback : v;
	}

	/** 设置玩家立直特效风格（0..8，1 = 随机）；0 = 关闭也要持久化（与未设置的缺省值区分） */
	public void setRiichiEffect(String uuid, int style) {
		playerRiichiEffects.put(uuid, style);
		setDirty();
	}

	private static MahjongTableSavedData fromTag(CompoundTag tag) {
		MahjongTableSavedData data = new MahjongTableSavedData();
		for (String k : tag.keySet()) {
			if (k.equals(VOICES_KEY)) {
				ListTag voices = tag.getListOrEmpty(k);
				for (int i = 0; i < voices.size(); i++) {
					String[] kv = voices.getStringOr(i, "").split("=", 2);
					if (kv.length == 2 && !kv[1].isEmpty())
						data.playerVoices.put(kv[0], kv[1]);
				}
				continue;
			}
			if (k.equals(WIN_EFFECTS_KEY)) {
				ListTag effects = tag.getListOrEmpty(k);
				for (int i = 0; i < effects.size(); i++) {
					String[] kv = effects.getStringOr(i, "").split("=", 2);
					if (kv.length == 2) {
						try {
							int v = Integer.parseInt(kv[1]);
							if (v >= 0 && v <= 8) // 0 = 关闭，1 = 随机，2..7 具体样式，8 = 默认
								data.playerWinEffects.put(kv[0], v);
						} catch (NumberFormatException ignored) {
						}
					}
				}
				continue;
			}
			if (k.equals(RIICHI_EFFECTS_KEY)) {
				ListTag effects = tag.getListOrEmpty(k);
				for (int i = 0; i < effects.size(); i++) {
					String[] kv = effects.getStringOr(i, "").split("=", 2);
					if (kv.length == 2) {
						try {
							int v = Integer.parseInt(kv[1]);
							if (v >= 0 && v <= 8) // 0 = 关闭，1 = 随机，2..7 具体样式，8 = 默认
								data.playerRiichiEffects.put(kv[0], v);
						} catch (NumberFormatException ignored) {
						}
					}
				}
				continue;
			}
			CompoundTag t = tag.getCompoundOrEmpty(k);
			boolean[] reserved = new boolean[4];
			int mask = t.getIntOr("r", 0);
			for (int i = 0; i < 4; i++)
				reserved[i] = (mask & 1 << i) != 0;
			ListTag list = t.getListOrEmpty("a");
			String[] modes = new String[4];
			for (int i = 0; i < 4 && i < list.size(); i++)
				modes[i] = list.getStringOr(i, "");
			data.tables.put(k, new Entry(t.getIntOr("g", 0), t.getIntOr("p", 4), t.getIntOr("t", 0), t.getIntOr("s", 0),
					t.getBooleanOr("o", false),
					t.getIntOr("rt", 0),
					t.getBooleanOr("tb", true), t.getBooleanOr("kk", false),
					t.getBooleanOr("sw", true),
					reserved, modes,
					t.contains("cm") ? (t.getIntOr("cm", 0) & RichiTableState.CHAOS_ALL) : RichiTableState.CHAOS_ALL,
					t.getBooleanOr("ao", false)));
		}
		return data;
	}

	private CompoundTag toTag() {
		CompoundTag tag = new CompoundTag();
		for (Map.Entry<String, Entry> e : tables.entrySet()) {
			CompoundTag t = new CompoundTag();
			Entry en = e.getValue();
			t.putInt("g", en.gameType());
			t.putInt("p", en.playerCount());
			t.putInt("t", en.thinkIdx());
			t.putInt("s", en.aiSpeedIdx());
			t.putBoolean("o", en.openHand());
			t.putInt("rt", en.roomType());
			t.putBoolean("tb", en.tobi());
			t.putBoolean("kk", en.kuikae());
			t.putBoolean("sw", en.swap());
			t.putInt("cm", en.chaosMask());
			t.putBoolean("ao", en.aotenjou());
			int mask = 0;
			ListTag list = new ListTag();
			for (int i = 0; i < 4; i++) {
				if (en.reservedAI()[i])
					mask |= 1 << i;
				list.add(StringTag.valueOf(en.avatarModes()[i] == null ? "" : en.avatarModes()[i]));
			}
			t.putInt("r", mask);
			t.put("a", list);
			tag.put(e.getKey(), t);
		}
		ListTag voices = new ListTag();
		for (Map.Entry<String, String> e : playerVoices.entrySet())
			voices.add(StringTag.valueOf(e.getKey() + "=" + e.getValue()));
		tag.put(VOICES_KEY, voices);
		ListTag effects = new ListTag();
		for (Map.Entry<String, Integer> e : playerWinEffects.entrySet())
			effects.add(StringTag.valueOf(e.getKey() + "=" + e.getValue()));
		tag.put(WIN_EFFECTS_KEY, effects);
		ListTag riichiEffects = new ListTag();
		for (Map.Entry<String, Integer> e : playerRiichiEffects.entrySet())
			riichiEffects.add(StringTag.valueOf(e.getKey() + "=" + e.getValue()));
		tag.put(RIICHI_EFFECTS_KEY, riichiEffects);
		return tag;
	}
}
