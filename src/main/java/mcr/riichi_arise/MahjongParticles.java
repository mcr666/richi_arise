package mcr.riichi_arise;

import mcr.riichi_arise.event.client.RegisterParticleProvidersEvent;
import mcr.riichi_arise.event.EventBusSubscriber;
import mcr.riichi_arise.event.SubscribeEvent;
import mcr.riichi_arise.event.Dist;

import mcr.riichi_arise.client.particle.AstralBurstParticle;
import mcr.riichi_arise.client.particle.FengPanEdgeParticle;
import mcr.riichi_arise.client.particle.RiichiBurstParticle;

/**
 * 麻雀内容粒子提供者注册（客户端）。
 */
@EventBusSubscriber(Dist.CLIENT)
public class MahjongParticles {
	@SubscribeEvent
	public static void registerParticles(RegisterParticleProvidersEvent event) {
		event.registerSpriteSet(MahjongParticleTypes.ASTRAL_BURST.get(), AstralBurstParticle::provider);
		event.registerSpriteSet(MahjongParticleTypes.FENG_PAN_EDGE.get(), FengPanEdgeParticle::provider);
		event.registerSpriteSet(MahjongParticleTypes.RIICHI_BURST.get(), RiichiBurstParticle::provider);
	}
}
