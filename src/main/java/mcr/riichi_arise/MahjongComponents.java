package mcr.riichi_arise;

import com.mojang.serialization.Codec;
import mcr.riichi_arise.fabric.Reg;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.resources.ResourceLocation;

/** 麻雀内容数据组件（Fabric 直接注册，保留原 .get() 调用形式）。 */
public class MahjongComponents {
	/** 牌面代码：0m..9m=0..9，0p..9p=10..19，0s..9s=20..29，1z..7z=30..36；无组件视为未知牌 */
	public static final Reg<DataComponentType<Integer>> TILE_CODE = register("mahjong_tile_code",
			DataComponentType.<Integer>builder().persistent(Codec.INT).networkSynchronized(ByteBufCodecs.VAR_INT).build());

	/** 透明牌（玻璃之间） */
	public static final Reg<DataComponentType<Boolean>> TILE_GLASS = register("mahjong_tile_glass",
			DataComponentType.<Boolean>builder().persistent(Codec.BOOL).networkSynchronized(ByteBufCodecs.BOOL).build());

	/** 玻璃牌背（玻璃之间） */
	public static final Reg<DataComponentType<Boolean>> TILE_GLASS_BACK = register("mahjong_tile_glass_back",
			DataComponentType.<Boolean>builder().persistent(Codec.BOOL).networkSynchronized(ByteBufCodecs.BOOL).build());

	private static <T> Reg<DataComponentType<T>> register(String id, DataComponentType<T> type) {
		Registry.register(BuiltInRegistries.DATA_COMPONENT_TYPE,
				ResourceLocation.fromNamespaceAndPath(MahjongItems.NAMESPACE, id), type);
		return new Reg<>(type);
	}
}
