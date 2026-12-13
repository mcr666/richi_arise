package mcr.riichi_arise.event.client;

import net.fabricmc.fabric.api.client.particle.v1.ParticleProviderRegistry;
import net.minecraft.client.particle.ParticleProvider;
import net.minecraft.client.particle.SpriteSet;
import net.minecraft.core.particles.ParticleType;

import java.util.function.Function;

/** 兼容 源项目加载器 RegisterParticleProvidersEvent：转发到 Fabric ParticleFactoryRegistry。 */
public final class RegisterParticleProvidersEvent {
	@SuppressWarnings({"unchecked", "rawtypes"})
	public void registerSpriteSet(ParticleType<?> type, Function<SpriteSet, ? extends ParticleProvider<?>> factory) {
		ParticleProviderRegistry.getInstance().register((ParticleType) type,
				(ParticleProviderRegistry.PendingParticleProvider) spriteSet -> (ParticleProvider) factory
						.apply((SpriteSet) spriteSet));
	}
}
