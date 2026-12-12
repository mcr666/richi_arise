package mcr.riichi_arise.event;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;

/** 兼容 NeoForge EntityJoinLevelEvent 的最小载荷。 */
public final class EntityJoinLevelEvent {
	private final Entity entity;
	private final Level level;
	private final boolean loadedFromDisk;
	private boolean canceled;

	public EntityJoinLevelEvent(Entity entity, Level level, boolean loadedFromDisk) {
		this.entity = entity;
		this.level = level;
		this.loadedFromDisk = loadedFromDisk;
	}

	public Entity getEntity() {
		return entity;
	}

	public Level getLevel() {
		return level;
	}

	public boolean loadedFromDisk() {
		return loadedFromDisk;
	}

	public void setCanceled(boolean canceled) {
		this.canceled = canceled;
	}

	public boolean isCanceled() {
		return canceled;
	}
}
