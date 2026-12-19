package de.champonthis.ghs.server.businesslogic;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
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
		Attempts value = attempts.get(key(address));
		return value != null && !expired(value, System.currentTimeMillis()) && value.count >= limit;
	}

	/**
	 * Counts an attempt with an unknown game code (invalid or new game), false if
	 * it is over the limit. Counted atomically, so concurrent attempts cannot all
	 * pass an earlier check.
	 */
	public boolean attempt(String address) {
		if (limit <= 0) {
			return true;
		}
		long now = System.currentTimeMillis();
		return attempts.compute(key(address), (key, value) -> {
			Attempts result = value == null || expired(value, now) ? new Attempts(now) : value;
			result.count++;
			return result;
		}).count <= limit;
	}

	// IPv6 clients usually get a whole /64 network, its addresses count together
	public static String key(String address) {
		// only literal addresses, InetAddress would resolve host names
		if (address == null || !address.contains(":") || !address.matches("[0-9a-fA-F:.]+")) {
			return address;
		}
		try {
			byte[] bytes = InetAddress.getByName(address).getAddress();
			return bytes.length == 16
					? InetAddress.getByAddress(Arrays.copyOf(Arrays.copyOf(bytes, 8), 16)).getHostAddress() + "/64"
					: address;
		} catch (UnknownHostException e) {
			return address;
		}
	}

	/**
	 * Runs the rejection of an attempt delayed, without blocking the calling
	 * thread.
	 */
	public void delayed(Runnable runnable) {
		if (delayMillis == 0) {
			runnable.run();
		} else {
			schedule(runnable, delayMillis);
		}
	}

	public void schedule(Runnable runnable, long delayMillis) {
		scheduler.schedule(runnable, delayMillis, TimeUnit.MILLISECONDS);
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
