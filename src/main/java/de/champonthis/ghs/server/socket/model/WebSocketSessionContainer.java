package de.champonthis.ghs.server.socket.model;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.tomcat.websocket.Constants;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;

import jakarta.websocket.Session;
import lombok.Getter;
import lombok.Setter;

@Getter
public class WebSocketSessionContainer {

	private static final int SEND_TIME_LIMIT = 5 * 1000;
	// sends run outside of the game lock, a stalled client only delays its own messages
	private static final ExecutorService SENDER = Executors.newCachedThreadPool(runnable -> {
		Thread thread = new Thread(runnable, "ghs-sender");
		thread.setDaemon(true);
		return thread;
	});

	@Setter
	private volatile long gameId;
	@Setter
	private volatile String gameCode;
	// permissions of the game code, looked up once when joining
	@Setter
	private volatile String permissions;
	@Setter
	private volatile boolean rejected;
	private final WebSocketSession session;
	private final String address;
	private final long sendLimit;
	private final Queue<TextMessage> queue = new ConcurrentLinkedQueue<>();
	private final AtomicBoolean sending = new AtomicBoolean();
	private final AtomicLong queued = new AtomicLong();
	private volatile CloseStatus closing;
	private final AtomicBoolean closed = new AtomicBoolean();

	public WebSocketSessionContainer(long gameId, WebSocketSession session, String address, long sendLimit) {
		this.gameId = gameId;
		this.session = session;
		this.address = address;
		this.sendLimit = sendLimit;
		// a stalled client gets closed instead of keeping its sender thread for the default 20s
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

	// queued in order, closes sessions which cannot keep up (messages waiting over the limit), so the client reconnects
	public void send(TextMessage message) {
		if (closing != null) {
			return;
		}
		long waiting = queued.addAndGet(message.getPayloadLength());
		if (waiting > sendLimit && waiting > message.getPayloadLength()) {
			abort();
			// the sender may hang in a send, closing must not block the caller (e.g. holding the game lock)
			SENDER.execute(this::closeSession);
			return;
		}
		queue.add(message);
		flush();
	}

	private void flush() {
		if (!sending.compareAndSet(false, true)) {
			return;
		}
		SENDER.execute(() -> {
			try {
				for (TextMessage message = queue.poll(); message != null; message = queue.poll()) {
					queued.addAndGet(-message.getPayloadLength());
					session.sendMessage(message);
				}
				if (closing != null) {
					closeSession();
				}
			} catch (Exception e) {
				abort();
				closeSession();
			} finally {
				sending.set(false);
				if ((!queue.isEmpty() || closing != null && !closed.get()) && session.isOpen()) {
					flush();
				}
			}
		});
	}

	// after the queued messages, e.g. an error telling the reason
	public void close(CloseStatus status) {
		closing = status;
		flush();
	}

	private void abort() {
		closing = CloseStatus.SESSION_NOT_RELIABLE;
		queue.clear();
		queued.set(0);
	}

	private void closeSession() {
		if (closed.compareAndSet(false, true)) {
			try {
				session.close(closing);
			} catch (Exception e) {
				// already closed or the connection failed
			}
		}
	}

}
