package mcr.riichi_arise;

import mcr.riichi_arise.fabric.Reg;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;

import java.util.ArrayList;
import java.util.List;

/**
 * 麻雀内容物品注册。Fabric 版直接调用 {@link Registry#register}，用 {@link Reg} 保留原 .get() 调用形式。
 * 《雀魂绝艺总纲》（Patchouli）按移植计划本期移除。
 */
public class MahjongItems {
	public static final String NAMESPACE = "riichi_arise";

	public static final List<String> IDS = new ArrayList<>();

	static {
		IDS.add("mahjong_stick_1000");
	}

	public static final Reg<Item> MAHJONG_TILE = register("mahjong_tile",
			new MahjongTileItem(MahjongBlocks.MAHJONG_TILE_BLOCK.get(), new Item.Properties().stacksTo(4)));

	public static final Reg<Item> FENG_PAN = register("fengpan",
			new net.minecraft.world.item.BlockItem(MahjongBlocks.FENG_PAN.get(), new Item.Properties()));

	public static final Reg<Item> FENG_PAN_SMALL = register("fengpan_small",
			new net.minecraft.world.item.BlockItem(MahjongBlocks.FENG_PAN_SMALL.get(), new Item.Properties()));

	public static final List<Reg<Item>> ITEMS = IDS.stream()
			.map(id -> {
				Item.Properties props = new Item.Properties();
				if (id.equals("mahjong_stick_1000"))
					props.food(new net.minecraft.world.food.FoodProperties.Builder()
							.nutrition(6)
							.saturationModifier(1.0f)
							.build());
				return register(id, new Item(props));
			})
			.toList();

	/** 立直棒（1000 点棒，立直宣言用） */
	public static final Reg<Item> STICK_1000 = ITEMS.get(0);

	private static <T extends Item> Reg<T> register(String id, T item) {
		Registry.register(BuiltInRegistries.ITEM, ResourceLocation.fromNamespaceAndPath(NAMESPACE, id), item);
		return new Reg<>(item);
	}
}
