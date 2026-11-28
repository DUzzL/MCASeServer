package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.api.ExportApi;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.RegionFiles;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The export endpoints behind the full policy stack, over a temporary world. */
@Timeout(120)
class ExportApiTest {
	private static final String DIM = WorldApiHarness.OVERWORLD;
	private static final String EXPORT = ExportApi.EXPORT_PATH;
	private static final String DOWNLOAD = "/api/exports/download";
	private static final Duration RETENTION = Duration.ofHours(2);
	private static final long UNLIMITED = 1L << 40;

	@TempDir
	Path dir;
	WorldApiHarness w;
	SecurityHarness h;
	Sess alice;
	Path regionDir;
	Path entitiesDir;
	Path exportDir;

	@BeforeEach
	void setUp() throws IOException {
		w = new WorldApiHarness(dir);
		h = w.h;
		regionDir = w.worldDir.resolve("region");
		entitiesDir = Files.createDirectories(w.worldDir.resolve("entities"));
		RegionFiles.write(regionDir, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
		RegionFiles.write(entitiesDir, 0, 0, 0, 1, 2, 3, 4);
		RegionFiles.write(regionDir, 1, 0, 0, 1, 2);
		exportDir = dir.resolve("data").resolve("exports");
		alice = h.tokenSession(ALICE);
	}

	@AfterEach
	void tearDown() {
		w.close();
	}

	// ------------------------------------------------------------------ helpers

	/** Registers the export routes; must be called once per test. */
	private ExportApi start(long maxExportBytes) {
		ExportApi api = new ExportApi(h.bridge, w.paths, w.jobs, h.events, exportDir, RETENTION, maxExportBytes,
				32 << 20, 50.0, new WriteGate(), h.clock);
		api.register(h.router);
		return api;
	}

	/** Chunks 0..3 of region 0.0 and all of region 1.0: 7 region chunks, 4 entity chunks. */
	private static Selection selection() {
		Selection selection = new Selection();
		for (int x = 0; x < 4; x++) {
			selection.addChunk(new ChunkCoord(x, 0));
		}
		selection.addRegion(new RegionCoord(1, 0));
		return selection;
	}

	private static String encoded(Selection selection) {
		return Base64.getEncoder().encodeToString(SelectionCodec.encode(selection));
	}

	private static String body(String dimension, String selection) {
		JsonObject body = new JsonObject();
		if (dimension != null) {
			body.addProperty("dimension", dimension);
		}
		if (selection != null) {
			body.addProperty("selection", selection);
		}
		return body.toString();
	}

	private JsonObject awaitJob(String id) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		while (System.nanoTime() < deadline) {
			JobManager.Snapshot job = w.jobs.get(id);
			if (job != null && job.finished() != null) {
				return JobManager.toJson(job);
			}
			sleep(5);
		}
		throw new AssertionError("job " + id + " did not finish: " + w.jobs.get(id));
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	/** Submits an export and waits for the job; returns the job JSON. */
	private JsonObject export(Selection selection) {
		Result r = h.post(alice, EXPORT, body(DIM, encoded(selection)));
		assertEquals(202, r.status(), r.toString());
		return awaitJob(r.json().get("id").getAsString());
	}

	private JsonObject exportOk(Selection selection) {
		JsonObject job = export(selection);
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		return job.getAsJsonObject("result");
	}

	private Path zipOf(String exportId) {
		return exportDir.resolve(exportId + ".zip");
	}

	private static Map<String, byte[]> readZip(Path zip) throws IOException {
		Map<String, byte[]> entries = new TreeMap<>();
		try (ZipFile file = new ZipFile(zip.toFile())) {
			for (ZipEntry entry : java.util.Collections.list(file.entries())) {
				try (InputStream in = file.getInputStream(entry)) {
					assertNull(entries.put(entry.getName(), in.readAllBytes()), "duplicate " + entry.getName());
				}
			}
		}
		return entries;
	}

	/** Reads the slots of an archive entry (extracted next to its external files) back as raw chunks. */
	private ChunkReadResult[] readEntry(Map<String, byte[]> entries, String folder, String name, int rx, int rz)
			throws IOException {
		Path scratch = Files.createTempDirectory(dir, "extract");
		Path file = scratch.resolve("x.mca");
		Files.write(file, entries.get(folder + "/" + name));
		for (Map.Entry<String, byte[]> e : entries.entrySet()) {
			if (e.getKey().startsWith(folder + "/") && e.getKey().endsWith(".mcc")) {
				Files.write(scratch.resolve(e.getKey().substring(folder.length() + 1)), e.getValue());
			}
		}
		try (RegionFileReader reader = RegionFileReader.openAs(file, rx, rz, RegionReadLimits.DEFAULT)) {
			ChunkReadResult[] all = new ChunkReadResult[RegionFormat.CHUNKS_PER_REGION];
			for (int i = 0; i < all.length; i++) {
				all[i] = reader.readRaw(i);
			}
			return all;
		}
	}

	private static void assertSlot(ChunkReadResult expected, ChunkReadResult actual, String what) {
		ChunkReadResult.Raw want = assertInstanceOf(ChunkReadResult.Raw.class, expected, what);
		ChunkReadResult.Raw got = assertInstanceOf(ChunkReadResult.Raw.class, actual, what);
		assertEquals(want.compression(), got.compression(), what);
		assertEquals(want.timestamp(), got.timestamp(), what);
		assertArrayEquals(want.data(), got.data(), what);
	}

	private static void assertAbsent(ChunkReadResult actual, String what) {
		assertInstanceOf(ChunkReadResult.Absent.class, actual, what);
	}

	private Set<String> exportDirFiles() throws IOException {
		Set<String> names = new TreeSet<>();
		if (Files.isDirectory(exportDir)) {
			try (Stream<Path> list = Files.list(exportDir)) {
				list.forEach(p -> names.add(p.getFileName().toString()));
			}
		}
		return names;
	}

	private void touch(Path file, java.time.Instant when) throws IOException {
		Files.setLastModifiedTime(file, FileTime.from(when));
	}

	private Result download(Sess session, String id) {
		return h.getQ(session, DOWNLOAD + "?id=" + id);
	}

	// ------------------------------------------------------------------ authentication and CSRF

	@Test
	void bothRoutesRequireASession() {
		start(UNLIMITED);
		Result export = h.send(remote("POST", EXPORT).body(body(DIM, encoded(selection()))));
		assertEquals(401, export.status());
		assertEquals("unauthenticated", export.error());
		Result download = h.send(remote("GET", DOWNLOAD).query("id=" + "0".repeat(32)));
		assertEquals(401, download.status());
		assertEquals("unauthenticated", download.error());
		assertEquals(0, w.jobs.list().size(), "an unauthenticated request must not create a job");
		assertTrue(h.events.ofType("export.created").isEmpty());
		assertTrue(h.events.ofType("export.download").isEmpty());
	}

	@Test
	void anUnauthenticatedDownloadOfARealArchiveIsRefused() {
		start(UNLIMITED);
		String id = exportOk(selection()).get("exportId").getAsString();
		Result r = h.send(remote("GET", DOWNLOAD).query("id=" + id));
		assertEquals(401, r.status());
		assertNull(r.response.file(), "no file may be streamed without a session");
		assertTrue(h.events.ofType("export.download").isEmpty());
	}

	@Test
	void postNeedsTheCsrfToken() {
		start(UNLIMITED);
		String cookie = alice.cookieName() + "=" + alice.rawId();
		Result missing = h.send(remote("POST", EXPORT).cookie(cookie).body(body(DIM, encoded(selection()))));
		assertEquals(403, missing.status());
		assertEquals("csrf_rejected", missing.error());
		Result wrong = h.send(remote("POST", EXPORT).cookie(cookie).header("x-csrf-token", "0".repeat(alice.csrf().length()))
				.body(body(DIM, encoded(selection()))));
		assertEquals(403, wrong.status());
		assertEquals(0, w.jobs.list().size());
	}

	// ------------------------------------------------------------------ validation

	@Test
	void badSelectionsAreRefusedWith400() {
		start(UNLIMITED);
		for (String selection : new String[] {"", "!!!", "AAAA", Base64.getEncoder().encodeToString(new byte[] {2, 0, 0, 0, 0, 0}),
				Base64.getEncoder().encodeToString(new byte[] {1, 0, 0, 0, 0, 1})}) {
			Result r = h.post(alice, EXPORT, body(DIM, selection));
			assertEquals(400, r.status(), selection + " -> " + r);
			assertEquals("bad_selection", r.error(), selection);
		}
		assertEquals(0, w.jobs.list().size());
	}

	@Test
	void missingOrWronglyTypedFieldsAreRefusedWith400() {
		start(UNLIMITED);
		for (String body : new String[] {body(DIM, null), body(null, encoded(selection())), "{}", "not json", "[]", "",
				"{\"dimension\":\"" + DIM + "\",\"selection\":12}", "{\"dimension\":5,\"selection\":\"" + encoded(selection()) + "\"}"}) {
			Result r = h.post(alice, EXPORT, body);
			assertEquals(400, r.status(), body + " -> " + r);
		}
		assertEquals(0, w.jobs.list().size());
	}

	@Test
	void anEmptySelectionIsRefused() {
		start(UNLIMITED);
		Result r = h.post(alice, EXPORT, body(DIM, encoded(new Selection())));
		assertEquals(400, r.status());
		assertEquals("empty_selection", r.error());
		assertEquals(0, w.jobs.list().size());
	}

	@Test
	void anUnknownDimensionIsRefused() {
		start(UNLIMITED);
		for (String dimension : new String[] {"minecraft:nope", "", "MINECRAFT:OVERWORLD", "../world", DIM + " "}) {
			Result r = h.post(alice, EXPORT, body(dimension, encoded(selection())));
			assertEquals(400, r.status(), dimension);
			assertEquals("unknown_dimension", r.error(), dimension);
		}
		assertEquals(0, w.jobs.list().size());
		assertFalse(Files.exists(exportDir), "a refused request must not create the export directory");
	}

	// ------------------------------------------------------------------ job result and archive

	@Test
	void theJobResultCarriesTheSummary() throws IOException {
		start(UNLIMITED);
		Result submitted = h.post(alice, EXPORT, body(DIM, encoded(selection())));
		assertEquals(202, submitted.status());
		assertEquals("export", submitted.json().get("type").getAsString());

		JsonObject job = awaitJob(submitted.json().get("id").getAsString());
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		JsonObject result = job.getAsJsonObject("result");
		String id = result.get("exportId").getAsString();
		assertTrue(id.matches("[0-9a-f]{32}"), id);
		assertEquals("export", result.get("operation").getAsString());
		assertEquals(DIM, result.get("dimension").getAsString());
		assertEquals(7, result.get("chunks").getAsLong());
		assertEquals(3, result.get("files").getAsLong(), "r.0.0 region, r.0.0 entities, r.1.0 region");
		assertEquals(0, result.get("problemCount").getAsInt());
		assertEquals(0, result.getAsJsonArray("problems").size());
		assertEquals(Files.size(zipOf(id)), result.get("archiveBytes").getAsLong());
		assertEquals(h.clock.instant().plus(RETENTION), java.time.Instant.parse(result.get("expires").getAsString()));
		assertEquals(h.clock.instant(), java.time.Instant.parse(result.get("created").getAsString()));

		long entryBytes = 0;
		Map<String, byte[]> entries = readZip(zipOf(id));
		for (Map.Entry<String, byte[]> e : entries.entrySet()) {
			if (!e.getKey().equals("mcaseserver-export.json")) {
				entryBytes += e.getValue().length;
			}
		}
		assertEquals(entryBytes, result.get("bytes").getAsLong());
		assertTrue(result.get("archiveBytes").getAsLong() > 0);
	}

	@Test
	void theArchiveHoldsExactlyTheSelectedChunksAndTheManifest() throws IOException {
		start(UNLIMITED);
		ChunkReadResult[] regionBefore = RegionFiles.readAll(regionDir.resolve("r.0.0.mca"));
		ChunkReadResult[] entitiesBefore = RegionFiles.readAll(entitiesDir.resolve("r.0.0.mca"));
		ChunkReadResult[] region10Before = RegionFiles.readAll(regionDir.resolve("r.1.0.mca"));
		Map<String, byte[]> worldBefore = RegionFiles.snapshot(w.worldDir);

		JsonObject result = exportOk(selection());
		String id = result.get("exportId").getAsString();

		Map<String, byte[]> entries = readZip(zipOf(id));
		assertEquals(Set.of("region/r.0.0.mca", "entities/r.0.0.mca", "region/r.1.0.mca", "mcaseserver-export.json"),
				entries.keySet());

		ChunkReadResult[] region = readEntry(entries, "region", "r.0.0.mca", 0, 0);
		ChunkReadResult[] entities = readEntry(entries, "entities", "r.0.0.mca", 0, 0);
		ChunkReadResult[] region10 = readEntry(entries, "region", "r.1.0.mca", 1, 0);
		for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
			if (i < 4) {
				assertSlot(regionBefore[i], region[i], "region 0.0 slot " + i);
				assertSlot(entitiesBefore[i], entities[i], "entities 0.0 slot " + i);
			} else {
				assertAbsent(region[i], "region 0.0 slot " + i + " was not selected");
				assertAbsent(entities[i], "entities 0.0 slot " + i + " was not selected");
			}
			if (i < 3) {
				assertSlot(region10Before[i], region10[i], "region 1.0 slot " + i);
			} else {
				assertAbsent(region10[i], "region 1.0 slot " + i);
			}
		}

		JsonObject manifest = JsonParser.parseString(new String(entries.get("mcaseserver-export.json"),
				StandardCharsets.UTF_8)).getAsJsonObject();
		assertEquals("export", manifest.get("operation").getAsString());
		assertEquals(id, manifest.get("exportId").getAsString());
		assertEquals(DIM, manifest.get("dimension").getAsString());
		assertEquals(7, manifest.get("chunks").getAsLong());
		assertEquals(3, manifest.get("files").getAsLong());
		assertEquals(0, manifest.get("problemCount").getAsInt());
		assertFalse(manifest.has("archiveBytes"), "the manifest is written before the archive size is known");

		RegionFiles.assertSameFiles(worldBefore, RegionFiles.snapshot(w.worldDir));
		assertEquals(Set.of(id + ".zip", id + ".owner"), exportDirFiles(), "no temp file is left behind");
	}

