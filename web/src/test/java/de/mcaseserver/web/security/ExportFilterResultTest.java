package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.chunks;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.testsupport.ChunkRegions;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The export job with a selection taken from a stored filter result. */
@Timeout(120)
class ExportFilterResultTest {
	private static final String EXPORT = "/api/export";
	private static final int DV = ChunkRegions.DV_26_3;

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

	private static JsonObject body(String filterResultId) {
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("filterResultId", filterResultId);
		return body;
	}

	private Path archive(JsonObject result) {
		return a.exportDir.resolve(result.get("exportId").getAsString() + ".zip");
	}

	private static List<String> names(Path zip) throws IOException {
		List<String> names = new ArrayList<>();
		try (ZipFile file = new ZipFile(zip.toFile())) {
			file.stream().map(ZipEntry::getName).forEach(names::add);
		}
		return names;
	}

	@Test
	void exportsTheChunksOfAFilterResult() throws IOException {
		String filterId = a.runFilter(a.alice, "xPos >= 4 AND xPos <= 5").get("resultId").getAsString();

		JsonObject result = a.jobOk(a.alice, EXPORT, body(filterId));

		assertEquals("export", result.get("operation").getAsString());
		assertEquals(2, result.get("chunks").getAsLong());
		assertEquals(0, result.get("problemCount").getAsInt());
		Path zip = archive(result);
		assertTrue(Files.isRegularFile(zip));
		List<String> names = names(zip);
		assertTrue(names.contains("mcaseserver-export.json"), names.toString());
		assertTrue(names.stream().anyMatch(n -> n.endsWith("r.0.0.mca")), names.toString());
		assertTrue(names.stream().noneMatch(n -> n.endsWith("r.1.0.mca")), "region 1.0 holds no filtered chunk: " + names);

		Path extracted = Files.createDirectories(dir.resolve("extracted")).resolve("r.0.0.mca");
		try (ZipFile file = new ZipFile(zip.toFile())) {
			ZipEntry entry = file.stream().filter(e -> e.getName().startsWith("region/") && e.getName().endsWith("r.0.0.mca"))
					.findFirst().orElseThrow();
			try (InputStream in = file.getInputStream(entry)) {
				Files.write(extracted, in.readAllBytes());
			}
		}
		assertEquals(2, ChunkRegions.count(extracted));
		assertNull(ChunkRegions.read(extracted, 3));
		assertEquals(1004, ChunkRegions.marker(extracted, 4));
		assertEquals(1005, ChunkRegions.marker(extracted, 5));
		assertEquals(1, a.h.events.ofType("export.created").size());
		assertEquals("2", a.h.events.ofType("export.created").get(0).details().get("chunks"));
	}

	@Test
	void aFilterResultTakesPrecedenceOverASelection() {
		String filterId = a.runFilter(a.alice, "xPos = 1").get("resultId").getAsString();
		JsonObject request = body(filterId);
		request.addProperty("selection", ApiHarness.encoded(chunks(0, 0, 1, 2, 3, 4, 5)));
		JsonObject result = a.jobOk(a.alice, EXPORT, request);
		assertEquals(1, result.get("chunks").getAsLong());
	}

	@Test
	void aPlainSelectionStillWorks() {
		JsonObject request = new JsonObject();
		request.addProperty("dimension", DIM);
		request.addProperty("selection", ApiHarness.encoded(chunks(0, 0, 1, 33)));
		assertEquals(3, a.jobOk(a.alice, EXPORT, request).get("chunks").getAsLong());
	}

	@Test
	void anUnknownForeignOrExpiredFilterResultIsABadSelection() {
		String filterId = a.runFilter(a.alice, "xPos >= 2").get("resultId").getAsString();
		for (String id : new String[] {"0".repeat(32), "nope", "", filterId + "0"}) {
			Result r = a.h.post(a.alice, EXPORT, body(id).toString());
			assertEquals(400, r.status(), id);
			assertEquals("bad_selection", r.error(), id);
		}
		Result foreign = a.h.post(a.bob, EXPORT, body(filterId).toString());
		assertEquals(400, foreign.status());
		assertEquals("bad_selection", foreign.error());

		a.h.clock.advance(Duration.ofMinutes(31));
		Result expired = a.h.post(a.h.tokenSession(SecurityHarness.ALICE), EXPORT, body(filterId).toString());
		assertEquals(400, expired.status());
		assertEquals("bad_selection", expired.error());
		assertTrue(a.w.jobs.list().stream().noneMatch(j -> j.type().equals("export")));
	}

	@Test
	void aFilterResultWithoutMatchesIsAnEmptySelection() {
		String filterId = a.runFilter(a.alice, "xPos > 1000").get("resultId").getAsString();
		Result r = a.h.post(a.alice, EXPORT, body(filterId).toString());
		assertEquals(400, r.status());
		assertEquals("empty_selection", r.error());
	}

	@Test
	void exportingNeedsASessionAndAKnownDimension() {
		assertEquals(401, a.h.send(SecurityHarness.remote("POST", EXPORT).body(body("0".repeat(32)).toString())).status());
		JsonObject unknown = body("0".repeat(32));
		unknown.addProperty("dimension", "minecraft:nope");
		Result r = a.h.post(a.alice, EXPORT, unknown.toString());
		assertEquals(400, r.status());
		assertEquals("unknown_dimension", r.error());
		assertNotNull(a.exportDir);
	}
}
