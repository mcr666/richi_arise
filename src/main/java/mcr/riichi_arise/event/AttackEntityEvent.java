package mcr.riichi_arise.event;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;

/** 兼容 NeoForge AttackEntityEvent 的最小载荷。 */
public final class AttackEntityEvent {
	private final Player player;
	private final Entity target;
	private boolean canceled;

	public AttackEntityEvent(Player player, Entity target) {
		this.player = player;
		this.target = target;
	}

	public Player getEntity() {
		return player;
	}

	public Entity getTarget() {
		return target;
	}

	public void setCanceled(boolean canceled) {
		this.canceled = canceled;
	}

	public boolean isCanceled() {
		return canceled;
	}
}