	@Test
	void anOversizedChunkIsAnMccEntryInTheArchive() throws IOException {
		start(UNLIMITED);
		byte[] big = new byte[1_100_000];
		new Random(5).nextBytes(big);
		RegionFileWriter.Slot[] slots = new RegionFileWriter.Slot[RegionFormat.CHUNKS_PER_REGION];
		slots[0] = new RegionFileWriter.Slot(CompressionType.ZLIB, big, 1_700_000_000);
		slots[1] = RegionFiles.slot(9, 100, 1_700_000_001);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		RegionFileWriter.write(slots, out, (index, data) -> {
			try {
				Files.write(regionDir.resolve(RegionFormat.externalFileName(64 + (index & 31), index >> 5)), data);
			} catch (IOException e) {
				throw new java.io.UncheckedIOException(e);
			}
		});
		Files.write(regionDir.resolve("r.2.0.mca"), out.toByteArray());
		Selection selection = new Selection();
		selection.addRegion(new RegionCoord(2, 0));

		JsonObject result = exportOk(selection);

		Map<String, byte[]> entries = readZip(zipOf(result.get("exportId").getAsString()));
		assertTrue(entries.containsKey("region/c.64.0.mcc"), entries.keySet().toString());
		assertArrayEquals(big, entries.get("region/c.64.0.mcc"));
		ChunkReadResult[] back = readEntry(entries, "region", "r.2.0.mca", 2, 0);
		assertSlot(RegionFiles.readAll(regionDir.resolve("r.2.0.mca"))[0], back[0], "oversized slot");
		assertTrue(((ChunkReadResult.Raw) back[0]).external());
		assertEquals(2, result.get("chunks").getAsLong());
		assertEquals(2, result.get("files").getAsLong());
	}

