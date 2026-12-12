package de.champonthis.ghs.server.performance;

import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import jakarta.websocket.ContainerProvider;
import jakarta.websocket.WebSocketContainer;

/**
 * A lightweight websocket client: received games are not parsed, only type and
 * revision are read, so the client costs little CPU in the shared JVM.
 */
class PerformanceClient extends TextWebSocketHandler {

	record Received(String type, long revision, long nanos, String raw) {
	}

	/**
	 * A game message with a replaceable revision, serialized once instead of for
	 * each update.
	 */
	static final class GameTemplate {

		private final String before;
		private final String rest;
		private final String after;
		final int size;

		GameTemplate(String before, JsonObject game, String after) {
			JsonObject copy = game.deepCopy();
			copy.remove("revision");
			String body = copy.toString();
			this.before = before + "{\"revision\":";
			this.rest = body.equals("{}") ? "}" : "," + body.substring(1);
			this.after = after;
			this.size = with(0).length();
		}

		static GameTemplate websocket(String code, JsonObject game) {
			return new GameTemplate("{\"type\":\"game\",\"code\":" + new JsonPrimitive(code) + ",\"payload\":", game,
					"}");
		}

		static GameTemplate rest(JsonObject game) {
			return new GameTemplate("", game, "");
		}

		String with(long revision) {
			return before + revision + rest + after;
		}
	}

	static final long TIMEOUT_MILLIS = 10_000;

	private final BlockingQueue<Received> received = new LinkedBlockingQueue<>();
	private final String code;
	private WebSocketSession session;
	private JsonObject game;

	private PerformanceClient(String code) {
		this.code = code;
	}

	static StandardWebSocketClient webSocketClient() {
		WebSocketContainer container = ContainerProvider.getWebSocketContainer();
		container.setDefaultMaxTextMessageBufferSize(2 * 1024 * 1024);
		return new StandardWebSocketClient(container);
	}

	static PerformanceClient connect(StandardWebSocketClient client, String url, String code) throws Exception {
		PerformanceClient performanceClient = new PerformanceClient(code);
		performanceClient.session = client.execute(performanceClient, url).get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
		return performanceClient;
	}

	static PerformanceClient join(StandardWebSocketClient client, String url, String code) throws Exception {
		PerformanceClient performanceClient = connect(client, url, code);
		performanceClient.game = performanceClient.requestGame();
		return performanceClient;
	}

	JsonObject game() {
		return game;
	}

	JsonObject requestGame() throws Exception {
		JsonObject request = new JsonObject();
		request.addProperty("type", "request-game");
		request.addProperty("code", code);
		send(request.toString());
		Received game = await("game", Long.MIN_VALUE);
		return JsonParser.parseString(game.raw()).getAsJsonObject().getAsJsonObject("payload");
	}

	void send(String message) throws IOException {
		session.sendMessage(new TextMessage(message));
	}

	/**
	 * Waits for a message of the type, games older than {@code minRevision} are
	 * skipped, other types too.
	 */
	Received await(String type, long minRevision) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MILLIS);
		while (true) {
			long remaining = deadline - System.nanoTime();
			Received message = remaining > 0 ? received.poll(remaining, TimeUnit.NANOSECONDS) : null;
			if (message == null) {
				throw new AssertionError("no '" + type + "' (revision >= " + minRevision + ") within "
						+ TIMEOUT_MILLIS + "ms for game code " + code);
			} else if (message.type().equals("error")) {
				throw new AssertionError("server error for game code " + code + ": " + message.raw());
			} else if (message.type().equals(type) && message.revision() >= minRevision) {
				return message;
			}
		}
	}

	void close() {
		try {
			session.close(CloseStatus.NORMAL);
		} catch (IOException e) {
			// already closed
		}
	}

	@Override
	protected void handleTextMessage(WebSocketSession session, TextMessage message) {
		long nanos = System.nanoTime();
		String payload = message.getPayload();
		String type = stringValue(payload, "\"type\":\"");
		received.add(new Received(type != null ? type : "", revision(payload), nanos, payload));
	}

	private static String stringValue(String json, String key) {
		int start = json.indexOf(key);
		if (start < 0) {
			return null;
		}
		start += key.length();
		int end = json.indexOf('"', start);
		return end < 0 ? null : json.substring(start, end);
	}

	// revision is the first field of a game, so its first occurrence belongs to the payload
	private static long revision(String json) {
		int start = json.indexOf("\"revision\":");
		if (start < 0) {
			return -1;
		}
		start += "\"revision\":".length();
		int end = start;
		while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) {
			end++;
		}
		return end > start ? Long.parseLong(json.substring(start, end)) : -1;
	}

}
