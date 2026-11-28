package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.api.ExportApi;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.ChunkRegions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code limits.maxExportBytes} for the image export. The limit is a constructor argument of the API, so each case
 * builds its own environment.
 */
@Timeout(120)
class ImageExportLimitTest {
	private static final String DIM = WorldApiHarness.NETHER;

	@TempDir
	Path dir;

	/** A world with one region of chunks and an image export API with the given byte limit. */
	private static final class Env implements AutoCloseable {
		final WorldApiHarness w;
		final SecurityHarness h;
		final Sess alice;
		final Path exportDir;

		Env(Path dir, long maxExportBytes) throws IOException {
			w = new WorldApiHarness(dir);
			h = w.h;
			ChunkRegions.write(w.netherDir, 0, 0, ChunkRegions.DV_26_3, 1000, 0, 1, 2, 33);
			exportDir = dir.resolve("data").resolve("exports");
			new ExportApi(h.bridge, w.paths, w.jobs, h.events, exportDir, Duration.ofHours(2), maxExportBytes, 32 << 20, 50.0,
					new WriteGate(), h.clock).register(h.router);
			alice = h.tokenSession(ALICE);
		}

		JsonObject run() {
			Selection selection = new Selection();
			for (int x = 0; x < 3; x++) {
				selection.addChunk(new ChunkCoord(x, 0));
			}
			JsonObject body = new JsonObject();
			body.addProperty("dimension", DIM);
			body.addProperty("scale", 1);
			body.addProperty("selection", Base64.getEncoder().encodeToString(SelectionCodec.encode(selection)));
			Result r = h.post(alice, ExportApi.IMAGE_PATH, body.toString());
			assertEquals(202, r.status(), r.toString());
			String id = r.json().get("id").getAsString();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
			while (System.nanoTime() < deadline) {
				JobManager.Snapshot job = w.jobs.get(id);
				if (job != null && job.finished() != null) {
					return JobManager.toJson(job);
				}
				try {
					Thread.sleep(5);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new AssertionError(e);
				}
			}
			throw new AssertionError("job did not finish");
		}

		Set<String> files() throws IOException {
			Set<String> names = new TreeSet<>();
			if (Files.isDirectory(exportDir)) {
				try (Stream<Path> list = Files.list(exportDir)) {
					list.forEach(p -> names.add(p.getFileName().toString()));
				}
			}
			return names;
		}

		@Override
		public void close() {
			w.close();
		}
	}

	@Test
	void anImageAboveTheByteLimitFailsAndLeavesNoFiles() throws IOException {
		try (Env env = new Env(dir, 16)) {
			JsonObject job = env.run();
			assertEquals("failed", job.get("state").getAsString(), job.toString());
			assertFalse(job.has("result"), job.toString());
			assertEquals(Set.of(), env.files(), "no png, tmp or owner file");
			assertTrue(env.h.events.ofType("export.created").isEmpty());
			assertTrue(env.h.events.ofType("export.download").isEmpty());
		}
	}

	@Test
	void theLimitIsInclusive() throws IOException {
		long size;
		try (Env env = new Env(dir.resolve("a"), 1L << 30)) {
			JsonObject job = env.run();
			assertEquals("succeeded", job.get("state").getAsString(), job.toString());
			size = job.getAsJsonObject("result").get("archiveBytes").getAsLong();
			assertTrue(size > 16);
		}
		try (Env env = new Env(dir.resolve("b"), size)) {
			JsonObject job = env.run();
			assertEquals("succeeded", job.get("state").getAsString(), "a file of exactly the limit is allowed: " + job);
			assertEquals(size, job.getAsJsonObject("result").get("archiveBytes").getAsLong());
		}
		try (Env env = new Env(dir.resolve("c"), size - 1)) {
			JsonObject job = env.run();
			assertEquals("failed", job.get("state").getAsString(), "one byte above the limit: " + job);
			assertEquals(Set.of(), env.files());
		}
	}

	@Test
	void theByteLimitFailureTellsTheUserWhichLimit() throws IOException {
		try (Env env = new Env(dir, 16)) {
			JsonObject job = env.run();
			assertEquals("failed", job.get("state").getAsString());
			assertTrue(job.get("message").getAsString().contains("maxExportBytes"),
					"the zip export names limits.maxExportBytes, the image export said: " + job.get("message"));
		}
	}
}
