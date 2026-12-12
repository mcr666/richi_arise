package mcr.riichi_arise.event;

import net.minecraft.server.MinecraftServer;

/** 兼容 NeoForge ServerTickEvent.Post 的最小载荷。 */
public class ServerTickEvent {
	public static final class Post extends ServerTickEvent {
		private final MinecraftServer server;

		public Post(MinecraftServer server) {
			this.server = server;
		}

		public MinecraftServer getServer() {
			return server;
		}
	}
}
