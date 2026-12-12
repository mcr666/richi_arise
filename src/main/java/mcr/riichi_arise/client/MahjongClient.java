package mcr.riichi_arise.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.client.renderer.item.ItemProperties;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import mcr.riichi_arise.event.Dist;
import mcr.riichi_arise.event.SubscribeEvent;
import mcr.riichi_arise.event.EventBusSubscriber;
import mcr.riichi_arise.event.client.FMLClientSetupEvent;
import mcr.riichi_arise.event.client.ClientTickEvent;

import java.util.HashSet;
import java.util.Set;

import mcr.riichi_arise.RichiConfig;
import mcr.riichi_arise.MahjongParticleTypes;
import mcr.riichi_arise.MahjongItems;
import mcr.riichi_arise.MahjongTileItem;
import mcr.riichi_arise.block.FengPanBlock;

/**
 * 麻雀内容客户端注册：为麻雀牌物品注册 "code" 物品属性，
 * 配合模型 overrides（assets/riichi_arise/models/item/mahjong_tile.json）实现按 NBT 牌面切换模型。
 * 注意：无组件时必须返回 -1（不匹配任何 override，显示背面），不能钳到 0（0 是红五万）。
 * 另：手持风盘时用 astral_burst 粒子绕桌心围圈标记桌位（类原版屏障的标记显示）。
 */
@EventBusSubscriber(Dist.CLIENT)
public class MahjongClient {
	/** 客户端 tick 计数（粒子圈节流用） */
	private static int tickCounter;
	/** 粒子圈扫描半径（格，水平） */
	private static final int SCAN_RADIUS = 10;
	/** 每张桌子的粒子圈点数 */
	private static final int CIRCLE_POINTS = 12;
	/** 粒子圈半径（格） */
	private static final double CIRCLE_RADIUS = 0.5;
	/** 报番语音资源包下载/说明页（进游戏时缺包提示里给出的可点击链接） */
	private static final String FAN_VOICE_PACK_URL = "https://github.com/mcr666/richi_arise/";
	/** 本次进服是否已检查（只在进游戏时提示一次，断开重进重新检查） */
	private static boolean fanPackChecked;
	/** 本次进服第几次尝试检查（资源包可能在客户端登录后仍异步加载） */
	private static int fanPackTries;
	/** 提示前的等待 tick 数与最多尝试次数 */
	private static final int FAN_PACK_CHECK_DELAY = 40;
	private static final int FAN_PACK_CHECK_MAX_TRIES = 10;
	/** 本次进服是否已上报左右键偏好（服务端据此分发左右键交互） */
	private static boolean handSwapSynced;

	@SubscribeEvent
	public static void onClientSetup(FMLClientSetupEvent event) {
		event.enqueueWork(() -> {
			ItemProperties.register(
					MahjongItems.MAHJONG_TILE.get(),
					ResourceLocation.withDefaultNamespace("code"),
					// 1.21.1 的 ClampedItemPropertyFunction 默认 call 会把返回值钳到 0..1；
					// 牌面代码是 0..36 的离散整数，必须覆写 call 绕过钳制，否则所有牌都会退化到 0/1。
					new net.minecraft.client.renderer.item.ClampedItemPropertyFunction() {
						@Override
						public float unclampedCall(net.minecraft.world.item.ItemStack stack,
								net.minecraft.client.multiplayer.ClientLevel level,
								net.minecraft.world.entity.LivingEntity entity, int seed) {
							return MahjongTileItem.getCode(stack);
						}

						@Override
						public float call(net.minecraft.world.item.ItemStack stack,
								net.minecraft.client.multiplayer.ClientLevel level,
								net.minecraft.world.entity.LivingEntity entity, int seed) {
							return unclampedCall(stack, level, entity, seed);
						}
					});
			// 玻璃之间：透明牌标记（模型包装据此只替换侧面/背面贴图，牌面仍用共用模型）
			ItemProperties.register(
					MahjongItems.MAHJONG_TILE.get(),
					ResourceLocation.withDefaultNamespace("glass"),
					(stack, level, entity, seed) -> Boolean.TRUE.equals(
							stack.get(mcr.riichi_arise.MahjongComponents.TILE_GLASS.get())) ? 1f : 0f);
			// 玻璃之间：玻璃牌背标记（隐藏手牌/牌山/飞牌渲染为玻璃质感牌背）
			ItemProperties.register(
					MahjongItems.MAHJONG_TILE.get(),
					ResourceLocation.withDefaultNamespace("glass_back"),
					(stack, level, entity, seed) -> Boolean.TRUE.equals(
							stack.get(mcr.riichi_arise.MahjongComponents.TILE_GLASS_BACK.get())) ? 1f : 0f);
			// 内置 mp3 播放器预热：后台初始化音频子系统并加载 jlayer，消除首次角色语音的播放延迟
			mcr.riichi_arise.voice.VoicePlayer.warmup();
		});
	}

