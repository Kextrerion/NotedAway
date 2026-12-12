package io.github.kextrerion.notedaway.neoforge;

import io.github.kextrerion.notedaway.NotedAway;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.common.NeoForge;

/** NeoForge entry point: hooks the shared mod into NeoForge's key, HUD and tick events. Client only. */
@Mod(value = NotedAway.MOD_ID, dist = Dist.CLIENT)
public final class NotedAwayNeoForge {
	private final KeyMapping.Category keyCategory = new KeyMapping.Category(NotedAway.KEY_CATEGORY);

	public NotedAwayNeoForge(IEventBus modBus, ModContainer container) {
		NotedAway.init(container.getModInfo().getVersion().toString(), FMLPaths.CONFIGDIR.get(), keyCategory);

		modBus.addListener(this::registerKeys);
		modBus.addListener(this::registerHud);
		NeoForge.EVENT_BUS.addListener(this::onClientTick);
	}

	private void registerKeys(RegisterKeyMappingsEvent event) {
		event.registerCategory(keyCategory);
		event.register(NotedAway.openKey());
		event.register(NotedAway.hudKey());
	}

	private void registerHud(RegisterGuiLayersEvent event) {
		event.registerAboveAll(NotedAway.id("plan"), (graphics, delta) -> NotedAway.hud().extractRenderState(graphics));
	}

	private void onClientTick(ClientTickEvent.Post event) {
		NotedAway.onClientTick(Minecraft.getInstance());
	}
}
