package mcr.riichi_arise;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 麻雀模块客户端配置。Fabric 版用 Gson JSON 实现，存储于 config/riichi_arise.json。
 * 保持 源项目加载器 版的静态字段 API（get/set/SPEC.save）不变，所有 Screen 调用点无需改动。
 */
public final class RichiConfig {
	private RichiConfig() {
	}

	/** 备选牌区渲染位置（四角预设） */
	public enum CandidatePosition {
		TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
	}

	/** 与 ModConfigSpec.BooleanValue 对齐的最小值类型 */
	public static final class BooleanValue implements ValueEntry {
		private final String key;
		private final boolean defaultValue;
		private boolean value;

		BooleanValue(String key, boolean defaultValue) {
			this.key = key;
			this.defaultValue = defaultValue;
			this.value = defaultValue;
			VALUES.add(this);
		}

		public boolean get() {
			return value;
		}

		public void set(boolean v) {
			this.value = v;
		}

		@Override
		public void read(JsonObject root) {
			value = root.has(key) && root.get(key).isJsonPrimitive() ? root.get(key).getAsBoolean() : defaultValue;
		}

		@Override
		public void write(JsonObject root) {
			root.addProperty(key, value);
		}
	}

	/** 与 ModConfigSpec.DoubleValue 对齐的最小值类型 */
	public static final class DoubleValue implements ValueEntry {
		private final String key;
		private final double defaultValue;
		private final double min;
		private final double max;
		private double value;

		DoubleValue(String key, double defaultValue, double min, double max) {
			this.key = key;
			this.defaultValue = defaultValue;
			this.min = min;
			this.max = max;
			this.value = defaultValue;
			VALUES.add(this);
		}

		public Double get() {
			return value;
		}

		public void set(double v) {
			this.value = Math.max(min, Math.min(max, v));
		}

		@Override
		public void read(JsonObject root) {
			if (root.has(key) && root.get(key).isJsonPrimitive()) {
				try {
					set(root.get(key).getAsDouble());
					return;
				} catch (RuntimeException ignored) {
					// 落到默认值
				}
			}
			value = defaultValue;
		}

		@Override
		public void write(JsonObject root) {
			root.addProperty(key, value);
		}
	}

	/** 与 ModConfigSpec.EnumValue 对齐的最小值类型 */
	public static final class EnumValue<E extends Enum<E>> implements ValueEntry {
		private final String key;
		private final E defaultValue;
		private final Class<E> type;
		private E value;

		EnumValue(String key, Class<E> type, E defaultValue) {
			this.key = key;
			this.type = type;
			this.defaultValue = defaultValue;
			this.value = defaultValue;
			VALUES.add(this);
		}

		public E get() {
			return value;
		}

		public void set(E v) {
			this.value = v == null ? defaultValue : v;
		}

		@Override
		public void read(JsonObject root) {
			if (root.has(key) && root.get(key).isJsonPrimitive()) {
				try {
					value = Enum.valueOf(type, root.get(key).getAsString());
					return;
				} catch (IllegalArgumentException ignored) {
					// 落到默认值
				}
			}
			value = defaultValue;
		}

		@Override
		public void write(JsonObject root) {
			root.addProperty(key, value.name());
		}
	}

	/** 与 源项目加载器 的 SPEC.save() 对齐：把所有配置写回磁盘 */
	public static final class ConfigSpec {
		public void save() {
			JsonObject root = new JsonObject();
			for (ValueEntry entry : VALUES)
				entry.write(root);
			try {
				Files.createDirectories(path().getParent());
				Files.writeString(path(), GSON.toJson(root), StandardCharsets.UTF_8);
			} catch (IOException e) {
				RichiiAriseMod.LOGGER.warn("Failed to save riichi_arise config: {}", e.toString());
			}
		}

		public void load() {
			if (!Files.exists(path()))
				return;
			try {
				JsonObject root = JsonParser.parseString(Files.readString(path(), StandardCharsets.UTF_8)).getAsJsonObject();
				for (ValueEntry entry : VALUES)
					entry.read(root);
			} catch (Exception e) {
				RichiiAriseMod.LOGGER.warn("Failed to read riichi_arise config, using defaults: {}", e.toString());
			}
		}
	}

	private interface ValueEntry {
		public void read(JsonObject root);

		public void write(JsonObject root);
	}

	private static final List<ValueEntry> VALUES = new ArrayList<>();
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	public static final BooleanValue SPECTATOR_OPEN_HANDS = new BooleanValue("spectatorOpenHands", false);
	public static final BooleanValue MAHJONG_AVATAR_STANDING = new BooleanValue("mahjongAvatarStanding", false);
	public static final BooleanValue SPECTATOR_SHOW_TABLE = new BooleanValue("spectatorShowTable", true);
	public static final DoubleValue VOICE_VOLUME = new DoubleValue("voiceVolume", 0.5, 0.0, 1.0);
	public static final BooleanValue TILE_MOVE_ANIMATIONS = new BooleanValue("tileMoveAnimations", true);
	public static final BooleanValue SWAP_HAND_BUTTONS = new BooleanValue("swapHandButtons", false);
	public static final EnumValue<CandidatePosition> CANDIDATE_POSITION =
			new EnumValue<>("candidatePosition", CandidatePosition.class, CandidatePosition.BOTTOM_LEFT);
	public static final BooleanValue FLAT_GLASS_HAND_TILES = new BooleanValue("flatGlassHandTiles", false);
	/** 结算界面显示方式（默认悬浮牌桌上空）：CENTER=屏幕居中 GUI、LEFT=停靠屏幕左侧（旧式叠加层）、
	 *  FLOAT=悬浮参战桌上空（竖直立牌始终面向玩家，自动倒计时确认）。同时作用于和牌/终局结算与点数变动。 */
	public enum SettlementDisplay {
		CENTER, LEFT, FLOAT
	}

	public static final EnumValue<SettlementDisplay> SETTLEMENT_DISPLAY =
			new EnumValue<>("settlementDisplay", SettlementDisplay.class, SettlementDisplay.FLOAT);

	public static final ConfigSpec SPEC = new ConfigSpec();

	static {
		SPEC.load();
	}

	private static Path path() {
		return FabricLoader.getInstance().getConfigDir().resolve("riichi_arise.json");
	}
}
