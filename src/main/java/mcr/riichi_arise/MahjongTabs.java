package mcr.riichi_arise;

import mcr.riichi_arise.fabric.Reg;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;

/** 麻雀内容创造模式标签页（Fabric 直接注册）。 */
public class MahjongTabs {
	public static final Reg<CreativeModeTab> MAHJONG = register("mahjong", CreativeModeTab.builder(CreativeModeTab.Row.TOP, 0)
			.title(Component.translatable("item_group.riichi_arise.mahjong"))
			.icon(() -> new ItemStack(MahjongItems.FENG_PAN.get()))
			.displayItems((parameters, tabData) -> {
				tabData.accept(MahjongItems.FENG_PAN.get());
				tabData.accept(MahjongItems.FENG_PAN_SMALL.get());
				// TODO(Fabric)：Patchouli 手册本期移除，原由 book.json creative_tab 自动加入
				tabData.accept(MahjongTileItem.create(-1));
				tabData.accept(MahjongItems.ITEMS.get(0).get());
			})
			.build());

	private static <T extends CreativeModeTab> Reg<T> register(String id, T tab) {
		Registry.register(BuiltInRegistries.CREATIVE_MODE_TAB,
				ResourceLocation.fromNamespaceAndPath(MahjongItems.NAMESPACE, id), tab);
		return new Reg<>(tab);
	}
}
