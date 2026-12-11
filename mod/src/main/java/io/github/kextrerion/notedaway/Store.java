package io.github.kextrerion.notedaway;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import io.github.kextrerion.notedaway.data.Item;
import io.github.kextrerion.notedaway.data.Plan;
import io.github.kextrerion.notedaway.net.Api;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/**
 * Your plans, kept in memory and in config/notedaway-cache.json, plus everything that talks to the server.
 *
 * <p>Edits show up at once and are sent right away, in order (an outbox keeps them while offline).
 * Changes made elsewhere are fetched every 5 minutes, when you open the plans screen, or when you
 * press "Sync now". If nothing changed the server answers with an empty 204, so this costs almost nothing.
 *
 * <p>Everything here runs on the game thread; network replies are handed back with {@link Minecraft#execute}.
 */
public final class Store {
	public static final long SYNC_INTERVAL_MS = 5 * 60_000L;
	private static final long OPEN_REFRESH_MS = 30_000L;
	private static final long LINK_POLL_MS = 3_000L;
	private static final long FIRST_RETRY_MS = 15_000L;

	private static final Gson GSON = new GsonBuilder().create();

	private final Config config;
	private final Api api;
	private final Path cacheFile;

	private List<Plan> plans = new ArrayList<>();
	private long rev = -1;
	private final Deque<Op> outbox = new ArrayDeque<>();

	private boolean sending;
	private boolean syncing;
	private boolean resyncWanted;
	private long mutationSeq;
	private long lastSyncAt;
	private long nextSyncAt;
	private long retryAt;
	private long retryDelay = FIRST_RETRY_MS;
	private boolean offline;
	private String problem;

	// Linking this game to an account
	private boolean linkRequested;
	private boolean linkPolling;
	private String linkCode;
	private String linkUrl;
	private String linkSecret;
	private long linkExpiresAt;
	private long nextLinkPollAt;
	private String linkMessage;

	/** One queued change. */
	private static final class Op {
		String method;
		String path;
		JsonObject body;
	}

	/** What is saved between game sessions. */
	private static final class Cache {
		String account;
		long rev = -1;
		List<Plan> plans = new ArrayList<>();
		List<Op> outbox = new ArrayList<>();
	}

	public Store(Config config, Api api) {
		this.config = config;
		this.api = api;
		this.cacheFile = FabricLoader.getInstance().getConfigDir().resolve("notedaway-cache.json");
		loadCache();
	}

	// ------------------------------------------------------------------------------------------
	// Reading
	// ------------------------------------------------------------------------------------------

	public List<Plan> plans() {
		List<Plan> sorted = new ArrayList<>(plans);
		sorted.sort(Plan.ORDER);
		return sorted;
	}

	public Plan findPlan(String id) {
		if (id == null || id.isEmpty()) return null;
		for (Plan plan : plans) {
			if (plan.id.equals(id)) return plan;
		}
		return null;
	}

	public Plan hudPlan() {
		return findPlan(config.hudPlanId);
	}

	public boolean isLinked() {
		return config.isLinked();
	}

	public String statusText() {
		if (!isLinked()) return "Not linked";
		int pending = outbox.size();
		if (offline) return pending > 0 ? "Offline, " + pending + " change" + (pending == 1 ? "" : "s") + " waiting" : "Offline";
		if (sending || syncing) return pending > 0 ? "Saving..." : "Syncing...";
		if (problem != null) return "Sync problem: " + problem;
		if (pending > 0) return pending + " change" + (pending == 1 ? "" : "s") + " waiting";
		if (lastSyncAt == 0) return "Not synced yet";
		long seconds = (System.currentTimeMillis() - lastSyncAt) / 1000;
		if (seconds < 45) return "Synced just now";
		long minutes = Math.round(seconds / 60.0);
		if (minutes < 60) return "Synced " + minutes + " min ago";
		return "Synced " + Math.round(minutes / 60.0) + " h ago";
	}

	public boolean hasProblem() {
		return offline || problem != null;
	}

	// ------------------------------------------------------------------------------------------
	// Timers (called every client tick, so keep this cheap)
	// ------------------------------------------------------------------------------------------

