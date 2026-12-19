package mcr.riichi_arise.network;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import mcr.riichi_arise.network.fabric.IPayloadContext;

import mcr.riichi_arise.RichiiAriseMod;
import mcr.riichi_arise.game.MahjongLobby;

/**
 * 麻雀大厅（等待队列 / 管理）网络包。
 * <ul>
 * <li>SyncMessage（S→C）：全量同步一张桌的大厅状态（阶段/座位/队列/管理权限），
 * 客户端缓存按原点存放，管理界面与队列渲染据此刷新。</li>
 * <li>ActionMessage（C→S）：玩家操作（排队/退出/开始/安排与移除 AI/踢出）。</li>
 * <li>OpenMessage（S→C）：潜行右击风盘后请求客户端打开管理界面。</li>
 * </ul>
 * 客户端缓存只存原始类型与字符串（该类服务端也会加载）。
 */
public class MahjongLobbyPayloads {
	/** 客户端缓存：原点（打包 long）→ 最近一次 Sync */
	public static final java.util.Map<Long, LobbySync> CLIENT_SYNC = new java.util.HashMap<>();

	/** 座位/队列状态快照（客户端只读）；thinkIdx：思考时间档位；aiSpeedIdx：AI 速度档；
	 * ownVoice：收件人自己当前的角色语音 id（个人设置界面显示）；seatVoices：各座角色语音 id（人类 = 自选，AI = 座位角色内置语音；他人可见，用于对局播报） */
	public record LobbySync(int phase, String[] seatNames, boolean[] seatAI,
			List<String> queueNames, boolean canManage, int gameType, int voteCount,
			boolean openHand, String[] seatAvatarModes, int thinkIdx,
			int aiSpeedIdx, String ownVoice, String[] seatVoices, int playerCount, int roomType,
			int ownWinEffect, int ownRiichiEffect, boolean tobi, boolean kuikae, boolean swap, int chaosMask,
			boolean aotenjou) {
	}

	/** C→S 动作类型 */
	public static final int ACT_JOIN_QUEUE = 0, ACT_LEAVE_QUEUE = 1, ACT_START = 2,
			ACT_ADD_AI = 3, ACT_REMOVE_AI = 4, ACT_KICK = 5, ACT_SET_TYPE = 6, ACT_CLEAR = 7,
			ACT_VOTE_END = 8, ACT_SET_OPEN = 10, ACT_SET_AVATAR_SEAT = 12, ACT_SET_THINK = 13, ACT_SET_SPEED = 14,
			ACT_SET_PLAYERS = 15, ACT_SET_ROOM = 16, ACT_SET_TOBI = 20, ACT_SET_KUIKAE = 21,
			/** 换牌开关（青金石之间）：extra 1 = 启用每局开始的换牌环节（默认开） */
			ACT_SET_SWAP = 23,
			/** 混沌之间：extra = 纳入规则位（1 透明 / 2 紫水晶 / 4 钻石 / 8 青金石） */
			ACT_SET_CHAOS_MASK = 22,
			/** 青天井开关：extra 1 = 启用日麻青天井计分规则（无上限、役满按13翻复合） */
			ACT_SET_AOTENJOU = 24,
			/** 雀魂连接控制面板：建立连接并接管该桌（extra 忽略） */
			ACT_TAKEOVER_ON = 17,
			/** 雀魂连接控制面板：关闭外部接管（恢复常规交互） */
			ACT_TAKEOVER_OFF = 18,
			/** 雀魂连接控制面板：请求刷新连接状态（仅回推 NetState） */
			ACT_TAKEOVER_STATUS = 19;

