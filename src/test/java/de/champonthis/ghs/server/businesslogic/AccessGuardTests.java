package de.champonthis.ghs.server.businesslogic;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class AccessGuardTests {

	@Test
	void blocksAnAddressAfterTheLimit() {
		AccessGuard guard = new AccessGuard(2, 10, 0);
		guard.attempt("10.0.0.1");
		assertThat(guard.blocked("10.0.0.1")).isFalse();
		guard.attempt("10.0.0.1");
		assertThat(guard.blocked("10.0.0.1")).isTrue();
		assertThat(guard.blocked("10.0.0.2")).isFalse();
		guard.destroy();
	}

	@Test
	void isDisabledWithoutLimit() {
		AccessGuard guard = new AccessGuard(0, 10, 0);
		for (int i = 0; i < 100; i++) {
			guard.attempt("10.0.0.1");
		}
		assertThat(guard.blocked("10.0.0.1")).isFalse();
		guard.destroy();
	}

	@Test
	void runsRejectionsDelayed() throws InterruptedException {
		AccessGuard guard = new AccessGuard(2, 10, 200);
		CountDownLatch latch = new CountDownLatch(1);
		long start = System.currentTimeMillis();
		guard.delayed(latch::countDown);
		assertThat(latch.getCount()).isEqualTo(1);
		assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(System.currentTimeMillis() - start).isGreaterThanOrEqualTo(190);
		guard.destroy();
	}

	@Test
	void countsConcurrentAttemptsAtomically() {
		AccessGuard guard = new AccessGuard(5, 10, 0);
		assertThat(IntStream.range(0, 200).parallel().filter(i -> guard.attempt("10.0.0.1")).count()).isEqualTo(5);
		assertThat(guard.blocked("10.0.0.1")).isTrue();
		guard.destroy();
	}

	@Test
	void countsAddressesOfAnIpv6NetworkTogether() {
		assertThat(AccessGuard.key("10.0.0.1")).isEqualTo("10.0.0.1");
		assertThat(AccessGuard.key("2001:db8:1:2::1")).isEqualTo("2001:db8:1:2:0:0:0:0/64");
		assertThat(AccessGuard.key("::ffff:10.0.0.1")).isEqualTo("::ffff:10.0.0.1");
		assertThat(AccessGuard.key("not:an:address")).isEqualTo("not:an:address");

		AccessGuard guard = new AccessGuard(2, 10, 0);
		assertThat(guard.attempt("2001:db8:1:2::1")).isTrue();
		assertThat(guard.attempt("2001:db8:1:2::2")).isTrue();
		assertThat(guard.attempt("2001:db8:1:2:ffff::3")).isFalse();
		assertThat(guard.blocked("2001:db8:1:3::1")).isFalse();
		guard.destroy();
	}

}
