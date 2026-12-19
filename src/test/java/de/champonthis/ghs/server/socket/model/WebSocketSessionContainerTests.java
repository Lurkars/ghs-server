package de.champonthis.ghs.server.socket.model;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

class WebSocketSessionContainerTests {

	@Test
	void closesSessionsWhichCannotKeepUp() throws Exception {
		WebSocketSession session = mock(WebSocketSession.class);
		when(session.isOpen()).thenReturn(true);
		CountDownLatch sending = new CountDownLatch(1);
		CountDownLatch stalled = new CountDownLatch(1);
		doAnswer(invocation -> {
			sending.countDown();
			stalled.await(5, TimeUnit.SECONDS);
			return null;
		}).when(session).sendMessage(any());
		WebSocketSessionContainer container = new WebSocketSessionContainer(1, session, "address", 100);

		// a single message larger than the limit is sent
		container.send(new TextMessage("x".repeat(150)));
		sending.await(5, TimeUnit.SECONDS);
		container.send(new TextMessage("x".repeat(60)));
		verify(session, never()).close(any());

		container.send(new TextMessage("x".repeat(60)));
		verify(session, timeout(1000)).close(CloseStatus.SESSION_NOT_RELIABLE);
		stalled.countDown();
	}

	@Test
	void closingSessionsWhichCannotKeepUpDoesNotBlockTheSender() throws Exception {
		WebSocketSession session = mock(WebSocketSession.class);
		when(session.isOpen()).thenReturn(true);
		CountDownLatch sending = new CountDownLatch(1);
		CountDownLatch stalled = new CountDownLatch(1);
		doAnswer(invocation -> {
			sending.countDown();
			stalled.await(5, TimeUnit.SECONDS);
			return null;
		}).when(session).sendMessage(any());
		// the close frame waits for the stalled send
		doAnswer(invocation -> {
			stalled.await(5, TimeUnit.SECONDS);
			return null;
		}).when(session).close(any());
		WebSocketSessionContainer container = new WebSocketSessionContainer(1, session, "address", 100);

		container.send(new TextMessage("x".repeat(60)));
		sending.await(5, TimeUnit.SECONDS);
		container.send(new TextMessage("x".repeat(60)));
		assertTimeoutPreemptively(Duration.ofSeconds(1), () -> container.send(new TextMessage("x".repeat(60))));
		verify(session, timeout(1000)).close(CloseStatus.SESSION_NOT_RELIABLE);
		stalled.countDown();
	}

	@Test
	void closesFailingSessionsOnlyOnce() throws Exception {
		WebSocketSession session = mock(WebSocketSession.class);
		when(session.isOpen()).thenReturn(true);
		doThrow(new IOException("broken pipe")).when(session).sendMessage(any());
		doThrow(new IllegalStateException("remote endpoint busy")).when(session).close(any());
		WebSocketSessionContainer container = new WebSocketSessionContainer(1, session, "address", 100);

		container.send(new TextMessage("x"));
		verify(session, after(500).times(1)).close(CloseStatus.SESSION_NOT_RELIABLE);

		container.close(CloseStatus.POLICY_VIOLATION);
		verify(session, after(200).times(1)).close(any());
	}

}
