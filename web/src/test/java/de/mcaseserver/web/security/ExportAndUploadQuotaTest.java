package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.chunks;
import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.api.ExportApi;
import de.mcaseserver.web.api.UploadApi;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.ChunkRegions;
import de.mcaseserver.web.testsupport.Zips;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Per-account storage quotas: at most 8 kept exports (archives and images together, 429 {@code too_many_exports}) and
 * at most 4 kept uploads in any state (429 {@code too_many_uploads}); the limit of 2 active uploads is covered by
 * {@code UploadApiTest}.
 */
@Timeout(180)
class ExportAndUploadQuotaTest {
	private static final int DV = ChunkRegions.DV_26_3;

	@TempDir
	Path dir;
	ApiHarness a;

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, 1L << 30);
		ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1, 2, 3, 4, 5);
	}

	@AfterEach
	void tearDown() {
		a.close();
	}

	// ------------------------------------------------------------------ exports

	private JsonObject exportBody() {
		Selection selection = chunks(0, 0, 1, 2);
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("selection", ApiHarness.encoded(selection));
		return body;
	}

	private JsonObject imageBody() {
		JsonObject body = exportBody();
		body.addProperty("scale", 4);
		return body;
	}

	private Result zip(Sess session) {
		return a.h.post(session, ExportApi.EXPORT_PATH, exportBody().toString());
	}

	private Result image(Sess session) {
		return a.h.post(session, ExportApi.IMAGE_PATH, imageBody().toString());
	}

	/** Submits an export and waits until its job has finished. */
	private Result finished(Result submitted) {
		if (submitted.status() == 202) {
			JsonObject job = a.awaitJob(submitted.json().get("id").getAsString());
			assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		}
		return submitted;
	}

	private long ownedBy(UUID account) throws IOException {
		if (!Files.isDirectory(a.exportDir)) {
			return 0;
		}
		try (Stream<Path> files = Files.list(a.exportDir)) {
			return files.filter(p -> p.getFileName().toString().endsWith(".owner")).filter(p -> {
				try {
					return account.toString().equals(Files.readString(p).trim());
				} catch (IOException e) {
					return false;
				}
			}).count();
		}
	}

	@Test
	void anAccountKeepsAtMostEightZipExports() throws IOException {
		for (int i = 0; i < 8; i++) {
			assertEquals(202, finished(zip(a.alice)).status(), "export " + i);
		}
		assertEquals(8, ownedBy(ALICE));
		Result ninth = zip(a.alice);
		assertEquals(429, ninth.status(), ninth.toString());
		assertEquals("too_many_exports", ninth.error());
		assertEquals(8, ownedBy(ALICE), "a refused export leaves nothing behind");
		assertEquals(8, a.w.jobs.list().stream().filter(j -> j.type().equals("export")).count(), "and no job");
	}

	@Test
	void archivesAndImagesShareTheSameQuota() throws IOException {
		for (int i = 0; i < 4; i++) {
			assertEquals(202, finished(zip(a.alice)).status());
			assertEquals(202, finished(image(a.alice)).status());
		}
		assertEquals(8, ownedBy(ALICE));
		Result zip = zip(a.alice);
		assertEquals(429, zip.status());
		assertEquals("too_many_exports", zip.error());
		Result image = image(a.alice);
		assertEquals(429, image.status());
		assertEquals("too_many_exports", image.error());
	}

	@Test
	void theQuotaIsPerAccount() throws IOException {
		for (int i = 0; i < 8; i++) {
			finished(zip(a.alice));
		}
		assertEquals("too_many_exports", zip(a.alice).error());
		assertEquals(202, finished(zip(a.bob)).status(), "Bob has his own eight");
		assertEquals(202, finished(image(a.bob)).status());
		assertEquals(2, ownedBy(BOB));
	}

	@Test
	void expiredExportsFreeTheirSlots() throws IOException {
		for (int i = 0; i < 8; i++) {
			finished(zip(a.alice));
		}
		assertEquals("too_many_exports", zip(a.alice).error());
		// All archives become older than the retention of one hour.
		FileTime old = FileTime.from(a.h.clock.instant().minus(Duration.ofHours(2)));
		try (Stream<Path> files = Files.list(a.exportDir)) {
			for (Path file : files.toList()) {
				Files.setLastModifiedTime(file, old);
			}
		}
		assertEquals(202, finished(zip(a.alice)).status(), "purged archives no longer count");
		assertEquals(1, ownedBy(ALICE));
	}

	// Each queued export is only counted once it runs, and running exports of all accounts are added to the count of
	// the submitting account (running.size() is global): the quota can be exceeded by queueing exports behind busy
	// workers. Reproduction: four kept exports, both job threads busy, then eight more export requests are accepted
	// (the per-account job limit is the only brake); afterwards twelve archives belong to the account.
	@Test
	void queuedExportsCountTowardsTheQuota() throws Exception {
		for (int i = 0; i < 4; i++) {
			finished(zip(a.alice));
		}
		CountDownLatch release = new CountDownLatch(1);
		for (int i = 0; i < 2; i++) {
			a.w.jobs.submit("block", new UUID(7, i), "Blocker", progress -> {
				release.await(60, TimeUnit.SECONDS);
				return new JsonObject();
			});
		}
		Thread.sleep(300);
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			Result r = zip(a.alice);
			if (r.status() == 202) {
				ids.add(r.json().get("id").getAsString());
			}
		}
		release.countDown();
		for (String id : ids) {
			a.awaitJob(id);
		}
		assertTrue(ownedBy(ALICE) <= 8, "an account must not keep more than eight exports: " + ownedBy(ALICE));
	}

	// ------------------------------------------------------------------ uploads

	private static final String BEGIN = "/api/uploads/begin";
	private static final String DELETE = "/api/uploads/delete";

	private Result begin(Sess session, int size) {
		JsonObject body = new JsonObject();
		body.addProperty("name", "world.zip");
		body.addProperty("size", size);
		return a.h.post(session, BEGIN, body.toString());
	}

	/** Uploads the bytes and finishes the upload; returns the upload id and leaves its job finished. */
	private String upload(Sess session, byte[] data, boolean expectSuccess) {
		Result begin = begin(session, data.length);
		assertEquals(200, begin.status(), begin.toString());
		String id = begin.json().get("uploadId").getAsString();
		JsonObject piece = new JsonObject();
		piece.addProperty("uploadId", id);
		piece.addProperty("offset", 0);
		piece.addProperty("data", Base64.getEncoder().encodeToString(data));
		Result sent = a.h.post(session, UploadApi.CHUNK_PATH, piece.toString());
		assertEquals(200, sent.status(), sent.toString());
		Result finish = a.h.post(session, "/api/uploads/finish", json("uploadId", id));
		assertEquals(202, finish.status(), finish.toString());
		JsonObject job = a.awaitJob(finish.json().get("id").getAsString(), 60);
		assertEquals(expectSuccess ? "succeeded" : "failed", job.get("state").getAsString(), job.toString());
		return id;
	}

	private static byte[] validZip(int index) {
		return Zips.zip(java.util.Map.of("region/r." + index + ".0.mca", Zips.bytes(100, index)));
	}

	@Test
	void anAccountKeepsAtMostFourUploads() {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			ids.add(upload(a.alice, validZip(i), true));
		}
		Result fifth = begin(a.alice, 10);
		assertEquals(429, fifth.status(), fifth.toString());
		assertEquals("too_many_uploads", fifth.error());

		assertEquals(200, begin(a.bob, 10).status(), "the quota is per account");
		assertEquals(204, a.h.post(a.alice, DELETE, json("uploadId", ids.get(0))).status());
		assertEquals(200, begin(a.alice, 10).status(), "deleting an upload frees its slot");
		assertEquals("too_many_uploads", begin(a.alice, 10).error(), "the freed slot is taken again");
	}

	@Test
	void failedUploadsCountTowardsTheQuotaToo() {
		upload(a.alice, validZip(0), true);
		upload(a.alice, validZip(1), true);
		upload(a.alice, Zips.bytes(500, 9), false);
		upload(a.alice, Zips.bytes(500, 10), false);
		Result fifth = begin(a.alice, 10);
		assertEquals(429, fifth.status());
		assertEquals("too_many_uploads", fifth.error());
	}

	@Test
	void expiredUploadsFreeTheirSlots() {
		for (int i = 0; i < 4; i++) {
			upload(a.alice, validZip(i), true);
		}
		assertEquals("too_many_uploads", begin(a.alice, 10).error());
		a.h.clock.advance(Duration.ofMinutes(61));
		Sess fresh = a.h.tokenSession(ALICE);
		assertEquals(200, begin(fresh, 10).status(), "uploads older than the retention are purged");
		assertFalse(a.h.get(fresh, "/api/uploads").json().getAsJsonArray("uploads").isEmpty());
	}

	@Test
	void theLimitOfTwoActiveUploadsStillApplies() {
		assertEquals(200, begin(a.alice, 10).status());
		assertEquals(200, begin(a.alice, 10).status());
		Result third = begin(a.alice, 10);
		assertEquals(429, third.status());
		assertEquals("too_many_uploads", third.error());
	}
}