	@SubscribeEvent
	public static void onRegisterGuiLayers(mcr.riichi_arise.event.client.RegisterGuiLayersEvent event) {
		// Tab 玩家列表打开时，屏幕左侧的对局信息叠加层（四家点数排名 / 局目与牌山量 / 场供）
		event.registerAboveAll(net.minecraft.resources.ResourceLocation.fromNamespaceAndPath(
				mcr.riichi_arise.RichiiAriseMod.MODID, "table_overlay"),
				(guiGraphics, partialTick) -> MahjongTableOverlay.render(guiGraphics));
		// 紫水晶之间：屏幕左下角的公开备选牌区（3 格实时更新；参战者/开对局信息旁观者可见）
		event.registerAboveAll(net.minecraft.resources.ResourceLocation.fromNamespaceAndPath(
				mcr.riichi_arise.RichiiAriseMod.MODID, "amethyst_candidates"),
				(guiGraphics, partialTick) -> AmethystCandidateOverlay.render(guiGraphics));
		// 万象修罗中局点数结算：屏幕左侧停靠的叠加层（1s 自动确认）
		event.registerAboveAll(net.minecraft.resources.ResourceLocation.fromNamespaceAndPath(
				mcr.riichi_arise.RichiiAriseMod.MODID, "lazurite_point_delta"),
				(guiGraphics, partialTick) -> MahjongPointDeltaOverlay.render(guiGraphics));
		// 结算界面叠加层（客户端设置「结算界面停靠左侧」开启时）：左侧面板，不打开 GUI、不接管输入
		event.registerAboveAll(net.minecraft.resources.ResourceLocation.fromNamespaceAndPath(
				mcr.riichi_arise.RichiiAriseMod.MODID, "settlement_overlay"),
				(guiGraphics, partialTick) -> MahjongSettlementScreen.renderOverlay(guiGraphics));
	}

	/**
	 * 进游戏时提示：未安装报番语音资源包则发一条可点击的聊天提示（含 GitHub 链接）。
	 * 报番语音完全由资源包提供，缺包时结算只按固定节奏显示役种、没有念白。
	 */
	private static void noticeMissingFanVoicePack(LocalPlayer player) {
		if (mcr.riichi_arise.voice.VoiceCache.hasFanVoicePack())
			return;
		net.minecraft.network.chat.Component link = net.minecraft.network.chat.Component
				.literal(FAN_VOICE_PACK_URL)
				.withStyle(s -> s.withColor(net.minecraft.ChatFormatting.AQUA)
						.withUnderlined(true)
						.withClickEvent(new net.minecraft.network.chat.ClickEvent(
								net.minecraft.network.chat.ClickEvent.Action.OPEN_URL, FAN_VOICE_PACK_URL))
						.withHoverEvent(new net.minecraft.network.chat.HoverEvent(
								net.minecraft.network.chat.HoverEvent.Action.SHOW_TEXT,
								net.minecraft.network.chat.Component.literal("点击打开下载页面"))));
		player.displayClientMessage(
				net.minecraft.network.chat.Component.translatable("message.riichi_arise.fan_voice_missing")
						.append(link),
				false);
	}

	/** 平放麻将牌方块实体渲染器（按牌面代码渲染躺平的麻将牌） */
	@SubscribeEvent
	public static void onRegisterRenderers(mcr.riichi_arise.event.client.EntityRenderersEvent.RegisterRenderers event) {
		event.registerBlockEntityRenderer(mcr.riichi_arise.MahjongBlockEntities.MAHJONG_TILE.get(),
				MahjongTileBlockRenderer::new);
	}

