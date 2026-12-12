package mcr.riichi_arise.mixin;

import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 牌局实体（richi_display 标签）不持久化：牌局状态只在内存，
 * 若写入存档，服务器重启后陈旧实体会与状态脱节。
 *
 * <p>源项目用 NeoForge EntityJoinLevelEvent 取消「从磁盘加载」的实体实现同一目的；
 * Fabric 无该事件，且按 NBT 加载时机（Entity.load）区分不了磁盘读取与对局中新生成
 * （EntityType.loadEntityRecursive 同样走 Entity.load），会误杀手牌交互代理。
 * 这里改为直接过滤持久化：原版保存/卸载路径会查询 Entity.shouldBeSaved()，
 * 对带标签的服务端实体返回 false，即可同时做到「不写入存档」与「区块卸载即丢弃」。</p>
 */
@Mixin(Entity.class)
public abstract class GameEntityNoPersistMixin {
	@Inject(method = "shouldBeSaved()Z", at = @At("HEAD"), cancellable = true, remap = true)
	private void riichiArise$skipPersistingGameEntities(CallbackInfoReturnable<Boolean> cir) {
		Entity self = (Entity) (Object) this;
		if (!self.level().isClientSide() && self.entityTags().contains("richi_display"))
			cir.setReturnValue(false);
	}
}
