package io.github.kextrerion.notedaway;

import com.mojang.blaze3d.platform.InputConstants;
import io.github.kextrerion.notedaway.net.Api;
import io.github.kextrerion.notedaway.ui.PlanHud;
import io.github.kextrerion.notedaway.ui.PlansScreen;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class NotedAwayClient implements ClientModInitializer {
	public static final String MOD_ID = "notedaway";
	public static final Logger LOGGER = LoggerFactory.getLogger("NotedAway");

	private static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));

	private static Config config;
	private static Store store;

	public static Config config() {
		return config;
	}

	public static Store store() {
		return store;
	}

	@Override
	public void onInitializeClient() {
		String version = FabricLoader.getInstance().getModContainer(MOD_ID)
			.map(mod -> mod.getMetadata().getVersion().getFriendlyString())
			.orElse("dev");
		config = Config.load();
		store = new Store(config, new Api(version));

		KeyMapping openKey = KeyMappingHelper.registerKeyMapping(
			new KeyMapping("key.notedaway.open", InputConstants.KEY_N, CATEGORY));
		KeyMapping hudKey = KeyMappingHelper.registerKeyMapping(
			new KeyMapping("key.notedaway.toggle_hud", InputConstants.UNKNOWN.getValue(), CATEGORY));

		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath(MOD_ID, "plan"), new PlanHud(config, store));

		ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			while (openKey.consumeClick()) {
				mc.gui.setScreen(new PlansScreen(config, store));
			}
			while (hudKey.consumeClick()) {
				config.hudEnabled = !config.hudEnabled;
				config.save();
			}
			store.tick();
		});
	}
}