	@Test
	void aCorruptSelectedChunkIsReportedInTheJobResult() throws IOException {
		start(UNLIMITED);
		Path file = regionDir.resolve("r.0.0.mca");
		byte[] bytes = Files.readAllBytes(file);
		// Point slot 2 far beyond the end of the file.
		int location = (100_000 << 8) | 3;
		bytes[8] = (byte) (location >>> 24);
		bytes[9] = (byte) (location >>> 16);
		bytes[10] = (byte) (location >>> 8);
		bytes[11] = (byte) location;
		Files.write(file, bytes);

		JsonObject result = exportOk(selection());

		assertEquals(6, result.get("chunks").getAsLong());
		assertEquals(1, result.get("problemCount").getAsInt());
		assertEquals(1, result.getAsJsonArray("problems").size());
		assertTrue(result.getAsJsonArray("problems").get(0).getAsString().contains("OUT_OF_BOUNDS"), result.toString());
		Map<String, byte[]> entries = readZip(zipOf(result.get("exportId").getAsString()));
		assertAbsent(readEntry(entries, "region", "r.0.0.mca", 0, 0)[2], "corrupt chunk must be left out");
	}

	@Test
	void aSelectionWithoutAnyChunkInTheWorldYieldsAnArchiveWithOnlyTheManifest() throws IOException {
		start(UNLIMITED);
		Selection selection = new Selection();
		selection.addRegion(new RegionCoord(40, 40));
		JsonObject result = exportOk(selection);
		assertEquals(0, result.get("chunks").getAsLong());
		assertEquals(0, result.get("files").getAsLong());
		assertEquals(Set.of("mcaseserver-export.json"), readZip(zipOf(result.get("exportId").getAsString())).keySet());
	}

