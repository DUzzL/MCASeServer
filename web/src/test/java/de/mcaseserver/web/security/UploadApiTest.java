package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.web.api.UploadApi;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.ChunkRegions;
import de.mcaseserver.web.testsupport.RegionFiles;
import de.mcaseserver.web.testsupport.Zips;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Chunked uploads of world archives: limits, ordering, extraction rules, lifecycle and use as import source. */
@Timeout(120)
class UploadApiTest {
	private static final String BEGIN = "/api/uploads/begin";
	private static final String PIECE = UploadApi.CHUNK_PATH;
	private static final String FINISH = "/api/uploads/finish";
	private static final String DELETE = "/api/uploads/delete";
	private static final String LIST = "/api/uploads";
	private static final long MAX_UPLOAD = 64L << 20;
	private static final int DV = ChunkRegions.DV_26_3;

	@TempDir
	Path dir;
	ApiHarness a;

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, MAX_UPLOAD);
	}

	@AfterEach
	void tearDown() {
		a.close();
	}

	// ------------------------------------------------------------------ helpers

	private static JsonObject json(Object... keyValues) {
		JsonObject o = new JsonObject();
		for (int i = 0; i < keyValues.length; i += 2) {
			String key = (String) keyValues[i];
			Object value = keyValues[i + 1];
			if (value instanceof Number n) {
				o.addProperty(key, n);
			} else if (value instanceof Boolean b) {
				o.addProperty(key, b);
			} else if (value != null) {
				o.addProperty(key, value.toString());
			}
		}
		return o;
	}

	private Result begin(Sess s, Object name, Object size) {
		return a.h.post(s, BEGIN, json("name", name, "size", size).toString());
	}

	private String beginOk(Sess s, long size) {
		Result r = begin(s, "world.zip", size);
		assertEquals(200, r.status(), r.toString());
		assertEquals(UploadApi.PIECE_BYTES, r.json().get("pieceBytes").getAsInt());
		assertTrue(r.json().get("uploadId").getAsString().matches("^[0-9a-f]{32}$"));
		return r.json().get("uploadId").getAsString();
	}

	private Result piece(Sess s, String id, long offset, byte[] data) {
		return a.h.post(s, PIECE,
				json("uploadId", id, "offset", offset, "data", Base64.getEncoder().encodeToString(data)).toString());
	}

	/** Sends the whole archive in pieces; returns the upload id (not finished yet). */
	private String send(Sess s, byte[] zip) {
		String id = beginOk(s, zip.length);
		int offset = 0;
		while (offset < zip.length) {
			int n = Math.min(UploadApi.PIECE_BYTES, zip.length - offset);
			Result r = piece(s, id, offset, java.util.Arrays.copyOfRange(zip, offset, offset + n));
			assertEquals(200, r.status(), r.toString());
			offset += n;
			assertEquals(offset, r.json().get("received").getAsLong());
		}
		return id;
	}

	private JsonObject finish(Sess s, String id) {
		Result r = a.h.post(s, FINISH, json("uploadId", id).toString());
		assertEquals(202, r.status(), r.toString());
		assertEquals("upload", r.json().get("type").getAsString());
		return a.awaitJob(r.json().get("id").getAsString(), 120);
	}

	private String ready(Sess s, byte[] zip) {
		String id = send(s, zip);
		JsonObject job = finish(s, id);
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		return id;
	}

	private JsonObject entry(Sess s, String id) {
		JsonArray list = a.h.get(s, LIST).json().getAsJsonArray("uploads");
		for (int i = 0; i < list.size(); i++) {
			if (list.get(i).getAsJsonObject().get("uploadId").getAsString().equals(id)) {
				return list.get(i).getAsJsonObject();
			}
		}
		return null;
	}

	/** Relative paths (with '/') of every file below the extracted world of an upload. */
	private Set<String> extracted(String id) {
		Path world = a.uploadDir.resolve(id).resolve("world");
		return filesBelow(world);
	}

	private static Set<String> filesBelow(Path root) {
		Set<String> names = new TreeSet<>();
		if (!Files.isDirectory(root)) {
			return names;
		}
		try (Stream<Path> walk = Files.walk(root)) {
			walk.filter(Files::isRegularFile).forEach(p -> names.add(root.relativize(p).toString().replace('\\', '/')));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return names;
	}

	private static Map<String, byte[]> entries(Object... nameBytes) {
		Map<String, byte[]> map = new LinkedHashMap<>();
		for (int i = 0; i < nameBytes.length; i += 2) {
			map.put((String) nameBytes[i], (byte[]) nameBytes[i + 1]);
		}
		return map;
	}

	private static final byte[] DATA = Zips.bytes(100, 1);

	// ------------------------------------------------------------------ authentication

	@Test
	void everyUploadRouteRequiresASessionAndTheCsrfToken() {
		String id = beginOk(a.alice, 10);
		for (String path : new String[] {BEGIN, PIECE, FINISH, DELETE}) {
			assertEquals(401, a.h.send(remote("POST", path).body(json("uploadId", id, "size", 5).toString())).status(), path);
		}
		assertEquals(401, a.h.send(remote("GET", LIST)).status());
		String cookie = a.alice.cookieName() + "=" + a.alice.rawId();
		for (String path : new String[] {BEGIN, PIECE, FINISH, DELETE}) {
			Result r = a.h.send(remote("POST", path).cookie(cookie).body(json("uploadId", id, "size", 5).toString()));
			assertEquals(403, r.status(), path);
			assertEquals("csrf_rejected", r.error(), path);
		}
		assertEquals(1, a.h.get(a.alice, LIST).json().getAsJsonArray("uploads").size());
	}

	// ------------------------------------------------------------------ begin

	@Test
	void beginRefusesSizesAboveTheConfiguredMaximum() {
		Result r = begin(a.alice, "world.zip", MAX_UPLOAD + 1);
		assertEquals(413, r.status());
		assertEquals("upload_too_large", r.error());
		assertEquals(200, begin(a.alice, "world.zip", MAX_UPLOAD).status(), "the maximum itself is allowed");
		assertEquals(413, begin(a.alice, "w.zip", 1L << 40).status());
	}

	@Test
	void beginRefusesMissingOrIllegalSizes() {
		for (Object size : new Object[] {null, 0, -1, 1.5, "100", Long.MAX_VALUE, (1L << 53) + 1}) {
			Result r = begin(a.alice, "world.zip", size);
			assertEquals(400, r.status(), String.valueOf(size));
			assertEquals("bad_upload_request", r.error(), String.valueOf(size));
		}
		assertEquals(0, a.h.get(a.alice, LIST).json().getAsJsonArray("uploads").size());
	}

	@Test
	void beginAllowsTwoActiveUploadsPerAccount() {
		String first = beginOk(a.alice, 10);
		beginOk(a.alice, 10);
		Result third = begin(a.alice, "c.zip", 10);
		assertEquals(429, third.status());
		assertEquals("too_many_uploads", third.error());
		assertEquals(200, begin(a.bob, "b.zip", 10).status(), "the limit is per account");

		// Deleting one frees a slot.
		assertEquals(204, a.h.post(a.alice, DELETE, json("uploadId", first).toString()).status());
		assertEquals(200, begin(a.alice, "c.zip", 10).status());
	}

	@Test
	void finishedUploadsDoNotCountAsActive() {
		for (int i = 0; i < 3; i++) {
			ready(a.alice, Zips.zip(entries("region/r." + i + ".0.mca", DATA)));
		}
		assertEquals(3, a.h.get(a.alice, LIST).json().getAsJsonArray("uploads").size());
		assertEquals(200, begin(a.alice, "more.zip", 10).status());
	}

	@Test
	void theNameIsSanitizedAndOptional() {
		String evil = "../../etc/passwd<script>\u0000.zip";
		String id = beginOk(a.alice, 10);
		assertEquals("world.zip", entry(a.alice, id).get("name").getAsString());

		Result r = begin(a.alice, evil, 10);
		assertEquals(200, r.status());
		String name = entry(a.alice, r.json().get("uploadId").getAsString()).get("name").getAsString();
		assertFalse(name.contains("/") || name.contains("<") || name.contains("\u0000"), name);
		assertEquals(evil.replaceAll("[^A-Za-z0-9_. -]", "_"), name);

		a.h.post(a.alice, DELETE, json("uploadId", id).toString());
		Result noName = begin(a.alice, null, 10);
		assertEquals(200, noName.status());
		assertEquals("", entry(a.alice, noName.json().get("uploadId").getAsString()).get("name").getAsString());
		Result tooLong = begin(a.bob, "x".repeat(201), 10);
		assertEquals(200, tooLong.status(), "a long name is dropped, not refused");
		assertEquals("", entry(a.bob, tooLong.json().get("uploadId").getAsString()).get("name").getAsString());
	}

	// ------------------------------------------------------------------ pieces

	@Test
	void piecesMustArriveInOrder() {
		String id = beginOk(a.alice, 10);

		Result gap = piece(a.alice, id, 5, new byte[5]);
		assertEquals(409, gap.status());
		assertEquals("upload_out_of_order", gap.error());

		Result first = piece(a.alice, id, 0, new byte[6]);
		assertEquals(200, first.status(), first.toString());
		assertEquals(6, first.json().get("received").getAsLong());

		assertEquals(409, piece(a.alice, id, 0, new byte[4]).status(), "a repeated offset");
		assertEquals(409, piece(a.alice, id, 3, new byte[4]).status(), "an overlapping offset");
		assertEquals(409, piece(a.alice, id, 6, new byte[5]).status(), "beyond the announced size");
		assertEquals(409, piece(a.alice, id, 6, new byte[0]).status(), "an empty piece");

		Result last = piece(a.alice, id, 6, new byte[4]);
		assertEquals(200, last.status());
		assertEquals(10, last.json().get("received").getAsLong());
		assertEquals(409, piece(a.alice, id, 10, new byte[1]).status(), "nothing may follow the last byte");
	}

	@Test
	void malformedPiecesAreRefused() {
		String id = beginOk(a.alice, 10);
		String ok = Base64.getEncoder().encodeToString(new byte[2]);
		List<JsonObject> bad = List.of(json("uploadId", id, "offset", 0, "data", "***not base64***"),
				json("uploadId", id, "offset", 0), json("uploadId", id, "data", ok),
				json("offset", 0, "data", ok), json("uploadId", id, "offset", -1, "data", ok),
				json("uploadId", id, "offset", 0.5, "data", ok), json("uploadId", id, "offset", "0", "data", ok),
				json("uploadId", id, "offset", 0, "data", 12));
		for (JsonObject body : bad) {
			Result r = a.h.post(a.alice, PIECE, body.toString());
			assertEquals(400, r.status(), body.toString());
			assertEquals("bad_upload_request", r.error(), body.toString());
		}
		assertEquals(0, entry(a.alice, id).get("received").getAsLong());
	}

	@Test
	void aPieceBeyondTheTextLimitIsRefused() {
		String id = beginOk(a.alice, 5L << 20);
		String huge = "A".repeat(UploadApi.PIECE_BYTES / 3 * 4 + 9);
		Result r = a.h.post(a.alice, PIECE, json("uploadId", id, "offset", 0, "data", huge).toString());
		assertEquals(400, r.status());
		assertEquals("bad_upload_request", r.error());
		assertEquals(0, entry(a.alice, id).get("received").getAsLong());
	}

	@Test
	void aDecodedPieceLargerThanThePieceSizeIsRefused() {
		String id = beginOk(a.alice, UploadApi.PIECE_BYTES + 10L);
		Result r = piece(a.alice, id, 0, new byte[UploadApi.PIECE_BYTES + 1]);
		assertTrue(r.status() == 400 || r.status() == 409, r.toString());
	}

	@Test
	void aMaximumPieceIsAccepted() {
		String id = beginOk(a.alice, UploadApi.PIECE_BYTES + 10L);
		Result r = piece(a.alice, id, 0, new byte[UploadApi.PIECE_BYTES]);
		assertEquals(200, r.status(), r.toString().substring(0, Math.min(200, r.toString().length())));
		assertEquals(UploadApi.PIECE_BYTES, r.json().get("received").getAsLong());
	}

	@Test
	void theUploadedBytesAreStoredExactly() throws IOException {
		byte[] zip = Zips.zip(entries("region/r.0.0.mca", Zips.bytes(5000, 7)));
		String id = send(a.alice, zip);
		Path part = a.uploadDir.resolve(id).resolve("upload.zip.part");
		assertArrayEquals(zip, Files.readAllBytes(part));
	}

	// ------------------------------------------------------------------ finish and ownership

	@Test
	void finishNeedsAllBytes() {
		String id = beginOk(a.alice, 10);
		piece(a.alice, id, 0, new byte[4]);
		Result r = a.h.post(a.alice, FINISH, json("uploadId", id).toString());
		assertEquals(409, r.status());
		assertEquals("upload_incomplete", r.error());
		assertEquals("receiving", entry(a.alice, id).get("state").getAsString());
		assertEquals(0, a.w.jobs.list().size(), "no job for an incomplete upload");
		assertEquals(200, piece(a.alice, id, 4, new byte[6]).status(), "the upload can still be completed");
	}

	@Test
	void anUploadCanBeFinishedOnlyOnce() {
		String id = ready(a.alice, Zips.zip(entries("region/r.0.0.mca", DATA)));
		Result again = a.h.post(a.alice, FINISH, json("uploadId", id).toString());
		assertEquals(404, again.status());
		assertEquals("upload_not_found", again.error());
		assertEquals(404, piece(a.alice, id, 0, new byte[1]).status(), "no more pieces after the upload was finished");
	}

	@Test
	void anotherAccountsUploadIsNotFound() {
		String id = beginOk(a.alice, 10);
		Result p = piece(a.bob, id, 0, new byte[10]);
		assertEquals(404, p.status());
		assertEquals("upload_not_found", p.error());
		piece(a.alice, id, 0, new byte[10]);
		for (String path : new String[] {FINISH, DELETE}) {
			Result r = a.h.post(a.bob, path, json("uploadId", id).toString());
			assertEquals(404, r.status(), path);
			assertEquals("upload_not_found", r.error(), path);
		}
		assertEquals(0, a.h.get(a.bob, LIST).json().getAsJsonArray("uploads").size());
		assertEquals(1, a.h.get(a.alice, LIST).json().getAsJsonArray("uploads").size());
		assertEquals("receiving", entry(a.alice, id).get("state").getAsString(), "nothing happened to the upload");
	}

	@Test
	void unknownAndMalformedUploadIdsAreNotFound() {
		for (String id : new String[] {"0".repeat(32), "nope", "../..", "", "A".repeat(32), "0".repeat(31)}) {
			for (String path : new String[] {FINISH, DELETE}) {
				Result r = a.h.post(a.alice, path, json("uploadId", id).toString());
				assertEquals(404, r.status(), path + " " + id);
				assertEquals("upload_not_found", r.error());
			}
			assertEquals(404, piece(a.alice, id, 0, new byte[1]).status(), id);
		}
		assertEquals(404, a.h.post(a.alice, FINISH, "{}").status());
		assertEquals(404, a.h.post(a.alice, DELETE, "{}").status());
	}

	@Test
	void listShowsOnlyTheOwnUploads() {
		String mine = beginOk(a.alice, 10);
		String bobs = beginOk(a.bob, 20);
		JsonArray list = a.h.get(a.alice, LIST).json().getAsJsonArray("uploads");
		assertEquals(1, list.size());
		JsonObject entry = list.get(0).getAsJsonObject();
		assertEquals(mine, entry.get("uploadId").getAsString());
		assertEquals(10, entry.get("size").getAsLong());
		assertEquals(0, entry.get("received").getAsLong());
		assertEquals("receiving", entry.get("state").getAsString());
		assertNotNull(entry.get("created"));
		assertEquals(bobs, a.h.get(a.bob, LIST).json().getAsJsonArray("uploads").get(0).getAsJsonObject().get("uploadId")
				.getAsString());
	}

	// ------------------------------------------------------------------ extraction

	@Test
	void onlyCanonicalRegionFilesAreExtracted() throws IOException {
		byte[] r00 = Zips.bytes(120, 1);
		byte[] e00 = Zips.bytes(130, 2);
		byte[] p00 = Zips.bytes(140, 3);
		byte[] west = Zips.bytes(150, 4);
		byte[] mcc = Zips.bytes(160, 5);
		Map<String, byte[]> zip = new LinkedHashMap<>();
		zip.put("region/r.0.0.mca", r00);
		zip.put("entities/r.0.0.mca", e00);
		zip.put("poi/r.0.0.mca", p00);
		zip.put("region/r.-1.5.mca", west);
		zip.put("region/c.3.-4.mcc", mcc);
		// Everything below is ignored.
		zip.put("region/r.01.0.mca", DATA);
		zip.put("region/r.0.00.mca", DATA);
		zip.put("region/r.-0.0.mca", DATA);
		zip.put("region/r.+1.0.mca", DATA);
		zip.put("region/r.9999999.0.mca", DATA);
		zip.put("region/r.0.0.mca.bak", DATA);
		zip.put("region/R.1.1.mca", DATA);
		zip.put("region/c.01.2.mcc", DATA);
		zip.put("region/c.0.0.mca", DATA);
		zip.put("region/r.0.0.mcc", DATA);
		zip.put("region/sub/r.2.2.mca", DATA);
		zip.put("a/b/region/r.3.3.mca", DATA);
		zip.put("region", DATA);
		zip.put("level.dat", DATA);
		zip.put("playerdata/x.dat", DATA);
		zip.put("DIM-1/region.txt", DATA);
		zip.put("session.lock", DATA);
		zip.put("region/", new byte[0]);
		zip.put("misc/", new byte[0]);

		String id = ready(a.alice, Zips.zip(zip));

		assertEquals(Set.of("region/r.0.0.mca", "entities/r.0.0.mca", "poi/r.0.0.mca", "region/r.-1.5.mca",
				"region/c.3.-4.mcc"), extracted(id));
		Path world = a.uploadDir.resolve(id).resolve("world");
		assertArrayEquals(r00, Files.readAllBytes(world.resolve("region/r.0.0.mca")));
		assertArrayEquals(e00, Files.readAllBytes(world.resolve("entities/r.0.0.mca")));
		assertArrayEquals(p00, Files.readAllBytes(world.resolve("poi/r.0.0.mca")));
		assertArrayEquals(west, Files.readAllBytes(world.resolve("region/r.-1.5.mca")));
		assertArrayEquals(mcc, Files.readAllBytes(world.resolve("region/c.3.-4.mcc")));
		JsonObject entry = entry(a.alice, id);
		assertEquals("ready", entry.get("state").getAsString());
		assertEquals(5, entry.get("files").getAsLong());
		assertEquals(2, entry.get("regions").getAsLong(), "region files only; entities, poi and mcc are not counted");
		assertFalse(Files.exists(a.uploadDir.resolve(id).resolve("upload.zip.part")), "the raw archive is deleted");
		assertEquals(1, a.h.events.ofType("upload.ready").size());
		assertEquals(id, a.h.events.ofType("upload.ready").get(0).details().get("uploadId"));
	}

	@Test
	void aSingleTopLevelFolderIsAccepted() {
		String id = ready(a.alice, Zips.zip(entries("My World/region/r.0.0.mca", DATA, "My World/entities/r.0.0.mca", DATA,
				"My World/level.dat", DATA)));
		assertEquals(Set.of("region/r.0.0.mca", "entities/r.0.0.mca"), extracted(id));
	}

	@Test
	void theTopLevelFolderNameIsRestricted() {
		String id = ready(a.alice, Zips.zip(entries("a b/region/r.1.0.mca", DATA, "bad:name/region/r.2.0.mca", DATA,
				"x".repeat(65) + "/region/r.3.0.mca", DATA, "ok_name.1-2/poi/r.4.0.mca", DATA)));
		assertEquals(Set.of("region/r.1.0.mca", "poi/r.4.0.mca"), extracted(id));
	}

	@Test
	void duplicateEntriesUnderDifferentPrefixesFailTheUpload() {
		String id = send(a.alice, Zips.zip(entries("region/r.0.0.mca", DATA, "World/region/r.0.0.mca", Zips.bytes(100, 2))));
		JsonObject job = finish(a.alice, id);

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertTrue(job.get("message").getAsString().startsWith("Archiv ungültig"), job.get("message").getAsString());
		JsonObject entry = entry(a.alice, id);
		assertEquals("failed", entry.get("state").getAsString());
		assertTrue(entry.get("detail").getAsString().contains("doppelter Eintrag"), entry.toString());
		assertEquals(Set.of(), extracted(id), "a failed upload leaves no extracted files");
		assertTrue(a.h.events.ofType("upload.ready").isEmpty());
	}

	@Test
	void aFailedUploadCannotBeImportedButCanBeDeleted() {
		String id = send(a.alice, Zips.zip(entries("level.dat", DATA)));
		assertEquals("failed", finish(a.alice, id).get("state").getAsString());
		assertNull(a.uploads.folders(id, ALICE));

		JsonObject body = ApiHarness.planBody("import", DIM);
		body.addProperty("sourceUpload", id);
		Result r = a.h.post(a.alice, ApiHarness.PLAN, body.toString());
		assertEquals(400, r.status());
		assertEquals("bad_import_source", r.error());

		assertEquals(204, a.h.post(a.alice, DELETE, json("uploadId", id).toString()).status());
		assertFalse(Files.exists(a.uploadDir.resolve(id)));
	}

	@Test
	void archivesWithoutRegionFilesFail() {
		Map<String, Map<String, byte[]>> cases = new LinkedHashMap<>();
		cases.put("only other files", entries("level.dat", DATA, "playerdata/a.dat", DATA));
		cases.put("only ignored names", entries("region/r.01.0.mca", DATA, "region/sub/r.1.1.mca", DATA));
		cases.put("empty archive", entries());
		cases.put("only directories", entries("region/", new byte[0], "entities/", new byte[0]));
		for (Map.Entry<String, Map<String, byte[]>> c : cases.entrySet()) {
			String id = send(a.alice, Zips.zip(c.getValue()));
			JsonObject job = finish(a.alice, id);
			assertEquals("failed", job.get("state").getAsString(), c.getKey() + " " + job);
			assertTrue(entry(a.alice, id).get("detail").getAsString().contains("keine Region-Dateien"), c.getKey());
			assertEquals(Set.of(), extracted(id), c.getKey());
		}
	}

	@Test
	void garbageAndTruncatedArchivesFailCleanly() {
		byte[] zip = Zips.zip(entries("region/r.0.0.mca", Zips.bytes(20_000, 9), "region/r.1.0.mca", Zips.bytes(20_000, 10)));
		byte[][] bad = {Zips.bytes(5000, 3), java.util.Arrays.copyOf(zip, zip.length / 2), new byte[] {'P', 'K', 3, 4, 1},
				"not a zip at all".getBytes(java.nio.charset.StandardCharsets.UTF_8)};
		for (byte[] data : bad) {
			String id = send(a.alice, data);
			JsonObject job = finish(a.alice, id);
			assertEquals("failed", job.get("state").getAsString(), job.toString());
			assertEquals("failed", entry(a.alice, id).get("state").getAsString());
			assertEquals(Set.of(), extracted(id));
			assertEquals(204, a.h.post(a.alice, DELETE, json("uploadId", id).toString()).status());
		}
	}

	// ------------------------------------------------------------------ zip slip

	@Test
	void unsafeEntryNamesNeverWriteOutsideTheUploadFolder() throws IOException {
		String[] names = {"../region/r.0.0.mca", "../../region/r.0.0.mca", "/abs/region/r.0.0.mca", "/region/r.0.0.mca",
				"region\\..\\x", "region/..\\..\\x.mca", "region/../../x.mca", "region/../r.9.9.mca", "..\\region\\r.0.0.mca",
				"C:/x/region/r.0.0.mca", "C:\\x\\region\\r.0.0.mca", "region/r.0.0.mca/../../../evil", "region/./r.0.0.mca",
				"region//r.0.0.mca", "a/../region/r.0.0.mca", "..", "../", "region/..", "region/%2e%2e/r.0.0.mca",
				"region/r.0.0.mca\u0000.txt", "\\\\server\\share\\region\\r.0.0.mca", "~/region/r.0.0.mca"};
		Map<String, byte[]> before = outsideSnapshot();
		for (String name : names) {
			String id = send(a.alice, Zips.zip(entries(name, Zips.bytes(64, 5), "region/r.7.7.mca", DATA)));
			JsonObject job = finish(a.alice, id);
			assertEquals("succeeded", job.get("state").getAsString(), name + " " + job);

			Path world = a.uploadDir.resolve(id).resolve("world");
			for (String file : extracted(id)) {
				assertTrue(file.matches("^(region|entities|poi)/[^/]+$"), name + " -> " + file);
				assertTrue(Files.isRegularFile(world.resolve(file)));
				assertTrue(world.resolve(file).toRealPath().startsWith(world.toRealPath()), name);
			}
			assertTrue(extracted(id).contains("region/r.7.7.mca"));
			assertTrue(extracted(id).size() <= 2, name + " -> " + extracted(id));
			// Everything stays inside the per-upload folder.
			try (Stream<Path> walk = Files.walk(a.uploadDir.resolve(id))) {
				assertTrue(walk.filter(Files::isRegularFile).allMatch(p -> p.startsWith(a.uploadDir.resolve(id))));
			}
			RegionFiles.assertSameFiles(before, outsideSnapshot());
			// An account keeps at most four uploads, so every finished one is removed again.
			assertEquals(204, a.h.post(a.alice, DELETE, json("uploadId", id).toString()).status());
		}
	}

	@Test
	void namesThatLookLikeTraversalButAreNotCanonicalAreIgnored() {
		String id = ready(a.alice, Zips.zip(entries("region/r.7.7.mca", DATA, "region/..", DATA, "region\\r.1.1.mca", DATA,
				"/region/r.2.2.mca", DATA, "region/../x/r.3.3.mca", DATA, "\\region/r.4.4.mca", DATA)));
		assertEquals(Set.of("region/r.7.7.mca"), extracted(id));
	}

	/** Every file of the test's temp directory outside the uploads folder and the harness' own changing folders. */
	private Map<String, byte[]> outsideSnapshot() {
		Map<String, byte[]> all = new TreeMap<>(RegionFiles.snapshot(dir));
		all.keySet().removeIf(name -> name.startsWith("uploads/"));
		return all;
	}

	// ------------------------------------------------------------------ bombs

	@Test
	@Timeout(300)
	void anEntryAboveTheRegionFileLimitFailsCleanly() {
		long limit = 1024L * 255 * 4096 + 8192;
		byte[] zip = Zips.zeros("region/r.5.5.mca", limit + 1, entries("region/r.0.0.mca", DATA));
		assertTrue(zip.length < 8 << 20, "the archive itself is small: " + zip.length);
		String id = send(a.alice, zip);

		JsonObject job = finish(a.alice, id);

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertTrue(entry(a.alice, id).get("detail").getAsString().contains("Limit"), entry(a.alice, id).toString());
		assertEquals(Set.of(), extracted(id), "no extracted file stays, not even the small entry before the bomb");
		assertFalse(Files.exists(a.uploadDir.resolve(id).resolve("world").resolve("region").resolve("r.5.5.mca")));
	}

	@Test
	void anEntryJustWithinTheLimitIsAccepted() {
		// Not the maximum itself (that is a gigabyte); a mid-sized entry proves the limit is not hit early.
		String id = ready(a.alice, Zips.zip(entries("region/r.0.0.mca", new byte[3 << 20])));
		assertEquals(Set.of("region/r.0.0.mca"), extracted(id));
	}

	@Test
	@Timeout(300)
	void moreEntriesThanTheLimitFailTheUpload() {
		byte[] zip = Zips.manyDirectories(300_001, entries("region/r.0.0.mca", DATA));
		assertTrue(zip.length < MAX_UPLOAD, "archive size " + zip.length);
		String id = send(a.alice, zip);

		JsonObject job = finish(a.alice, id);

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertTrue(entry(a.alice, id).get("detail").getAsString().contains("zu viele"), entry(a.alice, id).toString());
		assertEquals(Set.of(), extracted(id));
	}

	// ------------------------------------------------------------------ delete, pins, purge

	@Test
	void deleteRemovesAnUploadAndItsFiles() {
		String id = ready(a.alice, Zips.zip(entries("region/r.0.0.mca", DATA)));
		assertTrue(Files.isDirectory(a.uploadDir.resolve(id)));

		Result r = a.h.post(a.alice, DELETE, json("uploadId", id).toString());

		assertEquals(204, r.status());
		assertFalse(Files.exists(a.uploadDir.resolve(id)));
		assertNull(entry(a.alice, id));
		assertNull(a.uploads.folders(id, ALICE));
		assertEquals(404, a.h.post(a.alice, DELETE, json("uploadId", id).toString()).status(), "twice");
	}

	@Test
	void aReceivingUploadCanBeDeleted() {
		String id = beginOk(a.alice, 100);
		piece(a.alice, id, 0, new byte[50]);
		assertEquals(204, a.h.post(a.alice, DELETE, json("uploadId", id).toString()).status());
		assertFalse(Files.exists(a.uploadDir.resolve(id)));
		assertEquals(404, piece(a.alice, id, 50, new byte[50]).status());
	}

	@Test
	void anUploadThatIsInUseCannotBeDeleted() {
		String id = ready(a.alice, Zips.zip(entries("region/r.0.0.mca", DATA)));
		a.uploads.pinUntil(id, Duration.ofMinutes(30));

		Result r = a.h.post(a.alice, DELETE, json("uploadId", id).toString());
		assertEquals(409, r.status());
		assertEquals("upload_in_use", r.error());
		assertTrue(Files.isDirectory(a.uploadDir.resolve(id)));

		a.uploads.pinUntil(id, Duration.ofMinutes(1));
		a.h.clock.advance(Duration.ofMinutes(20));
		Sess later = a.h.tokenSession(ALICE);
		assertEquals(409, a.h.post(later, DELETE, json("uploadId", id).toString()).status(),
				"a shorter pin never shortens an existing one");

		a.h.clock.advance(Duration.ofMinutes(11));
		assertEquals(204, a.h.post(later, DELETE, json("uploadId", id).toString()).status());
	}

	@Test
	void pinningAnUnknownUploadIsHarmless() {
		a.uploads.pinUntil("0".repeat(32), Duration.ofHours(1));
		a.uploads.pinUntil(null, Duration.ofHours(1));
	}

	@Test
	void anUploadThatIsBeingCheckedCannotBeDeletedOrExtended() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		for (int i = 0; i < 2; i++) {
			assertNotNull(a.w.jobs.submit("block", ALICE, "Alice", progress -> {
				release.await();
				return new JsonObject();
			}));
		}
		try {
			String id = send(a.alice, Zips.zip(entries("region/r.0.0.mca", DATA)));
			Result finish = a.h.post(a.alice, FINISH, json("uploadId", id).toString());
			assertEquals(202, finish.status());

			assertEquals("checking", entry(a.alice, id).get("state").getAsString());
			Result delete = a.h.post(a.alice, DELETE, json("uploadId", id).toString());
			assertEquals(404, delete.status());
			assertEquals("upload_not_found", delete.error());
			assertEquals(404, piece(a.alice, id, 0, new byte[1]).status());
			assertEquals(404, a.h.post(a.alice, FINISH, json("uploadId", id).toString()).status());
			assertNull(a.uploads.folders(id, ALICE), "not ready yet");
			assertTrue(Files.isDirectory(a.uploadDir.resolve(id)));

			// A checking upload counts as active.
			beginOk(a.alice, 10);
			assertEquals(429, begin(a.alice, "x.zip", 10).status());

			release.countDown();
			JsonObject job = a.awaitJob(finish.json().get("id").getAsString());
			assertEquals("succeeded", job.get("state").getAsString(), job.toString());
			assertEquals("ready", entry(a.alice, id).get("state").getAsString());
		} finally {
			release.countDown();
		}
	}

	@Test
	void expiredAndStuckUploadsArePurged() {
		String stuck = beginOk(a.alice, 100);
		String done = ready(a.bob, Zips.zip(entries("region/r.0.0.mca", DATA)));
		String pinned = ready(a.bob, Zips.zip(entries("region/r.1.0.mca", DATA)));
		a.uploads.pinUntil(pinned, Duration.ofHours(5));
		assertTrue(Files.isDirectory(a.uploadDir.resolve(stuck)));

		a.h.clock.advance(Duration.ofMinutes(61));

		assertEquals(0, a.h.get(a.h.tokenSession(ALICE), LIST).json().getAsJsonArray("uploads").size());
		assertFalse(Files.exists(a.uploadDir.resolve(stuck)), "an upload that stays receiving for an hour is dropped");
		assertFalse(Files.exists(a.uploadDir.resolve(done)), "a finished upload expires after the retention time");
		assertTrue(Files.isDirectory(a.uploadDir.resolve(pinned)), "a pinned upload outlives the retention time");
		Sess bob = a.h.tokenSession(BOB);
		assertNull(entry(bob, done));
		assertNotNull(entry(bob, pinned));
		assertNull(a.uploads.folders(done, BOB));
	}

	@Test
	void restartingTheApiWipesAllUploads() {
		String id = ready(a.alice, Zips.zip(entries("region/r.0.0.mca", DATA)));
		String partial = beginOk(a.bob, 100);
		assertTrue(Files.isDirectory(a.uploadDir.resolve(id)));
		assertTrue(Files.isDirectory(a.uploadDir.resolve(partial)));

		UploadApi restarted = new UploadApi(a.h.bridge, a.w.jobs, a.h.events, a.uploadDir, MAX_UPLOAD, Duration.ofHours(1),
				a.h.clock);

		assertTrue(filesBelow(a.uploadDir).isEmpty(), filesBelow(a.uploadDir).toString());
		assertFalse(Files.exists(a.uploadDir.resolve(id)));
		assertNull(restarted.folders(id, ALICE));
	}

	@Test
	void theConstructorRemovesStrayFilesOfEarlierRuns() throws IOException {
		Path stale = Files.createDirectories(dir.resolve("stale-uploads").resolve("0".repeat(32)).resolve("world")
				.resolve("region"));
		Files.write(stale.resolve("r.0.0.mca"), DATA);
		Files.write(dir.resolve("stale-uploads").resolve("stray.bin"), DATA);

		new UploadApi(a.h.bridge, a.w.jobs, a.h.events, dir.resolve("stale-uploads"), MAX_UPLOAD, Duration.ofHours(1),
				a.h.clock);

		assertTrue(filesBelow(dir.resolve("stale-uploads")).isEmpty());
		assertFalse(Files.exists(stale));
	}

	// ------------------------------------------------------------------ import from an upload

	private void stageSource(Path staging) {
		ChunkRegions.write(staging, 0, 0, DV, 80000, 3, 4, 5, 6);
	}

	private JsonObject importFromUpload(String uploadId, int offsetX, boolean overwrite) {
		JsonObject body = ApiHarness.planBody("import", DIM);
		body.addProperty("sourceUpload", uploadId);
		body.addProperty("offsetX", offsetX);
		body.addProperty("overwrite", overwrite);
		return body;
	}

	@Test
	void importsFromAReadyUploadAndPinsIt() throws IOException {
		Path staging = Files.createDirectories(dir.resolve("staging"));
		stageSource(staging);
		ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1, 2, 3);
		String id = ready(a.alice, Zips.zipFolders(staging, "My World/", "region", "entities", "poi"));
		assertEquals(Set.of("region/r.0.0.mca", "entities/r.0.0.mca", "poi/r.0.0.mca"), extracted(id));
		RegionFolders folders = a.uploads.folders(id, ALICE);
		assertNotNull(folders);
		assertNull(a.uploads.folders(id, BOB), "another account has no access to the folders");

		JsonObject plan = a.plan(a.alice, importFromUpload(id, 0, false));

		assertEquals(3, plan.get("chunks").getAsLong(), "x 4..6; x 3 exists in the target");
		assertEquals("upload:" + id, a.h.events.ofType("ops.plan").get(0).details().get("source"));
		Result pinned = a.h.post(a.alice, DELETE, json("uploadId", id).toString());
		assertEquals(409, pinned.status(), "a plan pins its source upload");
		assertEquals("upload_in_use", pinned.error());

		JsonObject job = a.execute(plan.get("planId").getAsString());
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		assertEquals(1003, ChunkRegions.marker(a.region(0, 0), 3), "the existing chunk is kept");
		for (int i = 4; i <= 6; i++) {
			assertEquals(80000 + i, ChunkRegions.marker(a.region(0, 0), i));
			assertNotNull(ChunkRegions.read(a.entities(0, 0), i));
		}
		assertEquals(DIM, a.h.bridge.writes.get(0).dimension());
		assertTrue(Files.isDirectory(a.uploadDir.resolve(id)), "the upload stays for further imports");
	}

	@Test
	void importsFromAnUploadWithAnOffset() throws IOException {
		Path staging = Files.createDirectories(dir.resolve("staging"));
		stageSource(staging);
		String id = ready(a.alice, Zips.zipFolders(staging, "", "region", "entities", "poi"));
		// A target dimension that already has all three folders (see OpsWriteApiTest for the missing-folder case).
		Files.createDirectories(a.dimDir.resolve("entities"));
		Files.createDirectories(a.dimDir.resolve("poi"));

		JsonObject plan = a.plan(a.alice, importFromUpload(id, 64, false));
		assertEquals(4, plan.get("chunks").getAsLong());
		JsonObject job = a.execute(plan.get("planId").getAsString());
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());

		assertEquals(80003, ChunkRegions.marker(a.region(2, 0), 3));
		assertEquals(67, ChunkRegions.read(a.region(2, 0), 3).getInt("xPos", -1));
	}

	@Test
	void anUploadOfAnotherAccountOrAnUnreadyOneIsNotAnImportSource() throws IOException {
		Path staging = Files.createDirectories(dir.resolve("staging"));
		stageSource(staging);
		String id = ready(a.alice, Zips.zipFolders(staging, "", "region"));
		String receiving = beginOk(a.alice, 100);

		for (String sourceId : new String[] {receiving, "0".repeat(32), "nope"}) {
			Result r = a.h.post(a.alice, ApiHarness.PLAN, importFromUpload(sourceId, 0, false).toString());
			assertEquals(400, r.status(), sourceId);
			assertEquals("bad_import_source", r.error(), sourceId);
		}
		Result foreign = a.h.post(a.bob, ApiHarness.PLAN, importFromUpload(id, 0, false).toString());
		assertEquals(400, foreign.status());
		assertEquals("bad_import_source", foreign.error());
		assertTrue(a.h.events.ofType("ops.plan").isEmpty());
	}

	@Test
	void anExpiredUploadIsNotAnImportSource() throws IOException {
		Path staging = Files.createDirectories(dir.resolve("staging"));
		stageSource(staging);
		String id = ready(a.alice, Zips.zipFolders(staging, "", "region"));
		a.h.clock.advance(Duration.ofMinutes(61));
		Result r = a.h.post(a.h.tokenSession(ALICE), ApiHarness.PLAN, importFromUpload(id, 0, false).toString());
		assertEquals(400, r.status());
		assertEquals("bad_import_source", r.error());
	}

	@Test
	void aDeletedUploadIsNotAnImportSource() throws IOException {
		Path staging = Files.createDirectories(dir.resolve("staging"));
		stageSource(staging);
		String id = ready(a.alice, Zips.zipFolders(staging, "", "region"));
		assertEquals(204, a.h.post(a.alice, DELETE, json("uploadId", id).toString()).status());
		assertEquals("bad_import_source",
				a.h.post(a.alice, ApiHarness.PLAN, importFromUpload(id, 0, false).toString()).error());
	}

	@Test
	void anUploadFileChangedAfterPlanningFailsTheWriteBeforeWriting() throws IOException {
		Path staging = Files.createDirectories(dir.resolve("staging"));
		stageSource(staging);
		String id = ready(a.alice, Zips.zipFolders(staging, "", "region", "entities", "poi"));
		JsonObject plan = a.plan(a.alice, importFromUpload(id, 0, false));
		assertEquals(4, plan.get("chunks").getAsLong());

		// The source loses chunks after the operator saw the summary.
		ChunkRegions.write(a.uploadDir.resolve(id).resolve("world"), 0, 0, DV, 80000, 3);
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		JsonObject job = a.execute(plan.get("planId").getAsString());

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertEquals("changed_since_plan", job.getAsJsonObject("result").get("status").getAsString());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
	}
}
