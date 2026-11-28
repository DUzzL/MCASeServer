package de.mcaseserver.web.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import de.mcaseserver.web.jobs.JobManager.Snapshot;
import de.mcaseserver.web.jobs.JobManager.State;
import de.mcaseserver.web.testsupport.WorldFixtures;
import de.mcaseserver.web.testsupport.WorldFixtures.Expected;
import de.mcaseserver.web.testsupport.WorldFixtures.MutableClock;
import de.mcaseserver.web.world.DimensionInfo;
import de.mcaseserver.web.world.WorldPaths;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(90)
class StatsJobTest {
	private static final String DIM = "minecraft:overworld";
	private static final int MAX_CHUNK_BYTES = 32 << 20;
	/** Cuts the zlib fixture inside the data of the chunk in sector 8: later chunks are out of bounds, that one is cut. */
	private static final int TRUNCATED_SIZE = 8 * WorldFixtures.SECTOR + 200;

	@TempDir
	Path dir;
	Path regionDir;
	WorldPaths paths;
	JobManager jobs;
	final AtomicBoolean loaded = new AtomicBoolean();

	@BeforeEach
	void setUp() {
		Path dim = WorldFixtures.standardDimension(dir.resolve("world"));
		regionDir = dim.resolve("region");
		paths = new WorldPaths(List.of(new DimensionInfo(DIM, dim)));
		jobs = new JobManager(new MutableClock(Instant.parse("2026-10-26T12:00:00Z")), 2, Duration.ofHours(1));
	}

	@AfterEach
	void tearDown() {
		jobs.close();
	}

	private StatsJob job(boolean deep) {
		return new StatsJob(paths, DIM, deep, MAX_CHUNK_BYTES, () -> loaded.get() ? 500.0 : 1.0, 50.0);
	}

	private JsonObject run(boolean deep) {
		Snapshot submitted = jobs.submit(deep ? "stats-deep" : "stats", new UUID(1, 1), "Alice", job(deep));
		assertNotNull(submitted);
		Snapshot done = awaitFinished(submitted.id());
		assertEquals(State.SUCCEEDED, done.state(), done.message());
		return done.result();
	}

	private Snapshot awaitFinished(String id) {
		await(() -> jobs.get(id).finished() != null, "job end");
		return jobs.get(id);
	}

	private static void await(BooleanSupplier condition, String what) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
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

