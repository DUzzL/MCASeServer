package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.api.OpsApi;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.ops.DeleteWrite;
import de.mcaseserver.web.ops.MaintenanceException;
import de.mcaseserver.web.ops.PlanStore;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.ops.WorldWrite;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.RegionFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The world-write endpoints behind the full policy stack, with a fake maintenance bridge over a temporary world. */
@Timeout(120)
class OpsApiTest {
	private static final String DIM = WorldApiHarness.OVERWORLD;
	private static final String PLAN = "/api/ops/plan";
	private static final String EXECUTE = "/api/ops/execute";
	private static final String STATUS = "/api/ops/status";

	@TempDir
	Path dir;
	WorldApiHarness w;
	SecurityHarness h;
	OpsApi ops;
	Sess alice;
	Path regionDir;
	Path entitiesDir;

	@BeforeEach
	void setUp() throws IOException {
		w = new WorldApiHarness(dir);
		h = w.h;
		ops = new OpsApi(h.bridge, h.auth, w.paths, w.jobs, new PlanStore(h.clock, Duration.ofMinutes(10)), h.events,
				32 << 20, 50.0);
		ops.register(h.router);
		regionDir = w.worldDir.resolve("region");
		entitiesDir = Files.createDirectories(w.worldDir.resolve("entities"));
		RegionFiles.write(regionDir, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
		RegionFiles.write(entitiesDir, 0, 0, 0, 1, 2, 3, 4);
		RegionFiles.write(regionDir, 1, 0, 0, 1, 2);
		alice = h.tokenSession(ALICE);
	}

	@AfterEach
	void tearDown() {
		w.close();
	}

	// ------------------------------------------------------------------ helpers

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

	private static String planBody(String type, String dimension, String selection) {
		JsonObject body = new JsonObject();
		if (type != null) {
			body.addProperty("type", type);
		}
		if (dimension != null) {
			body.addProperty("dimension", dimension);
		}
		if (selection != null) {
			body.addProperty("selection", selection);
		}
		return body.toString();
	}

	private static String planBody(Selection selection) {
		return planBody("delete", DIM, encoded(selection));
	}

	private static String executeBody(String planId, Object backup, String password) {
		JsonObject body = new JsonObject();
		if (planId != null) {
			body.addProperty("planId", planId);
		}
		if (backup instanceof Boolean flag) {
			body.addProperty("backupConfirmed", flag);
		} else if (backup != null) {
			body.addProperty("backupConfirmed", backup.toString());
		}
		if (password != null) {
			body.addProperty("password", password);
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
			try {
				Thread.sleep(5);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
		}
		throw new AssertionError("job " + id + " did not finish: " + w.jobs.get(id));
	}

	/** Requests a plan and waits for the job; returns the job JSON. */
	private JsonObject plan(Sess session, Selection selection) {
		Result r = h.post(session, PLAN, planBody(selection));
		assertEquals(202, r.status(), r.toString());
		JsonObject job = awaitJob(r.json().get("id").getAsString());
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		return job;
	}

	private String planId(Sess session, Selection selection) {
		String id = plan(session, selection).getAsJsonObject("result").get("planId").getAsString();
		assertNotEquals("", id);
		return id;
	}

	private Result execute(Sess session, String planId, Object backup, String password) {
		return h.post(session, EXECUTE, executeBody(planId, backup, password));
	}

	private JsonObject executeOk(Sess session, String planId) {
		Result r = execute(session, planId, true, ALICE_PASSWORD);
		assertEquals(202, r.status(), r.toString());
		return awaitJob(r.json().get("id").getAsString());
	}

	// ------------------------------------------------------------------ authentication and CSRF

	@Test
	void everyOpsRouteRequiresASession() {
		assertEquals(401, h.send(remote("GET", STATUS)).status());
		Result plan = h.send(remote("POST", PLAN).body(planBody(selection())));
		assertEquals(401, plan.status());
		assertEquals("unauthenticated", plan.error());
		Result execute = h.send(remote("POST", EXECUTE).body(executeBody("x", true, ALICE_PASSWORD)));
		assertEquals(401, execute.status());
		assertEquals(0, w.jobs.list().size(), "an unauthenticated request must not create a job");
		assertTrue(h.events.ofType("ops.plan").isEmpty());
	}

	@Test
	void losingOperatorStatusBetweenPlanAndExecuteBlocksTheWrite() {
		String id = planId(alice, selection());
		de.mcaseserver.web.auth.OpSnapshot without = de.mcaseserver.web.auth.OpSnapshot.of(java.util.List.of(
				new de.mcaseserver.web.auth.OpSnapshot.Op(BOB, "Bob", 4)));
		h.bridge.ops = without;
		h.auth.onOpsChanged(without);
		Result r = execute(alice, id, true, ALICE_PASSWORD);
		assertEquals(401, r.status(), r.toString());
		assertTrue(h.bridge.writes.isEmpty(), "no world write may start for a former operator");
	}

	@Test
	void postsNeedTheCsrfToken() {
		String cookie = alice.cookieName() + "=" + alice.rawId();
		Result plan = h.send(remote("POST", PLAN).cookie(cookie).body(planBody(selection())));
		assertEquals(403, plan.status());
		assertEquals("csrf_rejected", plan.error());
		Result wrong = h.send(remote("POST", EXECUTE).cookie(cookie).header("x-csrf-token", "0".repeat(alice.csrf().length()))
				.body(executeBody("x", true, ALICE_PASSWORD)));
		assertEquals(403, wrong.status());
		assertEquals(0, w.jobs.list().size());
		assertTrue(h.events.ofType("ops.plan").isEmpty());
	}

	@Test
	void theStatusEndpointReportsTheDefaults() {
		Result r = h.get(alice, STATUS);
		assertEquals(200, r.status());
		assertTrue(r.json().get("writesEnabled").getAsBoolean());
		assertEquals("", r.json().get("blockedReason").getAsString());
		assertEquals(600, r.json().get("planTtlSeconds").getAsLong());
	}

	// ------------------------------------------------------------------ plan validation

	@Test
	void badSelectionsAreRefusedWith400() {
		for (String selection : new String[] {null, "", "!!!", "AAAA", Base64.getEncoder().encodeToString(new byte[] {2, 0, 0, 0, 0, 0}),
				Base64.getEncoder().encodeToString(new byte[] {1, 0, 0, 0, 0, 1})}) {
			Result r = h.post(alice, PLAN, planBody("delete", DIM, selection));
			assertEquals(400, r.status(), selection + " -> " + r);
			assertEquals("bad_selection", r.error(), selection);
		}
		assertEquals(0, w.jobs.list().size());
	}

	@Test
	void aSelectionAsAnotherJsonTypeIsRefused() {
		Result r = h.post(alice, PLAN, "{\"type\":\"delete\",\"dimension\":\"" + DIM + "\",\"selection\":12}");
		assertEquals(400, r.status());
		assertEquals("bad_selection", r.error());
	}

	@Test
	void anEmptySelectionIsRefused() {
		Result r = h.post(alice, PLAN, planBody(new Selection()));
		assertEquals(400, r.status());
		assertEquals("empty_selection", r.error());
	}

	@Test
	void anUnknownDimensionOrTypeIsRefused() {
		String selection = encoded(selection());
		for (String[] pair : new String[][] {{"delete", "minecraft:nope"}, {"delete", ""}, {"delete", null},
				{"copy", DIM}, {"", DIM}, {null, DIM}, {"DELETE", DIM}}) {
			Result r = h.post(alice, PLAN, planBody(pair[0], pair[1], selection));
			assertEquals(400, r.status(), String.join("|", String.valueOf(pair[0]), String.valueOf(pair[1])));
			assertEquals("bad_ops_request", r.error());
		}
		assertEquals(0, w.jobs.list().size());
	}

	@Test
	void malformedJsonIsRefused() {
		for (String body : new String[] {"not json", "[]", "{\"type\":", ""}) {
			Result r = h.post(alice, PLAN, body);
			assertEquals(400, r.status(), body);
			assertEquals(400, h.post(alice, EXECUTE, body).status(), body);
		}
	}

	// ------------------------------------------------------------------ plan result

	@Test
	void thePlanJobResultCarriesThePlanIdAndTheSummary() {
		Result submitted = h.post(alice, PLAN, planBody(selection()));
		assertEquals(202, submitted.status());
		assertEquals("plan-delete", submitted.json().get("type").getAsString());

		JsonObject job = awaitJob(submitted.json().get("id").getAsString());
		assertEquals("succeeded", job.get("state").getAsString());
		JsonObject result = job.getAsJsonObject("result");
		assertFalse(result.get("planId").getAsString().isEmpty());
		assertEquals("delete", result.get("operation").getAsString());
		assertEquals(DIM, result.get("dimension").getAsString());
		assertEquals(600, result.get("expiresInSeconds").getAsLong());
		assertEquals(2, result.get("regions").getAsInt());
		assertEquals(7, result.get("chunks").getAsLong());
		assertEquals(4, result.get("entityChunks").getAsLong());
		assertEquals(0, result.get("poiChunks").getAsLong());
		assertEquals(1, result.get("filesDeleted").getAsInt(), "the region file of r.1.0");
		assertEquals(2, result.get("filesRewritten").getAsInt(), "region and entities file of r.0.0");
		assertEquals(0, result.get("skippedRegions").getAsInt());
		assertEquals(0, result.getAsJsonArray("problems").size());

		assertEquals(1, h.events.ofType("ops.plan").size());
		Map<String, String> details = h.events.ofType("ops.plan").get(0).details();
		assertEquals("delete", details.get("operation"));
		assertEquals("2", details.get("regions"));
		assertEquals("7", details.get("chunks"));
		assertTrue(h.bridge.writes.isEmpty(), "planning never reaches the maintenance bridge");
	}

	@Test
	void aPlanThatMatchesNoFileHasNoPlanId() {
		Selection selection = new Selection();
		selection.addRegion(new RegionCoord(40, 40));
		JsonObject result = plan(alice, selection).getAsJsonObject("result");
		assertEquals("", result.get("planId").getAsString());
		assertEquals(0, result.get("regions").getAsInt());
		assertEquals(404, execute(alice, "", true, ALICE_PASSWORD).status());
	}

	@Test
	void planningDoesNotChangeTheWorld() {
		Map<String, byte[]> before = RegionFiles.snapshot(w.worldDir);
		planId(alice, selection());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(w.worldDir));
	}

	// ------------------------------------------------------------------ execute: gates

	@Test
	void anUnknownPlanIsNotFound() {
		for (String id : new String[] {"nope", "", null, "x".repeat(65)}) {
			Result r = execute(alice, id, true, ALICE_PASSWORD);
			assertEquals(404, r.status(), String.valueOf(id));
			assertEquals("plan_not_found", r.error());
		}
		assertTrue(h.bridge.writes.isEmpty());
	}

	@Test
	void executeWithoutTheBackupConfirmationIsRefusedAndKeepsThePlan() {
		String id = planId(alice, selection());
		for (Object backup : new Object[] {null, false, "true", "yes"}) {
			Result r = execute(alice, id, backup, ALICE_PASSWORD);
			assertEquals(400, r.status(), String.valueOf(backup));
			assertEquals("backup_not_confirmed", r.error());
		}
		assertTrue(h.events.ofType("stepup.failure").isEmpty(), "no password check before the notice is confirmed");
		assertTrue(h.events.ofType("stepup.success").isEmpty());
		assertTrue(h.bridge.writes.isEmpty());
		assertEquals(202, execute(alice, id, true, ALICE_PASSWORD).status(), "the plan is still executable");
	}

	@Test
	void aWrongPasswordIsRefusedAndThePlanStaysExecutable() {
		String id = planId(alice, selection());
		Map<String, byte[]> before = RegionFiles.snapshot(w.worldDir);

		Result wrong = execute(alice, id, true, "wrong-password-entirely");
		assertEquals(403, wrong.status());
		assertEquals("step_up_failed", wrong.error());
		assertEquals(403, execute(alice, id, true, null).status(), "a missing password fails the same way");
		assertEquals(403, execute(alice, id, true, "").status());
		assertTrue(h.bridge.writes.isEmpty(), "nothing is submitted before the password is right");
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(w.worldDir));
		assertEquals(3, h.events.ofType("stepup.failure").size());

		Result right = execute(alice, id, true, ALICE_PASSWORD);
		assertEquals(202, right.status(), right.toString());
		JsonObject job = awaitJob(right.json().get("id").getAsString());
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
	}

