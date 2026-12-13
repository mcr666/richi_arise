package mcr.riichi_arise.mixin;

import net.minecraft.network.chat.Component;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 暴露 TextDisplay 的文本数据通道：26.4 起 {@code readAdditionalSaveData} 只在
 * ServerLevel 解析 text（客户端 NBT 生成的 text_display 一律 setText(empty)），
 * 客户端本地生成的文本实体必须手工写数据 + 触发 {@code onSyncedDataUpdated}
 * 才能刷新渲染状态（{@link Display}#tick 仅在该标志置位时重建渲染子状态）。
 */
@Mixin(Display.TextDisplay.class)
public interface TextDisplayAccessor {
	@Accessor("DATA_TEXT_ID")
	static EntityDataAccessor<Component> riichiArise$textData() {
		throw new AssertionError();
	}
}
