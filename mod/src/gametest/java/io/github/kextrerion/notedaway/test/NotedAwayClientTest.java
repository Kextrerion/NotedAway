package io.github.kextrerion.notedaway.test;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import io.github.kextrerion.notedaway.NotedAwayClient;
import io.github.kextrerion.notedaway.Store;
import io.github.kextrerion.notedaway.data.Plan;
import io.github.kextrerion.notedaway.ui.PlansScreen;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

/**
 * Drives a real Minecraft against a local NotedAway server (wrangler dev with DEV_LOGIN=true).
 * Plays the phone's part through the API and the player's part through the mod's screen.
 */
public class NotedAwayClientTest implements FabricClientGameTest {
	private static final String SERVER = System.getProperty("notedaway.testServer", "http://127.0.0.1:8787");
	private final HttpClient http = HttpClient.newHttpClient();

	@Override
	public void runTest(ClientGameTestContext context) {
		Store store = NotedAwayClient.store();

		// The "phone": sign in and make a plan with two steps.
		String phone = post("/api/auth/dev", null, obj("email", "gametest-" + UUID.randomUUID() + "@example.com"))
			.get("token").getAsString();
		String planId = UUID.randomUUID().toString();
		JsonObject plan = obj("id", planId);
		plan.addProperty("title", "Iron farm");
		post("/api/plans", phone, plan);
		post("/api/plans/" + planId + "/items", phone, obj("text", "Collect 64 iron ingots"));
		post("/api/plans/" + planId + "/items", phone, obj("text", "Find a village with 3 beds"));
		JsonObject note = obj("note", "Next to the river, x 120 z -40");
		send("PATCH", "/api/plans/" + planId, phone, note);

		try (TestSingleplayerContext world = context.worldBuilder().create()) {
			world.getServer().runCommand("time set day");
			context.waitTicks(20);

			// Not linked yet: the screen offers to link.
			context.runOnClient(mc -> store.setServer(SERVER));
			context.setScreen(() -> new PlansScreen(NotedAwayClient.config(), store));
			context.waitForScreen(PlansScreen.class);
			context.takeScreenshot("notedaway-1-link");

			context.clickScreenButton("Get a link code");
			context.waitFor(mc -> store.linkCode() != null, 200);
			context.waitTicks(2);
			context.takeScreenshot("notedaway-2-code");

			// The phone confirms the code, the game picks up its token and syncs.
			String code = context.computeOnClient(mc -> store.linkCode());
			post("/api/link/confirm", phone, obj("code", code));
			context.waitFor(mc -> store.isLinked() && store.plans().size() == 1, 400);
			context.waitTicks(10);
			context.takeScreenshot("notedaway-3-plans");

			// Type a new step into the box at the bottom right and press Enter.
			clickGui(context, (mc, w, h) -> new int[] {rightX(w) + 10, h - 32 - 10});
			context.getInput().typeChars("Dig the pit");
			context.getInput().pressKey(InputConstants.KEY_RETURN);
			waitForServer(phone, planId, "Dig the pit", false);

			// Click the first step to check it off.
			clickGui(context, (mc, w, h) -> new int[] {rightX(w) + 40, 32 + 24 + 11 + 12 + 5});
			waitForServer(phone, planId, "Collect 64 iron ingots", true);
			context.waitTicks(5);
			context.takeScreenshot("notedaway-4-checked");

			// Show it while playing, then close the screen.
			context.clickScreenButton("Show on screen");
			context.setScreen(() -> null);
			context.waitTicks(10);
			context.takeScreenshot("notedaway-5-hud");

			// The phone adds a step; a sync (normally every 5 minutes) brings it into the game.
			post("/api/plans/" + planId + "/items", phone, obj("text", "Added on the phone"));
			context.runOnClient(mc -> store.sync());
			context.waitFor(mc -> {
				Plan p = store.findPlan(planId);
				return p != null && p.items.stream().anyMatch(i -> i.text.equals("Added on the phone"));
			}, 200);
			context.waitTicks(5);
			context.takeScreenshot("notedaway-6-hud-synced");

			// Settings view, then unlink.
			context.setScreen(() -> new PlansScreen(NotedAwayClient.config(), store));
			context.clickScreenButton("Settings");
			context.waitTicks(5);
			context.takeScreenshot("notedaway-7-settings");
			context.clickScreenButton("Unlink this game");
			context.clickScreenButton("Click again to unlink");
			context.waitFor(mc -> !store.isLinked(), 40);
			context.setScreen(() -> null);
		}
	}

	// ---- layout helpers (mirror PlansScreen) ----------------------------------------------

	private static int rightX(int width) {
		return 8 + Math.clamp(width * 3 / 10, 100, 160) + 10;
	}

	private interface GuiPoint {
		int[] at(Minecraft mc, int guiWidth, int guiHeight);
	}

	private static void clickGui(ClientGameTestContext context, GuiPoint point) {
		double[] pos = context.computeOnClient(mc -> {
			Window window = mc.getWindow();
			int[] gui = point.at(mc, window.getGuiScaledWidth(), window.getGuiScaledHeight());
			double scale = (double) window.getScreenWidth() / window.getGuiScaledWidth();
			return new double[] {gui[0] * scale, gui[1] * scale};
		});
		context.getInput().setCursorPos(pos[0], pos[1]);
		context.getInput().pressMouse(InputConstants.MOUSE_BUTTON_LEFT);
		context.waitTicks(2);
	}

	// ---- talking to the server like the phone app would -----------------------------------

	private void waitForServer(String token, String planId, String text, boolean done) {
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
			try {
				Thread.sleep(250);
			} catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		}
		throw new AssertionError("Server never showed \"" + text + "\" with done=" + done);
	}

	private static JsonObject obj(String key, String value) {
		JsonObject o = new JsonObject();
		o.addProperty(key, value);
		return o;
	}

	private JsonObject post(String path, String token, JsonObject body) {
		return send("POST", path, token, body);
	}

	private JsonObject send(String method, String path, String token, JsonObject body) {
		try {
			HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(SERVER + path))
				.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString()))
				.header("Content-Type", "application/json");
			if (token != null) b.header("Authorization", "Bearer " + token);
			HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
			if (res.statusCode() >= 300) throw new AssertionError(method + " " + path + " -> " + res.statusCode() + " " + res.body());
			return res.body().isBlank() ? new JsonObject() : JsonParser.parseString(res.body()).getAsJsonObject();
		} catch (java.io.IOException | InterruptedException e) {
			throw new AssertionError("Is the dev server running at " + SERVER + "?", e);
		}
	}
}