	public void tick() {
		long now = System.currentTimeMillis();
		if (isLinked()) {
			if (retryAt > 0 && now >= retryAt) {
				retryAt = 0;
				flush();
			}
			if (now >= nextSyncAt) sync();
		}
		if (linkCode != null && !linkPolling && now >= nextLinkPollAt) pollLink();
	}

	/** The plans screen was opened: fetch changes unless we did very recently. */
	public void onScreenOpened() {
		if (isLinked() && System.currentTimeMillis() - lastSyncAt > OPEN_REFRESH_MS) sync();
	}

	// ------------------------------------------------------------------------------------------
	// Edits
	// ------------------------------------------------------------------------------------------

	public Plan createPlan(String title) {
		long now = System.currentTimeMillis();
		Plan plan = new Plan();
		plan.id = UUID.randomUUID().toString();
		plan.title = title;
		plan.position = plans.stream().mapToDouble(p -> p.position).max().orElse(0) + 1;
		plan.createdAt = now;
		plan.updatedAt = now;
		plans.add(plan);
		JsonObject body = new JsonObject();
		body.addProperty("id", plan.id);
		body.addProperty("title", title);
		queue("POST", "/api/plans", body);
		return plan;
	}

	public void deletePlan(Plan plan) {
		plans.remove(plan);
		if (plan.id.equals(config.hudPlanId)) {
			config.hudPlanId = "";
			config.save();
		}
		queue("DELETE", "/api/plans/" + plan.id, null);
	}

	public void addItem(Plan plan, String text) {
		long now = System.currentTimeMillis();
		Item item = new Item();
		item.id = UUID.randomUUID().toString();
		item.planId = plan.id;
		item.text = text;
		item.position = plan.items.stream().mapToDouble(i -> i.position).max().orElse(0) + 1;
		item.createdAt = now;
		item.updatedAt = now;
		plan.items.add(item);
		JsonObject body = new JsonObject();
		body.addProperty("id", item.id);
		body.addProperty("text", text);
		queue("POST", "/api/plans/" + plan.id + "/items", body);
	}

	public void setDone(Item item, boolean done) {
		item.done = done;
		item.updatedAt = System.currentTimeMillis();
		JsonObject body = new JsonObject();
		body.addProperty("done", done);
		queue("PATCH", "/api/items/" + item.id, body);
	}

	public void editItem(Item item, String text) {
		item.text = text;
		item.updatedAt = System.currentTimeMillis();
		JsonObject body = new JsonObject();
		body.addProperty("text", text);
		queue("PATCH", "/api/items/" + item.id, body);
	}

	public void deleteItem(Plan plan, Item item) {
		plan.items.remove(item);
		queue("DELETE", "/api/items/" + item.id, null);
	}

	public void clearDone(Plan plan) {
		plan.items.removeIf(i -> i.done);
		queue("POST", "/api/plans/" + plan.id + "/clear-done", new JsonObject());
	}

	private void queue(String method, String path, JsonObject body) {
		mutationSeq++;
		Op last = outbox.peekLast();
		boolean lastInFlight = sending && outbox.size() == 1;
		if (last != null && !lastInFlight && "PATCH".equals(method) && "PATCH".equals(last.method) && path.equals(last.path)) {
			body.entrySet().forEach(e -> last.body.add(e.getKey(), e.getValue())); // two quick edits, one request
		} else {
			Op op = new Op();
			op.method = method;
			op.path = path;
			op.body = body;
			outbox.addLast(op);
		}
		saveCache();
		flush();
	}

	// ------------------------------------------------------------------------------------------
	// Sending and syncing
	// ------------------------------------------------------------------------------------------

	private void flush() {
		if (sending || outbox.isEmpty() || !isLinked()) return;
		Op op = outbox.peekFirst();
		sending = true;
		String token = config.token;
		api.send(config.server, token, op.method, op.path, op.body)
			.thenAccept(res -> Minecraft.getInstance().execute(() -> onSent(op, token, res)));
	}

