package de.champonthis.ghs.server.businesslogic;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Limits the attempts with unknown game codes (invalid codes and created games)
 * per address, so game codes cannot be guessed and public servers cannot be
 * flooded with games.
 */
@Component
public class AccessGuard implements DisposableBean {

	private final int limit;
	private final long windowMillis;
	private final long delayMillis;
	private final Map<String, Attempts> attempts = new ConcurrentHashMap<>();
	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
		Thread thread = new Thread(runnable, "ghs-access-guard");
		thread.setDaemon(true);
		return thread;
	});

	public AccessGuard(
			@Value("${ghs-server.codeAttemptLimit:20}") int limit,
			@Value("${ghs-server.codeAttemptMinutes:10}") int minutes,
			@Value("${ghs-server.codeAttemptDelay:1000}") long delayMillis) {
		this.limit = limit;
		this.windowMillis = TimeUnit.MINUTES.toMillis(Math.max(1, minutes));
		this.delayMillis = Math.max(0, delayMillis);
		scheduler.scheduleWithFixedDelay(this::removeExpired, windowMillis, windowMillis, TimeUnit.MILLISECONDS);
	}

	private static class Attempts {
		private final long start;
		private int count;

		Attempts(long start) {
			this.start = start;
		}
	}

	private boolean expired(Attempts value, long now) {
		return now - value.start >= windowMillis;
	}

	public boolean blocked(String address) {
		if (limit <= 0) {
			return false;
		}
		Attempts value = attempts.get(address);
		return value != null && !expired(value, System.currentTimeMillis()) && value.count >= limit;
	}

	/**
	 * Counts an attempt with an unknown game code (invalid or new game).
	 */
	public void attempt(String address) {
		if (limit <= 0) {
			return;
		}
		long now = System.currentTimeMillis();
		attempts.compute(address, (key, value) -> {
			Attempts result = value == null || expired(value, now) ? new Attempts(now) : value;
			result.count++;
			return result;
		});
	}

	/**
	 * Runs the rejection of an attempt delayed, without blocking the calling
	 * thread.
	 */
	public void delayed(Runnable runnable) {
		if (delayMillis == 0) {
			runnable.run();
		} else {
			scheduler.schedule(runnable, delayMillis, TimeUnit.MILLISECONDS);
		}
	}

	private void removeExpired() {
		long now = System.currentTimeMillis();
		attempts.values().removeIf(value -> expired(value, now));
	}

	@Override
	public void destroy() {
		scheduler.shutdownNow();
	}

}
