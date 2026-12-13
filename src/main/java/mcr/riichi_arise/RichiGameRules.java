package mcr.riichi_arise;

import net.fabricmc.fabric.api.gamerule.v1.GameRuleBuilder;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.gamerules.GameRuleCategory;

/**
 * 麻雀模块自定义游戏规则（26.4：FAPI GameRuleBuilder + 原版 GameRule<T>）。
 * autoOpenNetPort：启用后服务端启动会自动开启内网接入端口（默认关）。
 */
public final class RichiGameRules {
	private RichiGameRules() {
	}

	public static final GameRule<Boolean> AUTO_OPEN_NET_PORT = GameRuleBuilder.forBoolean(false)
			.category(GameRuleCategory.MISC)
			.buildAndRegister(Identifier.fromNamespaceAndPath(RichiiAriseMod.MODID, "auto_open_net_port"));
}
