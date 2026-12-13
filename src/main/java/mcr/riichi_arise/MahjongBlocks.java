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
	public static final Reg<Block> MAHJONG_TILE_BLOCK = register("mahjong_tile", new MahjongTileBlock(
			Block.Properties.of()
					.strength(2.0f)
					.sound(net.minecraft.world.level.block.sounds.BlockSoundSets.WOOD)
					.pushReaction(net.minecraft.world.level.material.PushReaction.POPPED)
					.noOcclusion()));

	public static final Reg<Block> FENG_PAN = register("fengpan", new FengPanBlock(
			Block.Properties.of()
					.strength(3.0f)
					.sound(net.minecraft.world.level.block.sounds.BlockSoundSets.GLASS)
					.pushReaction(net.minecraft.world.level.material.PushReaction.IMMOVEABLE)
					.noOcclusion()));

	public static final Reg<Block> FENG_PAN_SMALL = register("fengpan_small", new FengPanSmallBlock(
			Block.Properties.of()
					.strength(3.0f)
					.sound(net.minecraft.world.level.block.sounds.BlockSoundSets.GLASS)
					.pushReaction(net.minecraft.world.level.material.PushReaction.IMMOVEABLE)
					.noOcclusion()));

	private static <T extends Block> Reg<T> register(String id, T block) {
		Registry.register(BuiltInRegistries.BLOCK, Identifier.fromNamespaceAndPath(MahjongItems.NAMESPACE, id), block);
		return new Reg<>(block);
	}
}
