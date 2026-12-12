package mcr.riichi_arise;

import com.mojang.brigadier.CommandDispatcher;
import mcr.riichi_arise.event.AttackEntityEvent;
import mcr.riichi_arise.event.BlockEvent;
import mcr.riichi_arise.event.PlayerEvent;
import mcr.riichi_arise.event.PlayerInteractEvent;
import mcr.riichi_arise.event.RegisterCommandsEvent;
import mcr.riichi_arise.event.ServerStoppingEvent;
import mcr.riichi_arise.event.ServerTickEvent;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.world.InteractionResult;

/** 把源项目的服务端事件处理器挂到 Fabric 事件总线上（处理器代码保持原样）。 */
public final class FabricEventBridge {
	private static final RichiiAriseMod MOD = new RichiiAriseMod();

	private FabricEventBridge() {
	}

	public static void register() {
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			ServerTickEvent.Post event = new ServerTickEvent.Post(server);
			MOD.tick(event);
			MahjongTicker.onServerTick(event);
		});

		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				MahjongCommands.onRegisterCommands(new RegisterCommandsEvent(dispatcher)));

		ServerLifecycleEvents.SERVER_STOPPING.register(
				server -> MahjongTicker.onServerStopping(new ServerStoppingEvent()));

		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			PlayerEvent.PlayerLoggedOutEvent event = new PlayerEvent.PlayerLoggedOutEvent(handler.player);
			MahjongTicker.onPlayerLogout(event);
			MahjongTicker.onPlayerLoggedOut(event);
		});

		ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register((player, origin, destination) ->
				MahjongTicker.onPlayerChangedDimension(new PlayerEvent.PlayerChangedDimensionEvent(player)));

		PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, blockEntity) -> {
			BlockEvent.BreakEvent event = new BlockEvent.BreakEvent(state, pos, player, blockEntity);
			MahjongTicker.onBreakBlock(event);
			return !event.isCanceled();
		});

		UseEntityCallback.EVENT.register((player, level, hand, target, hitResult) -> {
			// 客户端不处理：实体标签（getTags）不向客户端同步，无法在客户端识别牌手代理；
			// 且返回消费型结果会让 Fabric 客户端跳过原版发包，反而断开交互链路。
			if (level.isClientSide())
				return InteractionResult.PASS;
			if (!(target instanceof net.minecraft.world.entity.Interaction interaction)
					|| !interaction.entityTags().contains("richi_hand"))
				return InteractionResult.PASS;
			// 客户端 interactAt 不消费时原版会回落重发一个无位置的 INTERACT 包；
			// 只处理带命中位置的 INTERACT_AT 包，否则一次右键会被触发两次（选中→立即打出）。
			if (hitResult == null)
				return InteractionResult.PASS;
			PlayerInteractEvent.EntityInteract event =
					new PlayerInteractEvent.EntityInteract(level, player, target);
			MahjongTicker.onEntityInteract(event);
			return event.isCanceled() ? InteractionResult.SUCCESS : InteractionResult.PASS;
		});

		AttackEntityCallback.EVENT.register((player, level, hand, target, hitResult) -> {
			AttackEntityEvent event = new AttackEntityEvent(player, target);
			MahjongTicker.onAttackEntity(event);
			return event.isCanceled() ? InteractionResult.SUCCESS : InteractionResult.PASS;
		});

		// 实体从磁盘加载的清理逻辑见 DisplayEntityCleanupMixin（Fabric 无 EntityJoinLevelEvent 等价取消事件）
	}
}
