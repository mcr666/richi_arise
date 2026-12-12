package mcr.riichi_arise.event;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

/** 兼容 NeoForge PlayerInteractEvent.EntityInteract 的最小载荷。 */
public class PlayerInteractEvent {
	public static final class EntityInteract extends PlayerInteractEvent {
		private final Level level;
		private final Entity target;
		private final Player player;
		private boolean canceled;

		public EntityInteract(Level level, Player player, Entity target) {
			this.level = level;
			this.player = player;
			this.target = target;
		}

		public Level getLevel() {
			return level;
		}

		public Entity getTarget() {
			return target;
		}

		public Player getEntity() {
			return player;
		}

		public void setCanceled(boolean canceled) {
			this.canceled = canceled;
		}

		public boolean isCanceled() {
			return canceled;
		}
	}
}
