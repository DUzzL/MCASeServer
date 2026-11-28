package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.EXECUTE;
import static de.mcaseserver.web.security.ApiHarness.OTHER;
import static de.mcaseserver.web.security.ApiHarness.PLAN;
import static de.mcaseserver.web.security.ApiHarness.chunks;
import static de.mcaseserver.web.security.ApiHarness.planBody;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.core.txn.Transaction;
import de.mcaseserver.web.ops.DeleteWrite;
import de.mcaseserver.web.ops.RegionWrite;
import de.mcaseserver.web.ops.WorldWrite;
import de.mcaseserver.web.security.SecurityHarness.Event;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.testsupport.ChunkRegions;
import de.mcaseserver.web.testsupport.RegionFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The change, defragment, swap and import operations end to end: plan job, step-up, write job through the fake
 * maintenance bridge, and the resulting files decoded from disk.
 *
 * <p>Nether (target): r.0.0 chunks x 0..5 (marker 1000 + index), r.1.0 chunks x 32..34 (marker 2000 + index).
 * Overworld (import source): r.0.0 chunks x 3..8 (marker 50000 + index). All chunks are DataVersion 5023.
 */
@Timeout(180)
class OpsWriteApiTest {
	private static final int DV = ChunkRegions.DV_26_3;

	@TempDir
	Path dir;
	ApiHarness a;

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, 1L << 30);
		ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1, 2, 3, 4, 5);
		ChunkRegions.write(a.dimDir, 1, 0, DV, 2000, 0, 1, 2);
		ChunkRegions.write(a.otherDir, 0, 0, DV, 50000, 3, 4, 5, 6, 7, 8);
	}

	@AfterEach
	void tearDown() {
		a.close();
	}

	// ------------------------------------------------------------------ helpers

	private JsonObject changeBody(String fields, Selection selection) {
		JsonObject body = planBody("change", DIM, selection);
		body.addProperty("fields", fields);
		return body;
	}

	private JsonObject importBody(String sourceDimension, int offsetX, boolean overwrite) {
		JsonObject body = planBody("import", DIM);
		body.addProperty("sourceDimension", sourceDimension);
		body.addProperty("offsetX", offsetX);
		body.addProperty("overwrite", overwrite);
		return body;
	}

	private JsonObject swapBody(int ax, int az, int bx, int bz) {
		JsonObject body = planBody("swap", DIM);
		body.addProperty("ax", ax);
		body.addProperty("az", az);
		body.addProperty("bx", bx);
		body.addProperty("bz", bz);
		return body;
	}

	private String planId(JsonObject body) {
		JsonObject result = a.plan(a.alice, body);
		String id = result.get("planId").getAsString();
		assertFalse(id.isEmpty(), result.toString());
		return id;
	}

	/** Executes and expects a succeeded write job; returns the job result. */
	private JsonObject executeOk(String planId) {
		JsonObject job = a.execute(planId);
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		return job.getAsJsonObject("result");
	}

	/** Files of the overworld's own region folders (the nether folder lies below the overworld folder). */
	private Map<String, byte[]> otherSnapshot() {
		Map<String, byte[]> all = new java.util.TreeMap<>();
		for (String folder : new String[] {"region", "entities", "poi"}) {
			RegionFiles.snapshot(a.otherDir.resolve(folder)).forEach((name, bytes) -> all.put(folder + "/" + name, bytes));
		}
		return all;
	}

	private static void assertBytesUnchanged(Map<String, byte[]> before, Path root, String... relative) {
		Map<String, byte[]> after = RegionFiles.snapshot(root);
		for (String name : relative) {
			assertArrayEquals(before.get(name), after.get(name), name);
		}
	}

	private static long marker(Path regionFile, int index) {
		return ChunkRegions.marker(regionFile, index);
	}

	private Event onlyEvent(String type) {
		List<Event> events = a.h.events.ofType(type);
		assertEquals(1, events.size(), type + " " + events);
		return events.get(0);
	}

	// ------------------------------------------------------------------ change

	@Test
	void changeSetsTheFieldInTheSelectedChunksOnly() {
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);
		JsonObject plan = a.plan(a.alice, changeBody("InhabitedTime = 5", chunks(0, 0, 1, 2)));
		assertEquals("change", plan.get("operation").getAsString());
		assertEquals(DIM, plan.get("dimension").getAsString());
		assertEquals(1, plan.get("units").getAsInt());
		assertEquals(3, plan.get("chunks").getAsLong());
		assertEquals(1, plan.get("filesRewritten").getAsInt(), "only the region file holds the field");
		assertEquals(0, plan.get("filesDeleted").getAsInt());
		assertEquals(0, plan.get("problemCount").getAsInt());
		assertEquals(600, plan.get("expiresInSeconds").getAsLong());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
		assertTrue(a.h.bridge.writes.isEmpty(), "planning never reaches the maintenance bridge");

		JsonObject result = executeOk(plan.get("planId").getAsString());

		assertEquals("completed", result.get("status").getAsString());
		assertEquals("change", result.get("operation").getAsString());
		assertEquals(1, result.get("regionsDone").getAsInt());
		assertEquals(3, result.get("chunksAffected").getAsLong());
		assertFalse(result.get("worldUnchanged").getAsBoolean());
		assertTrue(result.get("opId").getAsString().startsWith("change-"));

		assertEquals(1, a.h.bridge.writes.size());
		WorldWrite write = a.h.bridge.writes.get(0);
		assertInstanceOf(RegionWrite.class, write);
		assertEquals(DIM, write.dimension());
		assertEquals("Alice", write.actor());
		assertEquals(Set.of(new RegionCoord(0, 0)), write.regions());

		for (int i = 0; i < 3; i++) {
			CompoundTag chunk = ChunkRegions.read(a.region(0, 0), i);
			assertEquals(5L, chunk.getLong("InhabitedTime", -1), "chunk " + i);
			assertEquals(DV, chunk.getInt("DataVersion", -1));
			assertEquals(i, chunk.getInt("xPos", -1), "the position is untouched");
		}
		for (int i = 3; i < 6; i++) {
			assertEquals(1000 + i, marker(a.region(0, 0), i), "chunk " + i + " is not selected");
		}
		assertBytesUnchanged(before, a.dimDir, "entities/r.0.0.mca", "poi/r.0.0.mca", "region/r.1.0.mca",
				"entities/r.1.0.mca", "poi/r.1.0.mca");
	}

	@Test
	void changeWritesAuditEventsWithTheOperationName() {
		String id = planId(changeBody("InhabitedTime = 5", chunks(0, 0, 1)));
		Event plan = onlyEvent("ops.plan");
		assertEquals("change", plan.details().get("operation"));
		assertEquals("InhabitedTime = 5", plan.details().get("fields"));
		assertEquals("false", plan.details().get("force"));
		assertEquals("1", plan.details().get("units"));
		assertEquals("2", plan.details().get("chunks"));
		assertEquals(DIM, plan.details().get("dimension"));
		assertEquals("Alice", plan.name());

		JsonObject result = executeOk(id);

		Event execute = onlyEvent("ops.execute");
		assertEquals("change", execute.details().get("operation"));
		assertEquals(result.get("opId").getAsString(), execute.details().get("opId"));
		assertEquals("2", execute.details().get("chunks"));
		assertEquals("1", execute.details().get("regions"));
		Event done = onlyEvent("ops.result");
		assertEquals("change", done.details().get("operation"));
		assertEquals("completed", done.details().get("status"));
		assertEquals("2", done.details().get("chunksAffected"));
		assertEquals("1", done.details().get("regionsDone"));
		assertEquals("false", done.details().get("worldUnchanged"));
		assertEquals(result.get("opId").getAsString(), done.details().get("opId"));
	}

	@Test
	void forceCreatesAMissingTagAndWithoutItNothingIsPlanned() {
		CompoundTag without = ChunkRegions.regionChunk(DV, 0, 0, 1);
		without.remove("InhabitedTime");
		ChunkRegions.writeRoots(a.dimDir.resolve("region"), 2, 0, Map.of(0, without));

		Selection selection = chunks(0, 64);
		JsonObject plain = a.plan(a.alice, changeBody("InhabitedTime = 5", selection));
		assertEquals("", plain.get("planId").getAsString(), "a tag that does not exist is not created without force");
		assertEquals(0, plain.get("units").getAsInt());

		JsonObject body = changeBody("InhabitedTime = 5", selection);
		body.addProperty("force", true);
		String id = planId(body);
		assertEquals("true", a.h.events.ofType("ops.plan").get(1).details().get("force"));
		executeOk(id);
		assertEquals(5L, marker(a.region(2, 0), 0));
	}

	@Test
	void changeRejectsBadFieldText() {
		Selection selection = chunks(0, 0);
		for (String fields : new String[] {"Nonsense = 1", "InhabitedTime = abc", "InhabitedTime =", "= 5",
				"InhabitedTime = 1,,", "DataVersion = 99999999999"}) {
			Result r = a.h.post(a.alice, PLAN, changeBody(fields, selection).toString());
			assertEquals(400, r.status(), fields);
			assertEquals("bad_fields", r.error(), fields);
		}
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void changeWithScriptFieldsIsRefusedWith400WhenScriptsAreOff() {
		Selection selection = chunks(0, 0);
		for (String fields : new String[] {"Script = foo", "Custom = foo"}) {
			Result r = a.h.post(a.alice, PLAN, changeBody(fields, selection).toString());
			assertEquals(400, r.status(), fields);
			assertEquals("scripts_disabled", r.error(), fields);
		}
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void changeNeedsAFieldsTextOfSaneLength() {
		JsonObject missing = planBody("change", DIM, chunks(0, 0));
		Result none = a.h.post(a.alice, PLAN, missing.toString());
		assertEquals(400, none.status());
		assertEquals("bad_ops_request", none.error());

		// Beyond the request limit (256 KiB) the text is not even read.
		Result tooLong = a.h.post(a.alice, PLAN, changeBody("InhabitedTime = 5".repeat(16_000), chunks(0, 0)).toString());
		assertEquals(400, tooLong.status());
		assertEquals("bad_ops_request", tooLong.error());

		// Between 64 KiB and 256 KiB the parser refuses the length when scripts are not available.
		Result tooLongForPlainFields = a.h.post(a.alice, PLAN,
				changeBody("InhabitedTime = 5".repeat(4_000), chunks(0, 0)).toString());
		assertEquals(400, tooLongForPlainFields.status());
		assertEquals("bad_fields", tooLongForPlainFields.error());

		JsonObject notText = planBody("change", DIM, chunks(0, 0));
		notText.addProperty("fields", 5);
		assertEquals("bad_ops_request", a.h.post(a.alice, PLAN, notText.toString()).error());
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void anEmptyChangeTextPlansNothing() {
		JsonObject plan = a.plan(a.alice, changeBody("", chunks(0, 0, 1)));
		assertEquals("", plan.get("planId").getAsString());
		assertEquals(0, plan.get("units").getAsInt());
	}

	@Test
	void aChunkOfANewerDataVersionMakesTheRegionAProblem() {
		ChunkRegions.write(a.dimDir, 2, 0, ChunkRegions.DV_NEWER, 3000, 0);
		JsonObject plan = a.plan(a.alice, changeBody("InhabitedTime = 5", chunks(0, 64)));
		assertEquals("", plan.get("planId").getAsString());
		assertEquals(1, plan.get("skippedRegions").getAsInt());
		assertTrue(plan.get("problemCount").getAsInt() >= 1);
		assertTrue(plan.getAsJsonArray("problems").get(0).getAsString().startsWith("r.2.0: "), plan.toString());
	}

	// ------------------------------------------------------------------ plan input

	@Test
	void emptySelectionsAreRefusedForEveryWriteType() {
		Selection empty = new Selection();
		for (JsonObject body : List.of(planBody("delete", DIM, empty), changeBody("InhabitedTime = 5", empty),
				planBody("defragment", DIM, empty))) {
			Result r = a.h.post(a.alice, PLAN, body.toString());
			assertEquals(400, r.status(), body.toString());
			assertEquals("empty_selection", r.error(), body.toString());
		}
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void badSelectionsAreRefusedForEveryWriteType() {
		for (String type : new String[] {"change", "defragment", "delete"}) {
			for (String selection : new String[] {null, "", "!!!", "AAAA"}) {
				JsonObject body = planBody(type, DIM);
				body.addProperty("fields", "InhabitedTime = 5");
				if (selection != null) {
					body.addProperty("selection", selection);
				}
				Result r = a.h.post(a.alice, PLAN, body.toString());
				assertEquals(400, r.status(), type + " " + selection);
				assertEquals("bad_selection", r.error(), type + " " + selection);
			}
		}
	}

	@Test
	void unknownTypesAndDimensionsAreRefused() {
		for (String type : new String[] {"copy", "CHANGE", "", "import ", "swap2"}) {
			JsonObject body = planBody(type, DIM, chunks(0, 0));
			body.addProperty("fields", "InhabitedTime = 5");
			Result r = a.h.post(a.alice, PLAN, body.toString());
			assertEquals(400, r.status(), type);
			assertEquals("bad_ops_request", r.error(), type);
		}
		JsonObject body = planBody("change", "minecraft:nope", chunks(0, 0));
		body.addProperty("fields", "InhabitedTime = 5");
		assertEquals("bad_ops_request", a.h.post(a.alice, PLAN, body.toString()).error());
	}

	// ------------------------------------------------------------------ plan lifecycle

	@Test
	void aWritePlanCanOnlyBeExecutedOnce() {
		String id = planId(changeBody("InhabitedTime = 5", chunks(0, 0)));
		executeOk(id);
		Result again = a.h.post(a.alice, EXECUTE, ApiHarness.executeBody(id, ALICE_PASSWORD).toString());
		assertEquals(404, again.status());
		assertEquals("plan_not_found", again.error());
		assertEquals(1, a.h.bridge.writes.size());
	}

	@Test
	void aWritePlanBelongsToTheSessionThatRequestedIt() {
		String id = planId(changeBody("InhabitedTime = 5", chunks(0, 0)));
		Result bob = a.h.post(a.bob, EXECUTE, ApiHarness.executeBody(id, SecurityHarness.BOB_PASSWORD).toString());
		assertEquals(404, bob.status());
		Result elsewhere = a.h.post(a.h.tokenSession(SecurityHarness.ALICE), EXECUTE,
				ApiHarness.executeBody(id, ALICE_PASSWORD).toString());
		assertEquals(404, elsewhere.status());
		assertTrue(a.h.bridge.writes.isEmpty());
		executeOk(id);
	}

	@Test
	void aWritePlanNeedsTheBackupNoticeAndTheRightPassword() {
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);
		String id = planId(changeBody("InhabitedTime = 5", chunks(0, 0)));

		JsonObject noBackup = ApiHarness.executeBody(id, ALICE_PASSWORD);
		noBackup.addProperty("backupConfirmed", false);
		Result r1 = a.h.post(a.alice, EXECUTE, noBackup.toString());
		assertEquals(400, r1.status());
		assertEquals("backup_not_confirmed", r1.error());

		Result r2 = a.h.post(a.alice, EXECUTE, ApiHarness.executeBody(id, "wrong-password-entirely").toString());
		assertEquals(403, r2.status());
		assertEquals("step_up_failed", r2.error());
		assertTrue(a.h.bridge.writes.isEmpty());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));

		executeOk(id);
	}

	@Test
	void aWritePlanExpiresWithThePlanLifetime() {
		String id = planId(changeBody("InhabitedTime = 5", chunks(0, 0)));
		a.h.clock.advance(Duration.ofMinutes(11));
		Result r = a.h.post(a.h.tokenSession(SecurityHarness.ALICE), EXECUTE,
				ApiHarness.executeBody(id, ALICE_PASSWORD).toString());
		assertEquals(404, r.status());
	}

	@Test
	void deleteAndWritePlansCanBePendingTogetherAndRunAsTheirOwnKind() {
		String deleteId = planId(planBody("delete", DIM, chunks(0, 5)));
		String changeId = planId(changeBody("InhabitedTime = 5", chunks(0, 0)));

		executeOk(changeId);
		executeOk(deleteId);

		assertInstanceOf(RegionWrite.class, a.h.bridge.writes.get(0));
		assertInstanceOf(DeleteWrite.class, a.h.bridge.writes.get(1));
		assertEquals(5L, marker(a.region(0, 0), 0));
		assertEquals(-1L, marker(a.region(0, 0), 5), "chunk 5 was deleted");
		assertEquals(1004, marker(a.region(0, 0), 4));
	}

	@Test
	void anUnexpectedErrorInAWritePlanExposesOnlyTheExceptionType() {
		String id = planId(changeBody("InhabitedTime = 5", chunks(0, 0)));
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);
		a.h.bridge.writeFailure = new IllegalStateException("C:\\secret\\world");

		JsonObject job = a.execute(id);

		assertEquals("failed", job.get("state").getAsString());
		assertEquals("Schreibvorgang fehlgeschlagen", job.get("message").getAsString());
		assertEquals("IllegalStateException", job.getAsJsonObject("result").get("detail").getAsString());
		assertFalse(job.toString().contains("secret"));
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
		assertEquals("failed", onlyEvent("ops.result").details().get("status"));
	}

	// ------------------------------------------------------------------ changed since plan

	@Test
	void aTargetFileChangedAfterPlanningFailsTheWriteBeforeAnythingIsWritten() {
		String id = planId(changeBody("InhabitedTime = 5", chunks(0, 0, 1, 2)));
		// Only chunks 0 and 1 remain: the confirmed count of 3 no longer holds.
		ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1);
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		JsonObject job = a.execute(id);

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertTrue(job.get("message").getAsString().contains("Welt hat sich"), job.get("message").getAsString());
		assertTrue(job.get("message").getAsString().contains("Nichts wurde geändert"), job.get("message").getAsString());
		JsonObject result = job.getAsJsonObject("result");
		assertEquals("changed_since_plan", result.get("status").getAsString());
		assertEquals(0, result.get("regionsDone").getAsInt());
		assertTrue(result.get("worldUnchanged").getAsBoolean());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
		assertEquals("changed_since_plan", onlyEvent("ops.result").details().get("status"));
	}

	@Test
	void aTargetFileRewrittenWithTheSameChunkCountIsReplannedAndStillApplied() {
		String id = planId(changeBody("InhabitedTime = 5", chunks(0, 0, 1, 2)));
		ChunkRegions.write(a.dimDir, 0, 0, DV, 9000, 0, 1, 2, 3, 4, 5);

		JsonObject result = executeOk(id);

		assertEquals("completed", result.get("status").getAsString());
		assertEquals(5L, marker(a.region(0, 0), 0));
		assertEquals(9003, marker(a.region(0, 0), 3));
	}

	@Test
	void aPartialWriteReportsHowManyRegionsWereDone() {
		Selection selection = chunks(0, 0, 1, 2, 32, 33, 34);
		JsonObject plan = a.plan(a.alice, changeBody("InhabitedTime = 5", selection));
		assertEquals(2, plan.get("units").getAsInt());
		assertEquals(6, plan.get("chunks").getAsLong());
		String id = plan.get("planId").getAsString();

		AtomicInteger commits = new AtomicInteger();
		a.h.bridge.hooks = new Transaction.Hooks() {
			@Override
			public void afterCommit() {
				if (commits.incrementAndGet() == 1) {
					// The second region loses chunks while the first is already written.
					ChunkRegions.write(a.dimDir, 1, 0, DV, 2000, 0);
				}
			}
		};

		JsonObject job = a.execute(id);

		assertTrue(commits.get() >= 1, "the hook ran " + commits.get() + " times");
		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertTrue(job.get("message").getAsString().contains("1 von 2 Regionen wurden bereits geändert"),
				job.get("message").getAsString());
		JsonObject result = job.getAsJsonObject("result");
		assertEquals("changed_since_plan", result.get("status").getAsString());
		assertEquals(1, result.get("regionsDone").getAsInt());
		assertEquals(2, result.get("regionsPlanned").getAsInt());
		assertEquals(3, result.get("chunksAffected").getAsLong());
		assertFalse(result.get("worldUnchanged").getAsBoolean());
		assertEquals(1, commits.get(), "the second region must not be written");
		assertEquals(5L, marker(a.region(0, 0), 0), "the finished region stays applied");
		assertEquals(2000, marker(a.region(1, 0), 0), "the second region is as the hook left it");
		Event done = onlyEvent("ops.result");
		assertEquals("changed_since_plan", done.details().get("status"));
		assertEquals("1", done.details().get("regionsDone"));
		assertEquals("false", done.details().get("worldUnchanged"));
		// A changed world is not a failed write: writes stay enabled.
		assertTrue(a.h.get(a.alice, "/api/ops/status").json().get("writesEnabled").getAsBoolean());
	}

	// ------------------------------------------------------------------ defragment

	@Test
	void defragmentRewritesAFragmentedRegionCompactly() throws IOException {
		ChunkRegions.fragment(a.region(0, 0), 3);
		long fragmented = Files.size(a.region(0, 0));
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		JsonObject plan = a.plan(a.alice, planBody("defragment", DIM, chunks(0, 0)));
		assertEquals("defragment", plan.get("operation").getAsString());
		assertEquals(1, plan.get("units").getAsInt());
		assertEquals(6, plan.get("chunks").getAsLong());
		assertEquals(1, plan.get("filesRewritten").getAsInt());
		String id = plan.get("planId").getAsString();
		assertEquals("defragment", onlyEvent("ops.plan").details().get("operation"));

		JsonObject result = executeOk(id);

		assertTrue(result.get("opId").getAsString().startsWith("defrag-"));
		assertEquals(6, result.get("chunksAffected").getAsLong());
		assertTrue(Files.size(a.region(0, 0)) < fragmented, "the file shrank");
		for (int i = 0; i < 6; i++) {
			assertEquals(1000 + i, marker(a.region(0, 0), i), "chunk " + i);
			assertEquals(i, ChunkRegions.read(a.region(0, 0), i).getInt("xPos", -1));
		}
		assertBytesUnchanged(before, a.dimDir, "region/r.1.0.mca", "entities/r.0.0.mca", "poi/r.0.0.mca");
		assertEquals(Set.of(new RegionCoord(0, 0)), a.h.bridge.writes.get(0).regions());
		assertEquals("defragment", onlyEvent("ops.result").details().get("operation"));
	}

	@Test
	void defragmentSkipsFilesThatAreAlreadyCompact() {
		JsonObject plan = a.plan(a.alice, planBody("defragment", DIM, chunks(0, 0, 1)));
		assertEquals("", plan.get("planId").getAsString());
		assertEquals(0, plan.get("units").getAsInt());
		assertEquals(0, plan.get("problemCount").getAsInt());
		assertTrue(a.h.bridge.writes.isEmpty());
	}

	@Test
	void defragmentIgnoresSelectionsWithoutRegionFiles() {
		JsonObject plan = a.plan(a.alice, planBody("defragment", DIM, chunks(0, 640, 641)));
		assertEquals("", plan.get("planId").getAsString());
		assertEquals(0, plan.get("units").getAsInt());
	}

	@Test
	void defragmentCoversEveryFragmentedFileOfTheRegionCoordinate() throws IOException {
		ChunkRegions.fragment(a.region(0, 0), 2);
		ChunkRegions.fragment(a.entities(0, 0), 2);
		ChunkRegions.fragment(a.poi(0, 0), 2);
		long total = Files.size(a.region(0, 0)) + Files.size(a.entities(0, 0)) + Files.size(a.poi(0, 0));

		JsonObject plan = a.plan(a.alice, planBody("defragment", DIM, chunks(0, 3)));
		assertEquals(3, plan.get("filesRewritten").getAsInt());
		executeOk(plan.get("planId").getAsString());

		long after = Files.size(a.region(0, 0)) + Files.size(a.entities(0, 0)) + Files.size(a.poi(0, 0));
		assertTrue(after < total);
		assertEquals(1003, marker(a.region(0, 0), 3));
		assertNotNull(ChunkRegions.read(a.entities(0, 0), 3));
		assertNotNull(ChunkRegions.read(a.poi(0, 0), 5));
	}

	// ------------------------------------------------------------------ swap

	@Test
	void swapRefusesIdenticalMissingOrOutOfRangeCoordinates() {
		for (JsonObject body : List.of(swapBody(4, 0, 4, 0), swapBody(-3, -3, -3, -3))) {
			Result r = a.h.post(a.alice, PLAN, body.toString());
			assertEquals(400, r.status(), body.toString());
			assertEquals("bad_ops_request", r.error());
		}
		JsonObject missing = planBody("swap", DIM);
		missing.addProperty("ax", 0);
		missing.addProperty("az", 0);
		missing.addProperty("bx", 1);
		assertEquals("bad_ops_request", a.h.post(a.alice, PLAN, missing.toString()).error());

		JsonObject fractional = swapBody(0, 0, 1, 0);
		fractional.addProperty("bx", 1.5);
		assertEquals("bad_ops_request", a.h.post(a.alice, PLAN, fractional.toString()).error());

		JsonObject text = swapBody(0, 0, 1, 0);
		text.addProperty("bx", "1");
		assertEquals("bad_ops_request", a.h.post(a.alice, PLAN, text.toString()).error());

		for (int bad : new int[] {Integer.MAX_VALUE, Integer.MIN_VALUE, 30_000_000, -30_000_000, 1_000_000_000}) {
			Result r = a.h.post(a.alice, PLAN, swapBody(0, 0, bad, 0).toString());
			assertEquals(400, r.status(), Integer.toString(bad));
			assertEquals("bad_ops_request", r.error(), Integer.toString(bad));
		}
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void swapExchangesTwoChunksOfOneRegion() {
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);
		JsonObject plan = a.plan(a.alice, swapBody(0, 0, 3, 0));
		assertEquals("swap", plan.get("operation").getAsString());
		assertEquals(1, plan.get("units").getAsInt());
		assertEquals(2, plan.get("chunks").getAsLong());
		Event planned = onlyEvent("ops.plan");
		assertEquals("swap", planned.details().get("operation"));
		assertEquals("0,0", planned.details().get("a"));
		assertEquals("3,0", planned.details().get("b"));

		JsonObject result = executeOk(plan.get("planId").getAsString());

		assertTrue(result.get("opId").getAsString().startsWith("swap-"));
		assertEquals(2, result.get("chunksAffected").getAsLong());
		assertEquals(Set.of(new RegionCoord(0, 0)), a.h.bridge.writes.get(0).regions());
		assertEquals("swap", onlyEvent("ops.result").details().get("operation"));
		assertEquals("swap", onlyEvent("ops.execute").details().get("operation"));
		assertEquals(1003, marker(a.region(0, 0), 0), "slot 0 now holds the chunk that was at x = 3");
		assertEquals(1000, marker(a.region(0, 0), 3));
		assertEquals(0, ChunkRegions.read(a.region(0, 0), 0).getInt("xPos", -1), "relocated to its new position");
		assertEquals(3, ChunkRegions.read(a.region(0, 0), 3).getInt("xPos", -1));
		for (int i : new int[] {1, 2, 4, 5}) {
			assertEquals(1000 + i, marker(a.region(0, 0), i));
		}
		// Entities and poi follow their chunk.
		assertArrayEquals(new int[] {0, 0}, ChunkRegions.read(a.entities(0, 0), 0).getIntArray("Position"));
		assertArrayEquals(new int[] {3, 0}, ChunkRegions.read(a.entities(0, 0), 3).getIntArray("Position"));
		assertBytesUnchanged(before, a.dimDir, "region/r.1.0.mca", "entities/r.1.0.mca");
	}

	@Test
	void swapAcrossTwoRegionsLocksBothAndExchangesTheChunks() {
		String id = planId(swapBody(1, 0, 33, 0));

		JsonObject result = executeOk(id);

		assertEquals(2, result.get("chunksAffected").getAsLong());
		assertEquals(1, result.get("regionsDone").getAsInt(), "one atomic unit covers both regions");
		assertEquals(Set.of(new RegionCoord(0, 0), new RegionCoord(1, 0)), a.h.bridge.writes.get(0).regions());
		assertEquals(2001, marker(a.region(0, 0), 1), "the chunk of region 1.0 arrived in region 0.0");
		assertEquals(1001, marker(a.region(1, 0), 1));
		assertEquals(1, ChunkRegions.read(a.region(0, 0), 1).getInt("xPos", -1));
		assertEquals(33, ChunkRegions.read(a.region(1, 0), 1).getInt("xPos", -1));
		assertArrayEquals(new int[] {33, 0}, ChunkRegions.read(a.entities(1, 0), 1).getIntArray("Position"));
		assertEquals(1000, marker(a.region(0, 0), 0));
		assertEquals(2000, marker(a.region(1, 0), 0));
	}

	@Test
	void swapWithAnEmptyPositionMovesTheChunk() {
		String id = planId(swapBody(0, 0, 10, 0));
		executeOk(id);
		assertEquals(-1L, marker(a.region(0, 0), 0), "the old position is empty now");
		assertEquals(1000, marker(a.region(0, 0), 10));
		assertEquals(10, ChunkRegions.read(a.region(0, 0), 10).getInt("xPos", -1));
		assertNull(ChunkRegions.read(a.entities(0, 0), 0));
		assertNotNull(ChunkRegions.read(a.entities(0, 0), 10));
	}

	@Test
	void swappingTwoEmptyPositionsPlansNothing() {
		JsonObject plan = a.plan(a.alice, swapBody(20, 0, 21, 0));
		assertEquals("", plan.get("planId").getAsString());
		assertEquals(0, plan.get("units").getAsInt());
	}

	@Test
	void swapWithAChunkOfANewerDataVersionIsAProblemAndChangesNothing() {
		ChunkRegions.write(a.dimDir, 2, 0, ChunkRegions.DV_NEWER, 3000, 0);
		JsonObject plan = a.plan(a.alice, swapBody(0, 0, 64, 0));
		assertEquals("", plan.get("planId").getAsString());
		assertEquals(1, plan.get("skippedRegions").getAsInt());
		assertTrue(plan.get("problemCount").getAsInt() >= 1);
	}

	@Test
	void swapAcrossRegionsNoticesAChangeOfEitherRegionBeforeWriting() {
		String id = planId(swapBody(1, 0, 33, 0));
		// The second region loses its chunk 1 after planning: the swap would move a different chunk count.
		ChunkRegions.write(a.dimDir, 1, 0, DV, 2000, 0, 2);
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		JsonObject job = a.execute(id);

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertEquals("changed_since_plan", job.getAsJsonObject("result").get("status").getAsString());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
	}

	// ------------------------------------------------------------------ import: source checks

	@Test
	void importNeedsAnotherDimensionOrAReadyUpload() {
		JsonObject same = importBody(DIM, 0, false);
		JsonObject unknown = importBody("minecraft:nope", 0, false);
		JsonObject none = planBody("import", DIM);
		JsonObject unknownUpload = planBody("import", DIM);
		unknownUpload.addProperty("sourceUpload", "0".repeat(32));
		JsonObject garbageUpload = planBody("import", DIM);
		garbageUpload.addProperty("sourceUpload", "../../etc");
		for (JsonObject body : List.of(same, unknown, none, unknownUpload, garbageUpload)) {
			Result r = a.h.post(a.alice, PLAN, body.toString());
			assertEquals(400, r.status(), body.toString());
			assertEquals("bad_import_source", r.error(), body.toString());
		}
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void importRefusesOutOfRangeOffsetsAndBadSections() {
		for (String field : new String[] {"offsetX", "offsetZ"}) {
			for (Number bad : new Number[] {4_000_001, -4_000_001, 1.5, Long.MAX_VALUE}) {
				JsonObject body = importBody(OTHER, 0, false);
				body.addProperty(field, bad);
				Result r = a.h.post(a.alice, PLAN, body.toString());
				assertEquals(400, r.status(), field + "=" + bad);
				assertEquals("bad_ops_request", r.error(), field + "=" + bad);
			}
		}
		for (Number bad : new Number[] {25, -25, 0.5}) {
			JsonObject body = importBody(OTHER, 0, false);
			body.addProperty("offsetY", bad);
			assertEquals("bad_ops_request", a.h.post(a.alice, PLAN, body.toString()).error(), "offsetY=" + bad);
		}
		JsonObject text = importBody(OTHER, 0, false);
		text.addProperty("offsetX", "5");
		assertEquals("bad_ops_request", a.h.post(a.alice, PLAN, text.toString()).error());
		for (String sections : new String[] {"abc", "1..", "5..2x", ",", "1,,2"}) {
			JsonObject body = importBody(OTHER, 0, false);
			body.addProperty("sections", sections);
			Result r = a.h.post(a.alice, PLAN, body.toString());
			assertEquals(400, r.status(), sections);
			assertEquals("bad_ops_request", r.error(), sections);
		}
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void importSelectionsMustBeValidAndNotEmpty() {
		JsonObject empty = importBody(OTHER, 0, false);
		empty.addProperty("sourceSelection", ApiHarness.encoded(new Selection()));
		Result r1 = a.h.post(a.alice, PLAN, empty.toString());
		assertEquals(400, r1.status());
		assertEquals("empty_selection", r1.error());

		JsonObject bad = importBody(OTHER, 0, false);
		bad.addProperty("targetSelection", "!!!");
		Result r2 = a.h.post(a.alice, PLAN, bad.toString());
		assertEquals(400, r2.status());
		assertEquals("bad_selection", r2.error());
	}

	// ------------------------------------------------------------------ import: behaviour

	@Test
	void importCopiesMissingChunksAndKeepsExistingOnesWithoutOverwrite() {
		Map<String, byte[]> otherBefore = otherSnapshot();
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);
		JsonObject plan = a.plan(a.alice, importBody(OTHER, 0, false));
		assertEquals("import", plan.get("operation").getAsString());
		assertEquals(1, plan.get("units").getAsInt());
		assertEquals(3, plan.get("chunks").getAsLong(), "x 6..8; x 3..5 exist in the target");
		Event planned = onlyEvent("ops.plan");
		assertEquals("import", planned.details().get("operation"));
		assertEquals(OTHER, planned.details().get("source"));
		assertEquals("0,0,0", planned.details().get("offset"));
		assertEquals("false", planned.details().get("overwrite"));

		JsonObject result = executeOk(plan.get("planId").getAsString());

		assertTrue(result.get("opId").getAsString().startsWith("import-"));
		assertEquals(3, result.get("chunksAffected").getAsLong());
		assertEquals("import", onlyEvent("ops.result").details().get("operation"));
		assertEquals("import", onlyEvent("ops.execute").details().get("operation"));
		WorldWrite write = a.h.bridge.writes.get(0);
		assertEquals(DIM, write.dimension(), "only the target dimension is written");
		assertEquals(Set.of(new RegionCoord(0, 0)), write.regions());
		for (int i = 3; i <= 5; i++) {
			assertEquals(1000 + i, marker(a.region(0, 0), i), "existing chunk " + i + " is kept");
		}
		for (int i = 6; i <= 8; i++) {
			assertEquals(50000 + i, marker(a.region(0, 0), i), "imported chunk " + i);
			assertNotNull(ChunkRegions.read(a.entities(0, 0), i), "entities of chunk " + i);
			assertNotNull(ChunkRegions.read(a.poi(0, 0), i), "poi of chunk " + i);
		}
		for (int i = 0; i <= 2; i++) {
			assertEquals(1000 + i, marker(a.region(0, 0), i));
		}
		RegionFiles.assertSameFiles(otherBefore, otherSnapshot());
		assertBytesUnchanged(before, a.dimDir, "region/r.1.0.mca", "entities/r.1.0.mca");
	}

	@Test
	void importWithOverwriteReplacesExistingChunks() {
		JsonObject plan = a.plan(a.alice, importBody(OTHER, 0, true));
		assertEquals(6, plan.get("chunks").getAsLong());
		assertEquals("true", onlyEvent("ops.plan").details().get("overwrite"));

		executeOk(plan.get("planId").getAsString());

		for (int i = 3; i <= 8; i++) {
			assertEquals(50000 + i, marker(a.region(0, 0), i), "chunk " + i);
		}
		for (int i = 0; i <= 2; i++) {
			assertEquals(1000 + i, marker(a.region(0, 0), i), "chunks outside the source stay");
		}
	}

	@Test
	void importAppliesTheOffsetAndRelocatesTheChunks() {
		JsonObject plan = a.plan(a.alice, importBody(OTHER, 32, false));
		assertEquals(1, plan.get("units").getAsInt(), "x 3..8 + 32 lands in region 1.0 only");
		assertEquals(6, plan.get("chunks").getAsLong());
		assertEquals("32,0,0", onlyEvent("ops.plan").details().get("offset"));

		executeOk(plan.get("planId").getAsString());

		assertEquals(Set.of(new RegionCoord(1, 0)), a.h.bridge.writes.get(0).regions());
		for (int src = 3; src <= 8; src++) {
			int index = src; // x = src + 32 in region 1.0
			assertEquals(50000 + src, marker(a.region(1, 0), index), "source chunk " + src);
			CompoundTag chunk = ChunkRegions.read(a.region(1, 0), index);
			assertEquals(src + 32, chunk.getInt("xPos", -1));
			assertEquals(0, chunk.getInt("zPos", -1));
			assertArrayEquals(new int[] {src + 32, 0}, ChunkRegions.read(a.entities(1, 0), index).getIntArray("Position"));
		}
		for (int i = 0; i <= 2; i++) {
			assertEquals(2000 + i, marker(a.region(1, 0), i), "existing chunks of region 1.0 are kept");
		}
		// The source dimension is untouched and its chunks keep their original coordinates.
		assertEquals(3, ChunkRegions.read(a.otherDir.resolve("region").resolve("r.0.0.mca"), 3).getInt("xPos", -1));
	}

	@Test
	void importAcrossRegionBordersKeepsExistingTargetChunksWithoutOverwrite() {
		// x 3..8 - 5 = -2..3: x -2 and -1 are new (region -1.0), x 0..3 exist in the target.
		JsonObject plan = a.plan(a.alice, importBody(OTHER, -5, false));
		assertEquals(1, plan.get("units").getAsInt());
		assertEquals(2, plan.get("chunks").getAsLong());
		executeOk(plan.get("planId").getAsString());

		Path west = a.region(-1, 0);
		assertEquals(50003, marker(west, 30), "x = -2 is local index 30");
		assertEquals(50004, marker(west, 31));
		assertEquals(-2, ChunkRegions.read(west, 30).getInt("xPos", 0));
		for (int i = 0; i <= 5; i++) {
			assertEquals(1000 + i, marker(a.region(0, 0), i), "target chunk " + i + " is kept");
		}
		assertEquals(Set.of(new RegionCoord(-1, 0)), a.h.bridge.writes.get(0).regions());
	}

	@Test
	void importWithOverwriteAcrossRegionBordersLocksEveryTargetRegion() {
		JsonObject plan = a.plan(a.alice, importBody(OTHER, -5, true));
		assertEquals(2, plan.get("units").getAsInt());
		assertEquals(6, plan.get("chunks").getAsLong());
		executeOk(plan.get("planId").getAsString());

		assertEquals(Set.of(new RegionCoord(-1, 0), new RegionCoord(0, 0)), a.h.bridge.writes.get(0).regions());
		assertEquals(50005, marker(a.region(0, 0), 0), "source x = 5 is now at x = 0");
		assertEquals(50008, marker(a.region(0, 0), 3));
		assertEquals(1004, marker(a.region(0, 0), 4), "outside the imported range");
	}

	@Test
	void importHonoursSourceAndTargetSelections() {
		JsonObject body = importBody(OTHER, 0, true);
		body.addProperty("sourceSelection", ApiHarness.encoded(chunks(0, 4, 6, 7)));
		body.addProperty("targetSelection", ApiHarness.encoded(chunks(0, 6, 8, 4)));
		JsonObject plan = a.plan(a.alice, body);
		assertEquals(2, plan.get("chunks").getAsLong(), "x 4 and 6 are in both selections");
		executeOk(plan.get("planId").getAsString());

		assertEquals(50004, marker(a.region(0, 0), 4));
		assertEquals(50006, marker(a.region(0, 0), 6));
		assertEquals(-1L, marker(a.region(0, 0), 7), "not in the target selection");
		assertEquals(1003, marker(a.region(0, 0), 3), "not in the source selection");
		assertEquals(-1L, marker(a.region(0, 0), 8));
	}

	@Test
	void importOfASourceWithoutRegionsPlansNothing() throws IOException {
		Files.delete(a.otherDir.resolve("region").resolve("r.0.0.mca"));
		Files.delete(a.otherDir.resolve("entities").resolve("r.0.0.mca"));
		Files.delete(a.otherDir.resolve("poi").resolve("r.0.0.mca"));
		JsonObject plan = a.plan(a.alice, importBody(OTHER, 0, false));
		assertEquals("", plan.get("planId").getAsString());
		assertEquals(0, plan.get("units").getAsInt());
	}

	@Test
	void importIntoADimensionWithoutEntitiesAndPoiFoldersSucceeds() throws IOException {
		ApiHarness.deleteTree(a.dimDir.resolve("entities"));
		ApiHarness.deleteTree(a.dimDir.resolve("poi"));
		JsonObject plan = a.plan(a.alice, importBody(OTHER, 64, false));
		assertEquals(6, plan.get("chunks").getAsLong());

		JsonObject job = a.execute(plan.get("planId").getAsString());

		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		assertEquals(50003, marker(a.region(2, 0), 3));
		assertNotNull(ChunkRegions.read(a.entities(2, 0), 3));
	}

	@Test
	void importCanMergeSectionRangesIntoAMissingChunk() {
		JsonObject body = importBody(OTHER, 0, false);
		body.addProperty("sections", "0");
		body.addProperty("sourceSelection", ApiHarness.encoded(chunks(0, 6)));
		JsonObject plan = a.plan(a.alice, body);
		assertEquals(1, plan.get("chunks").getAsLong(), plan.toString());
		executeOk(plan.get("planId").getAsString());

		CompoundTag created = ChunkRegions.read(a.region(0, 0), 6);
		assertNotNull(created, "a missing target chunk is created from the merged sections");
		assertEquals(6, created.getInt("xPos", -1));
	}

	// ------------------------------------------------------------------ import: newer data versions

	@Test
	void aPureCopyNeverBringsAChunkOfANewerDataVersionIntoTheWorld() {
		// x 3..8 with x = 7 (index 7) written by a newer Minecraft version in all three parts.
		ChunkRegions.write(a.otherDir, 0, 0, index -> index == 7 ? ChunkRegions.DV_NEWER : DV, 50000, 3, 4, 5, 6, 7, 8);
		JsonObject plan = a.plan(a.alice, importBody(OTHER, 0, false));

		assertEquals(2, plan.get("chunks").getAsLong(), "x 6 and 8; x 7 is skipped");
		assertEquals(1, plan.get("warningCount").getAsInt(), plan.toString());
		String warning = plan.getAsJsonArray("warnings").get(0).getAsString();
		assertTrue(warning.contains("5024") && warning.contains("skipped"), warning);

		executeOk(plan.get("planId").getAsString());

		assertEquals(50006, marker(a.region(0, 0), 6));
		assertEquals(50008, marker(a.region(0, 0), 8));
		assertEquals(-1L, marker(a.region(0, 0), 7), "nothing newer than 5023 lands in the target");
		assertNull(ChunkRegions.read(a.entities(0, 0), 7));
		assertNull(ChunkRegions.read(a.poi(0, 0), 7));
		assertNoNewerChunk(a.region(0, 0));
		assertNoNewerChunk(a.entities(0, 0));
		assertNoNewerChunk(a.poi(0, 0));
	}

	@Test
	void aPureCopyWithOverwriteLeavesTheTargetChunkWhenTheSourceIsNewer() {
		ChunkRegions.write(a.otherDir, 0, 0, index -> index == 4 ? ChunkRegions.DV_NEWER : DV, 50000, 3, 4, 5);
		JsonObject plan = a.plan(a.alice, importBody(OTHER, 0, true));
		assertEquals(2, plan.get("chunks").getAsLong(), "x 3 and 5");
		executeOk(plan.get("planId").getAsString());

		assertEquals(50003, marker(a.region(0, 0), 3));
		assertEquals(1004, marker(a.region(0, 0), 4), "the existing chunk is not replaced by a newer one");
		assertEquals(DV, ChunkRegions.read(a.region(0, 0), 4).getInt("DataVersion", -1));
		assertEquals(50005, marker(a.region(0, 0), 5));
	}

	@Test
	void aRegionWithOnlyNewerChunksContributesWarningsButNoUnit() {
		ChunkRegions.write(a.otherDir, 3, 0, ChunkRegions.DV_NEWER, 60000, 0, 1);
		JsonObject plan = a.plan(a.alice, importBody(OTHER, 0, false));
		// Region 0.0 still imports its three chunks; region 3.0 contributes only warnings.
		assertEquals(1, plan.get("units").getAsInt());
		assertEquals(3, plan.get("chunks").getAsLong());
		assertEquals(2, plan.get("warningCount").getAsInt(), plan.toString());
		executeOk(plan.get("planId").getAsString());
		assertFalse(Files.exists(a.region(3, 0)), "nothing of region 3.0 reached the target");
	}

	@Test
	void anOffsetImportAlsoRefusesChunksOfANewerDataVersion() {
		ChunkRegions.write(a.otherDir, 0, 0, index -> index == 7 ? ChunkRegions.DV_NEWER : DV, 50000, 3, 4, 5, 6, 7, 8);
		JsonObject plan = a.plan(a.alice, importBody(OTHER, 32, false));
		assertEquals(5, plan.get("chunks").getAsLong());
		assertTrue(plan.get("warningCount").getAsInt() >= 1);
		executeOk(plan.get("planId").getAsString());
		assertEquals(-1L, marker(a.region(1, 0), 7));
		assertNoNewerChunk(a.region(1, 0));
	}

	private static void assertNoNewerChunk(Path file) {
		for (int i = 0; i < 1024; i++) {
			CompoundTag chunk = ChunkRegions.read(file, i);
			if (chunk != null) {
				assertTrue(chunk.getInt("DataVersion", 0) <= DV, file.getFileName() + " slot " + i + " has DataVersion "
						+ chunk.getInt("DataVersion", 0));
			}
		}
	}

	// ------------------------------------------------------------------ import: source changes after planning

	@Test
	void aSourceChunkRemovedAfterPlanningFailsTheWriteBeforeWriting() {
		String id = planId(importBody(OTHER, 0, false));
		// The source loses two of the three chunks that would be imported.
		ChunkRegions.write(a.otherDir, 0, 0, DV, 50000, 3, 4, 5, 6);
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		JsonObject job = a.execute(id);

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		JsonObject result = job.getAsJsonObject("result");
		assertEquals("changed_since_plan", result.get("status").getAsString());
		assertEquals(0, result.get("regionsDone").getAsInt());
		assertTrue(result.get("worldUnchanged").getAsBoolean());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
		assertNull(ChunkRegions.read(a.region(0, 0), 7));
	}

	@Test
	void aSourceFileEmptiedAfterPlanningFailsTheWriteBeforeWriting() throws IOException {
		String id = planId(importBody(OTHER, 0, false));
		Files.write(a.otherDir.resolve("region").resolve("r.0.0.mca"), new byte[3 * 4096]);
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);

		JsonObject job = a.execute(id);

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertEquals("changed_since_plan", job.getAsJsonObject("result").get("status").getAsString());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
	}

	// ------------------------------------------------------------------ plans from filter results

	@Test
	void changeDefragmentAndDeletePlansCanUseAFilterResult() {
		String filterId = a.runFilter(a.alice, "xPos >= 2 AND xPos <= 3").get("resultId").getAsString();

		JsonObject change = planBody("change", DIM);
		change.addProperty("fields", "InhabitedTime = 5");
		change.addProperty("filterResultId", filterId);
		JsonObject changePlan = a.plan(a.alice, change);
		assertEquals(2, changePlan.get("chunks").getAsLong());
		executeOk(changePlan.get("planId").getAsString());
		assertEquals(5L, marker(a.region(0, 0), 2));
		assertEquals(5L, marker(a.region(0, 0), 3));
		assertEquals(1001, marker(a.region(0, 0), 1));
		assertEquals(1004, marker(a.region(0, 0), 4));

		JsonObject delete = planBody("delete", DIM);
		delete.addProperty("filterResultId", filterId);
		JsonObject deletePlan = a.plan(a.alice, delete);
		assertEquals(2, deletePlan.get("chunks").getAsLong());
		executeOk(deletePlan.get("planId").getAsString());
		assertEquals(-1L, marker(a.region(0, 0), 2));
		assertEquals(-1L, marker(a.region(0, 0), 3));
		assertEquals(1004, marker(a.region(0, 0), 4));
		assertNull(ChunkRegions.read(a.entities(0, 0), 2));

		ChunkRegions.fragment(a.region(0, 0), 2);
		JsonObject defrag = planBody("defragment", DIM);
		defrag.addProperty("filterResultId", filterId);
		assertFalse(a.plan(a.alice, defrag).get("planId").getAsString().isEmpty());
	}

	@Test
	void aFilterResultTakesPrecedenceOverASelectionInTheSameRequest() {
		String filterId = a.runFilter(a.alice, "xPos = 1").get("resultId").getAsString();
		JsonObject body = changeBody("InhabitedTime = 5", chunks(0, 0, 1, 2, 3, 4));
		body.addProperty("filterResultId", filterId);
		JsonObject plan = a.plan(a.alice, body);
		assertEquals(1, plan.get("chunks").getAsLong());
	}

	@Test
	void anUnknownForeignOrExpiredFilterResultIsABadSelection() {
		String filterId = a.runFilter(a.alice, "xPos >= 2").get("resultId").getAsString();
		String[] ids = {"0".repeat(32), "nope", "", "x".repeat(65), filterId + "0"};
		for (String type : new String[] {"change", "defragment", "delete"}) {
			for (String id : ids) {
				JsonObject body = planBody(type, DIM);
				body.addProperty("fields", "InhabitedTime = 5");
				body.addProperty("filterResultId", id);
				Result r = a.h.post(a.alice, PLAN, body.toString());
				assertEquals(400, r.status(), type + " " + id);
				assertEquals("bad_selection", r.error(), type + " " + id);
			}
			JsonObject foreign = planBody(type, DIM);
			foreign.addProperty("fields", "InhabitedTime = 5");
			foreign.addProperty("filterResultId", filterId);
			Result r = a.h.post(a.bob, PLAN, foreign.toString());
			assertEquals(400, r.status(), type);
			assertEquals("bad_selection", r.error(), type);
		}
		a.h.clock.advance(Duration.ofMinutes(31));
		JsonObject expired = planBody("delete", DIM);
		expired.addProperty("filterResultId", filterId);
		Result r = a.h.post(a.h.tokenSession(SecurityHarness.ALICE), PLAN, expired.toString());
		assertEquals(400, r.status());
		assertEquals("bad_selection", r.error());
		assertEquals(0, a.w.jobs.list().stream().filter(j -> j.type().startsWith("plan")).count());
	}

	@Test
	void aFilterResultWithoutMatchesIsAnEmptySelection() {
		String filterId = a.runFilter(a.alice, "xPos > 1000").get("resultId").getAsString();
		for (String type : new String[] {"change", "defragment", "delete"}) {
			JsonObject body = planBody(type, DIM);
			body.addProperty("fields", "InhabitedTime = 5");
			body.addProperty("filterResultId", filterId);
			Result r = a.h.post(a.alice, PLAN, body.toString());
			assertEquals(400, r.status(), type);
			assertEquals("empty_selection", r.error(), type);
		}
	}

	@Test
	void theFilterResultIsNotUsedForTheImportSelections() {
		String filterId = a.runFilter(a.alice, "xPos >= 2").get("resultId").getAsString();
		JsonObject body = importBody(OTHER, 0, false);
		body.addProperty("filterResultId", filterId);
		// "sourceSelection" is a separate base64 field; only the main "selection" can be replaced by a filter result.
		body.addProperty("sourceSelection", "!!!");
		Result r = a.h.post(a.alice, PLAN, body.toString());
		assertEquals(400, r.status());
		assertEquals("bad_selection", r.error());
	}
}