	public record SyncMessage(long originPacked, int phase, List<String> seatNames, int aiMask,
			List<String> queueNames, boolean canManage, int gameType, int voteCount,
			boolean openHand, List<String> seatAvatarModes,
			int thinkIdx, int aiSpeedIdx, String ownVoice, List<String> seatVoices, int playerCount,
			int roomType, int ownWinEffect, int ownRiichiEffect, boolean tobi, boolean kuikae, boolean swap,
			int chaosMask, boolean aotenjou) implements CustomPacketPayload {
		public static final Type<SyncMessage> TYPE = new Type<>(
				Identifier.fromNamespaceAndPath(RichiiAriseMod.MODID, "richi_lobby_sync"));

		public static final StreamCodec<RegistryFriendlyByteBuf, SyncMessage> STREAM_CODEC = StreamCodec.of(
				MahjongLobbyPayloads::writeSync, MahjongLobbyPayloads::readSync);

		@Override
		public Type<SyncMessage> type() {
			return TYPE;
		}

		public static void handleData(final SyncMessage message, final IPayloadContext context) {
			if (context.flow() == PacketFlow.CLIENTBOUND) {
				context.enqueueWork(() -> {
							String[] names = new String[4];
					for (int i = 0; i < 4; i++)
						names[i] = message.seatNames().get(i);
					boolean[] ai = new boolean[4];
					for (int i = 0; i < 4; i++)
						ai[i] = (message.aiMask() & (1 << i)) != 0;
					String[] seatModes = new String[4];
					for (int i = 0; i < 4; i++)
						seatModes[i] = message.seatAvatarModes().get(i);
					String[] seatVoices = new String[4];
					for (int i = 0; i < 4; i++)
						seatVoices[i] = message.seatVoices().get(i);
					CLIENT_SYNC.put(message.originPacked(),
							new LobbySync(message.phase(), names, ai, message.queueNames(),
									message.canManage(), message.gameType(), message.voteCount(),
									message.openHand(), seatModes,
									message.thinkIdx(), message.aiSpeedIdx(), message.ownVoice(), seatVoices,
									message.playerCount(), message.roomType(), message.ownWinEffect(),
									message.ownRiichiEffect(), message.tobi(), message.kuikae(),
									message.swap(),
									message.chaosMask(), message.aotenjou()));
				});
			}
		}
	}

	/** C→S 操作：action 见 ACT_*，extra = 座位（ADD_AI/REMOVE_AI/KICK 用）；text 仅 ACT_SET_AVATAR_SEAT 使用（角色 id，空 = 旧协议角色下标） */
	public record ActionMessage(long originPacked, int action, int extra, String text) implements CustomPacketPayload {
		public ActionMessage(long originPacked, int action, int extra) {
			this(originPacked, action, extra, "");
		}

		public static final Type<ActionMessage> TYPE = new Type<>(
				Identifier.fromNamespaceAndPath(RichiiAriseMod.MODID, "richi_lobby_action"));

		public static final StreamCodec<RegistryFriendlyByteBuf, ActionMessage> STREAM_CODEC = StreamCodec.of(
				(RegistryFriendlyByteBuf buf, ActionMessage msg) -> {
					buf.writeLong(msg.originPacked());
					buf.writeVarInt(msg.action());
					buf.writeVarInt(msg.extra());
					buf.writeUtf(msg.text() == null ? "" : msg.text(), 64);
				},
				(RegistryFriendlyByteBuf buf) -> new ActionMessage(buf.readLong(), buf.readVarInt(), buf.readVarInt(),
						buf.readUtf(64)));

		@Override
		public Type<ActionMessage> type() {
			return TYPE;
		}

		public static void handleData(final ActionMessage message, final IPayloadContext context) {
			if (context.flow() == PacketFlow.SERVERBOUND) {
				context.enqueueWork(() -> {
					if (context.player() instanceof net.minecraft.server.level.ServerPlayer sp)
						MahjongLobby.handleAction(sp, BlockPos.of(message.originPacked()),
								message.action(), message.extra(), message.text());
				});
			}
		}
	}

	/** S→C：打开管理界面 */
	public record OpenMessage(long originPacked) implements CustomPacketPayload {
		public static final Type<OpenMessage> TYPE = new Type<>(
				Identifier.fromNamespaceAndPath(RichiiAriseMod.MODID, "richi_lobby_open"));

		public static final StreamCodec<RegistryFriendlyByteBuf, OpenMessage> STREAM_CODEC = StreamCodec.of(
				(RegistryFriendlyByteBuf buf, OpenMessage msg) -> buf.writeLong(msg.originPacked()),
				(RegistryFriendlyByteBuf buf) -> new OpenMessage(buf.readLong()));

		@Override
		public Type<OpenMessage> type() {
			return TYPE;
		}

		public static void handleData(final OpenMessage message, final IPayloadContext context) {
			if (context.flow() == PacketFlow.CLIENTBOUND) {
					context.enqueueWork(() -> {
					BlockPos origin = BlockPos.of(message.originPacked());
					// 屏幕逻辑收在客户端类（openFromNetwork）：专用服务端不加载 Screen，
					// 接管桌改开连接控制面板、否则打开大厅管理界面
					mcr.riichi_arise.client.MahjongLobbyScreen.openFromNetwork(origin);
				});
			}
		}
	}