	private void onSent(Op op, String token, Api.Response res) {
		sending = false;
		if (!token.equals(config.token) || outbox.peekFirst() != op) return; // unlinked in the meantime
		if (res.status() == 401) {
			lostAccess();
			return;
		}
		if (res.unreachable() || res.status() >= 500 || res.status() == 429) {
			offline = res.unreachable();
			if (!offline) problem = res.error("server error " + res.status());
			scheduleRetry();
			return;
		}
		outbox.pollFirst();
		offline = false;
		retryDelay = FIRST_RETRY_MS;
		if (res.ok()) {
			adoptRev(res.body());
		} else {
			// Refused, e.g. the plan was deleted on your phone. Drop the change and fetch the real state.
			if (res.status() != 404) problem = res.error("a change was refused");
			resyncWanted = true;
		}
		saveCache();
		if (!outbox.isEmpty()) {
			flush();
		} else if (resyncWanted) {
			resyncWanted = false;
			sync();
		}
	}

	/** Our change went through: keep our revision only if nothing else changed in between. */
	private void adoptRev(JsonObject body) {
		if (body == null || !body.has("rev") || !body.has("prevRev")) return;
		if (body.get("prevRev").getAsLong() == rev) rev = body.get("rev").getAsLong();
	}

	private void scheduleRetry() {
		retryAt = System.currentTimeMillis() + retryDelay;
		retryDelay = Math.min(retryDelay * 2, SYNC_INTERVAL_MS);
	}

	/** Fetches changes made elsewhere. Costs one tiny request when nothing changed. */
	public void sync() {
		if (!isLinked() || syncing) return;
		nextSyncAt = System.currentTimeMillis() + SYNC_INTERVAL_MS;
		if (!outbox.isEmpty()) {
			resyncWanted = true; // send our own changes first
			retryAt = 0;
			flush();
			return;
		}
		syncing = true;
		long seq = mutationSeq;
		String token = config.token;
		String path = rev >= 0 ? "/api/sync?rev=" + rev : "/api/sync";
		api.send(config.server, token, "GET", path, null)
			.thenAccept(res -> Minecraft.getInstance().execute(() -> onSynced(seq, token, res)));
	}

	private void onSynced(long seq, String token, Api.Response res) {
		syncing = false;
		if (!token.equals(config.token)) return;
		if (res.status() == 401) {
			lostAccess();
			return;
		}
		if (res.unreachable()) {
			offline = true;
			return;
		}
		offline = false;
		if (res.status() == 204) {
			lastSyncAt = System.currentTimeMillis();
			problem = null;
			return;
		}
		JsonObject body = res.body();
		if (!res.ok() || body == null || !body.has("plans")) {
			problem = res.error("could not sync (" + res.status() + ")");
			return;
		}
		lastSyncAt = System.currentTimeMillis();
		problem = null;
		if (seq != mutationSeq || !outbox.isEmpty()) {
			// You changed something while this was loading; fetch again once that is saved.
			if (outbox.isEmpty()) sync();
			else resyncWanted = true;
			return;
		}
		rev = body.get("rev").getAsLong();
		plans = GSON.fromJson(body.get("plans"), new TypeToken<List<Plan>>() {}.getType());
		for (Plan plan : plans) {
			if (plan.items == null) plan.items = new ArrayList<>();
		}
		saveCache();
	}

	private void lostAccess() {
		clearAccount();
		linkMessage = "This game was unlinked from your account. Link it again to see your plans.";
	}

	private void clearAccount() {
		config.token = "";
		config.account = "";
		config.save();
		plans = new ArrayList<>();
		outbox.clear();
		rev = -1;
		sending = false;
		syncing = false;
		offline = false;
		problem = null;
		lastSyncAt = 0;
		saveCache();
	}

	// ------------------------------------------------------------------------------------------
	// Linking
	// ------------------------------------------------------------------------------------------

	public String linkCode() {
		return linkCode;
	}

	public String linkUrl() {
		return linkUrl;
	}

	public String linkMessage() {
		return linkMessage;
	}

	public boolean isLinkRequested() {
		return linkRequested;
	}

	public long linkSecondsLeft() {
		return Math.max(0, (linkExpiresAt - System.currentTimeMillis()) / 1000);
	}

	public void setServer(String server) {
		String normalized = Config.normalizeServer(server);
		if (!normalized.equals(config.server)) {
			config.server = normalized;
			config.save();
		}
	}

