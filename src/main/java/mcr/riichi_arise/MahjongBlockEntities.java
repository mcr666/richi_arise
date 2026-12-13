package mcr.riichi_arise;

import mcr.riichi_arise.block.entity.MahjongTileBlockEntity;
import mcr.riichi_arise.fabric.Reg;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.entity.BlockEntityType;

/** 麻雀内容方块实体注册（Fabric 直接注册）。 */
public class MahjongBlockEntities {
	public static final Reg<BlockEntityType<MahjongTileBlockEntity>> MAHJONG_TILE = register("mahjong_tile",
			new BlockEntityType<>(MahjongTileBlockEntity::new, java.util.Set.of(MahjongBlocks.MAHJONG_TILE_BLOCK.get())));

	private static <T extends BlockEntityType<?>> Reg<T> register(String id, T type) {
		Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, Identifier.fromNamespaceAndPath(MahjongItems.NAMESPACE, id), type);
		return new Reg<>(type);
	}
}
