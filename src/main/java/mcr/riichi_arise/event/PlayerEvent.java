package mcr.riichi_arise.event;

import net.minecraft.world.entity.player.Player;

/** 兼容 NeoForge PlayerEvent 的两个生命周期事件。 */
public class PlayerEvent {
	public static class PlayerLoggedOutEvent extends PlayerEvent {
		private final Player entity;

		public PlayerLoggedOutEvent(Player entity) {
			this.entity = entity;
		}

		public Player getEntity() {
			return entity;
		}
	}

	public static final class PlayerChangedDimensionEvent extends PlayerLoggedOutEvent {
		public PlayerChangedDimensionEvent(Player entity) {
			super(entity);
		}
	}
}
