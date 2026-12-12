package mcr.riichi_arise;

import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import mcr.riichi_arise.fabric.Reg;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.functions.LootItemConditionalFunction;
import net.minecraft.world.level.storage.loot.functions.LootItemFunctionType;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;

import java.util.List;

/** 麻雀战利品支持：随机牌面 loot function（Fabric 直接注册）。 */
public final class MahjongLoot {
	public static final Reg<LootItemFunctionType<SetMahjongTileCode>> SET_TILE_CODE = register("set_mahjong_tile_code",
			new LootItemFunctionType<>(SetMahjongTileCode.CODEC));

	private MahjongLoot() {
	}

	public static final class SetMahjongTileCode extends LootItemConditionalFunction {
		public static final MapCodec<SetMahjongTileCode> CODEC = RecordCodecBuilder
				.mapCodec(i -> commonFields(i).apply(i, SetMahjongTileCode::new));

		private SetMahjongTileCode(List<LootItemCondition> conditions) {
			super(conditions);
		}

		@Override
		public LootItemFunctionType<SetMahjongTileCode> getType() {
			return SET_TILE_CODE.get();
		}

		@Override
		public ItemStack run(ItemStack stack, LootContext ctx) {
			stack.set(MahjongComponents.TILE_CODE.get(), ctx.getRandom().nextInt(37));
			return stack;
		}
	}

	private static <T extends LootItemFunctionType<?>> Reg<T> register(String id, T type) {
		Registry.register(BuiltInRegistries.LOOT_FUNCTION_TYPE,
				ResourceLocation.fromNamespaceAndPath(MahjongItems.NAMESPACE, id), type);
		return new Reg<>(type);
	}
}
