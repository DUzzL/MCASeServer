package de.mcaseserver.web.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Hashing waits at most 500 ms for a permit; after that the caller is told that the panel is busy (HTTP 503). */
@Timeout(120)
class PasswordHasherBusyTest {
	private static final String PASSWORD = "correct-horse-battery-staple";

	private static long millis(PasswordHasher hasher) throws Exception {
		long start = System.nanoTime();
		hasher.hash(PASSWORD);
		return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
	}

	private static int slowMemory;

	/** Parameters that make one hash take at least the given time on this machine (calibrated once). */
	private static synchronized PasswordHasher slowHasher(long atLeastMillis, int maxConcurrent) throws Exception {
		if (slowMemory == 0) {
			// Iterations stay at 10, the highest value a stored hash may use; memory grows up to the parse limit of
			// 1 GiB. Fast machines (for example Apple Silicon) need more than 128 MiB to reach the target.
			int memory = 16_384;
			while (memory < 1_048_576 && millis(new PasswordHasher(memory, 10, 1, 1)) < atLeastMillis) {
				memory *= 2;
			}
			slowMemory = memory;
		}
		return new PasswordHasher(slowMemory, 10, 1, maxConcurrent);
	}

	/** Starts a hash and returns once it holds the permit (it keeps running in the background). */
	private static Future<String> startHolding(ExecutorService pool, PasswordHasher hasher) throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		Future<String> future = pool.submit(() -> {
			started.countDown();
			return hasher.hash(PASSWORD);
		});
		assertTrue(started.await(5, TimeUnit.SECONDS));
		// Give the thread time to take the permit before the second caller arrives.
		Thread.sleep(100);
		return future;
	}

	@Test
	void aSecondHashIsRefusedAsBusyAfterAboutHalfASecond() throws Exception {
		PasswordHasher hasher = slowHasher(3_000, 1);
		ExecutorService pool = Executors.newCachedThreadPool();
		try {
			Future<String> holder = startHolding(pool, hasher);
			long start = System.nanoTime();
			assertThrows(PasswordHasher.BusyException.class, () -> hasher.hash(PASSWORD));
			long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
			assertTrue(waited >= 400, "the caller waits for a permit first: " + waited + " ms");
			assertTrue(waited < 2_000, "but not longer than the bounded wait: " + waited + " ms");
			assertNotNull(holder.get(60, TimeUnit.SECONDS), "the holder is not affected");
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void verifyAndDummyVerifyAreRefusedAsBusyToo() throws Exception {
		PasswordHasher hasher = slowHasher(3_000, 1);
		String stored = new PasswordHasher(16_384, 1, 1, 1).hash(PASSWORD);
		ExecutorService pool = Executors.newCachedThreadPool();
		try {
			Future<String> holder = startHolding(pool, hasher);
			assertThrows(PasswordHasher.BusyException.class, () -> hasher.verify(PASSWORD, stored));
			assertThrows(PasswordHasher.BusyException.class, () -> hasher.verifyDummy(PASSWORD));
			holder.get(60, TimeUnit.SECONDS);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void aHashThatFinishesWithinTheWaitReleasesThePermitForTheWaiter() throws Exception {
		// Pick the strongest setting whose single hash stays well below the 500 ms wait.
		PasswordHasher hasher = null;
		for (int memory = 8_192; memory <= 131_072; memory *= 2) {
			PasswordHasher candidate = new PasswordHasher(memory, 1, 1, 1);
			if (millis(candidate) > 150) {
				break;
			}
			hasher = candidate;
		}
		if (hasher == null) {
			hasher = new PasswordHasher(8_192, 1, 1, 1);
		}
		PasswordHasher shared = hasher;
		ExecutorService pool = Executors.newCachedThreadPool();
		try {
			Future<String> holder = startHolding(pool, shared);
			String second = shared.hash(PASSWORD);
			assertNotNull(second);
			assertNotNull(holder.get(10, TimeUnit.SECONDS));
			assertTrue(shared.verify(PASSWORD, second));
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void permitsAreReleasedAfterABusyRefusal() throws Exception {
		PasswordHasher hasher = slowHasher(3_000, 1);
		ExecutorService pool = Executors.newCachedThreadPool();
		try {
			Future<String> holder = startHolding(pool, hasher);
			assertThrows(PasswordHasher.BusyException.class, () -> hasher.hash(PASSWORD));
			holder.get(60, TimeUnit.SECONDS);
			// After the holder is done the hasher works again.
			assertEquals(true, hasher.verify(PASSWORD, hasher.hash(PASSWORD)));
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void anInterruptedWaitIsReportedAsBusyAndKeepsTheInterruptFlag() throws Exception {
		PasswordHasher hasher = slowHasher(3_000, 1);
		ExecutorService pool = Executors.newCachedThreadPool();
		try {
			Future<String> holder = startHolding(pool, hasher);
			Thread.currentThread().interrupt();
			try {
				assertThrows(PasswordHasher.BusyException.class, () -> hasher.hash(PASSWORD));
				assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag is kept");
			} finally {
				Thread.interrupted();
			}
			holder.get(60, TimeUnit.SECONDS);
		} finally {
			pool.shutdownNow();
		}
	}
}
