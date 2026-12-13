package mcr.riichi_arise.fabric;

import mcr.riichi_arise.network.fabric.IPayloadContext;
import mcr.riichi_arise.network.fabric.IPayloadHandler;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.entity.player.Player;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 将 源项目加载器 的中央 addNetworkMessage 注册表适配为 Fabric Networking API。
 * 所有 payload 的 record/StreamCodec/handleData 保持不变，只把 IPayloadContext 换成兼容接口。
 * 本类不含任何客户端类引用；S→C receiver 在 client 入口注册。
 */
public final class FabricNetwork {
	private FabricNetwork() {
	}

	public record Message<T extends CustomPacketPayload>(
			StreamCodec<RegistryFriendlyByteBuf, T> codec,
			IPayloadHandler<T> handler) {
	}

	private static final Map<CustomPacketPayload.Type<?>, Message<?>> MESSAGES = new LinkedHashMap<>();

	public static <T extends CustomPacketPayload> void addMessage(CustomPacketPayload.Type<T> type,
			StreamCodec<RegistryFriendlyByteBuf, T> codec, IPayloadHandler<T> handler) {
		if (MESSAGES.containsKey(type))
			throw new IllegalStateException("Duplicate network message: " + type.id());
		MESSAGES.put(type, new Message<>(codec, handler));
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	public static void init() {
		// 双向包：两个方向都注册类型；收发端各自注册 receiver（客户端 receiver 在 client 入口注册）
		MESSAGES.forEach((type, message) -> {
			Message m = message;
			PayloadTypeRegistry.serverboundPlay().register((CustomPacketPayload.Type) type, (StreamCodec) m.codec());
			PayloadTypeRegistry.clientboundPlay().register((CustomPacketPayload.Type) type, (StreamCodec) m.codec());
		});

		MESSAGES.forEach((type, message) -> {
			Message m = message;
			ServerPlayNetworking.registerGlobalReceiver((CustomPacketPayload.Type) type, (payload, context) ->
					context.server().execute(() -> m.handler().handle(payload, new ServerContext(context))));
		});
	}

	public static Collection<Map.Entry<CustomPacketPayload.Type<?>, Message<?>>> messages() {
		return Collections.unmodifiableCollection(MESSAGES.entrySet());
	}

	private record ServerContext(net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.Context delegate)
			implements IPayloadContext {
		@Override
		public PacketFlow flow() {
			return PacketFlow.SERVERBOUND;
		}

		@Override
		public Player player() {
			return delegate.player();
		}

		@Override
		public void enqueueWork(Runnable task) {
			delegate.server().execute(task);
		}
	}
}
