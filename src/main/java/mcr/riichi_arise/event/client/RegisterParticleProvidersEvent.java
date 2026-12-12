package mcr.riichi_arise.event.client;

import net.fabricmc.fabric.api.client.particle.v1.ParticleFactoryRegistry;
import net.minecraft.client.particle.ParticleProvider;
import net.minecraft.client.particle.SpriteSet;
import net.minecraft.core.particles.ParticleType;

import java.util.function.Function;

/** 兼容 NeoForge RegisterParticleProvidersEvent：转发到 Fabric ParticleFactoryRegistry。 */
public final class RegisterParticleProvidersEvent {
	public <T extends ParticleType<?>> void registerSpriteSet(
			ParticleType<T> type, Function<SpriteSet, ParticleProvider<T>> factory) {
		ParticleFactoryRegistry.getInstance().register(type,
				spriteProvider -> factory.apply((SpriteSet) spriteProvider));
	}
}
