package de.champonthis.ghs.server;

import static de.champonthis.ghs.server.TestUtils.assertRevisionViaRest;
import static de.champonthis.ghs.server.TestUtils.buildMinimalCharacter;
import static de.champonthis.ghs.server.TestUtils.connectAndRequestGame;
import static de.champonthis.ghs.server.TestUtils.patch;
import static de.champonthis.ghs.server.TestUtils.restGet;
import static de.champonthis.ghs.server.TestUtils.restPost;
import static de.champonthis.ghs.server.TestUtils.sendGamePatch;
import static de.champonthis.ghs.server.TestUtils.sendGameUpdate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import de.champonthis.ghs.server.TestUtils.TestHandler;
import de.champonthis.ghs.server.businesslogic.JsonPatch;
import de.champonthis.ghs.server.businesslogic.Manager;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ServerTests {

	@Autowired
	private Manager manager;

	@LocalServerPort
	private int port;

	private RestClient restClient;

	private StandardWebSocketClient wsClient;
	private String wsUrl;

	// Each test uses a unique code to avoid cross-test state
	private String gameCode;

	// websocket timeouts
	private final int defaultTimeout = 5;
	private final int shortTimeout = 1;

	@BeforeEach
	void setUp() {
		wsUrl = "ws://localhost:" + port + "/";
		wsClient = new StandardWebSocketClient();
		gameCode = "happy-" + UUID.randomUUID();

		restClient = RestClient.builder()
				.baseUrl("http://localhost:" + port)
				.defaultStatusHandler(status -> true, (request, response) -> {
				})
				.build();
	}

	@AfterEach
	void tearDown() {
	}

	/**
	 * The core client loop: connect, get game, send several updates with
	 * increasing revisions. Each update must be accepted and the
	 * final state must reflect the last write.
	 */
	@Test
	void sequentialGameUpdatesAreAccepted() throws Exception {
		TestUtils.TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);

		JsonObject game = handler.waitForType("game", defaultTimeout);
		assertThat(game).isNotNull();

		JsonObject payload = game.getAsJsonObject("payload").deepCopy();
		long revision = payload.get("revision").getAsLong();

		// Send three sequential updates (sender does not receive its own broadcast)
		for (int i = 1; i <= 3; i++) {
			payload.addProperty("revision", revision + i);
			sendGameUpdate(handler.session, gameCode, payload);
			Thread.sleep(100);
		}

		// Use REST GET (synchronous) to verify the persisted revision
		assertRevisionViaRest(gameCode, revision + 3, restClient);

		handler.session.close();
	}

	/**
	 * When a client sends a game payload whose revision equals the server's current
	 * revision, the server only takes its playSeconds: it does not store the
	 * payload's other fields and does not advance the revision. A payload with
	 * another state crossed another client's update, so the sender gets the
	 * current game back, marked as rejected.
	 */
	@Test
	void sameRevisionUpdateOnlyRefreshesPlaySeconds() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);

		JsonObject game = handler.waitForType("game", defaultTimeout);
		assertThat(game).isNotNull();

		JsonObject payload = game.getAsJsonObject("payload").deepCopy();
		long revision = payload.get("revision").getAsLong();
		long originalPlaySeconds = payload.get("playSeconds").getAsLong();
		int originalRound = payload.get("round").getAsInt();

		// Send with the same revision, a changed playSeconds, and a changed round
		long updatedPlaySeconds = originalPlaySeconds + 60;
		payload.addProperty("revision", revision);
		payload.addProperty("playSeconds", updatedPlaySeconds);
		payload.addProperty("round", originalRound + 5); // must be ignored
		sendGameUpdate(handler.session, gameCode, payload);

		JsonObject rejected = handler.waitForType("game", defaultTimeout);
		assertThat(rejected).as("Sender must get the current game back").isNotNull();
		assertThat(rejected.get("rejected").getAsBoolean()).isTrue();
		assertThat(rejected.getAsJsonObject("payload").get("round").getAsInt()).isEqualTo(originalRound);
		assertThat(rejected.getAsJsonObject("payload").get("revision").getAsLong()).isEqualTo(revision);

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		ResponseEntity<String> resp = restGet(restClient, "/game", headers);
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

		assertNotNull(resp.getBody());
		JsonObject updatedPayload = JsonParser.parseString(resp.getBody()).getAsJsonObject();
		assertThat(updatedPayload.get("revision").getAsLong())
				.as("Revision must not advance for a ping update")
				.isEqualTo(revision);
		assertThat(updatedPayload.get("playSeconds").getAsLong())
				.as("playSeconds must be refreshed by the ping")
				.isEqualTo(updatedPlaySeconds);
		assertThat(updatedPayload.get("round").getAsInt())
				.as("Other fields must not change for a ping update")
				.isEqualTo(originalRound);

		handler.session.close();
	}

	/**
	 * A same revision update with the server's state (only playSeconds changed)
	 * is a time-sync, the sender gets nothing back.
	 */
	@Test
	void sameRevisionPingIsNotRejected() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);

		JsonObject game = handler.waitForType("game", defaultTimeout);
		assertThat(game).isNotNull();

		JsonObject payload = game.getAsJsonObject("payload").deepCopy();
		long playSeconds = payload.get("playSeconds").getAsLong() + 60;
		payload.addProperty("playSeconds", playSeconds);
		payload.addProperty("server", false);
		sendGameUpdate(handler.session, gameCode, payload);

		assertThat(handler.waitForType("game", shortTimeout)).as("A ping must not be rejected").isNull();

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		ResponseEntity<String> resp = restGet(restClient, "/game", headers);
		assertThat(JsonParser.parseString(resp.getBody()).getAsJsonObject().get("playSeconds").getAsLong())
				.isEqualTo(playSeconds);

		handler.session.close();
	}

	/**
	 * A REST update with the server's revision but another state is a conflict.
	 */
	@Test
	void sameRevisionRestUpdateWithOtherStateConflicts() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);

		JsonObject game = handler.waitForType("game", defaultTimeout);
		assertThat(game).isNotNull();

		JsonObject payload = game.getAsJsonObject("payload").deepCopy();
		int round = payload.get("round").getAsInt();

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);
		ResponseEntity<String> samePing = restPost(restClient, "/game", payload.toString(), headers);
		assertThat(samePing.getStatusCode()).isEqualTo(HttpStatus.OK);

		payload.addProperty("round", round + 1);
		ResponseEntity<String> conflict = restPost(restClient, "/game", payload.toString(), headers);
		assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

		ResponseEntity<String> resp = restGet(restClient, "/game", headers);
		assertThat(JsonParser.parseString(resp.getBody()).getAsJsonObject().get("round").getAsInt()).isEqualTo(round);

		handler.session.close();
	}

	@Test
	void requestGameAnnouncesPatchCapability() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = handler.waitForType("game", defaultTimeout);
		assertThat(game.getAsJsonArray("capabilities").toString()).contains("game-patch");
		handler.session.close();
	}

	/**
	 * A patch is applied onto the server's game as the next revision: the sender
	 * gets an ack, the other clients get the whole game as before.
	 */
	@Test
	void gamePatchIsAppliedAndBroadcast() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = clientA.waitForType("game", defaultTimeout).getAsJsonObject("payload");
		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientB.waitForType("game", defaultTimeout);
		long revision = game.get("revision").getAsLong();
		int round = game.get("round").getAsInt();

		sendGamePatch(clientA.session, gameCode, patch("[{\"op\": \"test\", \"path\": \"/round\", \"value\": " + round
				+ "}, {\"op\": \"replace\", \"path\": \"/round\", \"value\": " + (round + 5) + "}]"), 1, "game");

		JsonObject ack = clientA.waitForType("game-patch-ack", defaultTimeout);
		assertThat(ack.get("seq").getAsInt()).isEqualTo(1);
		assertThat(ack.get("revision").getAsLong()).isEqualTo(revision + 1);

		JsonObject broadcast = clientB.waitForType("game", defaultTimeout);
		assertThat(broadcast.getAsJsonObject("payload").get("round").getAsInt()).isEqualTo(round + 5);
		assertThat(broadcast.getAsJsonObject("payload").get("revision").getAsLong()).isEqualTo(revision + 1);
		assertThat(broadcast.getAsJsonArray("undoinfo").get(0).getAsString()).isEqualTo("patchTest");
		assertThat(clientA.waitForType("game", shortTimeout)).as("Sender gets no game").isNull();

		assertRevisionViaRest(gameCode, revision + 1, restClient);
		clientA.session.close();
		clientB.session.close();
	}

	@Test
	void conflictingGamePatchIsRejected() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = clientA.waitForType("game", defaultTimeout).getAsJsonObject("payload");
		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientB.waitForType("game", defaultTimeout);
		long revision = game.get("revision").getAsLong();
		int round = game.get("round").getAsInt();

		sendGamePatch(clientA.session, gameCode, patch("[{\"op\": \"test\", \"path\": \"/round\", \"value\": " + (round + 1)
				+ "}, {\"op\": \"replace\", \"path\": \"/round\", \"value\": " + (round + 5) + "}]"), 7, "game");

		JsonObject rejected = clientA.waitForType("game", defaultTimeout);
		assertThat(rejected.get("rejected").getAsBoolean()).isTrue();
		assertThat(rejected.get("seq").getAsInt()).isEqualTo(7);
		assertThat(rejected.get("reason").getAsString()).isEqualTo("conflict");
		assertThat(rejected.getAsJsonObject("payload").get("round").getAsInt()).isEqualTo(round);
		assertThat(clientB.waitForType("game", shortTimeout)).as("Nothing changed for others").isNull();

		assertRevisionViaRest(gameCode, revision, restClient);
		clientA.session.close();
		clientB.session.close();
	}

	/**
	 * Two patches built on the same game, changing different fields, both land.
	 */
	@Test
	void crossingGamePatchesOfDifferentFieldsBothApply() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = clientA.waitForType("game", defaultTimeout).getAsJsonObject("payload");
		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientB.waitForType("game", defaultTimeout);
		long revision = game.get("revision").getAsLong();
		int round = game.get("round").getAsInt();
		int level = game.get("level").getAsInt();

		sendGamePatch(clientA.session, gameCode, patch("[{\"op\": \"test\", \"path\": \"/round\", \"value\": " + round
				+ "}, {\"op\": \"replace\", \"path\": \"/round\", \"value\": " + (round + 1) + "}]"), 1, "game");
		sendGamePatch(clientB.session, gameCode, patch("[{\"op\": \"test\", \"path\": \"/level\", \"value\": " + level
				+ "}, {\"op\": \"replace\", \"path\": \"/level\", \"value\": " + (level + 2) + "}]"), 1, "game");

		assertThat(clientA.waitForType("game-patch-ack", defaultTimeout)).isNotNull();
		assertThat(clientB.waitForType("game-patch-ack", defaultTimeout)).isNotNull();

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		JsonObject result = JsonParser.parseString(restGet(restClient, "/game", headers).getBody()).getAsJsonObject();
		assertThat(result.get("round").getAsInt()).isEqualTo(round + 1);
		assertThat(result.get("level").getAsInt()).isEqualTo(level + 2);
		assertThat(result.get("revision").getAsLong()).isEqualTo(revision + 2);

		clientA.session.close();
		clientB.session.close();
	}

	@Test
	void gamePatchKeepsTheKindOfChangeForOthers() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = clientA.waitForType("game", defaultTimeout).getAsJsonObject("payload");
		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientB.waitForType("game", defaultTimeout);
		int round = game.get("round").getAsInt();

		sendGamePatch(clientA.session, gameCode,
				patch("[{\"op\": \"replace\", \"path\": \"/round\", \"value\": " + (round + 1) + "}]"), 1, "game-undo");

		JsonObject undo = clientB.waitForType("game-undo", defaultTimeout);
		assertThat(undo).isNotNull();
		assertThat(undo.get("revision").getAsInt()).isEqualTo(3);

		clientA.session.close();
		clientB.session.close();
	}

	/**
	 * Disconnect a client, reconnect with the same game code, and verify the
	 * server still returns the correct persisted state.
	 */
	@Test
	void gameStateIsPersistedAcrossDisconnect() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);

		JsonObject game = handler.waitForType("game", defaultTimeout);
		assertThat(game).isNotNull();

		JsonObject payload = game.getAsJsonObject("payload").deepCopy();
		long revision = payload.get("revision").getAsLong();
		int round = 7;
		int level = 4;
		String edition = "gh";
		payload.addProperty("revision", revision + 1);
		payload.addProperty("round", round);
		payload.addProperty("level", level);
		payload.addProperty("edition", edition);
		sendGameUpdate(handler.session, gameCode, payload);
		Thread.sleep(200);

		// Disconnect and verify via REST (no session state involved, purely DB)
		handler.session.close();
		Thread.sleep(300);

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		ResponseEntity<String> resp = restGet(restClient, "/game", headers);
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

		assertNotNull(resp.getBody());
		JsonObject persisted = JsonParser.parseString(resp.getBody()).getAsJsonObject();
		assertThat(persisted.get("revision").getAsLong()).isEqualTo(revision + 1);
		assertThat(persisted.get("round").getAsInt()).isEqualTo(round);
		assertThat(persisted.get("level").getAsInt()).isEqualTo(level);
		assertThat(persisted.get("edition").getAsString()).isEqualTo(edition);
	}

	/**
	 * When client A sends a game update, client B (connected to the same game) must
	 * receive it.
	 */
	@Test
	void gameUpdateIsBroadcastToAllClients() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject gameA = clientA.waitForType("game", defaultTimeout);
		assertThat(gameA).isNotNull();

		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientB.waitForType("game", defaultTimeout); // discard initial state

		// Client B sends an update
		JsonObject payload = gameA.getAsJsonObject("payload").deepCopy();
		long revision = payload.get("revision").getAsLong();
		int round = 5;
		payload.addProperty("revision", revision + 1);
		payload.addProperty("round", round);
		sendGameUpdate(clientB.session, gameCode, payload);

		// Client A must receive the broadcast (skip any "requestUpdate" message)
		JsonObject broadcast = clientA.waitForType("game", defaultTimeout);
		assertThat(broadcast).isNotNull();
		assertThat(broadcast.getAsJsonObject("payload").get("revision").getAsLong())
				.isEqualTo(revision + 1);
		assertThat(broadcast.getAsJsonObject("payload").get("round").getAsInt())
				.isEqualTo(round);

		clientA.session.close();
		clientB.session.close();
	}

	/**
	 * A full-access code creates a restricted child code that may only modify
	 * the round/state. Attempting to change the scenario via the restricted code
	 * must be rejected with an error.
	 */
	@Test
	void restrictedCodeCannotUpdateForbiddenFields() throws Exception {
		String restrictedCode = "restricted-" + UUID.randomUUID();

		// Full-access client creates the game
		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject gameMsg = admin.waitForType("game", defaultTimeout);
		assertThat(gameMsg).isNotNull();

		// Admin issues a restricted permission code (round=true, scenario=false)
		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", restrictedCode);
		JsonObject permissions = new JsonObject();
		permissions.addProperty("round", true);
		permissions.addProperty("scenario", false);
		permissions.addProperty("characters", true);
		permissions.addProperty("monsters", true);
		permissions.addProperty("elements", true);
		permissions.addProperty("lootDeck", true);
		permissions.addProperty("level", true);
		permissions.addProperty("attackModifiers", true);
		permissions.addProperty("party", true);
		permissionsPayload.add("permissions", permissions);

		JsonObject permMsg = new JsonObject();
		permMsg.addProperty("type", "permissions");
		permMsg.addProperty("code", gameCode);
		permMsg.add("payload", permissionsPayload);
		admin.session.sendMessage(new TextMessage(permMsg.toString()));
		Thread.sleep(200);

		// Restricted client connects and tries to change the scenario
		TestHandler restricted = connectAndRequestGame(restrictedCode, wsClient, wsUrl);
		JsonObject restrictedGame = restricted.waitForType("game", defaultTimeout);
		assertThat(restrictedGame).isNotNull();

		JsonObject restrictedPayload = restrictedGame.getAsJsonObject("payload").deepCopy();
		long revision = restrictedPayload.get("revision").getAsLong();
		restrictedPayload.addProperty("revision", revision + 1);

		// Set a non-null scenario object to trigger the scenario-permission check
		JsonObject fakeScenario = new JsonObject();
		fakeScenario.addProperty("index", 1);
		fakeScenario.addProperty("edition", "gh");
		restrictedPayload.add("scenario", fakeScenario);

		sendGameUpdate(restricted.session, restrictedCode, restrictedPayload);

		JsonObject errorResponse = restricted.waitForType("error", shortTimeout);
		assertThat(errorResponse).as("Restricted client must receive a permission error").isNotNull();
		assertThat(errorResponse.get("message").getAsString()).contains("Permission");

		admin.session.close();
		restricted.session.close();
	}

	/**
	 * A client can write settings and read them back.
	 */
	@Test
	void settingsCanBeWrittenAndRead() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		handler.waitForType("game", defaultTimeout);

		// Write settings using real field names from the Settings model
		JsonObject settingsPayload = new JsonObject();
		settingsPayload.addProperty("battleGoals", true); // default is false
		settingsPayload.addProperty("locale", "de"); // default is "en"
		JsonArray soundboardSounds = new JsonArray();
		JsonObject customSound = new JsonObject();
		customSound.addProperty("id", "horn");
		customSound.addProperty("src", "https://example.com/horn.ogg");
		soundboardSounds.add(customSound);
		JsonObject disabledSound = new JsonObject();
		disabledSound.addProperty("id", "gold");
		disabledSound.add("src", JsonNull.INSTANCE);
		soundboardSounds.add(disabledSound);
		settingsPayload.add("soundboardSounds", soundboardSounds);

		JsonObject settingsMsg = new JsonObject();
		settingsMsg.addProperty("type", "settings");
		settingsMsg.addProperty("code", gameCode);
		settingsMsg.add("payload", settingsPayload);
		handler.session.sendMessage(new TextMessage(settingsMsg.toString()));
		Thread.sleep(200);

		// Read them back
		JsonObject requestSettings = new JsonObject();
		requestSettings.addProperty("type", "request-settings");
		requestSettings.addProperty("code", gameCode);
		handler.session.sendMessage(new TextMessage(requestSettings.toString()));

		JsonObject settingsResponse = handler.waitForType("settings", defaultTimeout);
		assertThat(settingsResponse).isNotNull();
		assertThat(settingsResponse.getAsJsonObject("payload").get("battleGoals").getAsBoolean())
				.isTrue();
		assertThat(settingsResponse.getAsJsonObject("payload").get("locale").getAsString())
				.isEqualTo("de");
		JsonArray responseSounds = settingsResponse.getAsJsonObject("payload").getAsJsonArray("soundboardSounds");
		assertThat(responseSounds).hasSize(2);
		assertThat(responseSounds.get(0)).isEqualTo(customSound);
		JsonObject responseDisabledSound = responseSounds.get(1).getAsJsonObject();
		assertThat(responseDisabledSound.get("id").getAsString()).isEqualTo("gold");
		// null src is omitted by Gson
		assertThat(responseDisabledSound.has("src") && !responseDisabledSound.get("src").isJsonNull()).isFalse();

		handler.session.close();
	}

	/**
	 * The REST API path: POST /game with incrementing revisions must be accepted.
	 */
	@Test
	void restSequentialUpdatesAreAccepted() throws Exception {
		// Create the game via WebSocket (so revision is correctly initialized)
		TestHandler wsHandler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject wsGame = wsHandler.waitForType("game", defaultTimeout);
		assertThat(wsGame).isNotNull();
		wsHandler.session.close();

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);

		// GET the current state
		ResponseEntity<String> getResp = restGet(restClient, "/game", headers);
		assertThat(getResp.getStatusCode()).isEqualTo(HttpStatus.OK);

		assertNotNull(getResp.getBody());
		JsonObject game = JsonParser.parseString(getResp.getBody()).getAsJsonObject();
		long revision = game.get("revision").getAsLong();

		// POST three sequential updates
		for (int i = 1; i <= 3; i++) {
			game.addProperty("revision", revision + i);
			ResponseEntity<String> postResp = restPost(restClient, "/game", game.toString(), headers);
			assertThat(postResp.getStatusCode())
					.as("Sequential REST update %d should succeed", i)
					.isEqualTo(HttpStatus.OK);
		}

		// Final GET must reflect last revision
		ResponseEntity<String> finalGet = restGet(restClient, "/game", headers);
		assertThat(finalGet.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertNotNull(finalGet.getBody());
		assertThat(JsonParser.parseString(finalGet.getBody())
				.getAsJsonObject().get("revision").getAsLong())
				.isEqualTo(revision + 3);
	}

	/**
	 * Sends a game update with specific primitive field values via WebSocket and
	 * verifies that those exact values are returned by a subsequent REST GET.
	 */
	@Test
	void wsGameFieldsArePersisted() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);

		JsonObject game = handler.waitForType("game", defaultTimeout);
		assertThat(game).isNotNull();

		JsonObject payload = game.getAsJsonObject("payload").deepCopy();
		long revision = payload.get("revision").getAsLong();
		int round = 5;
		int level = 3;
		boolean solo = true;
		int playerCount = 4;
		String edition = "gh";

		payload.addProperty("revision", revision + 1);
		payload.addProperty("round", round);
		payload.addProperty("level", level);
		payload.addProperty("solo", solo);
		payload.addProperty("playerCount", playerCount);
		payload.addProperty("edition", edition);
		sendGameUpdate(handler.session, gameCode, payload);

		Thread.sleep(200);

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		ResponseEntity<String> resp = restGet(restClient, "/game", headers);
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

		assertNotNull(resp.getBody());
		JsonObject persisted = JsonParser.parseString(resp.getBody()).getAsJsonObject();
		assertThat(persisted.get("revision").getAsLong()).isEqualTo(revision + 1);
		assertThat(persisted.get("round").getAsInt()).isEqualTo(round);
		assertThat(persisted.get("level").getAsInt()).isEqualTo(level);
		assertThat(persisted.get("solo").getAsBoolean()).isEqualTo(solo);
		assertThat(persisted.get("playerCount").getAsInt()).isEqualTo(playerCount);
		assertThat(persisted.get("edition").getAsString()).isEqualTo(edition);

		handler.session.close();
	}

	/**
	 * Posts a game update with specific primitive field values via REST and
	 * verifies that those exact values are returned by a subsequent REST GET.
	 * This is the REST-path equivalent of wsGameFieldsArePersisted, ensuring
	 * both write paths exercise the same persistence logic correctly.
	 */
	@Test
	void restGameFieldsArePersisted() throws Exception {
		// Create the game via WebSocket so revision is correctly initialized
		TestHandler wsHandler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		wsHandler.waitForType("game", defaultTimeout);
		wsHandler.session.close();

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);

		ResponseEntity<String> getResp = restGet(restClient, "/game", headers);
		assertThat(getResp.getStatusCode()).isEqualTo(HttpStatus.OK);

		assertNotNull(getResp.getBody());
		JsonObject game = JsonParser.parseString(getResp.getBody()).getAsJsonObject();
		long revision = game.get("revision").getAsLong();
		int round = 7;
		int level = 2;
		boolean solo = true;
		int playerCount = 3;
		String edition = "jotl";

		game.addProperty("revision", revision + 1);
		game.addProperty("round", round);
		game.addProperty("level", level);
		game.addProperty("solo", solo);
		game.addProperty("playerCount", playerCount);
		game.addProperty("edition", edition);

		ResponseEntity<String> postResp = restPost(restClient, "/game", game.toString(), headers);
		assertThat(postResp.getStatusCode()).isEqualTo(HttpStatus.OK);

		ResponseEntity<String> finalGet = restGet(restClient, "/game", headers);
		assertThat(finalGet.getStatusCode()).isEqualTo(HttpStatus.OK);

		assertNotNull(finalGet.getBody());
		JsonObject persisted = JsonParser.parseString(finalGet.getBody()).getAsJsonObject();
		assertThat(persisted.get("revision").getAsLong()).isEqualTo(revision + 1);
		assertThat(persisted.get("round").getAsInt()).isEqualTo(round);
		assertThat(persisted.get("level").getAsInt()).isEqualTo(level);
		assertThat(persisted.get("solo").getAsBoolean()).isEqualTo(solo);
		assertThat(persisted.get("playerCount").getAsInt()).isEqualTo(playerCount);
		assertThat(persisted.get("edition").getAsString()).isEqualTo(edition);
	}

	/**
	 * Message types are parsed independent of the default locale (turkish upper
	 * case of "i" is "İ").
	 */
	@Test
	void pingWorksWithTurkishLocale() throws Exception {
		Locale defaultLocale = Locale.getDefault();
		try {
			Locale.setDefault(Locale.forLanguageTag("tr-TR"));
			TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
			handler.waitForType("game", defaultTimeout);

			JsonObject ping = new JsonObject();
			ping.addProperty("type", "ping");
			ping.addProperty("code", gameCode);
			handler.session.sendMessage(new TextMessage(ping.toString()));

			assertThat(handler.waitForType("ping", defaultTimeout)).isNotNull();
			handler.session.close();
		} finally {
			Locale.setDefault(defaultLocale);
		}
	}

	/**
	 * A ping message must elicit a pong response on the same session, containing
	 * "message":"pong" and a "serverVersion" field.
	 */
	@Test
	void pingReturnsPong() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		handler.waitForType("game", defaultTimeout);

		JsonObject ping = new JsonObject();
		ping.addProperty("type", "ping");
		ping.addProperty("code", gameCode);
		handler.session.sendMessage(new TextMessage(ping.toString()));

		JsonObject pong = handler.waitForType("ping", defaultTimeout);
		assertThat(pong).isNotNull();
		assertThat(pong.get("message").getAsString()).isEqualTo("pong");
		assertThat(pong.has("serverVersion")).isTrue();

		handler.session.close();
	}

	/**
	 * Simulates the client-side undo flow: set some fields, advance them, then
	 * send the previous state as a game-undo. Verifies that:
	 * - the state is reverted to the pre-change values
	 * - the broadcast arrives on other clients with type "game-undo" (not "game")
	 * - the undoinfo field is forwarded in the broadcast
	 * Note: the server does not implement undo logic itself — it stores whatever
	 * payload arrives and re-broadcasts it with the "game-undo" type. The client
	 * is responsible for sending the correct previous state.
	 */
	@Test
	void gameUndoRevertsStateAndBroadcastsWithCorrectType() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientA.waitForType("game", defaultTimeout);

		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject initial = clientB.waitForType("game", defaultTimeout);
		assertThat(initial).isNotNull();

		JsonObject base = initial.getAsJsonObject("payload").deepCopy();
		long revision = base.get("revision").getAsLong();
		int round1 = 5;
		int level1 = 3;
		int round2 = 8;
		int level2 = 6;

		// Update 1: set round1/level1 — this becomes the "snapshot" to restore
		JsonObject update1 = base.deepCopy();
		update1.addProperty("revision", revision + 1);
		update1.addProperty("round", round1);
		update1.addProperty("level", level1);
		sendGameUpdate(clientB.session, gameCode, update1);
		Thread.sleep(100);

		// Update 2: advance to round2/level2
		JsonObject update2 = base.deepCopy();
		update2.addProperty("revision", revision + 2);
		update2.addProperty("round", round2);
		update2.addProperty("level", level2);
		sendGameUpdate(clientB.session, gameCode, update2);
		Thread.sleep(100);

		// Verify update 2 is current
		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		ResponseEntity<String> afterUpdate2 = restGet(restClient, "/game", headers);
		assertThat(afterUpdate2.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertNotNull(afterUpdate2.getBody());
		JsonObject state2 = JsonParser.parseString(afterUpdate2.getBody()).getAsJsonObject();
		assertThat(state2.get("round").getAsInt()).isEqualTo(round2);
		assertThat(state2.get("level").getAsInt()).isEqualTo(level2);

		// Undo: send update1's state with a new revision
		JsonObject undoPayload = update1.deepCopy();
		undoPayload.addProperty("revision", revision + 3);

		JsonArray undoInfo = new JsonArray();
		undoInfo.add("serverSync");
		undoInfo.add("undo");

		JsonObject undoMsg = new JsonObject();
		undoMsg.addProperty("type", "game-undo");
		undoMsg.addProperty("code", gameCode);
		undoMsg.add("payload", undoPayload);
		undoMsg.add("undoinfo", undoInfo);
		clientB.session.sendMessage(new TextMessage(undoMsg.toString()));

		// clientA must receive the undo broadcast with the correct type and reverted
		// values
		JsonObject broadcast = clientA.waitForType("game-undo", defaultTimeout);
		assertThat(broadcast).as("Client A must receive a game-undo broadcast").isNotNull();
		assertThat(broadcast.getAsJsonArray("undoinfo").get(1).getAsString()).isEqualTo("undo");
		assertThat(broadcast.getAsJsonObject("payload").get("round").getAsInt()).isEqualTo(round1);
		assertThat(broadcast.getAsJsonObject("payload").get("level").getAsInt()).isEqualTo(level1);

		// Verify the reverted state is persisted
		ResponseEntity<String> afterUndo = restGet(restClient, "/game", headers);
		assertThat(afterUndo.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertNotNull(afterUndo.getBody());
		JsonObject reverted = JsonParser.parseString(afterUndo.getBody()).getAsJsonObject();
		assertThat(reverted.get("revision").getAsLong()).isEqualTo(revision + 3);
		assertThat(reverted.get("round").getAsInt()).as("round must be reverted by undo").isEqualTo(round1);
		assertThat(reverted.get("level").getAsInt()).as("level must be reverted by undo").isEqualTo(level1);

		clientA.session.close();
		clientB.session.close();
	}

	/**
	 * Simulates the client-side redo flow: set some fields, undo them, then redo
	 * to restore the undone state. Verifies that:
	 * - the state is restored to the post-change values after redo
	 * - the broadcast arrives on other clients with type "game-redo" (not "game")
	 * - the undoinfo field is forwarded in the broadcast
	 * Like undo, the server is a pass-through — the client sends the "future" state
	 * as the redo payload.
	 */
	@Test
	void gameRedoRestoresStateAndBroadcastsWithCorrectType() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientA.waitForType("game", defaultTimeout);

		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject initial = clientB.waitForType("game", defaultTimeout);
		assertThat(initial).isNotNull();

		JsonObject base = initial.getAsJsonObject("payload").deepCopy();
		long revision = base.get("revision").getAsLong();
		int baseRound = base.get("round").getAsInt();
		int baseLevel = base.get("level").getAsInt();
		int round1 = 5;
		int level1 = 3;

		// Update 1: set round1/level1
		JsonObject update1 = base.deepCopy();
		update1.addProperty("revision", revision + 1);
		update1.addProperty("round", round1);
		update1.addProperty("level", level1);
		sendGameUpdate(clientB.session, gameCode, update1);
		Thread.sleep(100);

		// Undo: revert to base state
		JsonObject undoPayload = base.deepCopy();
		undoPayload.addProperty("revision", revision + 2);

		JsonObject undoMsg = new JsonObject();
		undoMsg.addProperty("type", "game-undo");
		undoMsg.addProperty("code", gameCode);
		undoMsg.add("payload", undoPayload);
		clientB.session.sendMessage(new TextMessage(undoMsg.toString()));
		Thread.sleep(100);

		// Verify undo is current
		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		ResponseEntity<String> afterUndo = restGet(restClient, "/game", headers);
		assertThat(afterUndo.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertNotNull(afterUndo.getBody());
		JsonObject stateAfterUndo = JsonParser.parseString(afterUndo.getBody()).getAsJsonObject();
		assertThat(stateAfterUndo.get("round").getAsInt()).isEqualTo(baseRound);
		assertThat(stateAfterUndo.get("level").getAsInt()).isEqualTo(baseLevel);

		// Redo: re-apply update1's state
		JsonObject redoPayload = update1.deepCopy();
		redoPayload.addProperty("revision", revision + 3);

		JsonArray redoInfo = new JsonArray();
		redoInfo.add("serverSync");
		redoInfo.add("redo");

		JsonObject redoMsg = new JsonObject();
		redoMsg.addProperty("type", "game-redo");
		redoMsg.addProperty("code", gameCode);
		redoMsg.add("payload", redoPayload);
		redoMsg.add("undoinfo", redoInfo);
		clientB.session.sendMessage(new TextMessage(redoMsg.toString()));

		// clientA must receive the redo broadcast with the correct type and restored
		// values
		JsonObject broadcast = clientA.waitForType("game-redo", defaultTimeout);
		assertThat(broadcast).as("Client A must receive a game-redo broadcast").isNotNull();
		assertThat(broadcast.getAsJsonArray("undoinfo").get(1).getAsString()).isEqualTo("redo");
		assertThat(broadcast.getAsJsonObject("payload").get("round").getAsInt()).isEqualTo(round1);
		assertThat(broadcast.getAsJsonObject("payload").get("level").getAsInt()).isEqualTo(level1);

		// Verify the restored state is persisted
		ResponseEntity<String> afterRedo = restGet(restClient, "/game", headers);
		assertThat(afterRedo.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertNotNull(afterRedo.getBody());
		JsonObject restored = JsonParser.parseString(afterRedo.getBody()).getAsJsonObject();
		assertThat(restored.get("revision").getAsLong()).isEqualTo(revision + 3);
		assertThat(restored.get("round").getAsInt()).as("round must be restored by redo").isEqualTo(round1);
		assertThat(restored.get("level").getAsInt()).as("level must be restored by redo").isEqualTo(level1);

		clientA.session.close();
		clientB.session.close();
	}

	/**
	 * The "game-update" message type overwrites playSeconds but ignores all other
	 * payload fields and never advances the revision. This is a distinct server
	 * code path from the same-revision ping handled by the "game" type.
	 */
	@Test
	void gameUpdateTypeOnlySyncsPlaySeconds() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject initial = handler.waitForType("game", defaultTimeout);
		assertThat(initial).isNotNull();

		JsonObject payload = initial.getAsJsonObject("payload").deepCopy();
		long revision = payload.get("revision").getAsLong();
		long originalPlaySeconds = payload.get("playSeconds").getAsLong();
		int originalRound = 0;
		int originalLevel = 1;
		int newPlaySeconds = 120;
		int newRound = 99;
		int newLevel = 9;

		// Change several fields — only playSeconds must take effect
		long updatedPlaySeconds = originalPlaySeconds + newPlaySeconds;
		payload.addProperty("round", newRound);
		payload.addProperty("level", newLevel);
		payload.addProperty("playSeconds", updatedPlaySeconds);

		JsonObject msg = new JsonObject();
		msg.addProperty("type", "game-update");
		msg.addProperty("code", gameCode);
		msg.add("payload", payload);
		handler.session.sendMessage(new TextMessage(msg.toString()));

		Thread.sleep(200);

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		ResponseEntity<String> resp = restGet(restClient, "/game", headers);
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

		assertNotNull(resp.getBody());
		JsonObject persisted = JsonParser.parseString(resp.getBody()).getAsJsonObject();
		assertThat(persisted.get("revision").getAsLong()).as("revision must not advance").isEqualTo(revision);
		assertThat(persisted.get("round").getAsInt()).as("round must not change").isEqualTo(originalRound);
		assertThat(persisted.get("level").getAsInt()).as("level must not change").isEqualTo(originalLevel);
		assertThat(persisted.get("playSeconds").getAsLong()).as("playSeconds must be updated")
				.isEqualTo(updatedPlaySeconds);

		handler.session.close();
	}

	/**
	 * When client A sends a "settings" update, all other clients connected to the
	 * same game must receive a "settings" push with the new values.
	 */
	@Test
	void settingsUpdateIsBroadcastToOtherClients() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientA.waitForType("game", defaultTimeout);

		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientB.waitForType("game", defaultTimeout);

		JsonObject settingsPayload = new JsonObject();
		settingsPayload.addProperty("battleGoals", true);
		settingsPayload.addProperty("locale", "fr");

		JsonObject settingsMsg = new JsonObject();
		settingsMsg.addProperty("type", "settings");
		settingsMsg.addProperty("code", gameCode);
		settingsMsg.add("payload", settingsPayload);
		clientA.session.sendMessage(new TextMessage(settingsMsg.toString()));

		JsonObject broadcast = clientB.waitForType("settings", defaultTimeout);
		assertThat(broadcast).as("Client B must receive the settings broadcast").isNotNull();
		assertThat(broadcast.getAsJsonObject("payload").get("battleGoals").getAsBoolean()).isTrue();
		assertThat(broadcast.getAsJsonObject("payload").get("locale").getAsString()).isEqualTo("fr");

		clientA.session.close();
		clientB.session.close();
	}

	/**
	 * A root (unrestricted) game code gets a null permissions payload on
	 * request-game. This verifies the permissions message is sent and contains the
	 * expected shape for a root code.
	 */
	@Test
	void requestGameReturnsNullPermissionsForRootCode() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		handler.waitForType("game", defaultTimeout);

		JsonObject permissionsMsg = handler.waitForType("permissions", defaultTimeout);
		assertThat(permissionsMsg).isNotNull();
		assertThat(!permissionsMsg.has("payload") || permissionsMsg.get("payload").isJsonNull())
				.as("Root code must have null or absent permissions payload")
				.isTrue();

		handler.session.close();
	}

	/**
	 * A restricted game code gets its Permissions object back in the permissions
	 * payload on request-game, matching what was set by the admin.
	 */
	@Test
	void requestGameReturnsPermissionsForRestrictedCode() throws Exception {
		String restrictedCode = "restricted-" + UUID.randomUUID();

		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		admin.waitForType("game", defaultTimeout);
		admin.waitForType("permissions", defaultTimeout);

		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", restrictedCode);
		JsonObject permissions = new JsonObject();
		permissions.addProperty("round", true);
		permissions.addProperty("scenario", false);
		permissions.addProperty("characters", false);
		permissions.addProperty("monsters", false);
		permissions.addProperty("elements", false);
		permissions.addProperty("lootDeck", false);
		permissions.addProperty("level", false);
		permissions.addProperty("attackModifiers", false);
		permissions.addProperty("party", false);
		permissionsPayload.add("permissions", permissions);

		JsonObject permMsg = new JsonObject();
		permMsg.addProperty("type", "permissions");
		permMsg.addProperty("code", gameCode);
		permMsg.add("payload", permissionsPayload);
		admin.session.sendMessage(new TextMessage(permMsg.toString()));
		Thread.sleep(200);

		TestHandler restricted = connectAndRequestGame(restrictedCode, wsClient, wsUrl);
		restricted.waitForType("game", defaultTimeout);

		JsonObject permissionsMsg = restricted.waitForType("permissions", defaultTimeout);
		assertThat(permissionsMsg).isNotNull();
		assertThat(permissionsMsg.get("payload").isJsonNull())
				.as("Restricted code must have a non-null permissions payload")
				.isFalse();

		JsonObject receivedPerms = permissionsMsg.getAsJsonObject("payload");
		assertThat(receivedPerms.get("round").getAsBoolean()).isTrue();
		assertThat(receivedPerms.get("scenario").getAsBoolean()).isFalse();

		admin.session.close();
		restricted.session.close();
	}

	/**
	 * The companion to restrictedCodeCannotUpdateForbiddenFields: a restricted code
	 * with round=true must be able to send an update that changes only the round
	 * field without receiving a permission error.
	 */
	@Test
	void restrictedCodeCanUpdateAllowedFields() throws Exception {
		String restrictedCode = "restricted-allowed-" + UUID.randomUUID();

		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		admin.waitForType("game", defaultTimeout);
		admin.waitForType("permissions", defaultTimeout);

		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", restrictedCode);
		JsonObject permissions = new JsonObject();
		permissions.addProperty("round", true);
		permissions.addProperty("scenario", false);
		permissions.addProperty("characters", false);
		permissions.addProperty("monsters", false);
		permissions.addProperty("elements", false);
		permissions.addProperty("lootDeck", false);
		permissions.addProperty("level", false);
		permissions.addProperty("attackModifiers", false);
		permissions.addProperty("party", false);
		permissionsPayload.add("permissions", permissions);

		JsonObject permMsg = new JsonObject();
		permMsg.addProperty("type", "permissions");
		permMsg.addProperty("code", gameCode);
		permMsg.add("payload", permissionsPayload);
		admin.session.sendMessage(new TextMessage(permMsg.toString()));
		Thread.sleep(200);

		TestHandler restricted = connectAndRequestGame(restrictedCode, wsClient, wsUrl);
		JsonObject restrictedGame = restricted.waitForType("game", defaultTimeout);
		assertThat(restrictedGame).isNotNull();
		restricted.waitForType("permissions", defaultTimeout);

		JsonObject payload = restrictedGame.getAsJsonObject("payload").deepCopy();
		long revision = payload.get("revision").getAsLong();
		payload.addProperty("revision", revision + 1);
		payload.addProperty("round", 3); // allowed by permissions

		sendGameUpdate(restricted.session, restrictedCode, payload);

		// Must NOT receive a permission error
		JsonObject error = restricted.waitForType("error", shortTimeout);
		assertThat(error).as("Restricted code with round=true must not get a permission error").isNull();

		assertRevisionViaRest(gameCode, revision + 1, restClient);

		admin.session.close();
		restricted.session.close();
	}

	@Test
	void joinedRestrictedCodeUsesChangedPermissions() throws Exception {
		String restrictedCode = "restricted-changed-" + UUID.randomUUID();

		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		admin.waitForType("game", defaultTimeout);
		admin.waitForType("permissions", defaultTimeout);
		sendRoundPermission(admin, restrictedCode, false);

		TestHandler restricted = connectAndRequestGame(restrictedCode, wsClient, wsUrl);
		JsonObject restrictedGame = restricted.waitForType("game", defaultTimeout);
		assertThat(restrictedGame).isNotNull();
		restricted.waitForType("permissions", defaultTimeout);
		long revision = restrictedGame.getAsJsonObject("payload").get("revision").getAsLong();

		JsonObject forbidden = restrictedGame.getAsJsonObject("payload").deepCopy();
		forbidden.addProperty("revision", revision + 1);
		forbidden.addProperty("round", 3);
		sendGameUpdate(restricted.session, restrictedCode, forbidden);
		JsonObject error = restricted.waitForType("error", shortTimeout);
		assertThat(error).as("round is not allowed yet").isNotNull();
		assertThat(error.get("message").getAsString()).contains("Permission");

		// the session joined already, the changed permissions apply without reconnecting
		sendRoundPermission(admin, restrictedCode, true);
		JsonObject allowed = restrictedGame.getAsJsonObject("payload").deepCopy();
		allowed.addProperty("revision", revision + 1);
		allowed.addProperty("round", 3);
		sendGameUpdate(restricted.session, restrictedCode, allowed);
		assertThat(restricted.waitForType("error", shortTimeout)).as("round is allowed now").isNull();
		assertRevisionViaRest(gameCode, revision + 1, restClient);

		admin.session.close();
		restricted.session.close();
	}

	private void sendRoundPermission(TestHandler admin, String restrictedCode, boolean round) throws Exception {
		JsonObject permissions = new JsonObject();
		permissions.addProperty("round", round);
		for (String permission : List.of("scenario", "characters", "monsters", "elements", "lootDeck", "level",
				"attackModifiers", "party")) {
			permissions.addProperty(permission, false);
		}
		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", restrictedCode);
		permissionsPayload.add("permissions", permissions);
		JsonObject permMsg = new JsonObject();
		permMsg.addProperty("type", "permissions");
		permMsg.addProperty("code", gameCode);
		permMsg.add("payload", permissionsPayload);
		admin.session.sendMessage(new TextMessage(permMsg.toString()));
		Thread.sleep(200);
	}

	/**
	 * POST /game?silent=true must persist the update but must NOT push a "game"
	 * broadcast to connected WebSocket clients.
	 */
	@Test
	void restSilentUpdateDoesNotBroadcast() throws Exception {
		TestHandler listener = connectAndRequestGame(gameCode, wsClient, wsUrl);
		listener.waitForType("game", defaultTimeout);

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);

		ResponseEntity<String> getResp = restGet(restClient, "/game", headers);
		assertThat(getResp.getStatusCode()).isEqualTo(HttpStatus.OK);

		assertNotNull(getResp.getBody());
		JsonObject game = JsonParser.parseString(getResp.getBody()).getAsJsonObject();
		long revision = game.get("revision").getAsLong();
		game.addProperty("revision", revision + 1);
		game.addProperty("round", 4);

		ResponseEntity<String> postResp = restPost(restClient, "/game?silent=true", game.toString(), headers);
		assertThat(postResp.getStatusCode()).isEqualTo(HttpStatus.OK);

		// Listener must NOT receive a broadcast
		JsonObject broadcast = listener.waitForType("game", shortTimeout);
		assertThat(broadcast).as("silent=true must not broadcast to WS clients").isNull();

		// But the update must be persisted
		assertRevisionViaRest(gameCode, revision + 1, restClient);

		listener.session.close();
	}

	/**
	 * POST /game/initiative must update the named character's initiative, advance
	 * the game revision by 1, and persist the change.
	 */
	@Test
	void restInitiativeUpdatesCharacterAndAdvancesRevision() throws Exception {
		TestHandler wsHandler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		wsHandler.waitForType("game", defaultTimeout);
		wsHandler.session.close();

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);

		ResponseEntity<String> getResp = restGet(restClient, "/game", headers);
		assertThat(getResp.getStatusCode()).isEqualTo(HttpStatus.OK);

		assertNotNull(getResp.getBody());
		JsonObject game = JsonParser.parseString(getResp.getBody()).getAsJsonObject();
		long revision = game.get("revision").getAsLong();

		// Add a character and save
		game.getAsJsonArray("characters").add(buildMinimalCharacter());
		game.addProperty("revision", revision + 1);

		ResponseEntity<String> setupResp = restPost(restClient, "/game", game.toString(), headers);
		assertThat(setupResp.getStatusCode()).isEqualTo(HttpStatus.OK);

		// POST initiative for player number 1
		JsonObject initiativePayload = new JsonObject();
		initiativePayload.addProperty("playerNumber", 1);
		initiativePayload.addProperty("initiative", 25);

		ResponseEntity<String> initResp = restPost(restClient, "/game/initiative", initiativePayload.toString(), headers);
		assertThat(initResp.getStatusCode()).isEqualTo(HttpStatus.OK);

		// Verify revision advanced and initiative was persisted
		ResponseEntity<String> finalGet = restGet(restClient, "/game", headers);
		assertThat(finalGet.getStatusCode()).isEqualTo(HttpStatus.OK);

		assertNotNull(finalGet.getBody());
		JsonObject persisted = JsonParser.parseString(finalGet.getBody()).getAsJsonObject();
		assertThat(persisted.get("revision").getAsLong()).isEqualTo(revision + 2);
		assertThat(persisted.getAsJsonArray("characters").get(0).getAsJsonObject()
				.get("initiative").getAsInt()).isEqualTo(25);
	}

	/**
	 * A POST /game with a revision lower than the server's current revision must be
	 * rejected with 400 Bad Request.
	 */
	@Test
	void restStaleRevisionIsRejected() throws Exception {
		TestHandler wsHandler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		wsHandler.waitForType("game", defaultTimeout);
		wsHandler.session.close();

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);

		ResponseEntity<String> getResp = restGet(restClient, "/game", headers);
		JsonObject game = JsonParser.parseString(getResp.getBody()).getAsJsonObject();
		long revision = game.get("revision").getAsLong();

		// Advance the server's revision
		game.addProperty("revision", revision + 1);
		restPost(restClient, "/game", game.toString(), headers);

		// Now POST with the old (stale) revision
		game.addProperty("revision", revision);
		ResponseEntity<String> staleResp = restPost(restClient, "/game", game.toString(), headers);
		assertThat(staleResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
	}

	/**
	 * The backup endpoint requires ghs-server.backup.path to be set. Without it,
	 * any POST /backup/{filename} must return 501 Not Implemented.
	 */
	@Test
	void backupEndpointReturnsNotImplementedWithoutConfig() {
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_JSON);
		ResponseEntity<String> resp = restPost(restClient, "/backup/test.json", "{}", headers);
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_IMPLEMENTED);
	}

	/**
	 * A WS game update whose revision is lower than the server's current revision
	 * must produce an error message back to the sending session.
	 */
	@Test
	void wsStaleRevisionProducesError() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = handler.waitForType("game", defaultTimeout);
		assertThat(game).isNotNull();

		JsonObject payload = game.getAsJsonObject("payload").deepCopy();
		long revision = payload.get("revision").getAsLong();

		// Advance the server revision via a second WS client so we can still receive
		// the error on the first client
		TestHandler advancer = connectAndRequestGame(gameCode, wsClient, wsUrl);
		advancer.waitForType("game", defaultTimeout);
		JsonObject advPayload = payload.deepCopy();
		advPayload.addProperty("revision", revision + 1);
		sendGameUpdate(advancer.session, gameCode, advPayload);
		Thread.sleep(150);
		advancer.session.close();

		// Drain the requestUpdate that handler received when advancer joined
		handler.waitForType("requestUpdate", shortTimeout);

		// Now send the old (stale) revision — must produce an error
		sendGameUpdate(handler.session, gameCode, payload); // revision = original

		JsonObject error = handler.waitForType("error", defaultTimeout);
		assertThat(error).as("Stale WS revision must produce an error").isNotNull();
		assertThat(error.get("message").getAsString()).containsIgnoringCase("revision");

		handler.session.close();
	}

	/**
	 * When a second (non-server) client joins a game, the server sends a
	 * "requestUpdate" message to the first (server) client, asking it to push
	 * a fresh game state.
	 */
	@Test
	void newClientJoinTriggersRequestUpdateToServerSession() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientA.waitForType("game", defaultTimeout);
		clientA.waitForType("permissions", defaultTimeout);

		// Client B joins the same game
		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientB.waitForType("game", defaultTimeout);

		// Client A (server session) must receive requestUpdate
		JsonObject requestUpdate = clientA.waitForType("requestUpdate", defaultTimeout);
		assertThat(requestUpdate).as("Server session must receive requestUpdate when a new client joins").isNotNull();

		clientA.session.close();
		clientB.session.close();
	}

	/**
	 * A "game-update" message sent by one client must be broadcast with the same
	 * type to all other connected clients, carrying the updated playSeconds.
	 */
	@Test
	void gameUpdateTypeIsBroadcastToOtherClients() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject initial = clientA.waitForType("game", defaultTimeout);
		assertThat(initial).isNotNull();
		long originalPlaySeconds = initial.getAsJsonObject("payload").get("playSeconds").getAsLong();

		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientB.waitForType("game", defaultTimeout);

		// Client A sends game-update with updated playSeconds
		long updatedPlaySeconds = originalPlaySeconds + 120;
		JsonObject payload = initial.getAsJsonObject("payload").deepCopy();
		payload.addProperty("playSeconds", updatedPlaySeconds);

		JsonObject msg = new JsonObject();
		msg.addProperty("type", "game-update");
		msg.addProperty("code", gameCode);
		msg.add("payload", payload);
		clientA.session.sendMessage(new TextMessage(msg.toString()));

		// Client B must receive the game-update broadcast
		JsonObject broadcast = clientB.waitForType("game-update", defaultTimeout);
		assertThat(broadcast).as("Client B must receive game-update broadcast").isNotNull();
		assertThat(broadcast.getAsJsonObject("payload").get("playSeconds").getAsLong())
				.isEqualTo(updatedPlaySeconds);

		clientA.session.close();
		clientB.session.close();
	}

	/**
	 * POST /game/command with a valid root code must broadcast a "remoteCommand"
	 * message to all connected WebSocket clients.
	 */
	@Test
	void remoteCommandIsBroadcastToWsClients() throws Exception {
		TestHandler listener = connectAndRequestGame(gameCode, wsClient, wsUrl);
		listener.waitForType("game", defaultTimeout);

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);

		String commandId = "scroll";
		int commandX = 100;
		int commandY = 200;
		JsonObject command = new JsonObject();
		command.addProperty("id", commandId);
		command.addProperty("x", commandX);
		command.addProperty("y", commandY);

		ResponseEntity<String> resp = restPost(restClient, "/game/command", command.toString(), headers);
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

		JsonObject broadcast = listener.waitForType("remoteCommand", defaultTimeout);
		assertThat(broadcast).as("WS listener must receive remoteCommand broadcast").isNotNull();
		assertThat(broadcast.getAsJsonObject("payload").get("id").getAsString()).isEqualTo(commandId);
		assertThat(broadcast.getAsJsonObject("payload").get("x").getAsInt()).isEqualTo(commandX);

		listener.session.close();
	}

	/**
	 * POST /game/command sent using a restricted (non-root) code must be rejected
	 * with 403 Forbidden.
	 */
	@Test
	void remoteCommandForbiddenForRestrictedCode() throws Exception {
		String restrictedCode = "cmd-restricted-" + UUID.randomUUID();

		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		admin.waitForType("game", defaultTimeout);

		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", restrictedCode);
		JsonObject permissions = new JsonObject();
		permissions.addProperty("round", true);
		permissions.addProperty("scenario", false);
		permissions.addProperty("characters", false);
		permissions.addProperty("monsters", false);
		permissions.addProperty("elements", false);
		permissions.addProperty("lootDeck", false);
		permissions.addProperty("level", false);
		permissions.addProperty("attackModifiers", false);
		permissions.addProperty("party", false);
		permissionsPayload.add("permissions", permissions);

		JsonObject permMsg = new JsonObject();
		permMsg.addProperty("type", "permissions");
		permMsg.addProperty("code", gameCode);
		permMsg.add("payload", permissionsPayload);
		admin.session.sendMessage(new TextMessage(permMsg.toString()));
		Thread.sleep(200);

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, restrictedCode);
		headers.setContentType(MediaType.APPLICATION_JSON);

		JsonObject command = new JsonObject();
		command.addProperty("id", "scroll");

		ResponseEntity<String> resp = restPost(restClient, "/game/command", command.toString(), headers);
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

		admin.session.close();
	}

	/**
	 * POST /game/initiative must return 304 Not Modified when the character's
	 * initiative is already set to the requested value.
	 */
	@Test
	void restInitiativeNotModifiedWhenUnchanged() throws Exception {
		TestHandler wsHandler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		wsHandler.waitForType("game", defaultTimeout);
		wsHandler.session.close();

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);

		ResponseEntity<String> getResp = restGet(restClient, "/game", headers);
		assertNotNull(getResp.getBody());
		JsonObject game = JsonParser.parseString(getResp.getBody()).getAsJsonObject();
		long revision = game.get("revision").getAsLong();

		// Add a character
		game.getAsJsonArray("characters").add(buildMinimalCharacter());
		game.addProperty("revision", revision + 1);
		restPost(restClient, "/game", game.toString(), headers);

		JsonObject initiativePayload = new JsonObject();
		initiativePayload.addProperty("playerNumber", 1);
		initiativePayload.addProperty("initiative", 25);

		// First call must succeed and advance the revision
		ResponseEntity<String> firstResp = restPost(restClient, "/game/initiative", initiativePayload.toString(), headers);
		assertThat(firstResp.getStatusCode()).isEqualTo(HttpStatus.OK);

		// Second call with identical initiative must return 304 Not Modified
		ResponseEntity<String> secondResp = restPost(restClient, "/game/initiative", initiativePayload.toString(), headers);
		assertThat(secondResp.getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
	}

	private static boolean serverFlag(JsonObject message) {
		assertThat(message).isNotNull();
		return message.getAsJsonObject("payload").get("server").getAsBoolean();
	}

	/**
	 * Only the first session of a game is the server session, every broadcast
	 * (WS update, same revision update, REST update and REST initiative) must
	 * set the server flag for each recipient.
	 */
	@Test
	void serverFlagIsOnlySentToFirstSession() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject gameA = clientA.waitForType("game", defaultTimeout);
		assertThat(serverFlag(gameA)).isTrue();
		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		assertThat(serverFlag(clientB.waitForType("game", defaultTimeout))).isFalse();
		TestHandler clientC = connectAndRequestGame(gameCode, wsClient, wsUrl);
		assertThat(serverFlag(clientC.waitForType("game", defaultTimeout))).isFalse();

		JsonObject payload = gameA.getAsJsonObject("payload").deepCopy();
		long revision = payload.get("revision").getAsLong();
		payload.getAsJsonArray("characters").add(buildMinimalCharacter());

		// WS update
		payload.addProperty("revision", revision + 1);
		sendGameUpdate(clientC.session, gameCode, payload);
		assertThat(serverFlag(clientA.waitForType("game", defaultTimeout))).isTrue();
		assertThat(serverFlag(clientB.waitForType("game", defaultTimeout))).isFalse();

		// same revision update
		sendGameUpdate(clientC.session, gameCode, payload);
		assertThat(serverFlag(clientA.waitForType("game", defaultTimeout))).isTrue();
		assertThat(serverFlag(clientB.waitForType("game", defaultTimeout))).isFalse();

		// REST update
		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);
		payload.addProperty("revision", revision + 2);
		ResponseEntity<String> updateResp = restPost(restClient, "/game", payload.toString(), headers);
		assertThat(updateResp.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(JsonParser.parseString(updateResp.getBody()).getAsJsonObject().get("server").getAsBoolean())
				.isFalse();
		assertThat(serverFlag(clientA.waitForType("game", defaultTimeout))).isTrue();
		assertThat(serverFlag(clientB.waitForType("game", defaultTimeout))).isFalse();
		assertThat(serverFlag(clientC.waitForType("game", defaultTimeout))).isFalse();

		// REST initiative
		JsonObject initiativePayload = new JsonObject();
		initiativePayload.addProperty("playerNumber", 1);
		initiativePayload.addProperty("initiative", 25);
		ResponseEntity<String> initResp = restPost(restClient, "/game/initiative", initiativePayload.toString(),
				headers);
		assertThat(initResp.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(serverFlag(clientA.waitForType("game", defaultTimeout))).isTrue();
		assertThat(serverFlag(clientB.waitForType("game", defaultTimeout))).isFalse();
		assertThat(serverFlag(clientC.waitForType("game", defaultTimeout))).isFalse();

		clientA.session.close();
		clientB.session.close();
		clientC.session.close();
	}

	@Test
	void nextSessionBecomesServerSessionOnDisconnect() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		assertThat(serverFlag(clientA.waitForType("game", defaultTimeout))).isTrue();
		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		assertThat(serverFlag(clientB.waitForType("game", defaultTimeout))).isFalse();

		clientA.session.close();
		JsonObject update = clientB.waitForType("game-update", defaultTimeout);
		assertThat(update).isNotNull();
		assertThat(serverFlag(update)).isTrue();

		clientB.session.close();
	}

	/**
	 * A restricted code without character permissions must not be able to remove
	 * a character.
	 */
	@Test
	void restrictedCodeCannotRemoveCharacters() throws Exception {
		String restrictedCode = "restricted-remove-" + UUID.randomUUID();

		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject gameMsg = admin.waitForType("game", defaultTimeout);
		admin.waitForType("permissions", defaultTimeout);

		JsonObject adminPayload = gameMsg.getAsJsonObject("payload").deepCopy();
		long revision = adminPayload.get("revision").getAsLong();
		adminPayload.getAsJsonArray("characters").add(buildMinimalCharacter());
		adminPayload.addProperty("revision", revision + 1);
		sendGameUpdate(admin.session, gameCode, adminPayload);
		Thread.sleep(200);

		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", restrictedCode);
		JsonObject permissions = new JsonObject();
		permissions.addProperty("round", true);
		permissionsPayload.add("permissions", permissions);
		JsonObject permMsg = new JsonObject();
		permMsg.addProperty("type", "permissions");
		permMsg.addProperty("code", gameCode);
		permMsg.add("payload", permissionsPayload);
		admin.session.sendMessage(new TextMessage(permMsg.toString()));
		Thread.sleep(200);

		TestHandler restricted = connectAndRequestGame(restrictedCode, wsClient, wsUrl);
		JsonObject restrictedGame = restricted.waitForType("game", defaultTimeout);
		assertThat(restrictedGame).isNotNull();

		JsonObject payload = restrictedGame.getAsJsonObject("payload").deepCopy();
		assertThat(payload.getAsJsonArray("characters")).hasSize(1);
		payload.add("characters", new JsonArray());
		payload.addProperty("revision", revision + 2);
		sendGameUpdate(restricted.session, restrictedCode, payload);

		JsonObject error = restricted.waitForType("error", defaultTimeout);
		assertThat(error).isNotNull();
		assertThat(error.get("message").getAsString()).isEqualTo("Permission(s) missing: characters");
		assertRevisionViaRest(gameCode, revision + 1, restClient);

		admin.session.close();
		restricted.session.close();
	}

	/**
	 * Only joining a game (request-game) creates it, other messages with an
	 * unknown code are rejected.
	 */
	@Test
	void onlyRequestGameCreatesGame() throws Exception {
		TestHandler handler = new TestHandler();
		handler.session = wsClient.execute(handler, wsUrl).get(5, TimeUnit.SECONDS);
		JsonObject ping = new JsonObject();
		ping.addProperty("type", "ping");
		ping.addProperty("code", gameCode);
		handler.session.sendMessage(new TextMessage(ping.toString()));

		JsonObject error = handler.waitForType("error", defaultTimeout);
		assertThat(error).isNotNull();
		assertThat(error.get("message").getAsString()).startsWith("Invalid game code");

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);
		JsonObject initiative = new JsonObject();
		initiative.addProperty("playerNumber", 1);
		initiative.addProperty("initiative", 25);
		assertThat(restPost(restClient, "/game/initiative", initiative.toString(), headers).getStatusCode())
				.isEqualTo(HttpStatus.FORBIDDEN);
		assertThat(restPost(restClient, "/game", "{\"revision\":1}", headers).getStatusCode())
				.isEqualTo(HttpStatus.FORBIDDEN);

		// an invalid game code closes the session
		long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(defaultTimeout);
		while (handler.session.isOpen() && System.currentTimeMillis() < deadline) {
			Thread.sleep(10);
		}
		assertThat(handler.session.isOpen()).isFalse();

		// joining creates the game
		TestHandler joining = new TestHandler();
		joining.session = wsClient.execute(joining, wsUrl).get(5, TimeUnit.SECONDS);
		joining.session.sendMessage(new TextMessage(requestGame(gameCode).toString()));
		assertThat(joining.waitForType("game", defaultTimeout)).isNotNull();
		joining.session.close();
	}

	/**
	 * Games created while other games are updated must not fail on a locked sqlite
	 * database.
	 */
	@Test
	void concurrentlyCreatedAndUpdatedGamesAreStored() throws Exception {
		int games = 20;
		int updates = 5;
		ExecutorService executor = Executors.newFixedThreadPool(games);
		CountDownLatch start = new CountDownLatch(1);
		try {
			List<Future<List<HttpStatusCode>>> results = new ArrayList<>();
			for (int i = 0; i < games; i++) {
				String code = gameCode + "-" + i;
				results.add(executor.submit(() -> {
					HttpHeaders headers = new HttpHeaders();
					headers.set(HttpHeaders.AUTHORIZATION, code);
					start.await();
					List<HttpStatusCode> statuses = new ArrayList<>();
					ResponseEntity<String> created = restGet(restClient, "/game", headers);
					statuses.add(created.getStatusCode());
					if (created.getStatusCode() == HttpStatus.OK) {
						JsonObject game = JsonParser.parseString(created.getBody()).getAsJsonObject();
						long revision = game.get("revision").getAsLong();
						for (int j = 1; j <= updates; j++) {
							game.addProperty("revision", revision + j);
							statuses.add(restPost(restClient, "/game", game.toString(), headers).getStatusCode());
						}
					}
					return statuses;
				}));
			}
			start.countDown();
			for (Future<List<HttpStatusCode>> result : results) {
				assertThat(result.get(defaultTimeout * 4, TimeUnit.SECONDS)).hasSize(updates + 1)
						.containsOnly(HttpStatus.OK);
			}
		} finally {
			executor.shutdownNow();
		}
	}

	private static JsonObject requestGame(String code) {
		JsonObject request = new JsonObject();
		request.addProperty("type", "request-game");
		request.addProperty("code", code);
		return request;
	}

	/**
	 * Revisions above the limit would make the game unusable for clients (javascript
	 * numbers), they are rejected.
	 */
	@Test
	void revisionAboveLimitIsRejected() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = handler.waitForType("game", defaultTimeout);
		long revision = game.getAsJsonObject("payload").get("revision").getAsLong();

		JsonObject payload = game.getAsJsonObject("payload").deepCopy();
		payload.addProperty("revision", Manager.MAX_REVISION + 1);
		sendGameUpdate(handler.session, gameCode, payload);

		JsonObject error = handler.waitForType("error", defaultTimeout);
		assertThat(error).isNotNull();
		assertThat(error.get("message").getAsString()).isEqualTo("invalid revision");
		assertRevisionViaRest(gameCode, revision, restClient);

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);
		assertThat(restPost(restClient, "/game", payload.toString(), headers).getStatusCode())
				.isEqualTo(HttpStatus.BAD_REQUEST);

		handler.session.close();
	}

	private void createRestrictedCode(TestHandler admin, String restrictedCode, boolean settings) throws Exception {
		JsonObject permissions = new JsonObject();
		permissions.addProperty("settings", settings);
		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", restrictedCode);
		permissionsPayload.add("permissions", permissions);
		JsonObject permMsg = new JsonObject();
		permMsg.addProperty("type", "permissions");
		permMsg.addProperty("code", gameCode);
		permMsg.add("payload", permissionsPayload);
		admin.session.sendMessage(new TextMessage(permMsg.toString()));
		Thread.sleep(200);
	}

	private static JsonObject settingsMessage(String code, String locale) {
		JsonObject settingsPayload = new JsonObject();
		settingsPayload.addProperty("locale", locale);
		JsonObject settingsMsg = new JsonObject();
		settingsMsg.addProperty("type", "settings");
		settingsMsg.addProperty("code", code);
		settingsMsg.add("payload", settingsPayload);
		return settingsMsg;
	}

	/**
	 * Restricted codes may only change the shared settings with the settings
	 * permission.
	 */
	@Test
	void restrictedCodeNeedsSettingsPermission() throws Exception {
		String readOnlyCode = "settings-read-" + UUID.randomUUID();
		String writeCode = "settings-write-" + UUID.randomUUID();

		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		admin.waitForType("game", defaultTimeout);
		createRestrictedCode(admin, readOnlyCode, false);
		createRestrictedCode(admin, writeCode, true);

		TestHandler readOnly = connectAndRequestGame(readOnlyCode, wsClient, wsUrl);
		readOnly.waitForType("game", defaultTimeout);
		readOnly.session.sendMessage(new TextMessage(settingsMessage(readOnlyCode, "de").toString()));
		JsonObject error = readOnly.waitForType("error", defaultTimeout);
		assertThat(error).isNotNull();
		assertThat(error.get("message").getAsString()).isEqualTo("Settings permission missing");
		assertThat(admin.waitForType("settings", shortTimeout)).isNull();

		TestHandler write = connectAndRequestGame(writeCode, wsClient, wsUrl);
		write.waitForType("game", defaultTimeout);
		write.session.sendMessage(new TextMessage(settingsMessage(writeCode, "fr").toString()));
		JsonObject broadcast = admin.waitForType("settings", defaultTimeout);
		assertThat(broadcast).isNotNull();
		assertThat(broadcast.getAsJsonObject("payload").get("locale").getAsString()).isEqualTo("fr");

		admin.session.close();
		readOnly.session.close();
		write.session.close();
	}

	/**
	 * Permission codes must not be empty.
	 */
	@Test
	void emptyPermissionCodeIsRejected() throws Exception {
		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		admin.waitForType("game", defaultTimeout);

		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", " ");
		permissionsPayload.add("permissions", new JsonObject());
		JsonObject permMsg = new JsonObject();
		permMsg.addProperty("type", "permissions");
		permMsg.addProperty("code", gameCode);
		permMsg.add("payload", permissionsPayload);
		admin.session.sendMessage(new TextMessage(permMsg.toString()));

		JsonObject error = admin.waitForType("error", defaultTimeout);
		assertThat(error).isNotNull();
		assertThat(error.get("message").getAsString()).isEqualTo("empty 'game code'");

		admin.session.close();
	}

	/**
	 * A REST request with a new code creates the game (public server).
	 */
	@Test
	void restRequestCreatesNewGame() {
		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		ResponseEntity<String> resp = restGet(restClient, "/game", headers);
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(JsonParser.parseString(resp.getBody()).getAsJsonObject().get("revision").getAsLong())
				.isEqualTo(-1L);
	}

	/**
	 * gloomhavensecretariat#907: a client that joined game P and then has its code
	 * field changed to Q without reconnecting stamps its messages with Q. The socket
	 * stays bound to the first code it used: a game update stamped with Q (with a
	 * higher revision than Q's) must not replace Q's game, and the sender is told.
	 */
	@Test
	void sessionCannotUpdateAnotherGameCode() throws Exception {
		String otherCode = "other-" + UUID.randomUUID();

		// group Q has a game with a character
		TestHandler groupQ = connectAndRequestGame(otherCode, wsClient, wsUrl);
		JsonObject gameQ = groupQ.waitForType("game", defaultTimeout).getAsJsonObject("payload").deepCopy();
		long revisionQ = gameQ.get("revision").getAsLong() + 1;
		gameQ.addProperty("revision", revisionQ);
		JsonArray characters = new JsonArray();
		characters.add(buildMinimalCharacter());
		gameQ.add("characters", characters);
		sendGameUpdate(groupQ.session, otherCode, gameQ);
		Thread.sleep(200);
		assertThat(storedGame(otherCode).getAsJsonArray("characters")).hasSize(1);

		// group P's client joined P, then sends its own game stamped with Q
		TestHandler groupP = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject gameP = groupP.waitForType("game", defaultTimeout).getAsJsonObject("payload").deepCopy();
		gameP.addProperty("revision", revisionQ + 5);
		gameP.add("characters", new JsonArray());
		sendGameUpdate(groupP.session, otherCode, gameP);

		JsonObject error = groupP.waitForType("error", defaultTimeout);
		JsonObject storedQ = storedGame(otherCode);
		assertThat(storedQ.getAsJsonArray("characters")).as("Q's characters").hasSize(1);
		assertThat(storedQ.get("revision").getAsLong()).as("Q's revision").isEqualTo(revisionQ);
		assertThat(groupQ.waitForType("game", shortTimeout)).as("Q receives no game from P's client").isNull();
		assertThat(error).as("P's client is told its message was rejected").isNotNull();

		// the socket still belongs to P
		sendGameUpdate(groupP.session, gameCode, gameP);
		Thread.sleep(200);
		assertThat(storedGame(gameCode).get("revision").getAsLong()).isEqualTo(revisionQ + 5);

		groupP.session.close();
		groupQ.session.close();
	}

	private JsonObject storedGame(String code) {
		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, code);
		ResponseEntity<String> resp = restGet(restClient, "/game", headers);
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
		return JsonParser.parseString(resp.getBody()).getAsJsonObject();
	}

	@Test
	void revisionJumpIsLimited() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = handler.waitForType("game", defaultTimeout);
		long revision = game.getAsJsonObject("payload").get("revision").getAsLong();

		JsonObject payload = game.getAsJsonObject("payload").deepCopy();
		payload.addProperty("revision", Manager.MAX_REVISION);
		sendGameUpdate(handler.session, gameCode, payload);
		Thread.sleep(200);
		revision += Manager.MAX_REVISION_STEP;
		assertRevisionViaRest(gameCode, revision, restClient);

		JsonObject message = new JsonObject();
		message.addProperty("type", "game-patch");
		message.addProperty("code", gameCode);
		message.addProperty("seq", 1);
		message.addProperty("gameRevision", Manager.MAX_REVISION);
		message.add("payload", patch("[{\"op\": \"replace\", \"path\": \"/round\", \"value\": 2}]"));
		handler.session.sendMessage(new TextMessage(message.toString()));
		revision += Manager.MAX_REVISION_STEP;
		assertThat(handler.waitForType("game-patch-ack", defaultTimeout).get("revision").getAsLong())
				.isEqualTo(revision);

		handler.session.close();
	}

	@Test
	void tooManyPatchOperationsAreAnError() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = handler.waitForType("game", defaultTimeout);
		long revision = game.getAsJsonObject("payload").get("revision").getAsLong();
		int round = game.getAsJsonObject("payload").get("round").getAsInt();

		JsonArray operations = new JsonArray();
		for (int i = 0; i <= JsonPatch.MAX_OPERATIONS; i++) {
			operations.add(patch("[{\"op\": \"test\", \"path\": \"/round\", \"value\": " + round + "}]").get(0));
		}
		sendGamePatch(handler.session, gameCode, operations, 1, "game");

		JsonObject error = handler.waitForType("error", defaultTimeout);
		assertThat(error.get("message").getAsString()).isEqualTo("too many patch operations");
		assertThat(handler.waitForType("game", shortTimeout)).isNull();
		assertRevisionViaRest(gameCode, revision, restClient);

		handler.session.close();
	}

	@Test
	void permissionRejectionCarriesTheStoredGame() throws Exception {
		String restrictedCode = "restricted-reject-" + UUID.randomUUID();

		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject gameMsg = admin.waitForType("game", defaultTimeout);
		JsonObject adminPayload = gameMsg.getAsJsonObject("payload").deepCopy();
		long revision = adminPayload.get("revision").getAsLong();
		adminPayload.getAsJsonArray("characters").add(buildMinimalCharacter());
		adminPayload.addProperty("revision", revision + 1);
		sendGameUpdate(admin.session, gameCode, adminPayload);
		Thread.sleep(200);

		JsonObject permissions = new JsonObject();
		permissions.addProperty("round", true);
		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", restrictedCode);
		permissionsPayload.add("permissions", permissions);
		JsonObject permMsg = new JsonObject();
		permMsg.addProperty("type", "permissions");
		permMsg.addProperty("code", gameCode);
		permMsg.add("payload", permissionsPayload);
		admin.session.sendMessage(new TextMessage(permMsg.toString()));
		Thread.sleep(200);

		TestHandler restricted = connectAndRequestGame(restrictedCode, wsClient, wsUrl);
		restricted.waitForType("game", defaultTimeout);
		sendGamePatch(restricted.session, restrictedCode,
				patch("[{\"op\": \"replace\", \"path\": \"/characters/0/off\", \"value\": true},"
						+ " {\"op\": \"replace\", \"path\": \"/characters/0/health\", \"value\": 1}]"),
				1, "game");

		JsonObject rejected = restricted.waitForType("game", defaultTimeout);
		assertThat(rejected.get("rejected").getAsBoolean()).isTrue();
		assertThat(rejected.get("reason").getAsString()).isEqualTo("permission");
		JsonObject character = rejected.getAsJsonObject("payload").getAsJsonArray("characters").get(0)
				.getAsJsonObject();
		assertThat(character.get("off").getAsBoolean()).isFalse();
		assertThat(character.get("health").getAsInt()).isEqualTo(10);
		assertThat(restricted.waitForType("error", defaultTimeout).get("message").getAsString())
				.isEqualTo("Permission(s) missing: characters");
		assertRevisionViaRest(gameCode, revision + 1, restClient);

		admin.session.close();
		restricted.session.close();
	}

	@Test
	void changedPermissionsApplyToConnectedSessions() throws Exception {
		String restrictedCode = "restricted-update-" + UUID.randomUUID();
		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject adminPayload = admin.waitForType("game", defaultTimeout).getAsJsonObject("payload").deepCopy();
		long revision = adminPayload.get("revision").getAsLong();
		adminPayload.getAsJsonArray("characters").add(buildMinimalCharacter());
		adminPayload.addProperty("revision", revision + 1);
		sendGameUpdate(admin.session, gameCode, adminPayload);
		Thread.sleep(200);
		createRestrictedCode(admin, restrictedCode, false);

		TestHandler restricted = connectAndRequestGame(restrictedCode, wsClient, wsUrl);
		restricted.waitForType("game", defaultTimeout);
		JsonArray damage = patch("[{\"op\": \"replace\", \"path\": \"/characters/0/health\", \"value\": 1}]");
		sendGamePatch(restricted.session, restrictedCode, damage, 1, "game");
		assertThat(restricted.waitForType("error", defaultTimeout).get("message").getAsString())
				.isEqualTo("Permission(s) missing: characters");

		JsonObject permissions = new JsonObject();
		permissions.addProperty("characters", true);
		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", restrictedCode);
		permissionsPayload.add("permissions", permissions);
		JsonObject permMsg = new JsonObject();
		permMsg.addProperty("type", "permissions");
		permMsg.addProperty("code", gameCode);
		permMsg.add("payload", permissionsPayload);
		admin.session.sendMessage(new TextMessage(permMsg.toString()));
		Thread.sleep(200);

		sendGamePatch(restricted.session, restrictedCode, damage, 2, "game");
		assertThat(restricted.waitForType("game-patch-ack", defaultTimeout)).isNotNull();

		admin.session.close();
		restricted.session.close();
	}

	@Test
	void gameCodesPerGameAreLimited() throws Exception {
		TestHandler admin = connectAndRequestGame(gameCode, wsClient, wsUrl);
		admin.waitForType("game", defaultTimeout);
		long gameId = manager.getGameIdByGameCode(gameCode);
		for (int i = 1; i < 20; i++) {
			manager.saveGameCode(gameCode + "-" + i, "{}", gameId);
		}

		createRestrictedCode(admin, gameCode + "-new", false);
		assertThat(admin.waitForType("error", defaultTimeout).get("message").getAsString())
				.isEqualTo("too many game codes");
		assertThat(manager.getGameIdByGameCode(gameCode + "-new")).isNull();

		admin.session.close();
	}

	@Test
	void gameUpdatesOnlyTakeThePlayTime() throws Exception {
		TestHandler clientA = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = clientA.waitForType("game", defaultTimeout).getAsJsonObject("payload");
		TestHandler clientB = connectAndRequestGame(gameCode, wsClient, wsUrl);
		clientB.waitForType("game", defaultTimeout);

		JsonObject payload = new JsonObject();
		payload.addProperty("revision", game.get("revision").getAsLong());
		payload.addProperty("playSeconds", 42);
		JsonObject msg = new JsonObject();
		msg.addProperty("type", "game-update");
		msg.addProperty("code", gameCode);
		msg.add("payload", payload);
		clientA.session.sendMessage(new TextMessage(msg.toString()));

		JsonObject update = clientB.waitForType("game-update", defaultTimeout).getAsJsonObject("payload");
		assertThat(update.get("revision").getAsLong()).isEqualTo(game.get("revision").getAsLong());
		assertThat(update.get("playSeconds").getAsLong()).isEqualTo(42);
		assertThat(manager.getGame(manager.getGameIdByGameCode(gameCode)).getPlaySeconds()).isEqualTo(42);

		clientA.session.close();
		clientB.session.close();
	}

	@Test
	void invalidMessagesGetAGenericError() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		handler.waitForType("game", defaultTimeout);

		handler.session.sendMessage(new TextMessage("[\"secret\"]"));
		assertThat(handler.waitForType("error", defaultTimeout).get("message").getAsString())
				.isEqualTo("invalid message");

		handler.session.close();
	}
}
