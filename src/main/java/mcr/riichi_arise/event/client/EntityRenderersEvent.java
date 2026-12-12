package mcr.riichi_arise.event.client;

import net.fabricmc.fabric.api.client.rendering.v1.BlockEntityRendererRegistry;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;

/** 兼容 NeoForge EntityRenderersEvent.RegisterRenderers 的 BER 注册入口。 */
public class EntityRenderersEvent {
	public static final class RegisterRenderers extends EntityRenderersEvent {
		public <E extends BlockEntity> void registerBlockEntityRenderer(
				BlockEntityType<E> type, BlockEntityRendererProvider<? super E> provider) {
			BlockEntityRendererRegistry.register(type, provider);
		}
	}
}
