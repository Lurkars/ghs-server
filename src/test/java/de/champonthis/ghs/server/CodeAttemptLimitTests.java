package de.champonthis.ghs.server;

import static de.champonthis.ghs.server.TestUtils.connectAndRequestGame;
import static de.champonthis.ghs.server.TestUtils.restGet;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.client.RestClient;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

import com.google.gson.JsonObject;

import de.champonthis.ghs.server.TestUtils.TestHandler;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"ghs-server.codeAttemptLimit=3", "ghs-server.codeAttemptDelay=0" })
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class CodeAttemptLimitTests {

	@LocalServerPort
	private int port;

	private JsonObject message(String type, String code) {
		JsonObject message = new JsonObject();
		message.addProperty("type", type);
		message.addProperty("code", code);
		return message;
	}

	private TestHandler send(StandardWebSocketClient client, JsonObject message) throws Exception {
		TestHandler handler = new TestHandler();
		handler.session = client.execute(handler, "ws://localhost:" + port + "/").get(5, TimeUnit.SECONDS);
		handler.session.sendMessage(new TextMessage(message.toString()));
		return handler;
	}

	@Test
	void invalidGameCodesBlockFurtherAttempts() throws Exception {
		StandardWebSocketClient client = new StandardWebSocketClient();
		String wsUrl = "ws://localhost:" + port + "/";
		// creating a game counts as attempt
		String gameCode = "limit-" + UUID.randomUUID();
		TestHandler joined = connectAndRequestGame(gameCode, client, wsUrl);
		assertThat(joined.waitForType("game", 5)).isNotNull();

		TestHandler invalid = send(client, message("ping", "wrong-1"));
		assertThat(invalid.waitForType("error", 5).get("message").getAsString()).startsWith("Invalid game code");
		send(client, message("ping", "wrong-2")).waitForType("error", 5);

		// blocked: no answer for any game code, also not for the valid one
		TestHandler blocked = send(client, message("ping", gameCode));
		assertThat(blocked.waitForType("error", 5).get("message").getAsString())
				.startsWith("Too many invalid game codes");
		assertThat(blocked.waitForType("ping", 1)).isNull();

		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.AUTHORIZATION, "wrong-3");
		RestClient restClient = RestClient.builder().baseUrl("http://localhost:" + port)
				.defaultStatusHandler(status -> true, (request, response) -> {
				}).build();
		assertThat(restGet(restClient, "/game", headers).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

		headers.set(HttpHeaders.AUTHORIZATION, gameCode);
		assertThat(restGet(restClient, "/game", headers).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

		// a session which already joined the game keeps working
		joined.session.sendMessage(new TextMessage(message("ping", gameCode).toString()));
		assertThat(joined.waitForType("ping", 5)).isNotNull();
		joined.session.close();
	}

	@Test
	void permissionCodesOfOtherGamesCountAsAttempts() throws Exception {
		StandardWebSocketClient client = new StandardWebSocketClient();
		String wsUrl = "ws://localhost:" + port + "/";
		String otherCode = "other-" + UUID.randomUUID();
		TestHandler other = connectAndRequestGame(otherCode, client, wsUrl);
		assertThat(other.waitForType("game", 5)).isNotNull();
		String gameCode = "limit-" + UUID.randomUUID();
		TestHandler admin = connectAndRequestGame(gameCode, client, wsUrl);
		assertThat(admin.waitForType("game", 5)).isNotNull();

		JsonObject permissionsPayload = new JsonObject();
		permissionsPayload.addProperty("code", otherCode);
		permissionsPayload.add("permissions", new JsonObject());
		JsonObject permissions = message("permissions", gameCode);
		permissions.add("payload", permissionsPayload);

		admin.session.sendMessage(new TextMessage(permissions.toString()));
		assertThat(admin.waitForType("error", 5).get("message").getAsString())
				.isEqualTo("'game code' already in use");
		admin.session.sendMessage(new TextMessage(permissions.toString()));
		assertThat(admin.waitForType("error", 5).get("message").getAsString())
				.startsWith("Too many invalid game codes");

		other.session.close();
	}

}