	@Test
	void everyExportGetsItsOwnId() {
		start(UNLIMITED);
		String first = exportOk(selection()).get("exportId").getAsString();
		String second = exportOk(selection()).get("exportId").getAsString();
		assertNotEquals(first, second);
		assertTrue(Files.isRegularFile(zipOf(first)));
		assertTrue(Files.isRegularFile(zipOf(second)));
	}

	// ------------------------------------------------------------------ download

	@Test
	void theDownloadStreamsTheArchiveFile() {
		start(UNLIMITED);
		String id = exportOk(selection()).get("exportId").getAsString();

		Result r = download(alice, id);

		assertEquals(200, r.status(), r.toString());
		assertEquals(zipOf(id), r.response.file());
		assertEquals("application/zip", r.response.contentType());
		assertEquals("no-store", r.header("Cache-Control"));
		String disposition = r.header("Content-Disposition");
		assertNotNull(disposition);
		assertTrue(disposition.matches("attachment; filename=\"mcaseserver-export-\\d{8}-\\d{6}\\.zip\""), disposition);
		assertTrue(disposition.contains("20261026-120010"), "stamp comes from the clock: " + disposition);
	}

	@Test
	void anotherAccountCannotDownloadTheExport() {
		start(UNLIMITED);
		String id = exportOk(selection()).get("exportId").getAsString();
		Sess bob = h.tokenSession(SecurityHarness.BOB);
		Result r = download(bob, id);
		assertEquals(404, r.status());
		assertEquals("not_found", r.error());
		assertTrue(h.events.ofType("export.download").isEmpty());
		assertEquals(200, download(alice, id).status());
	}

