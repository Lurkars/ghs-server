package de.champonthis.ghs.server.performance;

import static de.champonthis.ghs.server.TestUtils.buildMinimalCharacter;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import de.champonthis.ghs.server.performance.PerformanceClient.GameTemplate;

/**
 * Load scenarios for the server, excluded from the default build. Run with
 * {@code mvn test -Pperformance}, sizes are configurable with system
 * properties, e.g. {@code -Dperf.updates=500}. Results are printed and written
 * to {@code target/performance/report.md}.
 */
@Tag("performance")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"ghs-server.codeAttemptLimit=0", "ghs-server.codeAttemptDelay=0" })
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PerformanceTests {

	private static final int WARMUP = Integer.getInteger("perf.warmup", 20);
	private static final int UPDATES = Integer.getInteger("perf.updates", 200);
	private static final int TABLE_CLIENTS = Integer.getInteger("perf.clients", 6);
	private static final int GAMES = Integer.getInteger("perf.games", 20);
	private static final int GAME_UPDATES = Integer.getInteger("perf.gameUpdates", 50);
	private static final int LARGE_GAME_SIZE = Integer.getInteger("perf.largeGameSize", 400_000);
	private static final int MEDIUM_GAME_SIZE = Integer.getInteger("perf.mediumGameSize", 50_000);
	private static final int CONCURRENCY = Integer.getInteger("perf.concurrency", 8);
	private static final int REQUESTS = Integer.getInteger("perf.requests", 100);
	private static final int JOINS = Integer.getInteger("perf.joins", 200);

	private static final Path REPORT_FOLDER = Paths.get("target", "performance");

	/** Clients of one game, the first one sends the updates. */
	private record Table(String code, List<PerformanceClient> clients) {

		PerformanceClient host() {
			return clients.get(0);
		}

		void close() {
			clients.forEach(PerformanceClient::close);
		}
	}

	@LocalServerPort
	private int port;

	private String wsUrl;
	private StandardWebSocketClient wsClient;
	private HttpClient httpClient;

	@DynamicPropertySource
	static void database(DynamicPropertyRegistry registry) throws IOException {
		Files.createDirectories(REPORT_FOLDER);
		Path database = REPORT_FOLDER.resolve("performance.sqlite").toAbsolutePath();
		Files.deleteIfExists(database);
		registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + database);
	}

	@BeforeEach
	void setUp() {
		wsUrl = "ws://localhost:" + port + "/";
		wsClient = PerformanceClient.webSocketClient();
		httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
				.connectTimeout(Duration.ofSeconds(10)).build();
	}

	@AfterAll
	static void writeReport() throws IOException {
		PerformanceReport.write(REPORT_FOLDER.resolve("report.md"));
	}

	@Test
	@Order(1)
	void broadcastSmallGame() throws Exception {
		updateScenario("websocket update, small game", TABLE_CLIENTS, 0);
	}

	@Test
	@Order(2)
	void broadcastLargeGame() throws Exception {
		updateScenario("websocket update, large game", 4, LARGE_GAME_SIZE);
	}

	@Test
	@Order(3)
	void concurrentGames() throws Exception {
		int clientsPerGame = 4;
		ExecutorService executor = Executors.newFixedThreadPool(GAMES);
		CountDownLatch ready = new CountDownLatch(GAMES);
		CountDownLatch start = new CountDownLatch(1);
		try {
			List<Future<long[]>> futures = new ArrayList<>();
			for (int i = 0; i < GAMES; i++) {
				futures.add(executor.submit(() -> {
					boolean counted = false;
					Table table = null;
					try {
						table = joinTable("perf-games-", clientsPerGame);
						JsonObject game = gameOfSize(table.host().game(), MEDIUM_GAME_SIZE);
						GameTemplate template = GameTemplate.websocket(table.code(), game);
						long revision = runUpdates(table, template, revision(game), Math.min(WARMUP, 5), null);
						ready.countDown();
						counted = true;
						start.await();
						long[] latencies = new long[GAME_UPDATES];
						runUpdates(table, template, revision, GAME_UPDATES, latencies);
						return latencies;
					} finally {
						if (!counted) {
							ready.countDown();
						}
						if (table != null) {
							table.close();
						}
					}
				}));
			}
			assertThat(ready.await(5, TimeUnit.MINUTES)).as("games ready").isTrue();
			long begin = System.nanoTime();
			start.countDown();
			long[] latencies = collect(futures);
			PerformanceReport.add("concurrent games",
					GAMES + " games x " + clientsPerGame + " clients, ~" + kb(MEDIUM_GAME_SIZE) + " KB",
					System.nanoTime() - begin, latencies);
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	@Order(4)
	void restReads() throws Exception {
		Table table = joinTable("perf-rest-read-", 1);
		ExecutorService executor = Executors.newFixedThreadPool(CONCURRENCY);
		try {
			JsonObject game = gameOfSize(table.host().game(), LARGE_GAME_SIZE);
			assertThat(post(table.code(), GameTemplate.rest(game).with(revision(game) + 1)).statusCode())
					.isEqualTo(200);

			HttpRequest request = HttpRequest.newBuilder(gameUri()).header(HttpHeaders.AUTHORIZATION, table.code())
					.GET().build();
			for (int i = 0; i < WARMUP; i++) {
				assertThat(send(request).statusCode()).isEqualTo(200);
			}

			List<Future<long[]>> futures = new ArrayList<>();
			CountDownLatch start = new CountDownLatch(1);
			for (int i = 0; i < CONCURRENCY; i++) {
				futures.add(executor.submit(() -> {
					start.await();
					long[] latencies = new long[REQUESTS];
					for (int j = 0; j < REQUESTS; j++) {
						long begin = System.nanoTime();
						assertThat(send(request).statusCode()).isEqualTo(200);
						latencies[j] = System.nanoTime() - begin;
					}
					return latencies;
				}));
			}
			long begin = System.nanoTime();
			start.countDown();
			long[] latencies = collect(futures);
			PerformanceReport.add("REST GET /game", CONCURRENCY + " threads, ~" + kb(LARGE_GAME_SIZE) + " KB",
					System.nanoTime() - begin, latencies);
		} finally {
			executor.shutdownNow();
			table.close();
		}
	}

	@Test
	@Order(5)
	void restWrites() throws Exception {
		int listeners = 2;
		Table table = joinTable("perf-rest-write-", listeners);
		try {
			JsonObject game = gameOfSize(table.host().game(), LARGE_GAME_SIZE);
			GameTemplate template = GameTemplate.rest(game);
			long revision = revision(game);
			long[] latencies = new long[UPDATES];
			long begin = 0;
			for (int i = -WARMUP; i < UPDATES; i++) {
				if (i == 0) {
					begin = System.nanoTime();
				}
				revision++;
				long sent = System.nanoTime();
				assertThat(post(table.code(), template.with(revision)).statusCode()).isEqualTo(200);
				long answered = System.nanoTime();
				for (PerformanceClient client : table.clients()) {
					client.await("game", revision);
				}
				if (i >= 0) {
					latencies[i] = answered - sent;
				}
			}
			PerformanceReport.add("REST POST /game",
					"sequential, " + listeners + " listeners, ~" + kb(LARGE_GAME_SIZE) + " KB",
					System.nanoTime() - begin, latencies);
		} finally {
			table.close();
		}
	}

	@Test
	@Order(6)
	void joins() throws Exception {
		Table table = joinTable("perf-join-", 1);
		ExecutorService executor = Executors.newFixedThreadPool(CONCURRENCY);
		try {
			String code = table.code();
			JsonObject game = gameOfSize(table.host().game(), MEDIUM_GAME_SIZE);
			assertThat(post(code, GameTemplate.rest(game).with(revision(game) + 1)).statusCode()).isEqualTo(200);
			for (int i = 0; i < WARMUP; i++) {
				PerformanceClient.join(wsClient, wsUrl, code).close();
			}

			int perThread = Math.max(1, JOINS / CONCURRENCY);
			List<Future<long[]>> futures = new ArrayList<>();
			CountDownLatch start = new CountDownLatch(1);
			for (int i = 0; i < CONCURRENCY; i++) {
				futures.add(executor.submit(() -> {
					start.await();
					long[] latencies = new long[perThread];
					for (int j = 0; j < perThread; j++) {
						long begin = System.nanoTime();
						PerformanceClient client = PerformanceClient.join(wsClient, wsUrl, code);
						latencies[j] = System.nanoTime() - begin;
						client.close();
					}
					return latencies;
				}));
			}
			long begin = System.nanoTime();
			start.countDown();
			long[] latencies = collect(futures);
			PerformanceReport.add("websocket join",
					CONCURRENCY + " threads, connect + request-game, ~" + kb(MEDIUM_GAME_SIZE) + " KB",
					System.nanoTime() - begin, latencies);
		} finally {
			executor.shutdownNow();
			table.close();
		}
	}

	private void updateScenario(String scenario, int clientCount, int gameSize) throws Exception {
		Table table = joinTable("perf-table-", clientCount);
		try {
			JsonObject game = gameOfSize(table.host().game(), gameSize);
			GameTemplate template = GameTemplate.websocket(table.code(), game);
			long revision = runUpdates(table, template, revision(game), WARMUP, null);
			long[] latencies = new long[UPDATES];
			long begin = System.nanoTime();
			runUpdates(table, template, revision, UPDATES, latencies);
			PerformanceReport.add(scenario, clientCount + " clients, ~" + kb(template.size) + " KB",
					System.nanoTime() - begin, latencies);
		} finally {
			table.close();
		}
	}

	/**
	 * The host sends the updates one after another, each latency lasts until all
	 * other clients received the update. Returns the last revision.
	 */
	private static long runUpdates(Table table, GameTemplate template, long revision, int count, long[] latencies)
			throws Exception {
		List<PerformanceClient> receivers = table.clients().subList(1, table.clients().size());
		for (int i = 0; i < count; i++) {
			revision++;
			long sent = System.nanoTime();
			table.host().send(template.with(revision));
			long received = sent;
			for (PerformanceClient receiver : receivers) {
				received = Math.max(received, receiver.await("game", revision).nanos());
			}
			if (latencies != null) {
				latencies[i] = received - sent;
			}
		}
		return revision;
	}

	private Table joinTable(String prefix, int count) throws Exception {
		String code = prefix + UUID.randomUUID();
		List<PerformanceClient> clients = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			clients.add(PerformanceClient.join(wsClient, wsUrl, code));
		}
		return new Table(code, clients);
	}

	private URI gameUri() {
		return URI.create("http://localhost:" + port + "/game");
	}

	private HttpResponse<Void> post(String code, String body) throws Exception {
		return send(HttpRequest.newBuilder(gameUri()).header(HttpHeaders.AUTHORIZATION, code)
				.header(HttpHeaders.CONTENT_TYPE, "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
				.build());
	}

	private HttpResponse<Void> send(HttpRequest request) throws Exception {
		return httpClient.send(request, HttpResponse.BodyHandlers.discarding());
	}

	/**
	 * Four characters plus global achievements as filler, many small values like a
	 * long campaign.
	 */
	private static JsonObject gameOfSize(JsonObject base, int size) {
		JsonObject game = base.deepCopy();
		if (size <= 0) {
			return game;
		}
		JsonArray characters = new JsonArray();
		for (int i = 1; i <= 4; i++) {
			JsonObject character = buildMinimalCharacter();
			character.addProperty("number", i);
			characters.add(character);
		}
		game.add("characters", characters);
		if (!game.has("party") || !game.get("party").isJsonObject()) {
			game.add("party", new JsonObject());
		}
		JsonArray achievements = new JsonArray();
		game.getAsJsonObject("party").add("globalAchievementsList", achievements);
		int index = 0;
		while (game.toString().length() < size) {
			for (int i = 0; i < 500; i++) {
				achievements.add("achievement-" + index++);
			}
		}
		return game;
	}

	private static long revision(JsonObject game) {
		return game.has("revision") && !game.get("revision").isJsonNull() ? game.get("revision").getAsLong() : 0;
	}

	private static long[] collect(List<Future<long[]>> futures) throws Exception {
		List<long[]> parts = new ArrayList<>();
		int total = 0;
		for (Future<long[]> future : futures) {
			long[] part = future.get();
			parts.add(part);
			total += part.length;
		}
		long[] all = new long[total];
		int offset = 0;
		for (long[] part : parts) {
			System.arraycopy(part, 0, all, offset, part.length);
			offset += part.length;
		}
		return all;
	}

	private static int kb(int bytes) {
		return Math.max(1, bytes / 1024);
	}

}
