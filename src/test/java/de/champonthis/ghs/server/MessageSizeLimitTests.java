package de.champonthis.ghs.server;

import static de.champonthis.ghs.server.TestUtils.assertRevisionViaRest;
import static de.champonthis.ghs.server.TestUtils.connectAndRequestGame;
import static de.champonthis.ghs.server.TestUtils.restPost;
import static de.champonthis.ghs.server.TestUtils.sendGamePatch;
import static de.champonthis.ghs.server.TestUtils.sendGameUpdate;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import de.champonthis.ghs.server.TestUtils.TestHandler;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "ghs-server.maxMessageSize=200KB")
@ActiveProfiles("test")
class MessageSizeLimitTests {

	@LocalServerPort
	private int port;

	private final StandardWebSocketClient wsClient = new StandardWebSocketClient();
	private String wsUrl;
	private String gameCode;
	private RestClient restClient;

	@BeforeEach
	void setUp() {
		wsUrl = "ws://localhost:" + port + "/";
		gameCode = "size-" + UUID.randomUUID();
		restClient = RestClient.builder().baseUrl("http://localhost:" + port)
				.defaultStatusHandler(status -> true, (request, response) -> {
				}).build();
	}

	@Test
	void messagesUpToTheLimitAreAccepted() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = handler.waitForType("game", 5).getAsJsonObject("payload").deepCopy();
		long revision = game.get("revision").getAsLong();

		game.getAsJsonObject("party").addProperty("notes", "x".repeat(150 * 1024));
		game.addProperty("revision", revision + 1);
		sendGameUpdate(handler.session, gameCode, game);
		Thread.sleep(300);

		assertRevisionViaRest(gameCode, revision + 1, restClient);
		handler.session.sendMessage(new TextMessage("{\"type\": \"ping\", \"code\": \"" + gameCode + "\"}"));
		assertThat(handler.waitForType("ping", 5)).as("the connection is still open").isNotNull();
		handler.session.close();
	}

	@Test
	void messagesAboveTheLimitCloseTheConnection() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		handler.waitForType("game", 5);

		JsonObject message = new JsonObject();
		message.addProperty("type", "ping");
		message.addProperty("code", gameCode);
		message.addProperty("data", "x".repeat(210 * 1024));
		handler.session.sendMessage(new TextMessage(message.toString()));

		CloseStatus status = handler.waitForClose(5);
		assertThat(status).isNotNull();
		assertThat(status.getCode()).isEqualTo(CloseStatus.TOO_BIG_TO_PROCESS.getCode());
	}

	@Test
	void gamesAboveTheLimitAreRejected() throws Exception {
		TestHandler handler = connectAndRequestGame(gameCode, wsClient, wsUrl);
		JsonObject game = handler.waitForType("game", 5).getAsJsonObject("payload").deepCopy();
		long revision = game.get("revision").getAsLong();

		String notes = "x".repeat(150 * 1024);
		JsonArray patch = new JsonArray();
		JsonObject operation = new JsonObject();
		operation.addProperty("op", "add");
		operation.addProperty("path", "/party/notes");
		operation.add("value", new JsonPrimitive(notes));
		patch.add(operation);
		sendGamePatch(handler.session, gameCode, patch, 1, "game");
		assertThat(handler.waitForType("game-patch-ack", 5)).isNotNull();

		operation.addProperty("path", "/party/name");
		sendGamePatch(handler.session, gameCode, patch, 2, "game");
		assertThat(handler.waitForType("error", 5).get("message").getAsString()).isEqualTo("game too large");
		assertRevisionViaRest(gameCode, revision + 1, restClient);

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		headers.setContentType(MediaType.APPLICATION_JSON);
		game.getAsJsonObject("party").addProperty("notes", notes + notes);
		game.addProperty("revision", revision + 2);
		assertThat(restPost(restClient, "/game", game.toString(), headers).getStatusCode())
				.isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
		assertRevisionViaRest(gameCode, revision + 1, restClient);

		handler.session.close();
	}

}
