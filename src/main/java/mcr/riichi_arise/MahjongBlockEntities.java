package mcr.riichi_arise;

import mcr.riichi_arise.block.entity.MahjongTileBlockEntity;
import mcr.riichi_arise.fabric.Reg;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.entity.BlockEntityType;

/** 麻雀内容方块实体注册（Fabric 直接注册）。 */
public class MahjongBlockEntities {
	public static final Reg<BlockEntityType<MahjongTileBlockEntity>> MAHJONG_TILE = register("mahjong_tile",
			BlockEntityType.Builder.of(MahjongTileBlockEntity::new, MahjongBlocks.MAHJONG_TILE_BLOCK.get()).build(null));

	private static <T extends BlockEntityType<?>> Reg<T> register(String id, T type) {
		Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, ResourceLocation.fromNamespaceAndPath(MahjongItems.NAMESPACE, id), type);
		return new Reg<>(type);
	}
}