	@Test
	void theDownloadEmitsAnAuditEvent() {
		start(UNLIMITED);
		String id = exportOk(selection()).get("exportId").getAsString();
		assertEquals(1, h.events.ofType("export.created").size());
		assertTrue(h.events.ofType("export.download").isEmpty());

		assertEquals(200, download(alice, id).status());

		assertEquals(1, h.events.ofType("export.download").size());
		SecurityHarness.Event event = h.events.ofType("export.download").get(0);
		assertEquals(ALICE, event.account());
		assertEquals("Alice", event.name());
		assertEquals(Map.of("exportId", id), event.details());

		assertEquals(200, download(alice, id).status());
		assertEquals(2, h.events.ofType("export.download").size(), "a second download is a second event");
	}

	@Test
	void theCreatedEventCarriesTheSummary() {
		start(UNLIMITED);
		JsonObject result = exportOk(selection());
		assertEquals(1, h.events.ofType("export.created").size());
		SecurityHarness.Event event = h.events.ofType("export.created").get(0);
		assertEquals(ALICE, event.account());
		assertEquals("Alice", event.name());
		assertEquals(DIM, event.details().get("dimension"));
		assertEquals("7", event.details().get("chunks"));
		assertEquals(result.get("bytes").getAsString(), event.details().get("bytes"));
	}

