package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.chunks;
import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.web.api.ExportApi;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.ChunkRegions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Downloads are bound to the account that created the export ({@code <id>.owner} next to the archive). The archives
 * live for one hour in {@link ApiHarness}.
 */
@Timeout(120)
class ExportOwnerTest {
	private static final String DOWNLOAD = "/api/exports/download";
	private static final Duration RETENTION = Duration.ofHours(1);
	private static final String ORPHAN = "ab".repeat(16);

	@TempDir
	Path dir;
	ApiHarness a;

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, 1L << 30);
		ChunkRegions.write(a.dimDir, 0, 0, ChunkRegions.DV_26_3, 1000, 0, 1, 2, 3);
	}

	@AfterEach
	void tearDown() {
		a.close();
	}

	private String export(Sess session) {
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("selection", ApiHarness.encoded(chunks(0, 0, 1)));
		return a.jobOk(session, ExportApi.EXPORT_PATH, body).get("exportId").getAsString();
	}

	private Result download(Sess session, String id) {
		return a.h.getQ(session, DOWNLOAD + "?id=" + id);
	}

	private Path zip(String id) {
		return a.exportDir.resolve(id + ".zip");
	}

	private Path owner(String id) {
		return a.exportDir.resolve(id + ".owner");
	}

	private Set<String> files() throws IOException {
		Set<String> names = new TreeSet<>();
		try (Stream<Path> list = Files.list(a.exportDir)) {
			list.forEach(p -> names.add(p.getFileName().toString()));
		}
		return names;
	}

	private void touch(Path file, Instant when) throws IOException {
		Files.setLastModifiedTime(file, FileTime.from(when));
	}

	@Test
	void theOwnerFileHoldsTheAccountOfTheCreator() throws IOException {
		String byAlice = export(a.alice);
		String byBob = export(a.bob);
		assertEquals(ALICE.toString(), Files.readString(owner(byAlice), StandardCharsets.UTF_8).trim());
		assertEquals(BOB.toString(), Files.readString(owner(byBob), StandardCharsets.UTF_8).trim());
		assertEquals(Set.of(byAlice + ".zip", byAlice + ".owner", byBob + ".zip", byBob + ".owner"), files());
	}

	@Test
	void anotherAccountGetsNotFoundAndTheOwnerStillDownloads() {
		String id = export(a.alice);

		Result other = download(a.bob, id);

		assertEquals(404, other.status());
		assertEquals("not_found", other.error());
		assertTrue(a.h.events.ofType("export.download").isEmpty());
		Result mine = download(a.alice, id);
		assertEquals(200, mine.status());
		assertEquals(zip(id), mine.response.file());
		assertEquals(1, a.h.events.ofType("export.download").size());
		assertEquals(ALICE, a.h.events.ofType("export.download").get(0).account());
	}

	@Test
	void foreignAndUnknownExportsAreIndistinguishable() {
		String id = export(a.alice);
		Result foreign = download(a.bob, id);
		Result unknown = download(a.bob, "0".repeat(32));
		assertEquals(unknown.status(), foreign.status());
		assertEquals(unknown.bodyText(), foreign.bodyText());
		assertEquals(unknown.response.contentType(), foreign.response.contentType());
	}

	@Test
	void eachAccountOnlyGetsItsOwnExports() {
		String byAlice = export(a.alice);
		String byBob = export(a.bob);
		assertEquals(200, download(a.alice, byAlice).status());
		assertEquals(200, download(a.bob, byBob).status());
		assertEquals(404, download(a.alice, byBob).status());
		assertEquals(404, download(a.bob, byAlice).status());
	}

	@Test
	void anArchiveWithoutAnOwnerFileIsNotServedToAnyone() throws IOException {
		String id = export(a.alice);
		Files.delete(owner(id));
		assertEquals(404, download(a.alice, id).status());
		assertEquals(404, download(a.bob, id).status());
		assertTrue(a.h.events.ofType("export.download").isEmpty());
	}

	@Test
	void anUnreadableOwnerFileIsNotServedToAnyone() throws IOException {
		String id = export(a.alice);
		for (String content : new String[] {"", "garbage", ALICE + "x", BOB.toString(), "\n"}) {
			Files.writeString(owner(id), content, StandardCharsets.UTF_8);
			assertEquals(404, download(a.alice, id).status(), "[" + content + "]");
		}
		Files.writeString(owner(id), ALICE + "\n", StandardCharsets.UTF_8);
		assertEquals(200, download(a.alice, id).status(), "surrounding whitespace is tolerated");
	}

	@Test
	void anExpiredArchiveTakesItsOwnerFileWithItWhenTheNextExportPurges() throws IOException {
		String old = export(a.alice);
		touch(zip(old), a.h.clock.instant());
		touch(owner(old), a.h.clock.instant());
		a.h.clock.advance(RETENTION.plusMinutes(5));
		Sess alice = a.h.tokenSession(ALICE);
		assertEquals(404, download(alice, old).status(), "expired");
		assertTrue(Files.exists(owner(old)), "nothing is purged on download");

		String fresh = export(alice);

		assertFalse(Files.exists(zip(old)));
		assertFalse(Files.exists(owner(old)), "the owner file goes with the archive");
		assertEquals(Set.of(fresh + ".zip", fresh + ".owner"), files());
		assertEquals(200, download(alice, fresh).status());
	}

	@Test
	void anArchiveWithinTheRetentionKeepsItsOwnerFile() throws IOException {
		String kept = export(a.alice);
		touch(zip(kept), a.h.clock.instant());
		touch(owner(kept), a.h.clock.instant());
		a.h.clock.advance(RETENTION.minusMinutes(5));
		Sess alice = a.h.tokenSession(ALICE);
		String second = export(alice);
		assertTrue(Files.exists(zip(kept)));
		assertTrue(Files.exists(owner(kept)));
		assertEquals(Set.of(kept + ".zip", kept + ".owner", second + ".zip", second + ".owner"), files());
	}

	@Test
	void anOrphanedOwnerFileIsPurgedByTheNextExport() throws IOException {
		Files.createDirectories(a.exportDir);
		Path orphan = Files.writeString(a.exportDir.resolve(ORPHAN + ".owner"), ALICE.toString(), StandardCharsets.UTF_8);
		touch(orphan, a.h.clock.instant().minus(Duration.ofHours(2)));

		String id = export(a.alice);

		assertFalse(Files.exists(orphan));
		assertEquals(Set.of(id + ".zip", id + ".owner"), files());
	}

	@Test
	void aRecentOrphanedOwnerFileIsKeptBecauseItsExportMayStillBeRunning() throws IOException {
		Files.createDirectories(a.exportDir);
		Path recent = Files.writeString(a.exportDir.resolve(ORPHAN + ".owner"), ALICE.toString(), StandardCharsets.UTF_8);
		touch(recent, a.h.clock.instant().minus(Duration.ofMinutes(30)));

		String id = export(a.alice);

		assertTrue(Files.exists(recent), "the owner file is written before the archive is moved into place");
		assertEquals(Set.of(id + ".zip", id + ".owner", ORPHAN + ".owner"), files());
	}

	@Test
	void anOldOwnerFileWithItsArchivePresentIsKeptWhileTheArchiveLives() throws IOException {
		String id = export(a.alice);
		touch(owner(id), a.h.clock.instant().minus(Duration.ofHours(3)));
		touch(zip(id), a.h.clock.instant());

		export(a.alice);

		assertTrue(Files.exists(owner(id)));
		assertEquals(200, download(a.alice, id).status());
	}

	@Test
	void orphanedOwnerFilesAreAlsoPurgedWhenTheApiStarts() throws IOException {
		Files.createDirectories(a.exportDir);
		Path orphan = Files.writeString(a.exportDir.resolve(ORPHAN + ".owner"), ALICE.toString(), StandardCharsets.UTF_8);
		Path recent = Files.writeString(a.exportDir.resolve("cd".repeat(16) + ".owner"), BOB.toString(),
				StandardCharsets.UTF_8);
		touch(orphan, a.h.clock.instant().minus(Duration.ofHours(5)));
		touch(recent, a.h.clock.instant().minus(Duration.ofMinutes(5)));

		new ExportApi(a.h.bridge, a.w.paths, a.w.jobs, a.h.events, a.exportDir, RETENTION, 1L << 30, 32 << 20, 50.0,
				a.gate, a.h.clock);

		assertFalse(Files.exists(orphan));
		assertTrue(Files.exists(recent));
	}

	@Test
	void expiredArchivesAreAlsoPurgedWithTheirOwnerFileWhenTheApiStarts() throws IOException {
		String id = export(a.alice);
		touch(zip(id), a.h.clock.instant().minus(RETENTION).minusSeconds(60));

		new ExportApi(a.h.bridge, a.w.paths, a.w.jobs, a.h.events, a.exportDir, RETENTION, 1L << 30, 32 << 20, 50.0,
				a.gate, a.h.clock);

		assertFalse(Files.exists(zip(id)));
		assertFalse(Files.exists(owner(id)));
	}

	@Test
	void anOwnerFileNeverMakesAnythingDownloadableByItself() throws IOException {
		Files.createDirectories(a.exportDir);
		Files.writeString(a.exportDir.resolve(ORPHAN + ".owner"), ALICE.toString(), StandardCharsets.UTF_8);
		Result r = download(a.alice, ORPHAN);
		assertEquals(404, r.status());
		assertEquals("not_found", r.error());
	}
}
