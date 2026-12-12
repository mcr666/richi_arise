package mcr.riichi_arise.event.client;

import net.fabricmc.fabric.api.resource.IdentifiableResourceReloadListener;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceType;

/** 兼容 NeoForge RegisterClientReloadListenersEvent：转发到 Fabric ResourceManagerHelper。 */
public final class RegisterClientReloadListenersEvent {
	public void registerReloadListener(PreparableReloadListener listener) {
		if (listener instanceof IdentifiableResourceReloadListener identifiable)
			ResourceManagerHelper.get(ResourceType.CLIENT_RESOURCES).registerReloadListener(identifiable);
		else
			throw new IllegalArgumentException("Fabric requires IdentifiableResourceReloadListener: " + listener.getClass());
	}
}
