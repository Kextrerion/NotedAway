package io.github.kextrerion.notedaway.smoketest;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import io.github.kextrerion.notedaway.NotedAway;
import io.github.kextrerion.notedaway.Store;
import io.github.kextrerion.notedaway.data.Plan;
import io.github.kextrerion.notedaway.ui.PlansScreen;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;

/**
 * Drives NotedAway in a real NeoForge game against a local server (wrangler dev with DEV_LOGIN=true),
 * like the Fabric client game test. Plays the phone's part through the API and the player's part
 * through the mod's screen, the N key and the HUD. Writes PASS or FAIL to smoketest-result.txt and quits.
 */
@Mod(value = "notedaway_smoketest", dist = Dist.CLIENT)
public final class SmokeTest {
	private static final String SERVER = System.getProperty("notedaway.testServer", "http://127.0.0.1:8787");
	private final HttpClient http = HttpClient.newHttpClient();
	private Minecraft mc; // NeoForge loads mods before Minecraft exists, so this is set once it does

	public SmokeTest() {
		Thread thread = new Thread(this::runAndQuit, "NotedAway smoke test");
		thread.setDaemon(true);
		thread.start();
	}

	private void runAndQuit() {
		String result;
		try {
			while ((mc = Minecraft.getInstance()) == null) Thread.sleep(200);
			run();
			result = "PASS";
		} catch (Throwable t) {
			NotedAway.LOGGER.error("Smoke test failed", t);
			result = "FAIL " + t;
		}
		try {
			Files.writeString(mc.gameDirectory.toPath().resolve("smoketest-result.txt"), result + "\n", StandardCharsets.UTF_8);
		} catch (Exception e) {
			NotedAway.LOGGER.error("Could not write the result", e);
		}
		NotedAway.LOGGER.info("Smoke test result: {}", result);
		mc.execute(mc::stop);
	}

	private void run() throws Exception {
		// A fresh game shows the title screen or, the first time, the accessibility setup screen.
		waitFor("the game to finish loading", () -> mc.isGameLoadFinished() && mc.gui.screen() != null, 6000);
		Store store = NotedAway.store();

		// The "phone": sign in and make a plan with two steps.
		String phone = send("POST", "/api/auth/dev", null, obj("email", "smoke-" + UUID.randomUUID() + "@example.com"))
			.get("token").getAsString();
		String planId = UUID.randomUUID().toString();
		JsonObject plan = obj("id", planId);
		plan.addProperty("title", "Iron farm");
		send("POST", "/api/plans", phone, plan);
		send("POST", "/api/plans/" + planId + "/items", phone, obj("text", "Collect 64 iron ingots"));
		send("POST", "/api/plans/" + planId + "/items", phone, obj("text", "Find a village with 3 beds"));
		// The note takes one line above the steps; the click positions below count on it.
		send("PATCH", "/api/plans/" + planId, phone, obj("note", "Next to the river, x 120 z -40"));

		// A flat creative world.
		onClient(() -> {
			mc.createWorldOpenFlows().createFreshLevel("notedaway-smoke-" + System.currentTimeMillis(),
				new LevelSettings("NotedAway smoke test", GameType.CREATIVE, LevelSettings.DifficultySettings.DEFAULT,
					true, WorldDataConfiguration.DEFAULT),
				WorldOptions.testWorldWithRandomSeed(), WorldPresets::createTestWorldDimensions, new TitleScreen());
			return null;
		});
		waitFor("the world", () -> mc.player != null && mc.level != null && mc.gui.screen() == null, 600);
		sleepTicks(40);

		// The N key opens the plans screen; not linked yet, so it offers to link.
		onClient(() -> {
			store.setServer(SERVER);
			KeyMapping.click(NotedAway.openKey().getKey());
			return null;
		});
		waitFor("the plans screen from the N key", () -> mc.gui.screen() instanceof PlansScreen, 100);
		sleepTicks(5);
		screenshot("neoforge-1-link");

		clickButton("Get a link code");
		waitFor("a link code", () -> store.linkCode() != null, 200);
		sleepTicks(2);
		screenshot("neoforge-2-code");

		// The phone confirms the code, the game picks up its token and syncs.
		String code = onClient(store::linkCode);
		send("POST", "/api/link/confirm", phone, obj("code", code));
		waitFor("linking and the first sync", () -> store.isLinked() && store.plans().size() == 1, 400);
		sleepTicks(10);
		screenshot("neoforge-3-plans");

		// Left-click the first step to check it off.
		clickGui(rightX(guiWidth()) + 40, 32 + 24 + 11 + 12 + 5, InputConstants.MOUSE_BUTTON_LEFT);
		waitForServer(phone, planId, "Collect 64 iron ingots", true);
		sleepTicks(5);
		screenshot("neoforge-4-checked");

		// Show it while playing, then close the screen.
		clickButton("Show on screen");
		onClient(() -> {
			mc.gui.setScreen(null);
			return null;
		});
		sleepTicks(10);
		screenshot("neoforge-5-hud");

		// The phone adds a step; a sync (normally every 5 minutes) brings it into the game and the HUD.
		send("POST", "/api/plans/" + planId + "/items", phone, obj("text", "Added on the phone"));
		onClient(() -> {
			store.sync();
			return null;
		});
		waitFor("the phone's step", () -> {
			Plan p = store.findPlan(planId);
			return p != null && p.items.stream().anyMatch(i -> i.text.equals("Added on the phone"));
		}, 200);
		sleepTicks(5);
		screenshot("neoforge-6-hud-synced");

		onClient(() -> {
			store.unlink();
			return null;
		});
		waitFor("unlinking", () -> !store.isLinked(), 100);
	}

