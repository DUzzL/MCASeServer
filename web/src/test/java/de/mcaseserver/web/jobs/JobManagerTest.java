package de.mcaseserver.web.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.web.jobs.JobManager.Snapshot;
import de.mcaseserver.web.jobs.JobManager.State;
import de.mcaseserver.web.testsupport.WorldFixtures.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class JobManagerTest {
	private static final UUID OWNER = new UUID(1, 2);
	private static final Duration RETENTION = Duration.ofHours(1);

	final MutableClock clock = new MutableClock(Instant.parse("2026-10-26T12:00:00Z"));
	final List<CountDownLatch> gates = new ArrayList<>();
	JobManager jobs;

	@AfterEach
	void tearDown() {
		gates.forEach(CountDownLatch::countDown);
		if (jobs != null) {
			jobs.close();
		}
	}

	private JobManager manager(int concurrent) {
		jobs = new JobManager(clock, concurrent, RETENTION);
		return jobs;
	}

	private CountDownLatch gate() {
		CountDownLatch latch = new CountDownLatch(1);
		gates.add(latch);
		return latch;
	}

	/** Work that runs until its gate opens (or the job is cancelled). */
	private static JobManager.Work blockedUntil(CountDownLatch gate) {
		return progress -> {
			while (!gate.await(5, TimeUnit.MILLISECONDS)) {
				if (progress.cancelled()) {
					break;
				}
			}
			return new JsonObject();
		};
	}

	private static void await(BooleanSupplier condition, String what) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out waiting for " + what);
			}
			try {
				Thread.sleep(5);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
		}
	}

	private Snapshot awaitState(String id, State expected) {
		await(() -> jobs.get(id).state() == expected, "state " + expected + " of job (now " + jobs.get(id).state() + ")");
		return jobs.get(id);
	}

	private static JsonObject json(String key, int value) {
		JsonObject object = new JsonObject();
		object.addProperty(key, value);
		return object;
	}

	// ------------------------------------------------------------------ lifecycle

	@Test
	void aSuccessfulJobKeepsItsResultOwnerAndTimes() {
		manager(2);
		Snapshot submitted = jobs.submit("stats", OWNER, "Alice", progress -> {
			progress.update(3, 10, "working");
			return json("answer", 42);
		});
		assertNotNull(submitted);
		assertEquals("stats", submitted.type());
		assertEquals(OWNER, submitted.owner());
		assertEquals("Alice", submitted.ownerName());
		assertEquals(clock.instant(), submitted.created());
		assertNull(submitted.finished());
		assertNotNull(UUID.fromString(submitted.id()), "ids are random UUIDs");

		clock.advance(Duration.ofSeconds(7));
		Snapshot done = awaitState(submitted.id(), State.SUCCEEDED);
		assertEquals(42, done.result().get("answer").getAsInt());
		assertEquals(3, done.done());
		assertEquals(10, done.total());
		assertEquals("working", done.message(), "a successful job keeps its last progress message");
		assertNotNull(done.finished());
		assertFalse(done.finished().isBefore(done.created()));
	}

	@Test
	void progressIsVisibleWhileTheJobRuns() {
		manager(1);
		CountDownLatch release = gate();
		AtomicBoolean reported = new AtomicBoolean();
		Snapshot job = jobs.submit("stats", OWNER, "Alice", progress -> {
			progress.update(5, 10, "half");
			reported.set(true);
			release.await();
			progress.update(1, 2, null);
			return new JsonObject();
		});
		await(reported::get, "progress report");
		Snapshot running = jobs.get(job.id());
		assertEquals(State.RUNNING, running.state());
		assertEquals(5, running.done());
		assertEquals(10, running.total());
		assertEquals("half", running.message());
		release.countDown();
		Snapshot done = awaitState(job.id(), State.SUCCEEDED);
		assertEquals("", done.message(), "a null message reads as empty");
	}

	@Test
	void queuedJobsWaitForAFreeSlot() {
		manager(1);
		CountDownLatch release = gate();
		Snapshot first = jobs.submit("a", OWNER, "A", blockedUntil(release));
		Snapshot second = jobs.submit("b", OWNER, "B", progress -> json("b", 1));
		awaitState(first.id(), State.RUNNING);
		assertEquals(State.QUEUED, jobs.get(second.id()).state());
		release.countDown();
		awaitState(second.id(), State.SUCCEEDED);
		assertEquals(State.SUCCEEDED, jobs.get(first.id()).state());
	}

	@Test
	void anExceptionFailsTheJobAndOnlyTheTypeIsExposed() {
		manager(2);
		Snapshot io = jobs.submit("stats", OWNER, "A", progress -> {
			throw new java.io.IOException("C:\\secret\\world\\region\\r.0.0.mca (Access denied)");
		});
		Snapshot runtime = jobs.submit("stats", OWNER, "A", progress -> {
			throw new IllegalStateException("/home/mc/server/world password=hunter2");
		});
		for (Snapshot job : List.of(io, runtime)) {
			Snapshot failed = awaitState(job.id(), State.FAILED);
			assertNull(failed.result());
			assertNotNull(failed.finished());
			assertFalse(failed.message().contains("secret"));
			assertFalse(failed.message().contains("hunter2"));
			assertFalse(failed.message().contains("/"));
			assertFalse(failed.message().contains("\\"));
		}
		assertEquals("IOException", jobs.get(io.id()).message());
		assertEquals("IllegalStateException", jobs.get(runtime.id()).message());
	}

	@Test
	void anErrorFailsTheJobToo() {
		manager(1);
		Snapshot job = jobs.submit("stats", OWNER, "A", progress -> {
			throw new AssertionError("secret detail /etc/passwd");
		});
		Snapshot failed = awaitState(job.id(), State.FAILED);
		assertEquals("AssertionError", failed.message());
	}

	@Test
	void aFailedJobDoesNotBlockTheWorkerForLaterJobs() {
		manager(1);
		jobs.submit("bad", OWNER, "A", progress -> {
			throw new IllegalArgumentException("boom");
		});
		Snapshot ok = jobs.submit("good", OWNER, "A", progress -> json("ok", 1));
		awaitState(ok.id(), State.SUCCEEDED);
	}

	// ------------------------------------------------------------------ cancellation

	@Test
	void cancellingARunningJobStopsItAndEndsCancelled() {
		manager(1);
		AtomicBoolean started = new AtomicBoolean();
		Snapshot job = jobs.submit("stats", OWNER, "A", progress -> {
			started.set(true);
			while (!progress.cancelled()) {
				Thread.sleep(2);
			}
			return json("partial", 1);
		});
		await(started::get, "start");
		assertTrue(jobs.cancel(job.id()));
		Snapshot cancelled = awaitState(job.id(), State.CANCELLED);
		assertEquals("cancelled", cancelled.message());
		assertNotNull(cancelled.finished());
		assertFalse(jobs.cancel(job.id()), "a finished job cannot be cancelled again");
		assertEquals(State.CANCELLED, jobs.get(job.id()).state());
	}

	@Test
	void anExceptionDuringCancellationStillEndsCancelledNotFailed() {
		manager(1);
		AtomicBoolean started = new AtomicBoolean();
		Snapshot job = jobs.submit("stats", OWNER, "A", progress -> {
			started.set(true);
			while (!progress.cancelled()) {
				Thread.sleep(2);
			}
			throw new java.io.IOException("interrupted by cancel");
		});
		await(started::get, "start");
		assertTrue(jobs.cancel(job.id()));
		Snapshot cancelled = awaitState(job.id(), State.CANCELLED);
		assertNull(cancelled.result());
	}

	@Test
	void cancellingAQueuedJobPreventsItFromRunning() {
		manager(1);
		CountDownLatch release = gate();
		AtomicBoolean ran = new AtomicBoolean();
		Snapshot first = jobs.submit("a", OWNER, "A", blockedUntil(release));
		Snapshot second = jobs.submit("b", OWNER, "B", progress -> {
			ran.set(true);
			return new JsonObject();
		});
		awaitState(first.id(), State.RUNNING);
		assertTrue(jobs.cancel(second.id()));
		release.countDown();
		Snapshot cancelled = awaitState(second.id(), State.CANCELLED);
		assertEquals("cancelled before start", cancelled.message());
		assertFalse(ran.get(), "the work of a cancelled queued job must never run");
		assertEquals(State.SUCCEEDED, awaitState(first.id(), State.SUCCEEDED).state());
	}

	@Test
	void cancelOfUnknownIdsIsRejected() {
		manager(1);
		assertFalse(jobs.cancel("nope"));
		assertFalse(jobs.cancel(""));
		assertFalse(jobs.cancel(UUID.randomUUID().toString()));
		assertFalse(jobs.cancel(null));
	}

	@Test
	void aJobThatCompletesRightAfterCancelIsStillReportedCancelled() {
		manager(1);
		CountDownLatch release = gate();
		AtomicBoolean started = new AtomicBoolean();
		Snapshot job = jobs.submit("stats", OWNER, "A", progress -> {
			started.set(true);
			release.await();
			return json("late", 1);
		});
		await(started::get, "start");
		assertTrue(jobs.cancel(job.id()));
		assertEquals(State.CANCELLING, jobs.get(job.id()).state());
		release.countDown();
		assertEquals(State.CANCELLED, awaitState(job.id(), State.CANCELLED).state());
	}

	// ------------------------------------------------------------------ limits

	/** Eight different operators; each may hold 8 unfinished jobs, so four of them fill the global queue of 32. */
	private static UUID operator(int index) {
		return new UUID(100, index);
	}

	@Test
	void theQueueLimitRefusesFurtherJobs() {
		manager(2);
		CountDownLatch release = gate();
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 32; i++) {
			Snapshot job = jobs.submit("stats", operator(i / 8), "Op" + (i / 8), blockedUntil(release));
			assertNotNull(job, "job " + i + " must be accepted");
			ids.add(job.id());
		}
		assertNull(jobs.submit("stats", operator(4), "Op4", blockedUntil(release)), "the 33rd job must be refused");
		assertNull(jobs.submit("stats", operator(5), "Op5", blockedUntil(release)), "and stay refused");
		assertEquals(32, jobs.list().size(), "a refused job leaves no trace");

		release.countDown();
		for (String id : ids) {
			awaitState(id, State.SUCCEEDED);
		}
		assertNotNull(jobs.submit("stats", operator(4), "Op4", progress -> new JsonObject()),
				"finished jobs free their slots");
	}

	@Test
	void oneAccountMayHoldAtMostEightUnfinishedJobs() {
		manager(2);
		CountDownLatch release = gate();
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			ids.add(jobs.submit("stats", OWNER, "A", blockedUntil(release)).id());
		}
		assertNull(jobs.submit("stats", OWNER, "A", blockedUntil(release)), "the 9th job of one account is refused");
		assertNull(jobs.submitWrite("delete", OWNER, "A", blockedUntil(release)), "write jobs share the account limit");
		assertEquals(8, jobs.list().size(), "a refused job leaves no trace");
		// Other accounts are not affected by the full account.
		assertNotNull(jobs.submit("stats", operator(1), "B", blockedUntil(release)));

		release.countDown();
		for (String id : ids) {
			awaitState(id, State.SUCCEEDED);
		}
		assertNotNull(jobs.submit("stats", OWNER, "A", progress -> new JsonObject()), "finished jobs free the slots");
	}

	@Test
	void cancelledButNotYetFinishedJobsStillCountTowardsTheQueueLimit() {
		manager(1);
		CountDownLatch release = gate();
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 32; i++) {
			UUID owner = operator(i / 8);
			ids.add(jobs.submit("stats", owner, "Op" + (i / 8), blockedUntil(release)).id());
		}
		for (int i = 1; i < ids.size(); i++) {
			assertTrue(jobs.cancel(ids.get(i)));
		}
		// Regression (fixed in phase 4): submit() counts only QUEUED and RUNNING jobs, so jobs in CANCELLING (still sitting in the unbounded
		// executor queue until the single worker reaches them) no longer count: submit/cancel cycles grow the executor
		// queue and the job map without limit while one long job occupies the worker.
		assertNull(jobs.submit("stats", operator(4), "Op4", blockedUntil(release)),
				"31 cancelled jobs are still queued and must keep counting");
	}

	@Test
	void cancelledJobsOfOneAccountKeepCountingTowardsItsLimit() {
		manager(1);
		CountDownLatch release = gate();
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			ids.add(jobs.submit("stats", OWNER, "A", blockedUntil(release)).id());
		}
		for (int i = 1; i < ids.size(); i++) {
			assertTrue(jobs.cancel(ids.get(i)));
		}
		assertNull(jobs.submit("stats", OWNER, "A", blockedUntil(release)),
				"cancelled jobs behind the running one are unfinished and still count for the account");
	}

	@Test
	void onlyTheOwnerMayCancelAJobWithTheRequesterOverload() {
		manager(1);
		CountDownLatch release = gate();
		String id = jobs.submit("stats", OWNER, "A", blockedUntil(release)).id();
		UUID other = operator(7);
		assertFalse(jobs.cancel(id, other), "another operator cannot cancel");
		assertFalse(jobs.cancel(id, null), "no requester, no cancel");
		assertFalse(jobs.cancel("no-such-job", OWNER));
		assertNotEquals(State.CANCELLING, jobs.get(id).state());
		assertTrue(jobs.cancel(id, OWNER));
		awaitState(id, State.CANCELLED);
		assertFalse(jobs.cancel(id, OWNER), "a finished job cannot be cancelled again");
	}

	@Test
	void everyJobGetsItsOwnIdAndListIsNewestFirst() {
		manager(4);
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			ids.add(jobs.submit("stats", OWNER, "A", progress -> new JsonObject()).id());
			clock.advance(Duration.ofSeconds(1));
		}
		assertEquals(5, new java.util.HashSet<>(ids).size(), "ids must be unique");
		List<String> listed = jobs.list().stream().map(Snapshot::id).toList();
		assertEquals(ids.reversed(), listed);
	}

	// ------------------------------------------------------------------ retention

	@Test
	void finishedJobsAreKeptForExactlyTheRetentionPeriod() {
		manager(1);
		Snapshot job = jobs.submit("stats", OWNER, "A", progress -> json("r", 1));
		awaitState(job.id(), State.SUCCEEDED);
		Instant finished = jobs.get(job.id()).finished();
		assertEquals(clock.instant(), finished);

		clock.advance(RETENTION.minusSeconds(1));
		assertEquals(1, jobs.list().size());
		clock.advance(Duration.ofSeconds(1));
		assertEquals(1, jobs.list().size(), "at exactly the retention age the job is still there");
		assertNotNull(jobs.get(job.id()));
		clock.advance(Duration.ofNanos(1));
		assertEquals(0, jobs.list().size(), "one nanosecond later it is purged");
		assertNull(jobs.get(job.id()));
		assertFalse(jobs.cancel(job.id()));
	}

	@Test
	void retentionAlsoAppliesOnSubmitAndNeverTouchesUnfinishedJobs() {
		manager(2);
		CountDownLatch release = gate();
		Snapshot running = jobs.submit("long", OWNER, "A", blockedUntil(release));
		Snapshot quick = jobs.submit("quick", OWNER, "A", progress -> new JsonObject());
		awaitState(quick.id(), State.SUCCEEDED);
		clock.advance(RETENTION.plusHours(5));
		Snapshot newer = jobs.submit("new", OWNER, "A", progress -> new JsonObject());
		assertNotNull(newer);
		assertNull(jobs.get(quick.id()), "the finished job was purged by the submit");
		assertNotNull(jobs.get(running.id()), "an unfinished job is never purged, however old");
		assertEquals(State.RUNNING, awaitState(running.id(), State.RUNNING).state());
		release.countDown();
		awaitState(running.id(), State.SUCCEEDED);
	}

	@Test
	void retentionIsMeasuredFromTheFinishTimeNotTheCreationTime() {
		manager(1);
		CountDownLatch release = gate();
		Snapshot job = jobs.submit("long", OWNER, "A", blockedUntil(release));
		awaitState(job.id(), State.RUNNING);
		clock.advance(RETENTION.multipliedBy(3));
		release.countDown();
		awaitState(job.id(), State.SUCCEEDED);
		assertEquals(1, jobs.list().size(), "created long ago, but finished just now");
		clock.advance(RETENTION.plusSeconds(1));
		assertEquals(0, jobs.list().size());
	}

	@Test
	void atMostTwoHundredJobsAreKept() {
		manager(4);
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 250; i++) {
			Snapshot job = jobs.submit("stats", OWNER, "A", progress -> new JsonObject());
			assertNotNull(job, "job " + i);
			ids.add(job.id());
			clock.advance(Duration.ofMillis(10));
			if (i % 20 == 19) {
				// Keep the number of active jobs below the queue limit.
				awaitState(job.id(), State.SUCCEEDED);
				await(() -> jobs.list().stream().allMatch(s -> s.finished() != null), "all finished");
			}
		}
		await(() -> jobs.list().stream().allMatch(s -> s.finished() != null), "all finished");
		List<Snapshot> listed = jobs.list();
		assertEquals(200, listed.size());
		assertEquals(ids.get(249), listed.get(0).id(), "the newest job is kept");
		assertNull(jobs.get(ids.get(0)), "the oldest finished jobs are dropped first");
		assertNotNull(jobs.get(ids.get(50)));
		assertNotEquals(ids.get(0), listed.get(listed.size() - 1).id());
	}
}
