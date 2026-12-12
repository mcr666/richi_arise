package mcr.riichi_arise.event.client;

/** 兼容 NeoForge ClientTickEvent.Pre/Post 的空载荷。 */
public class ClientTickEvent {
	public static final class Pre extends ClientTickEvent {
	}

	public static final class Post extends ClientTickEvent {
	}
}