	// ---- driving the game ----------------------------------------------------------------

	private <T> T onClient(Callable<T> task) throws Exception {
		return mc.submit(() -> {
			try {
				return task.call();
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		}).get();
	}

	private void waitFor(String what, BooleanSupplier condition, int ticks) throws Exception {
		long deadline = System.currentTimeMillis() + ticks * 50L + 5_000;
		while (System.currentTimeMillis() < deadline) {
			if (onClient(condition::getAsBoolean)) return;
			Thread.sleep(100);
		}
		throw new AssertionError("Timed out waiting for " + what);
	}

	private void sleepTicks(int ticks) throws InterruptedException {
		Thread.sleep(ticks * 50L);
	}

	private int guiWidth() throws Exception {
		return onClient(() -> mc.getWindow().getGuiScaledWidth());
	}

	private static int rightX(int width) {
		return 8 + Math.clamp(width * 3 / 10, 100, 160) + 10;
	}

	private void clickGui(double x, double y, int button) throws Exception {
		onClient(() -> {
			Screen screen = mc.gui.screen();
			if (screen == null) throw new AssertionError("No screen to click on");
			screen.mouseClicked(new MouseButtonEvent(x, y, new MouseButtonInfo(button, 0)), false);
			screen.mouseReleased(new MouseButtonEvent(x, y, new MouseButtonInfo(button, 0)));
			return null;
		});
		sleepTicks(2);
	}

	private void clickButton(String label) throws Exception {
		double[] at = onClient(() -> {
			for (var child : mc.gui.screen().children()) {
				if (child instanceof AbstractWidget w && w.visible && w.getMessage().getString().equals(label)) {
					return new double[] {w.getX() + w.getWidth() / 2.0, w.getY() + w.getHeight() / 2.0};
				}
			}
			throw new AssertionError("No button \"" + label + "\"");
		});
		clickGui(at[0], at[1], InputConstants.MOUSE_BUTTON_LEFT);
	}

	private void screenshot(String name) throws Exception {
		onClient(() -> {
			Screenshot.grab(mc.gameDirectory, name + ".png", mc.gameRenderer.mainRenderTarget(), 1, message -> {});
			return null;
		});
		sleepTicks(5);
	}

	// ---- talking to the server like the phone app would -----------------------------------

	private void waitForServer(String token, String planId, String text, boolean done) throws Exception {
		long deadline = System.currentTimeMillis() + 15_000;
		while (System.currentTimeMillis() < deadline) {
			JsonObject sync = send("GET", "/api/sync", token, null);
			for (JsonElement p : sync.getAsJsonArray("plans")) {
				if (!p.getAsJsonObject().get("id").getAsString().equals(planId)) continue;
				JsonArray items = p.getAsJsonObject().getAsJsonArray("items");
				for (JsonElement i : items) {
					JsonObject item = i.getAsJsonObject();
					if (item.get("text").getAsString().equals(text) && item.get("done").getAsBoolean() == done) return;
				}
			}
			Thread.sleep(250);
		}
		throw new AssertionError("Server never showed \"" + text + "\" with done=" + done);
	}

	private static JsonObject obj(String key, String value) {
		JsonObject o = new JsonObject();
		o.addProperty(key, value);
		return o;
	}

	private JsonObject send(String method, String path, String token, JsonObject body) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(SERVER + path))
			.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString()))
			.header("Content-Type", "application/json");
		if (token != null) b.header("Authorization", "Bearer " + token);
		HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
		if (res.statusCode() >= 300) throw new AssertionError(method + " " + path + " -> " + res.statusCode() + " " + res.body());
		return res.body().isBlank() ? new JsonObject() : JsonParser.parseString(res.body()).getAsJsonObject();
	}
}
