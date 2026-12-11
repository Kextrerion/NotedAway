package io.github.kextrerion.notedaway;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Settings kept in config/notedaway.json. */
public final class Config {
	public enum HudCorner { TOP_LEFT, TOP_RIGHT }

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static Path file;

	/** NotedAway server, e.g. https://notedaway.yourname.workers.dev */
	public String server = "";
	/** Token this game got when it was linked. Anyone with it can read and change your plans. */
	public String token = "";
	/** Email of the linked account, shown in game. */
	public String account = "";

	public boolean hudEnabled = true;
	public String hudPlanId = "";
	public HudCorner hudCorner = HudCorner.TOP_LEFT;
	public int hudMaxItems = 5;

	public String selectedPlanId = "";

	public boolean isLinked() {
		return token != null && !token.isEmpty();
	}

	public static Config load() {
		file = FabricLoader.getInstance().getConfigDir().resolve("notedaway.json");
		Config config = null;
		if (Files.exists(file)) {
			try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
				config = GSON.fromJson(reader, Config.class);
			} catch (IOException | RuntimeException e) {
				NotedAwayClient.LOGGER.warn("Could not read {}, using defaults", file, e);
			}
		}
		if (config == null) config = new Config();
		if (config.server == null || config.server.isBlank()) config.server = defaultServer();
		config.server = normalizeServer(config.server);
		if (config.hudCorner == null) config.hudCorner = HudCorner.TOP_LEFT;
		config.hudMaxItems = Math.clamp(config.hudMaxItems, 1, 20);
		config.save();
		return config;
	}

	public void save() {
		try {
			Files.createDirectories(file.getParent());
			Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
			try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
				GSON.toJson(this, writer);
			}
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException e) {
			NotedAwayClient.LOGGER.warn("Could not save {}", file, e);
		}
	}

	/** "notedaway.example.com/" becomes "https://notedaway.example.com". */
	public static String normalizeServer(String input) {
		String s = input == null ? "" : input.trim();
		while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
		if (!s.isEmpty() && !s.startsWith("http://") && !s.startsWith("https://")) s = "https://" + s;
		return s;
	}

	/** The server baked in at build time (see notedaway_default_server in gradle.properties). */
	private static String defaultServer() {
		try (InputStream in = Config.class.getResourceAsStream("/notedaway-defaults.json")) {
			if (in != null) {
				JsonObject defaults = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
				if (defaults.has("server")) return defaults.get("server").getAsString();
			}
		} catch (IOException | RuntimeException e) {
			NotedAwayClient.LOGGER.warn("Could not read built-in defaults", e);
		}
		return "";
	}
}
