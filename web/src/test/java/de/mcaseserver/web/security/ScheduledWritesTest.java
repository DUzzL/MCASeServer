package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.EXECUTE;
import static de.mcaseserver.web.security.ApiHarness.OTHER;
import static de.mcaseserver.web.security.ApiHarness.chunks;
import static de.mcaseserver.web.security.ApiHarness.executeBody;
import static de.mcaseserver.web.security.ApiHarness.planBody;
import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.mcaseserver.core.script.ScriptEngine;
import de.mcaseserver.core.script.ScriptPolicy;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.api.ScheduledWrites;
import de.mcaseserver.web.api.ScriptAccess;
import de.mcaseserver.web.api.UploadApi;
import de.mcaseserver.web.auth.Account;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.security.SecurityHarness.Event;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.testsupport.ChunkRegions;
import de.mcaseserver.web.testsupport.RegionFiles;
import de.mcaseserver.web.testsupport.Zips;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Writes applied at the next server start (variant C): scheduling through {@code POST /api/ops/execute} with
 * {@code "mode":"restart"}, listing and cancelling, and {@link ScheduledWrites#runAll} on real files.
 *
 * <p>Nether (target): r.0.0 chunks x 0..5 (marker 1000 + index), r.1.0 chunks x 32..34 (marker 2000 + index).
 * Overworld: r.0.0 chunks x 3..8 (marker 50000 + index).
 */
@Timeout(180)
class ScheduledWritesTest {
	private static final int DV = ChunkRegions.DV_26_3;
	private static final String SCHEDULED = "/api/ops/scheduled";
	private static final String CANCEL = "/api/ops/scheduled/cancel";

	@TempDir
	Path dir;
	ApiHarness a;
	Path pending;
	Path jobsDir;
	final List<JobManager> managers = new ArrayList<>();

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, 1L << 30);
		pending = dir.resolve("mcaseserver").resolve("state").resolve("pending");
		jobsDir = dir.resolve("mcaseserver").resolve("state").resolve("jobs");
		a.ops.useScheduledDir(pending);
		ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1, 2, 3, 4, 5);
		ChunkRegions.write(a.dimDir, 1, 0, DV, 2000, 0, 1, 2);
		ChunkRegions.write(a.otherDir, 0, 0, DV, 50000, 3, 4, 5, 6, 7, 8);
	}

	@AfterEach
	void tearDown() {
		managers.forEach(JobManager::close);
		a.close();
	}

	// ------------------------------------------------------------------ helpers

	private JsonObject changeBody(String fields, Selection selection) {
		JsonObject body = planBody("change", DIM, selection);
		body.addProperty("fields", fields);
		return body;
	}

	private Result executeRestart(String planId, String password) {
		JsonObject body = executeBody(planId, password);
		body.addProperty("mode", "restart");
		return a.h.post(a.alice, EXECUTE, body.toString());
	}

	/** Plans the request as Alice and schedules it for the next start; returns the scheduled id. */
	private String schedule(JsonObject planBody) {
		JsonObject plan = a.plan(a.alice, planBody);
		String planId = plan.get("planId").getAsString();
		assertFalse(planId.isEmpty(), plan.toString());
		Result r = executeRestart(planId, ALICE_PASSWORD);
		assertEquals(200, r.status(), r.toString());
		String id = r.json().get("scheduledId").getAsString();
		assertTrue(id.matches("^[0-9a-f]{24}$"), id);
		return id;
	}

	private JsonObject stored(String id) throws IOException {
		return JsonParser.parseString(Files.readString(pending.resolve(id + ".json"), StandardCharsets.UTF_8))
				.getAsJsonObject();
	}

	private List<String> pendingFiles() throws IOException {
		if (!Files.isDirectory(pending)) {
			return List.of();
		}
		try (Stream<Path> files = Files.list(pending)) {
			return files.map(p -> p.getFileName().toString()).sorted().toList();
		}
	}

	private List<ScheduledWrites.Outcome> run(BiPredicate<UUID, Long> authorized, ScriptEngine engine) {
		return ScheduledWrites.runAll(pending, a.h.bridge.journalDir, jobsDir,
				id -> id.equals(DIM) ? a.dimDir : id.equals(OTHER) ? a.otherDir : null, 32 << 20, authorized, engine);
	}

	private List<ScheduledWrites.Outcome> run() {
		return run((owner, version) -> true, null);
	}

	private Map<String, byte[]> world() {
		Map<String, byte[]> all = new java.util.TreeMap<>(RegionFiles.snapshot(a.otherDir));
		return all;
	}

	private static long markerOrMissing(Path file, int index) {
		return ChunkRegions.marker(file, index);
	}

	private Event onlyEvent(String type) {
		List<Event> events = a.h.events.ofType(type);
		assertEquals(1, events.size(), type + " " + events);
		return events.get(0);
	}

	private static Set<String> keys(JsonObject json) {
		return new HashSet<>(json.keySet());
	}

	// ------------------------------------------------------------------ scheduling

	@Test
	void schedulingStoresTheRequestAndTouchesNeitherTheWorldNorTheMaintenanceBridge() throws IOException {
		Map<String, byte[]> before = world();
		JsonObject plan = a.plan(a.alice, planBody("delete", DIM, chunks(0, 0, 1)));
		Result r = executeRestart(plan.get("planId").getAsString(), ALICE_PASSWORD);

		assertEquals(200, r.status(), r.toString());
		String id = r.json().get("scheduledId").getAsString();
		assertEquals(Set.of("scheduledId"), keys(r.json()));
		assertEquals(List.of(id + ".json"), pendingFiles());
		assertTrue(a.h.bridge.writes.isEmpty(), "nothing runs now");
		RegionFiles.assertSameFiles(before, world());
		assertTrue(a.w.jobs.list().stream().noneMatch(j -> j.type().equals("delete")), "no write job was created");

		JsonObject file = stored(id);
		assertEquals(1, file.get("format").getAsInt());
		assertEquals(id, file.get("id").getAsString());
		assertEquals("delete", file.get("operation").getAsString());
		assertEquals(DIM, file.get("dimension").getAsString());
		assertEquals(ALICE.toString(), file.get("account").getAsString());
		assertEquals("Alice", file.get("accountName").getAsString());
		assertEquals(a.h.auth.account(ALICE).credentialVersion(), file.get("credentialVersion").getAsLong());
		assertEquals(2, file.get("chunks").getAsLong());
		JsonArray units = file.getAsJsonArray("units");
		assertEquals(1, units.size());
		assertEquals("[0,0,2]", units.get(0).toString(), "region x, region z and the confirmed chunk count");
		assertNotNull(file.get("created"));
		assertNotNull(file.get("description"));
	}

	@Test
	void thePasswordAndTheConfirmationNeverReachTheFile() throws IOException {
		String id = schedule(planBody("delete", DIM, chunks(0, 0, 1)));
		String text = Files.readString(pending.resolve(id + ".json"), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
		assertFalse(text.contains(ALICE_PASSWORD.toLowerCase(Locale.ROOT)));
		assertFalse(text.contains("password"));
		assertFalse(text.contains("backupconfirmed"));
		assertFalse(text.contains("totp"));
	}

	@Test
	void onlyWhitelistedRequestFieldsAreStored() throws IOException {
		JsonObject body = changeBody("InhabitedTime = 5", chunks(0, 0, 1));
		body.addProperty("force", true);
		body.addProperty("password", "leak-me-please-123");
		body.addProperty("backupConfirmed", true);
		body.addProperty("evil", "<script>");
		body.addProperty("sourceDimension", OTHER);
		body.addProperty("mode", "restart");
		String id = schedule(body);

		JsonObject request = stored(id).getAsJsonObject("request");
		assertEquals(Set.of("type", "dimension", "selection", "fields", "force"), keys(request));
		assertEquals("change", request.get("type").getAsString());
		assertEquals(DIM, request.get("dimension").getAsString());
		assertEquals("InhabitedTime = 5", request.get("fields").getAsString());
		assertTrue(request.get("force").getAsBoolean());
		String text = Files.readString(pending.resolve(id + ".json"), StandardCharsets.UTF_8);
		assertFalse(text.contains("leak-me-please-123"));
		assertFalse(text.contains("<script>"));
	}

	@Test
	void everyOperationStoresOnlyItsOwnFields() throws IOException {
		JsonObject swap = planBody("swap", DIM);
		swap.addProperty("ax", 0);
		swap.addProperty("az", 0);
		swap.addProperty("bx", 1);
		swap.addProperty("bz", 0);
		swap.addProperty("selection", ApiHarness.encoded(chunks(0, 0)));
		swap.addProperty("fields", "ignored");
		assertEquals(Set.of("type", "dimension", "ax", "az", "bx", "bz"),
				keys(stored(schedule(swap)).getAsJsonObject("request")));

		JsonObject defrag = planBody("defragment", DIM, chunks(0, 0));
		defrag.addProperty("offsetX", 3);
		ChunkRegions.fragment(a.region(0, 0), 2);
		assertEquals(Set.of("type", "dimension", "selection"),
				keys(stored(schedule(defrag)).getAsJsonObject("request")));

		JsonObject importBody = planBody("import", DIM);
		importBody.addProperty("sourceDimension", OTHER);
		importBody.addProperty("offsetX", 8);
		importBody.addProperty("overwrite", true);
		importBody.addProperty("fields", "ignored");
		assertEquals(Set.of("type", "dimension", "sourceDimension", "offsetX", "overwrite"),
				keys(stored(schedule(importBody)).getAsJsonObject("request")));
	}

	@Test
	void aFilterResultIsStoredAsTheSelectionItStandsFor() throws Exception {
		JsonObject filter = a.runFilter(a.alice, "xPos >= 3 AND xPos <= 4");
		JsonObject body = planBody("delete", DIM);
		body.addProperty("filterResultId", filter.get("resultId").getAsString());
		String id = schedule(body);

		JsonObject request = stored(id).getAsJsonObject("request");
		assertNull(request.get("filterResultId"), "the result id would be gone after the restart");
		assertNotNull(request.get("selection"));
		Selection selection = SelectionCodec.decode(Base64.getDecoder().decode(request.get("selection").getAsString()));
		assertEquals(List.of(3, 4), ApiHarness.xsOf(selection));

		run();
		assertEquals(-1, markerOrMissing(a.region(0, 0), 3));
		assertEquals(-1, markerOrMissing(a.region(0, 0), 4));
		assertEquals(1002, markerOrMissing(a.region(0, 0), 2));
		assertEquals(1005, markerOrMissing(a.region(0, 0), 5));
	}

	@Test
	void schedulingIsAuditedAndConsumesThePlan() throws IOException {
		JsonObject plan = a.plan(a.alice, planBody("delete", DIM, chunks(0, 0, 1)));
		String planId = plan.get("planId").getAsString();
		Result r = executeRestart(planId, ALICE_PASSWORD);
		String id = r.json().get("scheduledId").getAsString();

		Event event = onlyEvent("ops.scheduled");
		assertEquals("Alice", event.name());
		assertEquals(ALICE, event.account());
		assertEquals(Map.of("operation", "delete", "dimension", DIM, "scheduledId", id, "units", "1", "chunks", "2"),
				event.details());
		assertTrue(a.h.events.ofType("ops.execute").isEmpty(), "nothing was executed");

		Result again = executeRestart(planId, ALICE_PASSWORD);
		assertEquals(404, again.status());
		assertEquals("plan_not_found", again.error());
		assertEquals(1, pendingFiles().size());
	}

	@Test
	void schedulingNeedsThePasswordAndTheBackupConfirmationLikeAnyWrite() throws IOException {
		JsonObject plan = a.plan(a.alice, planBody("delete", DIM, chunks(0, 0, 1)));
		String planId = plan.get("planId").getAsString();

		Result wrong = executeRestart(planId, "definitely-the-wrong-password");
		assertEquals(403, wrong.status());
		assertEquals("step_up_failed", wrong.error());

		JsonObject noBackup = executeBody(planId, ALICE_PASSWORD);
		noBackup.addProperty("backupConfirmed", false);
		noBackup.addProperty("mode", "restart");
		Result refused = a.h.post(a.alice, EXECUTE, noBackup.toString());
		assertEquals(400, refused.status());
		assertEquals("backup_not_confirmed", refused.error());

		JsonObject missing = executeBody("0".repeat(32), ALICE_PASSWORD);
		missing.addProperty("mode", "restart");
		assertEquals(404, a.h.post(a.alice, EXECUTE, missing.toString()).status());

		assertEquals(List.of(), pendingFiles());
		assertTrue(a.h.events.ofType("ops.scheduled").isEmpty());
		// The plan survived all refusals and can still be scheduled.
		assertEquals(200, executeRestart(planId, ALICE_PASSWORD).status());
	}

	@Test
	void anotherOperatorCannotScheduleAPlanOfSomebodyElse() throws IOException {
		JsonObject plan = a.plan(a.alice, planBody("delete", DIM, chunks(0, 0, 1)));
		JsonObject body = executeBody(plan.get("planId").getAsString(), SecurityHarness.BOB_PASSWORD);
		body.addProperty("mode", "restart");
		Result r = a.h.post(a.bob, EXECUTE, body.toString());
		assertEquals(404, r.status());
		assertEquals("plan_not_found", r.error());
		assertEquals(List.of(), pendingFiles());
	}

	@Test
	void anImportFromAnUploadCannotWaitForARestart() throws Exception {
		Path staging = Files.createDirectories(dir.resolve("staging"));
		ChunkRegions.write(staging, 0, 0, DV, 80000, 3, 4, 5, 6);
		byte[] zip = Zips.zipFolders(staging, "", "region", "entities", "poi");
		String uploadId = upload(zip);
		JsonObject body = planBody("import", DIM);
		body.addProperty("sourceUpload", uploadId);
		body.addProperty("offsetX", 0);
		JsonObject plan = a.plan(a.alice, body);
		assertFalse(plan.get("planId").getAsString().isEmpty());

		Result r = executeRestart(plan.get("planId").getAsString(), ALICE_PASSWORD);
		assertEquals(400, r.status(), r.toString());
		assertEquals("restart_not_supported", r.error());
		assertEquals(List.of(), pendingFiles());
		assertTrue(a.h.events.ofType("ops.scheduled").isEmpty());
	}

	private String upload(byte[] zip) {
		JsonObject beginBody = new JsonObject();
		beginBody.addProperty("name", "world.zip");
		beginBody.addProperty("size", zip.length);
		Result begin = a.h.post(a.alice, "/api/uploads/begin", beginBody.toString());
		assertEquals(200, begin.status(), begin.toString());
		String id = begin.json().get("uploadId").getAsString();
		JsonObject piece = new JsonObject();
		piece.addProperty("uploadId", id);
		piece.addProperty("offset", 0);
		piece.addProperty("data", Base64.getEncoder().encodeToString(zip));
		Result sent = a.h.post(a.alice, UploadApi.CHUNK_PATH, piece.toString());
		assertEquals(200, sent.status(), sent.toString());
		Result finish = a.h.post(a.alice, "/api/uploads/finish", json("uploadId", id));
		assertEquals(202, finish.status(), finish.toString());
		JsonObject job = a.awaitJob(finish.json().get("id").getAsString(), 60);
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		return id;
	}

	@Test
	void withoutAScheduledFolderRestartIsNotSupported() throws IOException {
		Path other = Files.createDirectories(dir.resolve("second"));
		try (ApiHarness b = new ApiHarness(other, 1L << 30)) {
			ChunkRegions.write(b.dimDir, 0, 0, DV, 1000, 0, 1, 2);
			JsonObject plan = b.plan(b.alice, planBody("delete", DIM, chunks(0, 0)));
			JsonObject body = executeBody(plan.get("planId").getAsString(), ALICE_PASSWORD);
			body.addProperty("mode", "restart");
			Result r = b.h.post(b.alice, EXECUTE, body.toString());
			assertEquals(400, r.status());
			assertEquals("restart_not_supported", r.error());

			Result list = b.h.get(b.alice, SCHEDULED);
			assertEquals(200, list.status());
			assertFalse(list.json().get("enabled").getAsBoolean());
			assertEquals(0, list.json().getAsJsonArray("scheduled").size());
			assertEquals(404, b.h.post(b.alice, CANCEL, json("id", "0".repeat(24))).status());
		}
	}

	@Test
	void atMostEightWritesCanBePending() throws IOException {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			ids.add(schedule(planBody("delete", DIM, chunks(0, i % 6))));
		}
		assertEquals(8, pendingFiles().size());

		JsonObject plan = a.plan(a.alice, planBody("delete", DIM, chunks(0, 0)));
		Result ninth = executeRestart(plan.get("planId").getAsString(), ALICE_PASSWORD);
		assertEquals(409, ninth.status(), ninth.toString());
		assertEquals("too_many_scheduled", ninth.error());
		assertEquals(8, pendingFiles().size());
		assertEquals(8, a.h.events.ofType("ops.scheduled").size(), "a refusal is not audited as scheduled");

		assertEquals(204, a.h.post(a.alice, CANCEL, json("id", ids.get(3))).status());
		JsonObject replan = a.plan(a.alice, planBody("delete", DIM, chunks(0, 1)));
		assertEquals(200, executeRestart(replan.get("planId").getAsString(), ALICE_PASSWORD).status(),
				"a free slot can be used again");
	}

	// ------------------------------------------------------------------ list and cancel

	@Test
	void theListShowsEveryPendingWriteWithoutItsRequest() {
		String first = schedule(planBody("delete", DIM, chunks(0, 0, 1)));
		String second = schedule(changeBody("InhabitedTime = 5", chunks(0, 2)));

		Result r = a.h.get(a.bob, SCHEDULED);
		assertEquals(200, r.status());
		assertTrue(r.json().get("enabled").getAsBoolean());
		JsonArray list = r.json().getAsJsonArray("scheduled");
		assertEquals(2, list.size());
		Set<String> ids = new HashSet<>();
		for (var element : list) {
			JsonObject entry = element.getAsJsonObject();
			ids.add(entry.get("id").getAsString());
			assertEquals(Set.of("id", "operation", "dimension", "description", "owner", "created", "units", "chunks"),
					keys(entry));
			assertEquals("Alice", entry.get("owner").getAsString());
			assertEquals(DIM, entry.get("dimension").getAsString());
		}
		assertEquals(Set.of(first, second), ids);
		assertFalse(r.bodyText().contains("selection"));
		assertFalse(r.bodyText().contains("InhabitedTime"));
	}

	@Test
	void listAndCancelNeedASession() {
		schedule(planBody("delete", DIM, chunks(0, 0)));
		assertEquals(401, a.h.send(remote("GET", SCHEDULED)).status());
		assertEquals(401, a.h.send(remote("POST", CANCEL).body(json("id", "0".repeat(24)))).status());
		String cookie = a.alice.cookieName() + "=" + a.alice.rawId();
		Result noCsrf = a.h.send(remote("POST", CANCEL).cookie(cookie).body(json("id", "0".repeat(24))));
		assertEquals(403, noCsrf.status());
		assertEquals("csrf_rejected", noCsrf.error());
	}

	@Test
	void cancellingRemovesTheFileAndIsAudited() throws IOException {
		String keep = schedule(planBody("delete", DIM, chunks(0, 0)));
		String drop = schedule(planBody("delete", DIM, chunks(0, 1)));
		Map<String, byte[]> before = world();

		Result r = a.h.post(a.alice, CANCEL, json("id", drop));
		assertEquals(204, r.status(), r.toString());
		RegionFiles.assertSameFiles(before, world());
		assertEquals(List.of(keep + ".json"), pendingFiles());
		Event event = onlyEvent("ops.scheduled.cancel");
		assertEquals(Map.of("scheduledId", drop), event.details());
		assertEquals("Alice", event.name());

		assertEquals(404, a.h.post(a.alice, CANCEL, json("id", drop)).status(), "already gone");
		assertEquals(1, a.h.events.ofType("ops.scheduled.cancel").size());

		List<ScheduledWrites.Outcome> outcomes = run();
		assertEquals(1, outcomes.size());
		assertEquals(keep, outcomes.get(0).id());
		assertEquals(1001, markerOrMissing(a.region(0, 0), 1), "the cancelled write never ran");
		assertEquals(-1, markerOrMissing(a.region(0, 0), 0), "the other one did");
	}

	@Test
	void cancelRefusesMalformedAndUnknownIdsAndNeverLeavesTheFolder() throws IOException {
		String id = schedule(planBody("delete", DIM, chunks(0, 0)));
		Path outside = dir.resolve("mcaseserver").resolve("state").resolve("victim.json");
		Files.writeString(outside, "{}");
		for (String bad : new String[] {"../victim", "..\\victim", "../victim.json", "", " ", id.toUpperCase(Locale.ROOT), id + "0",
				id.substring(1), "0".repeat(24), id + ".json", "%2e%2e/victim", "/etc/passwd"}) {
			Result r = a.h.post(a.alice, CANCEL, json("id", bad));
			assertEquals(404, r.status(), "id '" + bad + "'");
			assertEquals("not_found", r.error());
		}
		assertEquals(404, a.h.post(a.alice, CANCEL, "{}").status());
		JsonObject number = new JsonObject();
		number.addProperty("id", 5);
		assertEquals(404, a.h.post(a.alice, CANCEL, number.toString()).status());
		assertTrue(Files.exists(outside));
		assertEquals(List.of(id + ".json"), pendingFiles());
		assertTrue(a.h.events.ofType("ops.scheduled.cancel").isEmpty());
	}

	// ------------------------------------------------------------------ runAll: applying

	@Test
	void aScheduledDeleteRemovesExactlyTheSelectedChunksAndNothingElse() throws IOException {
		String id = schedule(planBody("delete", DIM, chunks(0, 0, 1)));
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		List<ScheduledWrites.Outcome> outcomes = run();

		assertEquals(1, outcomes.size());
		ScheduledWrites.Outcome outcome = outcomes.get(0);
		assertEquals(id, outcome.id());
		assertEquals("delete", outcome.operation());
		assertEquals(DIM, outcome.dimension());
		assertEquals("completed", outcome.status(), outcome.toString());
		assertEquals(1, outcome.unitsDone());
		assertEquals(1, outcome.unitsPlanned());

		assertEquals(-1, markerOrMissing(a.region(0, 0), 0));
		assertEquals(-1, markerOrMissing(a.region(0, 0), 1));
		assertNull(ChunkRegions.read(a.entities(0, 0), 0));
		assertNull(ChunkRegions.read(a.poi(0, 0), 1));
		for (int i = 2; i <= 5; i++) {
			assertEquals(1000 + i, markerOrMissing(a.region(0, 0), i), "chunk " + i);
			assertNotNull(ChunkRegions.read(a.entities(0, 0), i), "entities " + i);
			assertNotNull(ChunkRegions.read(a.poi(0, 0), i), "poi " + i);
		}
		// Other regions are byte-identical.
		Map<String, byte[]> after = RegionFiles.snapshot(a.dimDir);
		for (String name : new String[] {"region/r.1.0.mca", "entities/r.1.0.mca", "poi/r.1.0.mca"}) {
			assertArrayEquals(before.get(name), after.get(name), name);
		}
		assertEquals(List.of(), pendingFiles(), "the applied file is gone");
	}

	@Test
	void theUntouchedChunksOfARewrittenRegionKeepTheirExactContent() throws IOException {
		java.util.Map<Integer, String> before = new java.util.HashMap<>();
		for (int i = 2; i <= 5; i++) {
			before.put(i, ChunkRegions.read(a.region(0, 0), i).toString());
		}
		schedule(planBody("delete", DIM, chunks(0, 0, 1)));
		run();
		for (int i = 2; i <= 5; i++) {
			assertEquals(before.get(i), ChunkRegions.read(a.region(0, 0), i).toString(), "chunk " + i);
		}
		assertEquals(4, ChunkRegions.count(a.region(0, 0)));
	}

	@Test
	void aScheduledChangeSetsTheFieldInTheSelectedChunksOnly() throws IOException {
		schedule(changeBody("InhabitedTime = 5", chunks(0, 0, 1, 2)));
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		List<ScheduledWrites.Outcome> outcomes = run();

		assertEquals("completed", outcomes.get(0).status(), outcomes.toString());
		for (int i = 0; i < 3; i++) {
			assertEquals(5L, markerOrMissing(a.region(0, 0), i), "chunk " + i);
		}
		for (int i = 3; i < 6; i++) {
			assertEquals(1000 + i, markerOrMissing(a.region(0, 0), i), "chunk " + i);
		}
		for (String name : new String[] {"region/r.1.0.mca", "entities/r.0.0.mca", "poi/r.0.0.mca", "entities/r.1.0.mca"}) {
			assertArrayEquals(before.get(name), RegionFiles.snapshot(a.dimDir).get(name), name);
		}
	}

	@Test
	void aScheduledImportCopiesTheSourceChunks() throws IOException {
		JsonObject body = planBody("import", DIM);
		body.addProperty("sourceDimension", OTHER);
		schedule(body);

		List<ScheduledWrites.Outcome> outcomes = run();

		assertEquals("completed", outcomes.get(0).status(), outcomes.toString());
		assertEquals(1003, markerOrMissing(a.region(0, 0), 3), "existing chunks are kept without overwrite");
		for (int i = 6; i <= 8; i++) {
			assertEquals(50000 + i, markerOrMissing(a.region(0, 0), i), "imported chunk " + i);
		}
		assertEquals(9, ChunkRegions.count(a.region(0, 0)));
	}

	@Test
	void everyPendingWriteRunsInTheOrderOfItsId() throws IOException {
		schedule(planBody("delete", DIM, chunks(0, 0)));
		schedule(changeBody("InhabitedTime = 7", chunks(0, 1, 2)));
		schedule(planBody("delete", DIM, chunks(0, 32)));

		List<ScheduledWrites.Outcome> outcomes = run();

		assertEquals(3, outcomes.size());
		for (ScheduledWrites.Outcome outcome : outcomes) {
			assertEquals("completed", outcome.status(), outcome.toString());
		}
		List<String> ids = outcomes.stream().map(ScheduledWrites.Outcome::id).toList();
		assertEquals(ids.stream().sorted().toList(), ids);
		assertEquals(-1, markerOrMissing(a.region(0, 0), 0));
		assertEquals(7L, markerOrMissing(a.region(0, 0), 1));
		assertEquals(-1, markerOrMissing(a.region(1, 0), 0));
		assertEquals(List.of(), pendingFiles());
	}

	@Test
	void runningTwiceDoesNotApplyTheWriteAgain() throws IOException {
		schedule(planBody("delete", DIM, chunks(0, 0)));
		assertEquals(1, run().size());
		Map<String, byte[]> after = RegionFiles.snapshot(a.dimDir);
		assertEquals(List.of(), run());
		RegionFiles.assertSameFiles(after, RegionFiles.snapshot(a.dimDir));
	}

	@Test
	void anEmptyOrMissingFolderIsNothingToDo() {
		assertEquals(List.of(), run());
		assertEquals(List.of(), ScheduledWrites.runAll(dir.resolve("does-not-exist"), a.h.bridge.journalDir, jobsDir,
				id -> a.dimDir, 32 << 20, (o, v) -> true, null));
	}

	// ------------------------------------------------------------------ runAll: refusing

	@Test
	void ifTheWorldChangedSinceTheConfirmationNothingIsWritten() throws IOException {
		String id = schedule(planBody("delete", DIM, chunks(0, 0, 1)));
		// Chunk 1 disappears between the confirmation and the start, so the confirmed count of 2 is wrong.
		ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 2, 3, 4, 5);
		Map<String, byte[]> changed = RegionFiles.snapshot(a.dimDir);

		List<ScheduledWrites.Outcome> outcomes = run();

		assertEquals(1, outcomes.size());
		assertEquals(id, outcomes.get(0).id());
		assertEquals("changed_since_plan", outcomes.get(0).status(), outcomes.toString());
		assertEquals(0, outcomes.get(0).unitsDone());
		RegionFiles.assertSameFiles(changed, RegionFiles.snapshot(a.dimDir));
		assertEquals(1000, markerOrMissing(a.region(0, 0), 0), "even the chunk that still exists was not deleted");
		assertEquals(List.of(id + ".failed"), pendingFiles(), "the request is kept for inspection but never run again");
		assertEquals(List.of(), run(), "a failed write is not retried");
	}

	@Test
	void anOperatorWhoIsNoLongerAuthorizedGetsNothingWritten() throws IOException {
		String id = schedule(planBody("delete", DIM, chunks(0, 0, 1)));
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);
		List<Object[]> asked = new ArrayList<>();

		List<ScheduledWrites.Outcome> outcomes = run((owner, version) -> {
			asked.add(new Object[] {owner, version});
			return false;
		}, null);

		assertEquals(1, outcomes.size());
		assertEquals("not_authorized", outcomes.get(0).status(), outcomes.toString());
		assertEquals(0, outcomes.get(0).unitsDone());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
		assertEquals(1, asked.size());
		assertEquals(ALICE, asked.get(0)[0]);
		assertEquals(a.h.auth.account(ALICE).credentialVersion(), asked.get(0)[1], "the version of the confirmation");
		assertEquals(List.of(id + ".failed"), pendingFiles());
		assertEquals(List.of(), run((owner, version) -> true, null), "and it is not picked up later");
	}

	@Test
	void aPasswordChangeAfterTheConfirmationInvalidatesTheScheduledWrite() throws IOException {
		schedule(planBody("delete", DIM, chunks(0, 0, 1)));
		Result changed = a.h.post(a.alice, "/api/me/password",
				json("currentPassword", ALICE_PASSWORD, "newPassword", "a-completely-new-long-password"));
		assertEquals(200, changed.status(), changed.toString());
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		List<ScheduledWrites.Outcome> outcomes = run((owner, version) -> {
			Account account = a.h.auth.account(owner);
			return account != null && account.credentialVersion() == version;
		}, null);

		assertEquals("not_authorized", outcomes.get(0).status(), outcomes.toString());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
	}

	@Test
	void aRunningLeftoverIsReportedAsInterruptedAndNeverAppliedAgain() throws IOException {
		String leftover = "0123456789abcdef01234567";
		Files.createDirectories(pending);
		Files.writeString(pending.resolve(leftover + ".running"), "{}");
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		List<ScheduledWrites.Outcome> outcomes = run();

		assertEquals(1, outcomes.size());
		assertEquals(leftover, outcomes.get(0).id());
		assertEquals("interrupted", outcomes.get(0).status());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
		assertEquals(List.of(leftover + ".failed"), pendingFiles());
		assertEquals(List.of(), run(), "reported once");
	}

	@Test
	void anInterruptedLeftoverDoesNotStopTheOtherWrites() throws IOException {
		schedule(planBody("delete", DIM, chunks(0, 0)));
		String leftover = "fedcba987654321001234567";
		Files.writeString(pending.resolve(leftover + ".running"), "{}");

		List<ScheduledWrites.Outcome> outcomes = run();

		assertEquals(2, outcomes.size());
		assertEquals("interrupted", outcomes.get(0).status(), "leftovers are reported first");
		assertEquals("completed", outcomes.get(1).status());
		assertEquals(-1, markerOrMissing(a.region(0, 0), 0));
	}

	@Test
	void unreadableAndForeignFilesAreNotApplied() throws IOException {
		Files.createDirectories(pending);
		String broken = "aaaaaaaaaaaaaaaaaaaaaaaa";
		Files.writeString(pending.resolve(broken + ".json"), "this is not json");
		Files.writeString(pending.resolve("notes.json"), "{}");
		Files.writeString(pending.resolve("BBBBBBBBBBBBBBBBBBBBBBBB.json"), "{}");
		Files.writeString(pending.resolve(broken + ".json.tmp"), "{}");
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		List<ScheduledWrites.Outcome> outcomes = run();

		assertEquals(1, outcomes.size());
		assertEquals(broken, outcomes.get(0).id());
		assertEquals("failed", outcomes.get(0).status());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
		assertEquals(List.of("BBBBBBBBBBBBBBBBBBBBBBBB.json", broken + ".failed", broken + ".json.tmp", "notes.json")
				.stream().sorted().toList(), pendingFiles(), "only a valid id is picked up");
	}

	// BUG: runOne() reads "operation" and "dimension" outside its try block, so a pending file that is valid JSON but
	// lacks one of them throws a NullPointerException out of runAll(): the start-up pass aborts, later writes do not
	// run, and the file stays a .json, so every following start fails the same way.
	// Reproduction: pending/<24 hex>.json containing {} followed by runAll(...).
	@Test
	@org.junit.jupiter.api.Disabled("BUG: ScheduledWrites.runAll throws NullPointerException for a pending file without 'operation'")
	void aPendingFileWithoutRequiredFieldsFailsCleanlyAndTheOthersStillRun() throws IOException {
		schedule(planBody("delete", DIM, chunks(0, 0)));
		String hollow = "cccccccccccccccccccccccc";
		Files.writeString(pending.resolve(hollow + ".json"), "{}");

		List<ScheduledWrites.Outcome> outcomes = run();

		assertEquals(2, outcomes.size());
		assertTrue(outcomes.stream().anyMatch(o -> o.id().equals(hollow) && o.status().equals("failed")));
		assertTrue(outcomes.stream().anyMatch(o -> o.status().equals("completed")));
		assertTrue(Files.exists(pending.resolve(hollow + ".failed")));
		assertEquals(-1, markerOrMissing(a.region(0, 0), 0));
	}

	@Test
	void aWriteForAnUnknownDimensionFails() throws IOException {
		String id = schedule(planBody("delete", DIM, chunks(0, 0)));
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		List<ScheduledWrites.Outcome> outcomes = ScheduledWrites.runAll(pending, a.h.bridge.journalDir, jobsDir, d -> null,
				32 << 20, (o, v) -> true, null);

		assertEquals(1, outcomes.size());
		assertEquals("failed", outcomes.get(0).status());
		assertEquals(id, outcomes.get(0).id());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
		assertEquals(List.of(id + ".failed"), pendingFiles());
	}

	@Test
	void aTamperedRequestCannotEscapeTheDimension() throws IOException {
		String id = schedule(changeBody("InhabitedTime = 5", chunks(0, 0)));
		JsonObject file = stored(id);
		file.getAsJsonObject("request").addProperty("dimension", "minecraft:../../etc");
		file.addProperty("dimension", "minecraft:../../etc");
		Files.writeString(pending.resolve(id + ".json"), file.toString());
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		List<ScheduledWrites.Outcome> outcomes = run();

		assertEquals("failed", outcomes.get(0).status(), outcomes.toString());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
	}

	// ------------------------------------------------------------------ runAll: scripts

	@Test
	void aScheduledScriptChangeNeedsTheScriptEngineAtTheNextStart() throws IOException {
		ScriptAccess access = new ScriptAccess(true, a.h.clock, dir.resolve("scripts"), a.h.events);
		a.ops.useScripts(access);
		assertEquals(200, a.h.post(a.alice, "/api/auth/step-up", json("password", ALICE_PASSWORD)).status());
		String id = schedule(changeBody("Custom = \"region.putLong('InhabitedTime', 4242L)\"", chunks(0, 0, 1)));
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		List<ScheduledWrites.Outcome> withoutEngine = run((o, v) -> true, null);
		assertEquals(1, withoutEngine.size());
		assertEquals("failed", withoutEngine.get(0).status());
		assertEquals("scripts_require_step_up", withoutEngine.get(0).detail());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
		assertEquals(List.of(id + ".failed"), pendingFiles());
	}

	@Test
	void aScheduledScriptChangeRunsWhenScriptsAreEnabledAtStart() throws IOException {
		ScriptAccess access = new ScriptAccess(true, a.h.clock, dir.resolve("scripts"), a.h.events);
		a.ops.useScripts(access);
		assertEquals(200, a.h.post(a.alice, "/api/auth/step-up", json("password", ALICE_PASSWORD)).status());
		schedule(changeBody("Custom = \"region.putLong('InhabitedTime', 4242L)\"", chunks(0, 0, 1)));

		List<ScheduledWrites.Outcome> outcomes = run((o, v) -> true, new ScriptEngine(ScriptPolicy.on()));

		assertEquals("completed", outcomes.get(0).status(), outcomes.toString());
		assertEquals(4242L, markerOrMissing(a.region(0, 0), 0));
		assertEquals(4242L, markerOrMissing(a.region(0, 0), 1));
		assertEquals(1002, markerOrMissing(a.region(0, 0), 2));
	}

	// ------------------------------------------------------------------ runAll: jobs shown in the panel

	@Test
	void everyOutcomeBecomesAFinishedJobThatTheJobManagerLoads() throws IOException {
		String done = schedule(planBody("delete", DIM, chunks(0, 0)));
		String second = schedule(planBody("delete", DIM, chunks(0, 1)));
		List<ScheduledWrites.Outcome> outcomes = run((owner, version) -> true, null);
		assertEquals(2, outcomes.size());

		Path[] files;
		try (Stream<Path> list = Files.list(jobsDir)) {
			files = list.toArray(Path[]::new);
		}
		assertEquals(2, files.length);

		JobManager jobs = new JobManager(Clock.systemUTC(), 1, Duration.ofHours(1), jobsDir);
		managers.add(jobs);
		List<JobManager.Snapshot> loaded = jobs.list();
		assertEquals(2, loaded.size());
		Set<String> scheduledIds = new HashSet<>();
		for (JobManager.Snapshot job : loaded) {
			assertEquals("delete", job.type());
			assertEquals(JobManager.State.SUCCEEDED, job.state());
			assertEquals("Neustart", job.ownerName());
			assertNotNull(job.finished());
			assertEquals("completed", job.result().get("status").getAsString());
			assertEquals(DIM, job.result().get("dimension").getAsString());
			assertEquals(1, job.result().get("regionsDone").getAsInt());
			assertFalse(job.result().get("worldUnchanged").getAsBoolean());
			scheduledIds.add(job.result().get("scheduledId").getAsString());
		}
		assertEquals(Set.of(done, second), scheduledIds);
	}

	@Test
	void aRefusedWriteIsShownAsAFailedJobWithTheReason() throws IOException {
		String id = schedule(planBody("delete", DIM, chunks(0, 0, 1)));

		run((owner, version) -> false, null);

		JobManager jobs = new JobManager(Clock.systemUTC(), 1, Duration.ofHours(1), jobsDir);
		managers.add(jobs);
		List<JobManager.Snapshot> loaded = jobs.list();
		assertEquals(1, loaded.size());
		JobManager.Snapshot job = loaded.get(0);
		assertEquals(JobManager.State.FAILED, job.state());
		assertTrue(job.message().startsWith("Beim Serverstart"), job.message());
		assertEquals("not_authorized", job.result().get("status").getAsString());
		assertEquals(id, job.result().get("scheduledId").getAsString());
		assertTrue(job.result().get("worldUnchanged").getAsBoolean());
	}
}
