package mcr.riichi_arise.mixin;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fabric 无 NeoForge EntityJoinLevelEvent 的取消入口：
 * 这里在服务端实体从磁盘加载完成后丢弃陈旧的牌桌显示实体（牌局状态只存在内存中）。
 */
@Mixin(Entity.class)
public abstract class DisplayEntityCleanupMixin {
	@Inject(method = "load(Lnet/minecraft/nbt/CompoundTag;)V", at = @At("TAIL"), remap = true)
	private void riichiArise$dropStaleDisplayEntities(CompoundTag tag, CallbackInfo ci) {
		Entity self = (Entity) (Object) this;
		if (!self.level().isClientSide() && self.getTags().contains("richi_display"))
			self.discard();
	}
}
