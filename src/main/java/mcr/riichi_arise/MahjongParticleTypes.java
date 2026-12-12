package mcr.riichi_arise;

import mcr.riichi_arise.fabric.Reg;
import net.minecraft.core.Registry;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;

/** 麻雀内容粒子类型注册（Fabric 直接注册）。 */
public class MahjongParticleTypes {
	public static final Reg<SimpleParticleType> ASTRAL_BURST = register("astral_burst", new SimpleParticleType(false));
	public static final Reg<SimpleParticleType> FENG_PAN_EDGE = register("fengpan_edge", new SimpleParticleType(false));
	public static final Reg<SimpleParticleType> RIICHI_BURST = register("riichi_burst", new SimpleParticleType(false));

	private static <T extends ParticleType<?>> Reg<T> register(String id, T type) {
		Registry.register(Registries.PARTICLE_TYPE, ResourceLocation.fromNamespaceAndPath(MahjongItems.NAMESPACE, id), type);
		return new Reg<>(type);
	}
}
