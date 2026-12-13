package mcr.riichi_arise.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import mcr.riichi_arise.client.WorldPanelSubmit;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 每帧世界提交阶段挂入：结算/点数面板的「牌桌上空固定立牌」在世界渲染里提交
 * （与方块实体同一阶段、同一 SubmitNodeCollector，坐标约定一致）。
 * 26.4 移除了 WorldRenderEvents，submit-node 阶段用此 Mixin 等价接入。
 */
@Mixin(LevelRenderer.class)
public class LevelRendererMixin {
	@Inject(method = "submitBlockEntities", at = @At("RETURN"))
	private void riichi_arise$submitWorldPanels(PoseStack pose, LevelRenderState state,
			SubmitNodeCollector collector, CallbackInfo ci) {
		WorldPanelSubmit.submit(pose, state, collector);
	}
}
