package de.mcaseserver.web.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.mcaseserver.web.jobs.JobManager.Snapshot;
import de.mcaseserver.web.jobs.JobManager.State;
import de.mcaseserver.web.testsupport.WorldFixtures.MutableClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Write jobs: serialised execution and persisted results. */
@Timeout(60)
class JobManagerWriteTest {
	private static final UUID OWNER = new UUID(3, 4);
	private static final Duration RETENTION = Duration.ofHours(1);

	@TempDir
	Path dir;
	final MutableClock clock = new MutableClock(Instant.parse("2026-10-26T12:00:00Z"));
	final List<JobManager> managers = new ArrayList<>();
	final List<CountDownLatch> gates = new ArrayList<>();

	@AfterEach
	void tearDown() {
		gates.forEach(CountDownLatch::countDown);
		managers.forEach(JobManager::close);
	}

	private JobManager manager(int concurrent, Path resultsDir) {
		JobManager manager = new JobManager(clock, concurrent, RETENTION, resultsDir);
		managers.add(manager);
		return manager;
	}

	private CountDownLatch gate() {
		CountDownLatch latch = new CountDownLatch(1);
		gates.add(latch);
		return latch;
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

	private static Snapshot awaitFinished(JobManager jobs, String id) {
		await(() -> jobs.get(id).finished() != null, "job " + id + " to finish");
		return jobs.get(id);
	}

	/** The final record appears after the state flips (a RUNNING record comes first), so tests wait for it. */
	private static void awaitFile(Path file) {
		await(() -> {
			try {
				return Files.isRegularFile(file) && Files.readString(file).contains("\"finished\"")
						&& !Files.exists(file.resolveSibling(file.getFileName() + ".tmp"));
			} catch (IOException e) {
				return false;
			}
		}, "persisted result " + file.getFileName());
	}

	private static JsonObject json(String key, int value) {
		JsonObject object = new JsonObject();
		object.addProperty(key, value);
		return object;
	}

	// ------------------------------------------------------------------ serialisation

	@Test
	void writeJobsNeverRunConcurrentlyEvenWithManyReadWorkers() {
		JobManager jobs = manager(4, null);
		AtomicInteger running = new AtomicInteger();
		AtomicInteger maxRunning = new AtomicInteger();
		List<Integer> started = Collections.synchronizedList(new ArrayList<>());
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			int number = i;
			Snapshot job = jobs.submitWrite("delete", OWNER, "Alice", progress -> {
				int now = running.incrementAndGet();
				maxRunning.accumulateAndGet(now, Math::max);
				started.add(number);
				Thread.sleep(25);
				running.decrementAndGet();
				return json("n", number);
			});
			assertNotNull(job);
			ids.add(job.id());
		}
		for (String id : ids) {
			assertEquals(State.SUCCEEDED, awaitFinished(jobs, id).state());
		}
		assertEquals(1, maxRunning.get(), "write jobs must run strictly one after another");
		assertEquals(List.of(0, 1, 2, 3, 4, 5), started, "in submission order");
	}

	@Test
	void aRunningWriteDoesNotBlockReadJobs() {
		JobManager jobs = manager(2, null);
		CountDownLatch release = gate();
		CountDownLatch started = new CountDownLatch(1);
		Snapshot write = jobs.submitWrite("delete", OWNER, "Alice", progress -> {
			started.countDown();
			release.await();
			return new JsonObject();
		});
		await(() -> started.getCount() == 0, "write start");
		Snapshot read = jobs.submit("stats", OWNER, "Alice", progress -> json("r", 1));
		assertEquals(State.SUCCEEDED, awaitFinished(jobs, read.id()).state());
		assertEquals(State.RUNNING, jobs.get(write.id()).state());
		release.countDown();
		assertEquals(State.SUCCEEDED, awaitFinished(jobs, write.id()).state());
	}

	@Test
	void aFailedWriteDoesNotStopTheNextOne() {
		JobManager jobs = manager(2, null);
		Snapshot bad = jobs.submitWrite("delete", OWNER, "Alice", progress -> {
			throw new IllegalStateException("boom");
		});
		Snapshot good = jobs.submitWrite("delete", OWNER, "Alice", progress -> json("ok", 1));
		assertEquals(State.FAILED, awaitFinished(jobs, bad.id()).state());
		assertEquals(State.SUCCEEDED, awaitFinished(jobs, good.id()).state());
	}

	@Test
	void writeJobsCountTowardsTheSharedQueueLimit() {
		JobManager jobs = manager(2, null);
		CountDownLatch release = gate();
		for (int i = 0; i < 32; i++) {
			// Eight jobs per account fill the global queue of 32 with four accounts.
			UUID owner = new UUID(200, i / 8);
			assertNotNull(jobs.submitWrite("delete", owner, "Op" + (i / 8), progress -> {
				release.await();
				return new JsonObject();
			}), "job " + i);
		}
		UUID fresh = new UUID(200, 99);
		assertNull(jobs.submitWrite("delete", fresh, "Fresh", progress -> new JsonObject()));
		assertNull(jobs.submit("stats", fresh, "Fresh", progress -> new JsonObject()));
	}

