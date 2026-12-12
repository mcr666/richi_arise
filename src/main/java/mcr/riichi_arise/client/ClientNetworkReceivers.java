package mcr.riichi_arise.client;

import mcr.riichi_arise.fabric.FabricNetwork;
import mcr.riichi_arise.network.fabric.IPayloadContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.entity.player.Player;

/** 客户端收包注册：所有 handler 通过 client.execute 回到渲染主线程。 */
public final class ClientNetworkReceivers {
	private ClientNetworkReceivers() {
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	public static void register() {
		FabricNetwork.messages().forEach(entry -> {
			CustomPacketPayload.Type type = entry.getKey();
			FabricNetwork.Message message = entry.getValue();
			ClientPlayNetworking.registerGlobalReceiver(type, (payload, context) ->
					context.client().execute(() ->
							message.handler().handle(payload, new ClientContext(context))));
		});
	}

	private record ClientContext(ClientPlayNetworking.Context delegate) implements IPayloadContext {
		@Override
		public PacketFlow flow() {
			return PacketFlow.CLIENTBOUND;
		}

		@Override
		public Player player() {
			return null;
		}

		@Override
		public void enqueueWork(Runnable task) {
			delegate.client().execute(task);
		}
	}
}
