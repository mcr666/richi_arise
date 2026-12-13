package mcr.riichi_arise;

import mcr.riichi_arise.block.FengPanBlock;
import mcr.riichi_arise.block.FengPanSmallBlock;
import mcr.riichi_arise.block.MahjongTileBlock;
import mcr.riichi_arise.fabric.Reg;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;

/** 麻雀内容方块注册（Fabric 直接注册）。 */
public class MahjongBlocks {
	/** 26.4：BlockBehaviour.Properties 必须携带自身 ResourceKey（掉落表/描述键由 id 派生），否则构造即抛 NPE */
	public static final net.minecraft.resources.ResourceKey<Block> MAHJONG_TILE_KEY = blockKey("mahjong_tile");
	public static final net.minecraft.resources.ResourceKey<Block> FENG_PAN_KEY = blockKey("fengpan");
	public static final net.minecraft.resources.ResourceKey<Block> FENG_PAN_SMALL_KEY = blockKey("fengpan_small");

	private static net.minecraft.resources.ResourceKey<Block> blockKey(String id) {
		return net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.BLOCK,
				Identifier.fromNamespaceAndPath(MahjongItems.NAMESPACE, id));
	}

	public static final Reg<Block> MAHJONG_TILE_BLOCK = register("mahjong_tile", new MahjongTileBlock(
			Block.Properties.of()
					.setId(MAHJONG_TILE_KEY)
					.strength(2.0f)
					.sound(net.minecraft.world.level.block.sounds.BlockSoundSets.WOOD)
					.pushReaction(net.minecraft.world.level.material.PushReaction.POPPED)
					.noOcclusion()));

	public static final Reg<Block> FENG_PAN = register("fengpan", new FengPanBlock(
			Block.Properties.of()
					.setId(FENG_PAN_KEY)
					.strength(3.0f)
					.sound(net.minecraft.world.level.block.sounds.BlockSoundSets.GLASS)
					.pushReaction(net.minecraft.world.level.material.PushReaction.IMMOVEABLE)
					.noOcclusion()));

	public static final Reg<Block> FENG_PAN_SMALL = register("fengpan_small", new FengPanSmallBlock(
			Block.Properties.of()
					.setId(FENG_PAN_SMALL_KEY)
					.strength(3.0f)
					.sound(net.minecraft.world.level.block.sounds.BlockSoundSets.GLASS)
					.pushReaction(net.minecraft.world.level.material.PushReaction.IMMOVEABLE)
					.noOcclusion()));

	private static <T extends Block> Reg<T> register(String id, T block) {
		Registry.register(BuiltInRegistries.BLOCK, Identifier.fromNamespaceAndPath(MahjongItems.NAMESPACE, id), block);
		return new Reg<>(block);
	}
}