	@Test
	void invalidAndUnknownIdsAreNotFound() {
		start(UNLIMITED);
		String real = exportOk(selection()).get("exportId").getAsString();
		h.events.clear();
		String[] bad = {"", "x", "0".repeat(31), "0".repeat(33), real.toUpperCase(java.util.Locale.ROOT), real + ".zip",
				"..%2F" + real, "%2e%2e%2f%2e%2e%2fetc%2fpasswd", real.substring(0, 31) + "g", "0".repeat(32),
				"a".repeat(32)};
		for (String id : bad) {
			Result r = download(alice, id);
			assertEquals(404, r.status(), id);
			assertEquals("not_found", r.error(), id);
			assertNull(r.response.file(), id);
		}
		Result noId = h.send(h.authed(alice, "GET", DOWNLOAD));
		assertEquals(404, noId.status());
		assertEquals("not_found", noId.error());
		assertTrue(h.events.ofType("export.download").isEmpty(), "no event for a failed download");
	}

	@Test
	void aTemporaryFileCannotBeDownloaded() throws IOException {
		start(UNLIMITED);
		Files.createDirectories(exportDir);
		String id = "ab".repeat(16);
		Files.write(exportDir.resolve(id + ".zip.tmp"), new byte[] {1, 2, 3});
		assertEquals(404, download(alice, id).status());
	}

	@Test
	void aSymlinkedArchiveIsNotServed() throws IOException {
		start(UNLIMITED);
		Files.createDirectories(exportDir);
		Path secret = Files.write(dir.resolve("secret.txt"), "secret".getBytes(StandardCharsets.UTF_8));
		String id = "cd".repeat(16);
		try {
			Files.createSymbolicLink(exportDir.resolve(id + ".zip"), secret);
		} catch (UnsupportedOperationException | IOException | SecurityException e) {
			// Symbolic links are not available in this environment.
			return;
		}
		Result r = download(alice, id);
		assertEquals(404, r.status(), r.toString());
		assertNull(r.response.file());
	}

	// ------------------------------------------------------------------ retention

	@Test
	void anExpiredArchiveIsNotFoundAndPurgedByTheNextExport() throws IOException {
		start(UNLIMITED);
		String old = exportOk(selection()).get("exportId").getAsString();
		touch(zipOf(old), h.clock.instant());
		assertEquals(200, download(alice, old).status());

		// The panel session idles out after 30 minutes, so each step uses a fresh one.
		h.clock.advance(RETENTION.minusMinutes(1));
		assertEquals(200, download(h.tokenSession(ALICE), old).status(), "still within the retention");
		h.clock.advance(Duration.ofMinutes(2));
		alice = h.tokenSession(ALICE);
		Result expired = download(alice, old);
		assertEquals(404, expired.status());
		assertEquals("not_found", expired.error());
		assertTrue(Files.exists(zipOf(old)), "the file stays until the next purge");

		String fresh = exportOk(selection()).get("exportId").getAsString();

		assertFalse(Files.exists(zipOf(old)), "the next export purges expired archives");
		assertTrue(Files.exists(zipOf(fresh)));
		assertEquals(Set.of(fresh + ".zip", fresh + ".owner"), exportDirFiles());
		assertEquals(200, download(alice, fresh).status());
	}