	@Test
	void anEarlierStepUpDoesNotReplaceThePasswordCheck() {
		String first = planId(alice, selection());
		assertEquals("succeeded", executeOk(alice, first).get("state").getAsString());
		Selection others = new Selection();
		others.addChunk(new ChunkCoord(4, 0));
		others.addChunk(new ChunkCoord(5, 0));
		String second = planId(alice, others);
		// The session is still stepped up, but a destructive action needs the password again.
		Result r = execute(alice, second, true, "wrong-password-entirely");
		assertEquals(403, r.status());
		assertEquals("step_up_failed", r.error());
	}

	// ------------------------------------------------------------------ execute: success

	@Test
	void theCorrectPasswordSubmitsTheWriteForThePlannedRegions() {
		String id = planId(alice, selection());
		ChunkReadResult[] before = RegionFiles.readAll(regionDir.resolve("r.0.0.mca"));
		ChunkReadResult[] entitiesBefore = RegionFiles.readAll(entitiesDir.resolve("r.0.0.mca"));
		h.events.clear();

		Result r = execute(alice, id, true, ALICE_PASSWORD);
		assertEquals(202, r.status(), r.toString());
		assertEquals("delete", r.json().get("type").getAsString());
		JsonObject job = awaitJob(r.json().get("id").getAsString());
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());

