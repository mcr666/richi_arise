package mcr.riichi_arise.event;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;

/** 兼容 NeoForge RegisterCommandsEvent 的最小载荷。 */
public final class RegisterCommandsEvent {
	private final CommandDispatcher<CommandSourceStack> dispatcher;

	public RegisterCommandsEvent(CommandDispatcher<CommandSourceStack> dispatcher) {
		this.dispatcher = dispatcher;
	}

	public CommandDispatcher<CommandSourceStack> getDispatcher() {
		return dispatcher;
	}
}