	@Test
	void expiredArchivesAreAlsoPurgedWhenTheApiStarts() throws IOException {
		Files.createDirectories(exportDir);
		Path expired = Files.write(exportDir.resolve("11".repeat(16) + ".zip"), new byte[] {1});
		Path fresh = Files.write(exportDir.resolve("22".repeat(16) + ".zip"), new byte[] {1});
		Path other = Files.write(exportDir.resolve("notes.txt"), new byte[] {1});
		touch(expired, h.clock.instant().minus(RETENTION).minusSeconds(60));
		touch(fresh, h.clock.instant().minus(RETENTION).plusSeconds(60));
		touch(other, h.clock.instant().minus(Duration.ofDays(30)));

		start(UNLIMITED);

		assertFalse(Files.exists(expired));
		assertTrue(Files.exists(fresh));
		assertTrue(Files.exists(other), "only archives and temp files are purged");
	}

	@Test
	void staleTempFilesArePurgedAndFreshOnesKept() throws IOException {
		Files.createDirectories(exportDir);
		Path stale = Files.write(exportDir.resolve("33".repeat(16) + ".zip.tmp"), new byte[] {1});
		Path recent = Files.write(exportDir.resolve("44".repeat(16) + ".zip.tmp"), new byte[] {1});
		touch(stale, h.clock.instant().minus(Duration.ofHours(1)).minusSeconds(60));
		touch(recent, h.clock.instant().minus(Duration.ofMinutes(30)));
		start(UNLIMITED);
		assertFalse(Files.exists(stale), "leftover of an interrupted export");
		assertTrue(Files.exists(recent), "may belong to a running export");

		String id = exportOk(selection()).get("exportId").getAsString();
		assertTrue(Files.exists(recent));
		assertTrue(Files.exists(zipOf(id)));
	}

	// ------------------------------------------------------------------ cancellation and limits

	/** Makes the export pause (server "under load") so the test can cancel it at a known point. */
	private String submitPausedExport(Selection selection) {
		h.bridge.tickMillis = 1000.0;
		Result r = h.post(alice, EXPORT, body(DIM, encoded(selection)));
		assertEquals(202, r.status(), r.toString());
		String id = r.json().get("id").getAsString();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!w.jobs.get(id).message().startsWith("paused")) {
			assertTrue(System.nanoTime() < deadline, "export never paused: " + w.jobs.get(id));
			sleep(5);
		}
		return id;
	}

	@Test
	void aCancelledExportLeavesNoArchiveAndNoTempFile() throws IOException {
		start(UNLIMITED);
		Selection two = new Selection();
		two.addRegion(new RegionCoord(0, 0));
		two.addRegion(new RegionCoord(1, 0));
		String id = submitPausedExport(two);
		assertTrue(exportDirFiles().stream().anyMatch(n -> n.endsWith(".zip.tmp")),
				"the temp archive exists while the export runs");

		assertTrue(w.jobs.cancel(id));
		JsonObject job = awaitJob(id);

		assertEquals("cancelled", job.get("state").getAsString(), job.toString());
		assertEquals(Set.of(), exportDirFiles(), "no .zip or .zip.tmp may remain");
		assertTrue(h.events.ofType("export.created").isEmpty(), "a cancelled export is not announced");
	}

	@Test
	void aCancelledSingleRegionExportLeavesNoArchive() throws IOException {
		start(UNLIMITED);
		Selection one = new Selection();
		one.addRegion(new RegionCoord(1, 0));
		String id = submitPausedExport(one);

		assertTrue(w.jobs.cancel(id));
		JsonObject job = awaitJob(id);

		assertEquals("cancelled", job.get("state").getAsString(), job.toString());
		assertEquals(Set.of(), exportDirFiles(), "no .zip or .zip.tmp may remain");
	}

	@Test
	void anExportAboveTheByteLimitFailsAndLeavesNoFiles() throws IOException {
		start(100);
		JsonObject job = export(selection());

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertTrue(job.get("message").getAsString().contains("maxExportBytes"), job.get("message").getAsString());
		assertEquals(Set.of(), exportDirFiles());
		assertTrue(h.events.ofType("export.created").isEmpty());
		assertTrue(h.events.ofType("export.download").isEmpty());
	}

	@Test
	void exportingNeverChangesTheWorldFiles() throws IOException {
		start(UNLIMITED);
		Map<String, byte[]> before = RegionFiles.snapshot(w.worldDir);
		exportOk(selection());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(w.worldDir));
	}
}
