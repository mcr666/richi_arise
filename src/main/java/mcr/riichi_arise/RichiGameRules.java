package mcr.riichi_arise;

import net.fabricmc.fabric.api.gamerule.v1.GameRuleFactory;
import net.fabricmc.fabric.api.gamerule.v1.GameRuleRegistry;
import net.minecraft.world.level.GameRules;

/**
 * 麻雀模块自定义游戏规则（Fabric 使用 GameRuleRegistry）。
 * autoOpenNetPort：启用后服务端启动会自动开启内网接入端口（默认关）。
 */
public final class RichiGameRules {
	private RichiGameRules() {
	}

	public static final GameRules.Key<GameRules.BooleanValue> AUTO_OPEN_NET_PORT = GameRuleRegistry.register(
			"autoOpenNetPort", GameRules.Category.MISC, GameRuleFactory.createBooleanRule(false));
}
