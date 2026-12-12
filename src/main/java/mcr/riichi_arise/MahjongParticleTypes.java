package mcr.riichi_arise;

import mcr.riichi_arise.fabric.Reg;
import net.minecraft.core.Registry;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;

/** 麻雀内容粒子类型注册（Fabric 直接注册）。 */
public class MahjongParticleTypes {
	public static final Reg<mcr.riichi_arise.fabric.RiichiParticleType> ASTRAL_BURST = register("astral_burst", new mcr.riichi_arise.fabric.RiichiParticleType(false));
	public static final Reg<mcr.riichi_arise.fabric.RiichiParticleType> FENG_PAN_EDGE = register("fengpan_edge", new mcr.riichi_arise.fabric.RiichiParticleType(false));
	public static final Reg<mcr.riichi_arise.fabric.RiichiParticleType> RIICHI_BURST = register("riichi_burst", new mcr.riichi_arise.fabric.RiichiParticleType(false));

	private static <T extends ParticleType<?>> Reg<T> register(String id, T type) {
		Registry.register(BuiltInRegistries.PARTICLE_TYPE, ResourceLocation.fromNamespaceAndPath(MahjongItems.NAMESPACE, id), type);
		return new Reg<>(type);
	}
}