	/**
	 * S→C：雀魂连接控制面板状态（端口/连接数/是否已接入/接管中/接管来源/阶段）。
	 * 客户端缓存按原点存放，控制面板据此渲染。
	 */
	public record NetStateMessage(long originPacked, NetState state) implements CustomPacketPayload {
		public static final Type<NetStateMessage> TYPE = new Type<>(
				Identifier.fromNamespaceAndPath(RichiiAriseMod.MODID, "richi_net_state"));

		public static final StreamCodec<RegistryFriendlyByteBuf, NetStateMessage> STREAM_CODEC = StreamCodec.of(
				(RegistryFriendlyByteBuf buf, NetStateMessage msg) -> {
					buf.writeLong(msg.originPacked());
					buf.writeUtf(msg.state().port(), 16);
					buf.writeBoolean(msg.state().running());
					buf.writeVarInt(msg.state().connections());
					buf.writeBoolean(msg.state().linked());
					buf.writeBoolean(msg.state().takeover());
					buf.writeUtf(msg.state().source(), 64);
					buf.writeUtf(msg.state().phase(), 16);
				},
				(RegistryFriendlyByteBuf buf) -> new NetStateMessage(buf.readLong(),
						new NetState(buf.readUtf(16), buf.readBoolean(), buf.readVarInt(), buf.readBoolean(),
								buf.readBoolean(), buf.readUtf(64), buf.readUtf(16))));

		@Override
		public Type<NetStateMessage> type() {
			return TYPE;
		}

		public static void handleData(final NetStateMessage message, final IPayloadContext context) {
			if (context.flow() == PacketFlow.CLIENTBOUND) {
					context.enqueueWork(() -> CLIENT_NET.put(message.originPacked(), message.state()));
			}
		}
	}

	/** 雀魂连接状态（客户端只读） */
	public record NetState(String port, boolean running, int connections, boolean linked,
			boolean takeover, String source, String phase) {
	}

	/** 客户端缓存：原点（打包 long）→ 最近一次 NetState */
	public static final java.util.Map<Long, NetState> CLIENT_NET = new java.util.HashMap<>();

	/**
	 * S→C：对局开始时的房间类型标题（原版 toast）。
	 * headerKey = 顶行语言键（铁之间 / 玻璃之间）；bodyKey = 正文语言键；color = 正文颜色。
	 * chaos = true 时改走屏幕中央的混沌之间演出（xxx混沌之间xxx，颜色循环后渐隐）。
	 */
	public record RoomTitlePayload(String headerKey, String bodyKey, int color, boolean chaos)
			implements CustomPacketPayload {
		public static final Type<RoomTitlePayload> TYPE = new Type<>(
				Identifier.fromNamespaceAndPath(RichiiAriseMod.MODID, "richi_room_title"));

		public static final StreamCodec<RegistryFriendlyByteBuf, RoomTitlePayload> STREAM_CODEC = StreamCodec.of(
				(RegistryFriendlyByteBuf buf, RoomTitlePayload msg) -> {
					buf.writeUtf(msg.headerKey() == null ? "" : msg.headerKey(), 64);
					buf.writeUtf(msg.bodyKey() == null ? "" : msg.bodyKey(), 64);
					buf.writeInt(msg.color());
					buf.writeBoolean(msg.chaos());
				},
				(RegistryFriendlyByteBuf buf) -> new RoomTitlePayload(buf.readUtf(64), buf.readUtf(64), buf.readInt(),
						buf.readBoolean()));

		@Override
		public Type<RoomTitlePayload> type() {
			return TYPE;
		}

		public static void handleData(final RoomTitlePayload message, final IPayloadContext context) {
			if (context.flow() == PacketFlow.CLIENTBOUND) {
				context.enqueueWork(() -> {
					if (message.chaos()) {
						mcr.riichi_arise.client.RoomTitleOverlay.showChaos(
								net.minecraft.network.chat.Component.translatable(message.bodyKey()));
					} else {
						mcr.riichi_arise.client.RoomTitleOverlay.show(
								net.minecraft.network.chat.Component.translatable(message.headerKey()),
								net.minecraft.network.chat.Component.translatable(message.bodyKey()), message.color());
					}
				});
			}
		}
	}

