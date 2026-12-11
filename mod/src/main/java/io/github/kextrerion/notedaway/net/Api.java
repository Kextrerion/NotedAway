package io.github.kextrerion.notedaway.net;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Talks JSON to the NotedAway server. Never blocks the game thread. */
public final class Api {
	/** status 0 means the server could not be reached at all. */
	public record Response(int status, JsonObject body) {
		public boolean ok() {
			return status >= 200 && status < 300;
		}

		public boolean unreachable() {
			return status == 0;
		}

		public String error(String fallback) {
			if (body != null && body.has("error") && body.get("error").isJsonPrimitive()) return body.get("error").getAsString();
			return fallback;
		}
	}

	private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "NotedAway network");
		t.setDaemon(true);
		return t;
	});

	private final HttpClient http = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(10))
		.followRedirects(HttpClient.Redirect.NORMAL)
		.executor(EXECUTOR)
		.build();

	private final String userAgent;

	public Api(String modVersion) {
		this.userAgent = "NotedAway-Minecraft/" + modVersion;
	}

	public CompletableFuture<Response> send(String server, String token, String method, String path, JsonObject body) {
		HttpRequest request;
		try {
			HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(server + path))
				.timeout(Duration.ofSeconds(20))
				.header("User-Agent", userAgent)
				.header("Accept", "application/json");
			if (token != null && !token.isEmpty()) builder.header("Authorization", "Bearer " + token);
			if (body != null) {
				builder.header("Content-Type", "application/json");
				builder.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
			} else {
				builder.method(method, HttpRequest.BodyPublishers.noBody());
			}
			request = builder.build();
		} catch (IllegalArgumentException e) {
			return CompletableFuture.completedFuture(new Response(0, null)); // bad server address
		}
		return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
			.handle((res, err) -> err != null ? new Response(0, null) : new Response(res.statusCode(), parse(res.body())));
	}

	private static JsonObject parse(String text) {
		if (text == null || text.isBlank()) return null;
		try {
			JsonElement element = JsonParser.parseString(text);
			return element.isJsonObject() ? element.getAsJsonObject() : null;
		} catch (RuntimeException e) {
			return null;
		}
	}
}
