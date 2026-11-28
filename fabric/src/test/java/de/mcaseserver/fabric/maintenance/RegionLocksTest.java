package de.mcaseserver.fabric.maintenance;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class RegionLocksTest {
	private static final Path FOLDER = RegionLocks.key(Path.of("world", "region"));
	private static final long REGION_A = pack(0, 0);
	private static final long REGION_C = pack(2, 0);

	private static long pack(int x, int z) {
		return (x & 0xFFFFFFFFL) | ((z & 0xFFFFFFFFL) << 32);
	}

	private static void arm() {
		LongSet keys = new LongOpenHashSet(new long[] {REGION_A, REGION_C});
		RegionLocks.arm(Map.of(FOLDER, keys));
	}

	@AfterEach
	void release() {
		RegionLocks.release();
	}

	@Test
	void anAccessWhileArmedTripsTheNextCommit() {
		arm();
		RegionLocks.onAccess(FOLDER, REGION_C);
		assertFalse(RegionLocks.trippedAt().isEmpty());
		assertFalse(RegionLocks.tryEnterCommit());
	}

	@Test
	void accessesOutsideTheLockedRegionsAreIgnored() {
		arm();
		RegionLocks.onAccess(FOLDER, pack(5, 5));
		RegionLocks.onAccess(RegionLocks.key(Path.of("world", "entities")), REGION_A);
		assertTrue(RegionLocks.trippedAt().isEmpty());
		assertTrue(RegionLocks.tryEnterCommit());
	}

	@Test
	void anAccessDuringACommitWaitsAndThenAbortsTheLaterTransactions() throws Exception {
		arm();
		assertTrue(RegionLocks.tryEnterCommit(), "first transaction commits");
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(1);
		Thread io = new Thread(() -> {
			started.countDown();
			RegionLocks.onAccess(FOLDER, REGION_C);
			done.countDown();
		});
		io.start();
		assertTrue(started.await(5, TimeUnit.SECONDS));
		assertFalse(done.await(300, TimeUnit.MILLISECONDS), "the access waits while the commit runs");
		RegionLocks.leaveCommit();
		assertTrue(done.await(5, TimeUnit.SECONDS), "the access continues after the commit");
		io.join();
		// The server may now hold region C open with its old contents: C's own transaction must not commit.
		assertFalse(RegionLocks.trippedAt().isEmpty());
		assertFalse(RegionLocks.tryEnterCommit());
	}

	@Test
	void armingAgainClearsAnEarlierTrip() {
		arm();
		RegionLocks.onAccess(FOLDER, REGION_A);
		assertFalse(RegionLocks.tryEnterCommit());
		arm();
		assertTrue(RegionLocks.tryEnterCommit());
	}
}
