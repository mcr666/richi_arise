package mcr.riichi_arise.event.client;

import net.minecraft.client.core.registries.BuiltInClientRegistries;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;

/**
 * 兼容 源项目加载器 EntityRenderersEvent.RegisterRenderers 的 BER 注册入口。
 *
 * <p>26.4：FAPI 不再提供 {@code BlockEntityRendererRegistry}，客户端方块实体渲染器改为
 * 内建注册表 {@link BuiltInClientRegistries#BLOCK_ENTITY_RENDERER}（provider 表），
 * 由 {@code BlockEntityRenderers.bootstrap} 消费。这里直接向该注册表写入，
 * 键沿用方块实体类型的注册名。</p>
 */
public class EntityRenderersEvent {
	public static final class RegisterRenderers extends EntityRenderersEvent {
		public <E extends BlockEntity, S extends BlockEntityRenderState> void registerBlockEntityRenderer(
				BlockEntityType<E> type, BlockEntityRendererProvider<E, S> provider) {
			Registry.register(BuiltInClientRegistries.BLOCK_ENTITY_RENDERER,
					BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type), provider);
		}
	}
}
