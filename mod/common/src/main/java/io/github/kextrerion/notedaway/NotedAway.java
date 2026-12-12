package io.github.kextrerion.notedaway;

import com.mojang.blaze3d.platform.InputConstants;
import io.github.kextrerion.notedaway.net.Api;
import io.github.kextrerion.notedaway.ui.PlanHud;
import io.github.kextrerion.notedaway.ui.PlansScreen;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * The mod itself, shared by the Fabric and NeoForge versions. Each loader's entry point calls
 * {@link #init} with a key category made its own way, registers {@link #openKey()}, {@link #hudKey()}
 * and {@link #hud()}, and calls {@link #onClientTick} at the end of every client tick.
 */
public final class NotedAway {
	public static final String MOD_ID = "notedaway";
	public static final Logger LOGGER = LoggerFactory.getLogger("NotedAway");

	/** Key category "NotedAway" in Controls; its name is the lang key key.category.notedaway.main. */
	public static final Identifier KEY_CATEGORY = id("main");

	private static KeyMapping openKey;
	private static KeyMapping hudKey;
	private static Config config;
	private static Store store;
	private static PlanHud hud;

	private NotedAway() {
	}

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}

	/**
	 * @param configDir   the game's config folder, where notedaway.json and the plan cache live
	 * @param keyCategory the {@link #KEY_CATEGORY} category, made the way the loader wants it
	 */
	public static void init(String version, Path configDir, KeyMapping.Category keyCategory) {
		openKey = new KeyMapping("key.notedaway.open", InputConstants.KEY_N, keyCategory);
		hudKey = new KeyMapping("key.notedaway.toggle_hud", InputConstants.UNKNOWN.getValue(), keyCategory);
		config = Config.load(configDir);
		store = new Store(config, new Api(version), configDir);
		hud = new PlanHud(config, store);
	}

	public static KeyMapping openKey() {
		return openKey;
	}

	public static KeyMapping hudKey() {
		return hudKey;
	}

	public static Config config() {
		return config;
	}

	public static Store store() {
		return store;
	}

	public static PlanHud hud() {
		return hud;
	}

	public static void onClientTick(Minecraft mc) {
		while (openKey.consumeClick()) {
			mc.gui.setScreen(new PlansScreen(config, store));
		}
		while (hudKey.consumeClick()) {
			config.hudEnabled = !config.hudEnabled;
			config.save();
		}
		store.tick();
	}
}
