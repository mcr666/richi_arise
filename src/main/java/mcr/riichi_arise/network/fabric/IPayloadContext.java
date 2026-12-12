package mcr.riichi_arise.network.fabric;

import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.world.entity.player.Player;

/**
 * 与 NeoForge IPayloadContext 对齐的最小接口，由 Fabric 网络回调适配实现。
 * 目的：12 个 payload 的 handler 代码可以原样保留（包括 packet flow 判断和 enqueueWork）。
 */
public interface IPayloadContext {
	PacketFlow flow();

	/** 仅服务端（SERVERBOUND）有值；客户端侧返回 null，避免专用服务端加载客户端类。 */
	Player player();

	void enqueueWork(Runnable task);
}