	public void startLink() {
		if (linkRequested) return;
		cancelLink();
		if (config.server.isEmpty()) {
			linkMessage = "Enter your NotedAway server address first.";
			return;
		}
		linkRequested = true;
		linkMessage = "Asking " + config.server + " for a code...";
		JsonObject body = new JsonObject();
		body.addProperty("label", Minecraft.getInstance().getUser().getName() + " (Minecraft)");
		api.send(config.server, null, "POST", "/api/link/start", body).thenAccept(res -> Minecraft.getInstance().execute(() -> {
			linkRequested = false;
			JsonObject b = res.body();
			if (res.unreachable()) {
				linkMessage = "Could not reach " + config.server + ". Check the address and your connection.";
			} else if (!res.ok() || b == null || !b.has("code")) {
				linkMessage = "The server said: " + res.error("error " + res.status());
			} else {
				linkCode = b.get("code").getAsString();
				linkUrl = b.get("url").getAsString();
				linkSecret = b.get("secret").getAsString();
				linkExpiresAt = System.currentTimeMillis() + b.get("expiresInSeconds").getAsLong() * 1000;
				nextLinkPollAt = System.currentTimeMillis() + LINK_POLL_MS;
				linkMessage = null;
			}
		}));
	}

	public void cancelLink() {
		linkCode = null;
		linkUrl = null;
		linkSecret = null;
		linkMessage = null;
	}

	private void pollLink() {
		if (System.currentTimeMillis() > linkExpiresAt) {
			cancelLink();
			linkMessage = "The code expired. Get a new one.";
			return;
		}
		linkPolling = true;
		nextLinkPollAt = System.currentTimeMillis() + LINK_POLL_MS;
		String code = linkCode;
		JsonObject body = new JsonObject();
		body.addProperty("code", code);
		body.addProperty("secret", linkSecret);
		api.send(config.server, null, "POST", "/api/link/poll", body).thenAccept(res -> Minecraft.getInstance().execute(() -> {
			linkPolling = false;
			if (!code.equals(linkCode)) return; // cancelled meanwhile
			JsonObject b = res.body();
			if (res.status() == 410) {
				cancelLink();
				linkMessage = "The code expired. Get a new one.";
			} else if (res.ok() && b != null && "linked".equals(b.get("status").getAsString())) {
				cancelLink();
				config.token = b.get("token").getAsString();
				config.account = b.has("user") && b.get("user").isJsonObject() ? b.getAsJsonObject("user").get("email").getAsString() : "";
				config.save();
				plans = new ArrayList<>();
				rev = -1;
				linkMessage = null;
				sync();
			}
			// "pending" or a network hiccup: just ask again in a few seconds.
		}));
	}

	/** Forget the account on this game and end its session on the server. */
	public void unlink() {
		if (isLinked()) api.send(config.server, config.token, "POST", "/api/auth/logout", null);
		clearAccount();
		cancelLink();
	}

	// ------------------------------------------------------------------------------------------
	// Cache on disk, so plans show right away and offline changes survive a restart
	// ------------------------------------------------------------------------------------------

	private void loadCache() {
		if (!Files.exists(cacheFile)) return;
		try (Reader reader = Files.newBufferedReader(cacheFile, StandardCharsets.UTF_8)) {
			Cache cache = GSON.fromJson(reader, Cache.class);
			if (cache == null || !config.isLinked() || !String.valueOf(cache.account).equals(config.account)) return;
			rev = cache.rev;
			plans = cache.plans != null ? cache.plans : new ArrayList<>();
			for (Plan plan : plans) {
				if (plan.items == null) plan.items = new ArrayList<>();
			}
			if (cache.outbox != null) outbox.addAll(cache.outbox);
		} catch (IOException | RuntimeException e) {
			NotedAwayClient.LOGGER.warn("Could not read {}", cacheFile, e);
		}
	}

	private void saveCache() {
		Cache cache = new Cache();
		cache.account = config.account;
		cache.rev = rev;
		cache.plans = plans;
		cache.outbox = new ArrayList<>(outbox);
		try {
			Files.createDirectories(cacheFile.getParent());
			Path tmp = cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp");
			try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
				GSON.toJson(cache, writer);
			}
			Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException e) {
			NotedAwayClient.LOGGER.warn("Could not save {}", cacheFile, e);
		}
	}
}
