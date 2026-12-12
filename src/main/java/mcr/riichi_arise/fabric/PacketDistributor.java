package mcr.riichi_arise.fabric;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/**
 * NeoForge PacketDistributor 的最小 Fabric 等价层。
 * 目的：十余处发包调用点无需逐个改写，语义与源项目一致（服务端按玩家发、客户端发服务端）。
 */
public final class PacketDistributor {
	private PacketDistributor() {
	}

	public static void sendToPlayer(ServerPlayer player, CustomPacketPayload payload) {
		ServerPlayNetworking.send(player, payload);
	}

	public static void sendToServer(CustomPacketPayload payload) {
		ClientPlayNetworking.send(payload);
	}

	/** 与 NeoForge sendToPlayersNear 对齐：半径内（可排除一个实体）的所有玩家 */
	public static void sendToPlayersNear(ServerLevel level, Entity excluded,
			double x, double y, double z, double radius, CustomPacketPayload payload) {
		double squared = radius * radius;
		for (ServerPlayer player : level.players()) {
			if (player != excluded && player.distanceToSqr(x, y, z) <= squared)
				sendToPlayer(player, payload);
		}
	}
}