	@Test
	void writeJobsCountTowardsThePerAccountLimit() {
		JobManager jobs = manager(2, null);
		CountDownLatch release = gate();
		for (int i = 0; i < 8; i++) {
			assertNotNull(jobs.submitWrite("delete", OWNER, "A", progress -> {
				release.await();
				return new JsonObject();
			}), "job " + i);
		}
		assertNull(jobs.submitWrite("delete", OWNER, "A", progress -> new JsonObject()));
		assertNull(jobs.submit("stats", OWNER, "A", progress -> new JsonObject()));
		assertNotNull(jobs.submit("stats", new UUID(200, 1), "B", progress -> new JsonObject()));
	}

	// ------------------------------------------------------------------ persistence

	@Test
	void aWriteResultIsPersistedAndVisibleToANewManagerOverTheSameDirectory() throws IOException {
		Path results = dir.resolve("jobs");
		JobManager first = manager(2, results);
		Snapshot submitted = first.submitWrite("delete", OWNER, "Alice", progress -> {
			progress.update(2, 3, "weiter");
			JsonObject result = json("chunksDeleted", 12);
			result.addProperty("status", "completed");
			return result;
		});
		Snapshot done = awaitFinished(first, submitted.id());
		assertEquals(State.SUCCEEDED, done.state());
		Path file = results.resolve(submitted.id() + ".json");
		awaitFile(file);
		JsonObject onDisk = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
		assertEquals(OWNER.toString(), onDisk.get("ownerUuid").getAsString());
		assertEquals("succeeded", onDisk.get("state").getAsString());
		first.close();

		JobManager second = manager(2, results);
		Snapshot reloaded = second.get(submitted.id());
		assertNotNull(reloaded, "the job survives a restart");
		assertEquals(submitted.id(), reloaded.id());
		assertEquals("delete", reloaded.type());
		assertEquals(OWNER, reloaded.owner());
		assertEquals("Alice", reloaded.ownerName());
		assertEquals(State.SUCCEEDED, reloaded.state());
		assertEquals(2, reloaded.done());
		assertEquals(3, reloaded.total());
		assertEquals(done.message(), reloaded.message());
		assertEquals(12, reloaded.result().get("chunksDeleted").getAsInt());
		assertEquals("completed", reloaded.result().get("status").getAsString());
		assertEquals(done.created(), reloaded.created());
		assertEquals(done.finished(), reloaded.finished());
		assertEquals(1, second.list().size());
		assertFalse(second.cancel(submitted.id()), "a finished job cannot be cancelled");
	}

	@Test
	void readJobsAreNotPersisted() throws IOException {
		Path results = dir.resolve("jobs");
		JobManager jobs = manager(2, results);
		Snapshot read = jobs.submit("stats", OWNER, "Alice", progress -> json("r", 1));
		awaitFinished(jobs, read.id());
		Snapshot write = jobs.submitWrite("delete", OWNER, "Alice", progress -> json("w", 1));
		awaitFinished(jobs, write.id());
		awaitFile(results.resolve(write.id() + ".json"));
		assertFalse(Files.exists(results.resolve(read.id() + ".json")));
		try (var files = Files.list(results)) {
			assertEquals(1, files.count(), "only the write result and no temp file");
		}
	}

	@Test
	void withoutAResultsDirectoryNothingIsWritten() {
		JobManager jobs = manager(1, null);
		Snapshot job = jobs.submitWrite("delete", OWNER, "Alice", progress -> json("w", 1));
		assertEquals(State.SUCCEEDED, awaitFinished(jobs, job.id()).state());
	}

	@Test
	void aFailureKeepsItsResultAndMessageAndIsPersisted() throws IOException {
		Path results = dir.resolve("jobs");
		JobManager first = manager(1, results);
		JsonObject detail = new JsonObject();
		detail.addProperty("status", "changed_since_plan");
		detail.addProperty("detail", "r.1.0: Anzahl hat sich geaendert");
		Snapshot submitted = first.submitWrite("delete", OWNER, "Alice", progress -> {
			throw new JobManager.Failure("Die Welt hat sich seit der Planung geaendert", detail);
		});
		Snapshot failed = awaitFinished(first, submitted.id());
		assertEquals(State.FAILED, failed.state());
		assertEquals("Die Welt hat sich seit der Planung geaendert", failed.message());
		assertEquals("changed_since_plan", failed.result().get("status").getAsString());
		awaitFile(results.resolve(submitted.id() + ".json"));
		first.close();

		JobManager second = manager(1, results);
		Snapshot reloaded = second.get(submitted.id());
		assertNotNull(reloaded);
		assertEquals(State.FAILED, reloaded.state());
		assertEquals(failed.message(), reloaded.message());
		assertEquals("r.1.0: Anzahl hat sich geaendert", reloaded.result().get("detail").getAsString());
	}

