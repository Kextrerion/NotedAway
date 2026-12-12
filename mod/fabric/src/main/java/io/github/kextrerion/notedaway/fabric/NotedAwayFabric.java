package io.github.kextrerion.notedaway.fabric;

import io.github.kextrerion.notedaway.NotedAway;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;

/** Fabric entry point: hooks the shared mod into Fabric's key, HUD and tick events. */
public final class NotedAwayFabric implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		String version = FabricLoader.getInstance().getModContainer(NotedAway.MOD_ID)
			.map(mod -> mod.getMetadata().getVersion().getFriendlyString())
			.orElse("dev");
		NotedAway.init(version, FabricLoader.getInstance().getConfigDir(),
			KeyMapping.Category.register(NotedAway.KEY_CATEGORY));

		KeyMappingHelper.registerKeyMapping(NotedAway.openKey());
		KeyMappingHelper.registerKeyMapping(NotedAway.hudKey());
		HudElementRegistry.addLast(NotedAway.id("plan"), NotedAway.hud()::extractRenderState);
		ClientTickEvents.END_CLIENT_TICK.register(NotedAway::onClientTick);
	}
}