		assertEquals(1, h.bridge.writes.size());
		WorldWrite write = h.bridge.writes.get(0);
		assertInstanceOf(DeleteWrite.class, write);
		assertEquals(DIM, write.dimension());
		assertEquals("Alice", write.actor());
		assertEquals(Set.of(new RegionCoord(0, 0), new RegionCoord(1, 0)), write.regions());

		JsonObject result = job.getAsJsonObject("result");
		assertEquals("completed", result.get("status").getAsString());
		assertEquals(2, result.get("regionsDone").getAsInt());
		assertEquals(7, result.get("chunksDeleted").getAsLong());
		assertTrue(result.get("opId").getAsString().startsWith("del-"));

		RegionFiles.assertDeleted(before, regionDir.resolve("r.0.0.mca"), 0, 1, 2, 3);
		RegionFiles.assertDeleted(entitiesBefore, entitiesDir.resolve("r.0.0.mca"), 0, 1, 2, 3);
		assertFalse(Files.exists(regionDir.resolve("r.1.0.mca")));

		assertEquals(1, h.events.ofType("stepup.success").size());
		assertEquals(1, h.events.ofType("ops.execute").size());
		assertEquals(result.get("opId").getAsString(), h.events.ofType("ops.execute").get(0).details().get("opId"));
		assertEquals(1, h.events.ofType("ops.result").size());
		assertEquals("completed", h.events.ofType("ops.result").get(0).details().get("status"));
		assertEquals("7", h.events.ofType("ops.result").get(0).details().get("chunksDeleted"));
	}

	@Test
	void withTotpEnabledExecuteNeedsAValidFreshCode() {
		Result begin = h.send(h.authed(alice, "POST", "/api/me/totp/begin"));
		assertEquals(200, begin.status(), begin.toString());
		byte[] secret = de.mcaseserver.web.auth.Totp.fromBase32(begin.json().get("secret").getAsString());
		Result confirm = h.post(alice, "/api/me/totp/confirm", "{\"code\":\"" + h.totpCode(secret, 0) + "\"}");
		assertEquals(200, confirm.status(), confirm.toString());
		Sess session = confirm.session() != null ? confirm.session() : alice;
		String id = planId(session, selection());

		JsonObject body = com.google.gson.JsonParser.parseString(executeBody(id, true, ALICE_PASSWORD)).getAsJsonObject();
		assertEquals(403, h.post(session, EXECUTE, body.toString()).status(), "password alone is not enough");
		body.addProperty("totp", "000000".equals(h.totpCode(secret, 0)) ? "111111" : "000000");
		assertEquals(403, h.post(session, EXECUTE, body.toString()).status(), "wrong code");
		body.addProperty("totp", h.totpCode(secret, 0));
		assertEquals(403, h.post(session, EXECUTE, body.toString()).status(), "the enrollment code is spent");
		assertTrue(h.bridge.writes.isEmpty());
		h.clock.advance(Duration.ofSeconds(30));
		body.addProperty("totp", h.totpCode(secret, 1));
		Result ok = h.post(session, EXECUTE, body.toString());
		assertEquals(202, ok.status(), ok.toString());
	}

	@Test
	void aPlanCanOnlyBeExecutedOnce() {
		String id = planId(alice, selection());
		assertEquals("succeeded", executeOk(alice, id).get("state").getAsString());
		Result again = execute(alice, id, true, ALICE_PASSWORD);
		assertEquals(404, again.status());
		assertEquals("plan_not_found", again.error());
		assertEquals(1, h.bridge.writes.size());
	}

	@Test
	void aPlanBelongsToTheSessionThatRequestedIt() {
		String id = planId(alice, selection());
		Sess aliceElsewhere = h.tokenSession(ALICE);
		Sess bob = h.tokenSession(BOB);

		for (Sess other : new Sess[] {aliceElsewhere, bob}) {
			Result r = execute(other, id, true, ALICE_PASSWORD);
			assertEquals(404, r.status());
			assertEquals("plan_not_found", r.error());
		}
		assertTrue(h.bridge.writes.isEmpty());
		assertEquals(202, execute(alice, id, true, ALICE_PASSWORD).status(), "the owner session still can");
	}

	@Test
	void anExpiredPlanCannotBeExecuted() {
		String id = planId(alice, selection());
		h.clock.advance(Duration.ofMinutes(9));
		assertEquals(403, execute(alice, id, true, "wrong-password-entirely").status(), "still valid after 9 minutes");
		h.clock.advance(Duration.ofMinutes(2));
		Result r = execute(alice, id, true, ALICE_PASSWORD);
		assertEquals(404, r.status());
		assertEquals("plan_not_found", r.error());
	}

	@Test
	void anAccountKeepsOnlyItsNewestPlans() {
		String oldest = planId(alice, selection());
		for (int i = 0; i < 4; i++) {
			planId(alice, selection());
		}
		assertEquals(404, execute(alice, oldest, true, ALICE_PASSWORD).status());
	}

	// ------------------------------------------------------------------ execute: failures

	@Test
	void aMaintenanceFailureFailsTheJobWithoutTouchingTheWorld() {
		String id = planId(alice, selection());
		Map<String, byte[]> before = RegionFiles.snapshot(w.worldDir);
		h.bridge.writeFailure = new MaintenanceException("Server nicht bereit");

		JsonObject job = executeOk(alice, id);

		assertEquals("failed", job.get("state").getAsString());
		assertEquals("Wartungsmodus nicht erreicht: Server nicht bereit", job.get("message").getAsString());
		assertEquals("Server nicht bereit", job.getAsJsonObject("result").get("detail").getAsString());
		assertEquals(1, h.bridge.writes.size());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(w.worldDir));
		assertEquals(1, h.events.ofType("ops.result").size());
	}

	@Test
	void anUnexpectedErrorExposesOnlyTheExceptionType() {
		String id = planId(alice, selection());
		h.bridge.writeFailure = new IllegalStateException("C:\\secret\\world\\region");

		JsonObject job = executeOk(alice, id);

		assertEquals("failed", job.get("state").getAsString());
		assertEquals("Schreibvorgang fehlgeschlagen", job.get("message").getAsString());
		JsonObject result = job.getAsJsonObject("result");
		assertEquals("failed", result.get("status").getAsString());
		assertEquals("IllegalStateException", result.get("detail").getAsString());
		assertFalse(job.toString().contains("secret"));
	}

	@Test
	void aWorldChangedAfterPlanningFailsTheJobAndChangesNothing() {
		String id = planId(alice, selection());
		RegionFiles.write(regionDir, 1, 0, 0, 1, 2, 3);
		Map<String, byte[]> before = RegionFiles.snapshot(w.worldDir);

		JsonObject job = executeOk(alice, id);

		assertEquals("failed", job.get("state").getAsString());
		assertTrue(job.get("message").getAsString().contains("Welt hat sich"), job.get("message").getAsString());
		assertEquals("changed_since_plan", job.getAsJsonObject("result").get("status").getAsString());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(w.worldDir));
	}

	@Test
	void aBridgeThatDoesNotRunTheWriteLeavesTheJobFailed() {
		String id = planId(alice, selection());
		Map<String, byte[]> before = RegionFiles.snapshot(w.worldDir);
		h.bridge.executeWrites = false;

		JsonObject job = executeOk(alice, id);

		assertEquals(1, h.bridge.writes.size());
		assertEquals("failed", job.get("state").getAsString());
		assertEquals("not_started", job.getAsJsonObject("result").get("status").getAsString());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(w.worldDir));
	}

	// ------------------------------------------------------------------ blocked writes

	@Test
	void blockedWritesRefusePlanAndExecuteAndShowInTheStatus() {
		String id = planId(alice, selection());
		ops.blockWrites("Wiederherstellung steht aus");

		Result status = h.get(alice, STATUS);
		assertEquals(200, status.status());
		assertFalse(status.json().get("writesEnabled").getAsBoolean());
		assertEquals("Wiederherstellung steht aus", status.json().get("blockedReason").getAsString());

		Result plan = h.post(alice, PLAN, planBody(selection()));
		assertEquals(409, plan.status());
		assertEquals("writes_blocked", plan.error());
		Result execute = execute(alice, id, true, ALICE_PASSWORD);
		assertEquals(409, execute.status());
		assertEquals("writes_blocked", execute.error());
		assertTrue(h.bridge.writes.isEmpty());
		assertTrue(h.events.ofType("stepup.success").isEmpty(), "no password check while blocked");

		ops.blockWrites(null);
		assertTrue(h.get(alice, STATUS).json().get("writesEnabled").getAsBoolean());
		assertEquals(202, execute(alice, id, true, ALICE_PASSWORD).status(), "the plan survived the block");
	}

	@Test
	void anEmptyReasonUnblocksWrites() {
		ops.blockWrites("x");
		assertFalse(h.get(alice, STATUS).json().get("writesEnabled").getAsBoolean());
		ops.blockWrites("");
		assertTrue(h.get(alice, STATUS).json().get("writesEnabled").getAsBoolean());
	}
}
