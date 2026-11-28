package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.FILTER_RUN;
import static de.mcaseserver.web.security.ApiHarness.FILTER_VALIDATE;
import static de.mcaseserver.web.security.ApiHarness.OTHER;
import static de.mcaseserver.web.security.ApiHarness.chunks;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.api.ChunkApi;
import de.mcaseserver.web.testsupport.ChunkRegions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code ServerBridge.flushForRead} (save the world before a panel read job) is called once at the start of every
 * filter job and every export job, and a failing flush fails the job.
 */
@Timeout(120)
class FlushForReadTest {
	private static final int DV = ChunkRegions.DV_26_3;
	private static final String EXPORT = "/api/export";

	@TempDir
	Path dir;
	ApiHarness a;

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, 1L << 30);
		ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1, 2, 3, 4, 5);
		ChunkRegions.write(a.dimDir, 1, 0, DV, 2000, 0, 1, 2);
	}

	@AfterEach
	void tearDown() {
		a.close();
	}

	private static JsonObject filterBody(String text) {
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("text", text);
		return body;
	}

	private static JsonObject exportBody(Selection selection) {
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("selection", ApiHarness.encoded(selection));
		return body;
	}

	private long exportDirFiles() throws IOException {
		if (!Files.isDirectory(a.exportDir)) {
			return 0;
		}
		try (Stream<Path> list = Files.list(a.exportDir)) {
			return list.count();
		}
	}

	// ------------------------------------------------------------------ filter

	@Test
	void everyFilterJobFlushesTheDimensionExactlyOnce() {
		assertTrue(a.h.bridge.flushes.isEmpty());
		a.runFilter(a.alice, "xPos >= 0");
		assertEquals(List.of(DIM), a.h.bridge.flushes, "one flush although the filter scans two region files");
		a.runFilter(a.alice, "xPos >= 0");
		assertEquals(List.of(DIM, DIM), a.h.bridge.flushes);
		a.runFilter(a.bob, "xPos >= 0", OTHER, null);
		assertEquals(List.of(DIM, DIM, OTHER), a.h.bridge.flushes, "the flushed dimension is the filtered one");
	}

	@Test
	void theFlushHappensBeforeTheFilterReadsTheFiles() {
		// A world save that writes chunk 9 while the flush runs: the filter must already see it.
		a.h.bridge.onFlush = () -> ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1, 2, 3, 4, 5, 9);
		JsonObject result = a.runFilter(a.alice, "xPos = 9");
		assertEquals(1, result.get("chunksMatched").getAsLong());
	}

	@Test
	void aFailingFlushFailsTheFilterJobWithoutAResult() {
		a.h.bridge.flushFailure = new IllegalStateException("save failed in /secret/path");

		JsonObject job = a.job(a.alice, FILTER_RUN, filterBody("xPos >= 0"));

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertFalse(job.has("result"), "no scan result: " + job);
		assertEquals("IllegalStateException", job.get("message").getAsString(), "only the exception type is exposed");
		assertFalse(job.toString().contains("/secret/path"));
		assertEquals(1, a.h.bridge.flushes.size());
	}

	@Test
	void aCheckedExceptionFromTheFlushAlsoFailsTheJob() {
		a.h.bridge.flushFailure = new IOException("disk gone");
		JsonObject job = a.job(a.alice, FILTER_RUN, filterBody("xPos >= 0"));
		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertEquals("IOException", job.get("message").getAsString());
	}

	@Test
	void theFilterWorksAgainAfterAFailedFlush() {
		a.h.bridge.flushFailure = new IllegalStateException("x");
		assertEquals("failed", a.job(a.alice, FILTER_RUN, filterBody("xPos >= 0")).get("state").getAsString());
		a.h.bridge.flushFailure = null;
		JsonObject result = a.runFilter(a.alice, "xPos >= 0");
		assertEquals(9, result.get("chunksMatched").getAsLong());
	}

	@Test
	void validatingAFilterNeverFlushes() {
		var r = a.h.post(a.alice, FILTER_VALIDATE, filterBody("xPos >= 0").toString());
		assertEquals(200, r.status(), r.toString());
		assertTrue(a.h.bridge.flushes.isEmpty());
	}

	// ------------------------------------------------------------------ export

	@Test
	void everyExportJobFlushesTheDimensionExactlyOnce() {
		a.jobOk(a.alice, EXPORT, exportBody(chunks(0, 0, 1, 32, 33)));
		assertEquals(List.of(DIM), a.h.bridge.flushes, "one flush although the export spans two region files");
		a.jobOk(a.bob, EXPORT, exportBody(chunks(0, 2)));
		assertEquals(List.of(DIM, DIM), a.h.bridge.flushes);
	}

	@Test
	void theFlushHappensBeforeTheExportReadsTheFiles() throws IOException {
		a.h.bridge.onFlush = () -> ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1, 2, 3, 4, 5, 9);
		JsonObject result = a.jobOk(a.alice, EXPORT, exportBody(chunks(0, 9)));
		assertEquals(1, result.get("chunks").getAsLong(), "chunk 9 only exists after the flush");
	}

	@Test
	void aFailingFlushFailsTheExportJobAndLeavesNoFiles() throws IOException {
		a.h.bridge.flushFailure = new IllegalStateException("save failed in /secret/path");

		JsonObject job = a.job(a.alice, EXPORT, exportBody(chunks(0, 0, 1)));

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertFalse(job.has("result"));
		assertEquals("IllegalStateException", job.get("message").getAsString());
		assertEquals(0, exportDirFiles(), "no archive, temp file or owner file");
		assertTrue(a.h.events.ofType("export.created").isEmpty());
		assertEquals(1, a.h.bridge.flushes.size());
	}

	@Test
	void anInvalidExportRequestDoesNotFlush() {
		var r = a.h.post(a.alice, EXPORT, exportBody(new Selection()).toString());
		assertEquals(400, r.status());
		JsonObject unknown = exportBody(chunks(0, 0));
		unknown.addProperty("dimension", "minecraft:the_end");
		assertEquals(400, a.h.post(a.alice, EXPORT, unknown.toString()).status());
		assertTrue(a.h.bridge.flushes.isEmpty());
	}

	// ------------------------------------------------------------------ not on a request thread

	@Test
	void readingAChunkNeverFlushes() {
		new ChunkApi(a.w.paths, 32 << 20, a.gate).register(a.h.router);
		var r = a.h.getQ(a.alice, "/api/chunk?dim=" + DIM + "&cx=0&cz=0");
		assertEquals(200, r.status(), r.toString());
		assertTrue(a.h.bridge.flushes.isEmpty(), "flushForRead may block for seconds; never on a request thread");
	}
}
