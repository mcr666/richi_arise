package mcr.riichi_arise.client.particle;

import mcr.riichi_arise.event.OnlyIn;
import mcr.riichi_arise.event.Dist;

import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.particle.SpriteSet;
import net.minecraft.client.particle.ParticleProvider;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.multiplayer.ClientLevel;

/**
 * 风盘边缘标记粒子：完全静止（无速度/重力/自转，尺寸不变），
 * 短生命周期内轻微淡出。贴图复用星幻冲击（astral_burst）粒子纹理。
 */
@OnlyIn(Dist.CLIENT)
public class FengPanEdgeParticle extends SingleQuadParticle {
	public static FengPanEdgeParticleProvider provider(SpriteSet spriteSet) {
		return new FengPanEdgeParticleProvider(spriteSet);
	}

	public static class FengPanEdgeParticleProvider implements ParticleProvider<SimpleParticleType> {
		private final SpriteSet spriteSet;

		public FengPanEdgeParticleProvider(SpriteSet spriteSet) {
			this.spriteSet = spriteSet;
		}

		public Particle createParticle(SimpleParticleType typeIn, ClientLevel worldIn, double x, double y, double z, double xSpeed, double ySpeed, double zSpeed, net.minecraft.util.RandomSource random) {
			return new FengPanEdgeParticle(worldIn, x, y, z, this.spriteSet.get(random));
		}
	}

	protected FengPanEdgeParticle(ClientLevel world, double x, double y, double z, net.minecraft.client.renderer.texture.TextureAtlasSprite sprite) {
		super(world, x, y, z, sprite);
		this.setSize(0.1f, 0.1f);
		this.quadSize = 0.35f;
		this.lifetime = 14; // 0.7s（与服务端 0.5s 一轮的刷新节奏衔接）
		this.gravity = 0.0f;
		this.hasPhysics = false;
		this.xd = 0;
		this.yd = 0;
		this.zd = 0;
	}

	@Override
	protected net.minecraft.client.particle.SingleQuadParticle.Layer getLayer() {
		return net.minecraft.client.particle.SingleQuadParticle.Layer.bySprite(this.sprite);
	}

	@Override
	public void tick() {
		super.tick();
		// 末段轻微淡出（quadSize 缩小模拟），本体不动
		this.quadSize = 0.35f * (1.0f - (float) this.age / (float) this.lifetime * 0.4f);
	}
}
