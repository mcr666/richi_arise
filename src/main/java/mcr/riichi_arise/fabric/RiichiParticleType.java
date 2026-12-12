package mcr.riichi_arise.fabric;

import net.minecraft.core.particles.SimpleParticleType;

/** 1.21.1 的 SimpleParticleType 构造器为 protected，这里开一个公开子类供注册使用。 */
public final class RiichiParticleType extends SimpleParticleType {
	public RiichiParticleType(boolean alwaysShow) {
		super(alwaysShow);
	}
}
