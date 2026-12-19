package de.champonthis.ghs.server;

import static de.champonthis.ghs.server.TestUtils.connectAndRequestGame;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

import com.google.gson.JsonObject;

import de.champonthis.ghs.server.TestUtils.TestHandler;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"ghs-server.maxConnections=2", "ghs-server.joinTimeout=1", "server.forward-headers-strategy=native" })
@ActiveProfiles("test")
class ConnectionLimitTests {

	@LocalServerPort
	private int port;

	private final StandardWebSocketClient client = new StandardWebSocketClient();

	private TestHandler connect(String address) throws Exception {
		WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
		headers.add("X-Forwarded-For", address);
		TestHandler handler = new TestHandler();
		handler.session = client.execute(handler, headers, URI.create("ws://localhost:" + port + "/"))
				.get(5, TimeUnit.SECONDS);
		return handler;
	}

	private TestHandler join(String address) throws Exception {
		TestHandler handler = connect(address);
		if (handler.session.isOpen()) {
			JsonObject request = new JsonObject();
			request.addProperty("type", "request-game");
			request.addProperty("code", "limit-" + UUID.randomUUID());
			handler.session.sendMessage(new TextMessage(request.toString()));
		}
		return handler;
	}

	@Test
	void connectionsPerAddressAreLimited() throws Exception {
		TestHandler first = join("203.0.113.1");
		TestHandler second = join("203.0.113.1");
		assertThat(first.waitForType("game", 5)).isNotNull();
		assertThat(second.waitForType("game", 5)).isNotNull();
		TestHandler third = connect("203.0.113.1");
		assertThat(third.waitForClose(5).getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());

		TestHandler other = join("203.0.113.2");
		assertThat(other.waitForType("game", 5)).isNotNull();
		second.session.close();
		Thread.sleep(200);
		TestHandler again = join("203.0.113.1");
		assertThat(again.waitForType("game", 5)).isNotNull();
		assertThat(first.session.isOpen()).isTrue();

		first.session.close();
		again.session.close();
		other.session.close();
	}

	@Test
	void connectionsWithoutGameAreClosed() throws Exception {
		TestHandler idle = connect("203.0.113.3");
		TestHandler joined = connectAndRequestGame("join-" + UUID.randomUUID(), client, "ws://localhost:" + port + "/");
		assertThat(joined.waitForType("game", 5)).isNotNull();

		assertThat(idle.waitForClose(5).getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());
		assertThat(joined.waitForClose(1)).isNull();
		joined.session.close();
	}

}
