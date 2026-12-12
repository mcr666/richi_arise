package mcr.riichi_arise.event;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.entity.BlockEntity;

/** 兼容 NeoForge BlockEvent.BreakEvent 的最小载荷（Fabric 侧由 BEFORE 回调构造）。 */
public class BlockEvent {
	public static final class BreakEvent extends BlockEvent {
		private final BlockState state;
		private final BlockPos pos;
		private final Player player;
		private final BlockEntity blockEntity;
		private boolean canceled;

		public BreakEvent(BlockState state, BlockPos pos, Player player, BlockEntity blockEntity) {
			this.state = state;
			this.pos = pos;
			this.player = player;
			this.blockEntity = blockEntity;
		}

		public BlockState getState() {
			return state;
		}

		public BlockPos getPos() {
			return pos;
		}

		public Player getPlayer() {
			return player;
		}

		public BlockEntity getBlockEntity() {
			return blockEntity;
		}

		public void setCanceled(boolean canceled) {
			this.canceled = canceled;
		}

		public boolean isCanceled() {
			return canceled;
		}
	}
}
