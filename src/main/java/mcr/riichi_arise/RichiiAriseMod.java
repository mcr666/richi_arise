package mcr.riichi_arise;

import it.unimi.dsi.fastutil.ints.IntObjectImmutablePair;
import it.unimi.dsi.fastutil.ints.IntObjectPair;
import mcr.riichi_arise.compat.TlmCompatBridge;
import mcr.riichi_arise.event.ServerTickEvent;
import mcr.riichi_arise.fabric.FabricNetwork;
import mcr.riichi_arise.network.fabric.IPayloadHandler;
import net.fabricmc.api.ModInitializer;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Fabric 主入口（common）。客户端相关初始化全部位于 client 包，由 client entrypoint 触发。 */
public final class RichiiAriseMod implements ModInitializer {
	public static final Logger LOGGER = LogManager.getLogger(RichiiAriseMod.class);
	public static final String MODID = "riichi_arise";

	@Override
	public void onInitialize() {
		// 触发静态注册（引用具体字段而非仅加载类）
		java.util.Objects.requireNonNull(MahjongItems.MAHJONG_TILE);
		java.util.Objects.requireNonNull(MahjongBlocks.FENG_PAN);
		java.util.Objects.requireNonNull(MahjongBlockEntities.MAHJONG_TILE);
		java.util.Objects.requireNonNull(MahjongComponents.TILE_CODE);
		java.util.Objects.requireNonNull(MahjongLoot.SET_TILE_CODE);
		java.util.Objects.requireNonNull(MahjongParticleTypes.ASTRAL_BURST);
		java.util.Objects.requireNonNull(MahjongTabs.MAHJONG);
		java.util.Objects.requireNonNull(RichiGameRules.AUTO_OPEN_NET_PORT);

		TlmCompatBridge.init();

		// 12 组 payload 的 register() 只向中央表写入 codec/handler
		registerPayloads();
		FabricNetwork.init();

		FabricEventBridge.register();
		LOGGER.info("Riichi Arise (Fabric) initialized");
	}

	private static void registerPayloads() {
		mcr.riichi_arise.network.MahjongCountdownPayload.register();
		mcr.riichi_arise.network.WinEffectPayload.register();
		mcr.riichi_arise.network.RiichiEffectPayload.register();
		mcr.riichi_arise.network.FengPanMusicPayload.register();
		mcr.riichi_arise.network.MahjongLobbyPayloads.register();
		mcr.riichi_arise.network.MahjongGamePayloads.register();
		mcr.riichi_arise.network.MahjongSettlementPayload.register();
		mcr.riichi_arise.network.MahjongPointDeltaPayload.register();
		mcr.riichi_arise.network.MahjongTablePayload.register();
		mcr.riichi_arise.network.PaipuPayload.register();
		// VoicePayloads 由 MahjongLobbyPayloads.register() 一并注册（源项目行为）
		mcr.riichi_arise.network.MahjongSettingsPayloads.register();
	}

	/** payload 类原样保留的注册入口 */
	public static <T extends CustomPacketPayload> void addNetworkMessage(CustomPacketPayload.Type<T> id,
			StreamCodec<RegistryFriendlyByteBuf, T> reader, IPayloadHandler<T> handler) {
		FabricNetwork.addMessage(id, reader, handler);
	}

	// ------------------------------------------------------------------
	// 服务端 tick 调度
	// ------------------------------------------------------------------
	private static final Queue<IntObjectPair<Runnable>> workToBeScheduled = new ConcurrentLinkedQueue<>();
	private static final PriorityQueue<Scheduled> workQueue =
			new PriorityQueue<>(Comparator.comparingInt(Scheduled::tick));

	private record Scheduled(int tick, Runnable task) {
	}

	public static void queueServerWork(int delay, Runnable action) {
		workToBeScheduled.add(new IntObjectImmutablePair<>(delay, action));
	}

	/** 由 FabricEventBridge 在 END_SERVER_TICK 调用 */
	public void tick(ServerTickEvent.Post event) {
		int currentTick = event.getServer().getTickCount();
		IntObjectPair<Runnable> work;
		while ((work = workToBeScheduled.poll()) != null)
			workQueue.add(new Scheduled(currentTick + work.leftInt(), work.right()));
		while (!workQueue.isEmpty() && currentTick >= workQueue.peek().tick())
			workQueue.poll().task().run();

		// 内网端口自动开启（gamerule autoOpenNetPort）：每 2 秒检测一次
		netCheckTicks++;
		if (netCheckTicks % 40 == 0
				&& event.getServer().getGameRules().getBoolean(RichiGameRules.AUTO_OPEN_NET_PORT)
				&& !mcr.riichi_arise.net.RichiNetManager.isRunning())
			mcr.riichi_arise.net.RichiNetManager.start(event.getServer(),
					mcr.riichi_arise.net.RichiNetConfig.PORT, mcr.riichi_arise.net.RichiNetConfig.BIND);
	}

	private static int netCheckTicks = 0;
}