	private static Map<String, Long> longs(JsonObject object) {
		Map<String, Long> map = new TreeMap<>();
		for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
			map.put(entry.getKey(), entry.getValue().getAsLong());
		}
		return map;
	}

	private static Map<String, Long> sum(Map<String, Long> a, Map<String, Long> b) {
		Map<String, Long> merged = new TreeMap<>(a);
		b.forEach((k, v) -> merged.merge(k, v, Long::sum));
		return merged;
	}

	// ------------------------------------------------------------------ clean world

	@Test
	void shallowStatisticsOfCleanFixturesCountRegionsChunksAndBytes() {
		JsonObject result = run(false);
		long expectedChunks = WorldFixtures.allocated(WorldFixtures.deflateRegion())
				+ WorldFixtures.allocated(WorldFixtures.lz4Region());
		assertEquals(DIM, result.get("dimension").getAsString());
		assertFalse(result.get("deep").getAsBoolean());
		assertEquals(2, result.get("regions").getAsInt());
		assertEquals(expectedChunks, result.get("chunks").getAsLong());
		assertEquals(WorldFixtures.deflateRegion().length + WorldFixtures.lz4Region().length,
				result.get("bytes").getAsLong());
		assertEquals(0, result.get("problemChunks").getAsLong());
		assertEquals(Map.of(), longs(result.getAsJsonObject("problems")));
		assertFalse(result.has("dataVersions"), "shallow mode does not decode chunks");
		assertFalse(result.has("compression"));
	}

	@Test
	void deepStatisticsOfCleanFixturesListDataVersionsAndCompression() {
		JsonObject result = run(true);
		Expected deflate = WorldFixtures.expect(WorldFixtures.deflateRegion(), true);
		Expected lz4 = WorldFixtures.expect(WorldFixtures.lz4Region(), true);
		assertTrue(result.get("deep").getAsBoolean());
		assertEquals(0, result.get("problemChunks").getAsLong());
		assertEquals(Map.of(), longs(result.getAsJsonObject("problems")));
		assertEquals(Map.of("5023", deflate.decoded() + lz4.decoded()), longs(result.getAsJsonObject("dataVersions")));
		assertEquals(Map.of("ZLIB", deflate.decoded(), "LZ4", lz4.decoded()), longs(result.getAsJsonObject("compression")));
		assertEquals(deflate.allocated() + lz4.allocated(), result.get("chunks").getAsLong());
		assertEquals(deflate.allocated(), deflate.decoded(), "every allocated chunk of the fixtures decodes");
	}

	@Test
	void anEmptyOrUnknownDimensionYieldsZeroCounts() {
		StatsJob unknown = new StatsJob(paths, "minecraft:the_end", true, MAX_CHUNK_BYTES, () -> 1.0, 50.0);
		Snapshot submitted = jobs.submit("stats-deep", new UUID(1, 1), "Alice", unknown);
		Snapshot done = awaitFinished(submitted.id());
		assertEquals(State.SUCCEEDED, done.state());
		assertEquals(0, done.result().get("regions").getAsInt());
		assertEquals(0, done.result().get("chunks").getAsLong());
		assertEquals(Map.of(), longs(done.result().getAsJsonObject("dataVersions")));
	}

	// ------------------------------------------------------------------ corrupted world

	private byte[] addCorruptedRegions() {
		byte[] truncated = WorldFixtures.truncated(WorldFixtures.deflateRegion(), TRUNCATED_SIZE);
		WorldFixtures.write(regionDir.resolve("r.7.7.mca"), WorldFixtures.corruptedRegion());
		WorldFixtures.write(regionDir.resolve("r.8.8.mca"), truncated);
		return truncated;
	}

	@Test
	void shallowStatisticsReportHeaderProblemsByKind() {
		byte[] truncated = addCorruptedRegions();
		Expected cut = WorldFixtures.expect(truncated, false);
		assertTrue(cut.problems().containsKey("OUT_OF_BOUNDS"), "the truncated fixture must lose whole chunks");

		JsonObject result = run(false);
		Map<String, Long> expectedProblems = sum(cut.problems(),
				Map.of("SECTOR_IN_HEADER", 1L, "ZERO_SECTORS", 1L, "OVERLAP", 2L, "OUT_OF_BOUNDS", 1L));
		assertEquals(4, result.get("regions").getAsInt());
		assertEquals(expectedProblems, longs(result.getAsJsonObject("problems")));
		assertEquals(5 + cut.problemChunks(), result.get("problemChunks").getAsLong());
		long chunks = WorldFixtures.allocated(WorldFixtures.deflateRegion()) + WorldFixtures.allocated(WorldFixtures.lz4Region())
				+ 7 + cut.allocated();
		assertEquals(chunks, result.get("chunks").getAsLong(), "problem slots are allocated slots too");
		long bytes = WorldFixtures.deflateRegion().length + WorldFixtures.lz4Region().length + 6L * WorldFixtures.SECTOR
				+ truncated.length;
		assertEquals(bytes, result.get("bytes").getAsLong());
	}

	@Test
	void deepStatisticsAlsoReportChunksThatFailToDecode() {
		byte[] truncated = addCorruptedRegions();
		Expected cut = WorldFixtures.expect(truncated, true);
		Expected deflate = WorldFixtures.expect(WorldFixtures.deflateRegion(), true);
		Expected lz4 = WorldFixtures.expect(WorldFixtures.lz4Region(), true);
		assertTrue(cut.problems().containsKey("OUT_OF_BOUNDS"));
		assertTrue(cut.problems().containsKey("BAD_LENGTH"), "one chunk must be cut in the middle of its data");

		JsonObject result = run(true);
		Map<String, Long> expectedProblems = sum(cut.problems(), Map.of("SECTOR_IN_HEADER", 1L, "ZERO_SECTORS", 1L,
				"OVERLAP", 2L, "OUT_OF_BOUNDS", 1L, "BAD_LENGTH", 1L, "DECOMPRESSION_FAILED", 1L));
		assertEquals(expectedProblems, longs(result.getAsJsonObject("problems")));
		assertEquals(7 + cut.problemChunks(), result.get("problemChunks").getAsLong());
		assertEquals(Map.of("5023", deflate.decoded() + lz4.decoded() + cut.decoded()),
				longs(result.getAsJsonObject("dataVersions")));
		assertEquals(Map.of("ZLIB", deflate.decoded() + cut.decoded(), "LZ4", lz4.decoded()),
				longs(result.getAsJsonObject("compression")));
	}

	@Test
	void shallowAndDeepAgreeOnEverythingTheyShareOnACorruptedWorld() {
		addCorruptedRegions();
		JsonObject shallow = run(false);
		JsonObject deep = run(true);
		for (String key : List.of("regions", "chunks", "bytes")) {
			assertEquals(shallow.get(key), deep.get(key), key);
		}
		for (Map.Entry<String, Long> problem : longs(shallow.getAsJsonObject("problems")).entrySet()) {
			assertEquals(problem.getValue(), longs(deep.getAsJsonObject("problems")).get(problem.getKey()),
					"every header problem is also found in deep mode: " + problem.getKey());
		}
	}

	@Test
	void aHeaderOnlyFileCountsNoChunksAndIsNotListed() {
		WorldFixtures.write(regionDir.resolve("r.20.20.mca"), WorldFixtures.emptyRegion());
		WorldFixtures.write(regionDir.resolve("r.21.21.mca"), new byte[100]);
		JsonObject result = run(true);
		assertEquals(2, result.get("regions").getAsInt(), "files without a body are not regions");
	}

	// ------------------------------------------------------------------ load and cancellation

	@Test
	void theJobPausesWhileTheServerIsUnderLoadAndFinishesAfterwards() {
		loaded.set(true);
		Snapshot submitted = jobs.submit("stats", new UUID(1, 1), "Alice", job(false));
		await(() -> jobs.get(submitted.id()).message().startsWith("paused"), "pause message");
		Snapshot paused = jobs.get(submitted.id());
		assertEquals(State.RUNNING, paused.state());
		assertEquals("paused: server under load", paused.message());
		assertEquals(2, paused.total(), "the number of regions is known while paused");
		assertEquals(0, paused.done());
		loaded.set(false);
		Snapshot done = awaitFinished(submitted.id());
		assertEquals(State.SUCCEEDED, done.state());
		assertEquals(2, done.result().get("regions").getAsInt());
		assertEquals(2, done.done());
	}

	@Test
	void cancellingWhilePausedEndsTheJobAsCancelled() {
		loaded.set(true);
		Snapshot submitted = jobs.submit("stats-deep", new UUID(1, 1), "Alice", job(true));
		await(() -> jobs.get(submitted.id()).message().startsWith("paused"), "pause message");
		long start = System.nanoTime();
		assertTrue(jobs.cancel(submitted.id()));
		Snapshot done = awaitFinished(submitted.id());
		long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
		assertEquals(State.CANCELLED, done.state());
		assertTrue(elapsedMs < 5_000, "cancellation must be prompt even while paused: " + elapsedMs + " ms");
		assertNotNull(done.result());
		assertTrue(done.result().get("regions").getAsInt() <= 1, "the job stopped before finishing all regions");
	}

	@Test
	void cancellingBeforeTheLoopStartsProcessesNothing() {
		// Occupy both worker threads so the stats job stays queued, cancel it, then release the workers.
		AtomicBoolean release = new AtomicBoolean();
		for (int i = 0; i < 2; i++) {
			jobs.submit("blocker", new UUID(1, 1), "A", progress -> {
				while (!release.get()) {
					Thread.sleep(2);
				}
				return new JsonObject();
			});
		}
		Snapshot stats = jobs.submit("stats", new UUID(1, 1), "Alice", job(true));
		assertTrue(jobs.cancel(stats.id()));
		release.set(true);
		Snapshot done = awaitFinished(stats.id());
		assertEquals(State.CANCELLED, done.state());
		assertNull(done.result(), "a job cancelled before it started has no result");
	}

	@Test
	void anExceptionInTheLoadProbeFailsTheJobWithoutLeakingDetails() {
		StatsJob broken = new StatsJob(paths, DIM, false, MAX_CHUNK_BYTES, () -> {
			throw new IllegalStateException("tick provider failed at C:\\secret");
		}, 50.0);
		Snapshot submitted = jobs.submit("stats", new UUID(1, 1), "Alice", broken);
		Snapshot done = awaitFinished(submitted.id());
		assertEquals(State.FAILED, done.state());
		assertEquals("IllegalStateException", done.message());
		assertFalse(done.message().contains("secret"));
	}
}
