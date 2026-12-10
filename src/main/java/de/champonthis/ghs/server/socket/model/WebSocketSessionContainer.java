package de.champonthis.ghs.server.socket.model;

import java.io.IOException;

import org.apache.tomcat.websocket.Constants;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.SessionLimitExceededException;

import jakarta.websocket.Session;
import lombok.Getter;
import lombok.Setter;

@Getter
public class WebSocketSessionContainer {

	private static final int SEND_TIME_LIMIT = 5 * 1000;
	private static final int BUFFER_SIZE_LIMIT = 16 * 1024 * 1024;

	@Setter
	private volatile long gameId;
	// the first game code the session used, a session cannot switch to another game
	@Setter
	private volatile String gameCode;
	private final WebSocketSession session;
	// sessions are written from several threads (websocket handlers, REST), the decorator serializes the sends
	private final WebSocketSession sender;

	public WebSocketSessionContainer(long gameId, WebSocketSession session) {
		this.gameId = gameId;
		this.session = session;
		this.sender = new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT, BUFFER_SIZE_LIMIT);
		// sends hold the game lock, a stalled client must not block it for the default 20s
		if (session instanceof NativeWebSocketSession nativeSession) {
			Session standardSession = nativeSession.getNativeSession(Session.class);
			if (standardSession != null) {
				standardSession.getUserProperties().put(Constants.BLOCKING_SEND_TIMEOUT_PROPERTY,
						Long.valueOf(SEND_TIME_LIMIT));
			}
		}
	}

	public boolean isSession(WebSocketSession other) {
		return other != null && session.getId().equals(other.getId());
	}

	public void send(TextMessage message) throws IOException {
		try {
			sender.sendMessage(message);
		} catch (SessionLimitExceededException e) {
			// the decorator drops all further messages, closing lets the client reconnect
			IOException exception = new IOException(e.getMessage(), e);
			try {
				session.close(e.getStatus());
			} catch (IOException closeException) {
				exception.addSuppressed(closeException);
			}
			throw exception;
		}
	}

}