	@Test
	void aFailureInAReadJobKeepsItsResultToo() {
		JobManager jobs = manager(1, null);
		Snapshot job = jobs.submit("stats", OWNER, "Alice", progress -> {
			throw new JobManager.Failure("nope", json("partial", 5));
		});
		Snapshot failed = awaitFinished(jobs, job.id());
		assertEquals(State.FAILED, failed.state());
		assertEquals("nope", failed.message());
		assertEquals(5, failed.result().get("partial").getAsInt());
	}

	@Test
	void aFailureWithoutResultIsHandled() throws IOException {
		Path results = dir.resolve("jobs");
		JobManager first = manager(1, results);
		Snapshot submitted = first.submitWrite("delete", OWNER, "Alice", progress -> {
			throw new JobManager.Failure("no result", null);
		});
		Snapshot failed = awaitFinished(first, submitted.id());
		assertEquals(State.FAILED, failed.state());
		assertNull(failed.result());
		awaitFile(results.resolve(submitted.id() + ".json"));
		first.close();
		Snapshot reloaded = manager(1, results).get(submitted.id());
		assertNotNull(reloaded);
		assertNull(reloaded.result());
		assertEquals("no result", reloaded.message());
	}

	@Test
	void aPersistedResultOlderThanTheRetentionIsDeletedOnLoad() throws IOException {
		Path results = dir.resolve("jobs");
		JobManager first = manager(1, results);
		Snapshot old = first.submitWrite("delete", OWNER, "Alice", progress -> json("w", 1));
		awaitFinished(first, old.id());
		Path oldFile = results.resolve(old.id() + ".json");
		awaitFile(oldFile);
		clock.advance(RETENTION.minusMinutes(10));
		Snapshot recent = first.submitWrite("delete", OWNER, "Alice", progress -> json("w", 2));
		awaitFinished(first, recent.id());
		Path recentFile = results.resolve(recent.id() + ".json");
		awaitFile(recentFile);
		first.close();

		// The old result is now RETENTION + 5 minutes old, the recent one 15 minutes.
		clock.advance(Duration.ofMinutes(15));
		JobManager second = manager(1, results);
		assertNull(second.get(old.id()), "expired results are not reloaded");
		assertFalse(Files.exists(oldFile), "and their file is removed");
		assertNotNull(second.get(recent.id()));
		assertTrue(Files.exists(recentFile));
	}

	@Test
	void aResultAtExactlyTheRetentionAgeIsStillLoaded() throws IOException {
		Path results = dir.resolve("jobs");
		JobManager first = manager(1, results);
		Snapshot job = first.submitWrite("delete", OWNER, "Alice", progress -> json("w", 1));
		awaitFinished(first, job.id());
		awaitFile(results.resolve(job.id() + ".json"));
		first.close();
		clock.advance(RETENTION);
		assertNotNull(manager(1, results).get(job.id()));
	}

	@Test
	void unreadableFilesInTheResultsDirectoryAreIgnored() throws IOException {
		Path results = Files.createDirectories(dir.resolve("jobs"));
		Files.writeString(results.resolve("garbage.json"), "not json {{{", StandardCharsets.UTF_8);
		Files.writeString(results.resolve("incomplete.json"), "{\"id\":\"x\"}", StandardCharsets.UTF_8);
		Files.writeString(results.resolve("array.json"), "[1,2,3]", StandardCharsets.UTF_8);
		Files.writeString(results.resolve("leftover.json.tmp"), "{}", StandardCharsets.UTF_8);
		Files.writeString(results.resolve("note.txt"), "hello", StandardCharsets.UTF_8);
		JobManager jobs = manager(1, results);
		assertEquals(0, jobs.list().size());
		Snapshot job = jobs.submitWrite("delete", OWNER, "Alice", progress -> json("w", 1));
		assertEquals(State.SUCCEEDED, awaitFinished(jobs, job.id()).state());
	}

	@Test
	void aMissingResultsDirectoryIsCreatedOnFirstPersist() {
		Path results = dir.resolve("does").resolve("not").resolve("exist");
		JobManager jobs = manager(1, results);
		assertEquals(0, jobs.list().size());
		Snapshot job = jobs.submitWrite("delete", OWNER, "Alice", progress -> json("w", 1));
		awaitFinished(jobs, job.id());
		awaitFile(results.resolve(job.id() + ".json"));
	}
}
