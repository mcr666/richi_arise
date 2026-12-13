package mcr.riichi_arise;

import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.ValidationContext;
import net.minecraft.world.level.storage.loot.functions.LootItemConditionalFunction;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;

import java.util.Optional;

/**
 * 麻雀战利品支持：随机牌面 loot function。
 * 26.4 起 LootItemFunctionType 已移除，注册表直接收 MapCodec（BuiltInRegistries.LOOT_FUNCTION_TYPE）。
 */
public final class MahjongLoot {
	private MahjongLoot() {
	}

	public static void init() {
		Registry.register(BuiltInRegistries.LOOT_FUNCTION_TYPE,
				Identifier.fromNamespaceAndPath(MahjongItems.NAMESPACE, "set_mahjong_tile_code"),
				SetMahjongTileCode.CODEC);
	}

	public static final class SetMahjongTileCode extends LootItemConditionalFunction {
		public static final MapCodec<SetMahjongTileCode> CODEC = RecordCodecBuilder
				.mapCodec(i -> commonFields(i).apply(i, SetMahjongTileCode::new));

		private SetMahjongTileCode(Optional<Holder<LootItemCondition>> conditions) {
			super(conditions);
		}

		@Override
		public MapCodec<? extends LootItemConditionalFunction> codec() {
			return CODEC;
		}

		@Override
		protected void validateCustom(ValidationContext ctx) {
		}

		@Override
		protected ItemStack run(ItemStack stack, LootContext ctx) {
			// 走 create() 而非直接写组件：create 会同步 custom_model_data，模型分发才能生效
			int code = ctx.getRandom().nextInt(37);
			ItemStack tile = mcr.riichi_arise.MahjongTileItem.create(code);
			tile.setCount(stack.getCount());
			return tile;
		}
	}
}