	/** 手持风盘（大/小型）时，扫描附近风盘并在每个桌面中心外围生成 astral_burst 粒子圈 */
	@SubscribeEvent
	public static void onClientTick(ClientTickEvent.Post event) {
		tickCounter++;
		MahjongTableClient.tick(); // 牌桌发牌/倒牌动画调度（逐 tick 驱动）
		MahjongSettlementScreen.tickDeferredOpen(); // 和牌语音播完后再展示结算界面
		MahjongSettlementScreen.tickOverlay();     // 结算界面叠加层：计时/播报/自动确认（不打开 GUI 时）
		MahjongPointDeltaScreen.tickWaiting(); // 点数变化界面"等待其他玩家"省略号动画与确认重发
		MahjongPointDeltaOverlay.tick();       // 万象修罗左侧叠加层：动画计时与 1s 自动确认
		Minecraft minecraft = Minecraft.getInstance();
		LocalPlayer player = minecraft.player;
		ClientLevel level = minecraft.level;
		if (player == null || level == null) {
			fanPackChecked = false; // 离开世界/未进游戏：下次进入时重新检查
			fanPackTries = 0;
			handSwapSynced = false;
			return;
		}
		if (!handSwapSynced) {
			handSwapSynced = true;
			mcr.riichi_arise.network.MahjongSettingsPayloads.sendHandSwap(RichiConfig.SWAP_HAND_BUTTONS.get());
		}
		if (!fanPackChecked) {
			fanPackTries++;
			// 资源包在客户端登录后才异步加载完成：先等一段时间，再连续复查若干 tick，
			// 只有始终找不到报番语音才提示，避免"装了却提示没装"
			if (fanPackTries >= FAN_PACK_CHECK_DELAY && mcr.riichi_arise.voice.VoiceCache.hasFanVoicePack()) {
				fanPackChecked = true; // 已装：静默
			} else if (fanPackTries >= FAN_PACK_CHECK_DELAY + FAN_PACK_CHECK_MAX_TRIES) {
				fanPackChecked = true; // 复查期满仍未找到：提示一次
				minecraft.execute(() -> noticeMissingFanVoicePack(player));
			}
		}
		WinEffectClient.tick(); // 推进和牌特效时间线
		RiichiEffectClient.tick(); // 推进立直特效时间线（支持多人立直叠加）
		// 每 4 tick 刷新一轮粒子圈（粒子本身有寿命，持续补充保持可见）
		if (tickCounter % 4 != 0)
			return;
		boolean holding = player.getMainHandItem().is(MahjongItems.FENG_PAN.get().asItem())
				|| player.getOffhandItem().is(MahjongItems.FENG_PAN.get().asItem())
				|| player.getMainHandItem().is(MahjongItems.FENG_PAN_SMALL.get().asItem())
				|| player.getOffhandItem().is(MahjongItems.FENG_PAN_SMALL.get().asItem());
		if (!holding)
			return;
		BlockPos base = player.blockPosition();
		Set<BlockPos> seenOrigins = new HashSet<>();
		for (BlockPos pos : BlockPos.betweenClosed(
				base.offset(-SCAN_RADIUS, -2, -SCAN_RADIUS), base.offset(SCAN_RADIUS, 2, SCAN_RADIUS))) {
			if (!(level.getBlockState(pos).getBlock() instanceof FengPanBlock))
				continue;
			// 同一张桌子由 4 个方块拼成，按原点去重，只画一圈
			BlockPos origin = FengPanBlock.getOrigin(level.getBlockState(pos), pos);
			if (!seenOrigins.add(origin))
				continue;
			Vec3 center = FengPanBlock.getTableCenter(level.getBlockState(pos), pos);
			for (int i = 0; i < CIRCLE_POINTS; i++) {
				double angle = Math.PI * 2 * i / CIRCLE_POINTS;
				level.addParticle(MahjongParticleTypes.ASTRAL_BURST.get(),
						center.x + Math.cos(angle) * CIRCLE_RADIUS,
						center.y,
						center.z + Math.sin(angle) * CIRCLE_RADIUS,
						0, 0, 0);
			}
		}
	}
}