	private static void writeSync(RegistryFriendlyByteBuf buf, SyncMessage msg) {
		buf.writeLong(msg.originPacked());
		buf.writeVarInt(msg.phase());
		for (int i = 0; i < 4; i++) {
			String name = msg.seatNames().get(i);
			buf.writeUtf(name == null ? "" : name, 64);
		}
		buf.writeVarInt(msg.aiMask());
		buf.writeVarInt(msg.queueNames().size());
		for (String name : msg.queueNames())
			buf.writeUtf(name, 64);
		buf.writeBoolean(msg.canManage());
		buf.writeVarInt(msg.gameType());
		buf.writeVarInt(msg.voteCount());
		buf.writeBoolean(msg.openHand());
		for (int i = 0; i < 4; i++) {
			String mode = msg.seatAvatarModes().get(i);
			buf.writeUtf(mode == null ? "" : mode, 32);
		}
		buf.writeVarInt(msg.thinkIdx());
		buf.writeVarInt(msg.aiSpeedIdx());
		String ownVoice = msg.ownVoice();
		buf.writeUtf(ownVoice == null ? "" : ownVoice, 64);
		for (int i = 0; i < 4; i++) {
			String v = msg.seatVoices().get(i);
			buf.writeUtf(v == null ? "" : v, 64);
		}
		buf.writeVarInt(msg.playerCount());
		buf.writeVarInt(msg.roomType());
		buf.writeVarInt(msg.ownWinEffect());
		buf.writeVarInt(msg.ownRiichiEffect());
		buf.writeBoolean(msg.tobi());
		buf.writeBoolean(msg.kuikae());
		buf.writeBoolean(msg.swap());
		buf.writeVarInt(msg.chaosMask());
		buf.writeBoolean(msg.aotenjou());
	}

	private static SyncMessage readSync(RegistryFriendlyByteBuf buf) {
		long origin = buf.readLong();
		int phase = buf.readVarInt();
		List<String> seats = new ArrayList<>(4);
		for (int i = 0; i < 4; i++)
			seats.add(buf.readUtf(64));
		int aiMask = buf.readVarInt();
		int queueSize = buf.readVarInt();
		List<String> queue = new ArrayList<>(queueSize);
		for (int i = 0; i < queueSize; i++)
			queue.add(buf.readUtf(64));
		boolean canManage = buf.readBoolean();
		int gameType = buf.readVarInt();
		int voteCount = buf.readVarInt();
		boolean openHand = buf.readBoolean();
		List<String> seatModes = new ArrayList<>(4);
		for (int i = 0; i < 4; i++)
			seatModes.add(buf.readUtf(32));
		int thinkIdx = buf.readVarInt();
		int aiSpeedIdx = buf.readVarInt();
		String ownVoice = buf.readUtf(64);
		List<String> seatVoices = new ArrayList<>(4);
		for (int i = 0; i < 4; i++)
			seatVoices.add(buf.readUtf(64));
		int playerCount = buf.readVarInt();
		int roomType = buf.readVarInt();
		int ownWinEffect = buf.readVarInt();
		int ownRiichiEffect = buf.readVarInt();
		boolean tobi = buf.readBoolean();
		boolean kuikae = buf.readBoolean();
		boolean swap = buf.readBoolean();
		int chaosMask = buf.readVarInt();
		boolean aotenjou = buf.readBoolean();
		return new SyncMessage(origin, phase, seats, aiMask, queue, canManage, gameType, voteCount,
				openHand, seatModes, thinkIdx, aiSpeedIdx, ownVoice, seatVoices, playerCount, roomType,
				ownWinEffect, ownRiichiEffect, tobi, kuikae, swap, chaosMask, aotenjou);
	}

	public static void register() {
		RichiiAriseMod.addNetworkMessage(SyncMessage.TYPE, SyncMessage.STREAM_CODEC, SyncMessage::handleData);
		RichiiAriseMod.addNetworkMessage(ActionMessage.TYPE, ActionMessage.STREAM_CODEC, ActionMessage::handleData);
		RichiiAriseMod.addNetworkMessage(OpenMessage.TYPE, OpenMessage.STREAM_CODEC, OpenMessage::handleData);
		RichiiAriseMod.addNetworkMessage(NetStateMessage.TYPE, NetStateMessage.STREAM_CODEC,
				NetStateMessage::handleData);
		RichiiAriseMod.addNetworkMessage(RoomTitlePayload.TYPE, RoomTitlePayload.STREAM_CODEC,
				RoomTitlePayload::handleData);
		mcr.riichi_arise.network.VoicePayloads.register();
	}
}
