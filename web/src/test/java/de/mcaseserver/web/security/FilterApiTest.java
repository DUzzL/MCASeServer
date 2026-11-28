package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.FILTER_RESULT;
import static de.mcaseserver.web.security.ApiHarness.FILTER_RUN;
import static de.mcaseserver.web.security.ApiHarness.FILTER_VALIDATE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.ChunkRegions;
import de.mcaseserver.web.testsupport.RegionFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Filter validation and the filter scan job behind the full policy stack, over real chunks in a temporary world. */
@Timeout(120)
class FilterApiTest {
	/** Chunks 0..5 of r.0.0 (x 0..5) and 0..2 of r.1.0 (x 32..34), all at z = 0. */
	private static final List<Integer> ALL_XS = List.of(0, 1, 2, 3, 4, 5, 32, 33, 34);

	@TempDir
	Path dir;
	ApiHarness a;
	Sess alice;
	Sess bob;

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, 1L << 30);
		alice = a.alice;
		bob = a.bob;
		ChunkRegions.write(a.dimDir, 0, 0, ChunkRegions.DV_26_3, 1000, 0, 1, 2, 3, 4, 5);
		ChunkRegions.write(a.dimDir, 1, 0, ChunkRegions.DV_26_3, 2000, 0, 1, 2);
	}

	@AfterEach
	void tearDown() {
		a.close();
	}

	private static JsonObject runBody(String text) {
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("text", text);
		return body;
	}

	private Selection fetch(Sess session, String resultId) throws SelectionCodec.InvalidSelection {
		Result r = a.h.getQ(session, FILTER_RESULT + "?id=" + resultId);
		assertEquals(200, r.status(), r.toString());
		return SelectionCodec.decode(Base64.getDecoder().decode(r.json().get("selection").getAsString()));
	}

	private List<Integer> matchedXs(Sess session, JsonObject result) throws SelectionCodec.InvalidSelection {
		return ApiHarness.xsOf(fetch(session, result.get("resultId").getAsString()));
	}

	// ------------------------------------------------------------------ validate

	private Result validate(String body) {
		return a.h.post(alice, FILTER_VALIDATE, body);
	}

	private static String textBody(String text) {
		JsonObject body = new JsonObject();
		body.addProperty("text", text);
		return body.toString();
	}

	@Test
	void validateAcceptsAValidFilterAndReturnsTheCanonicalForm() {
		Result r = validate(textBody("xPos >= 3   AND   xPos <= 5"));
		assertEquals(200, r.status(), r.toString());
		assertTrue(r.json().get("ok").getAsBoolean());
		assertEquals("xPos >= 3 AND xPos <= 5", r.json().get("canonical").getAsString());
		assertFalse(r.json().get("selectionOnly").getAsBoolean());
		assertEquals(0, r.json().getAsJsonArray("warnings").size());
	}

	@Test
	void validateReportsTheErrorPosition() {
		Result r = validate(textBody("xPos >= 3 AND Nonsense = 4"));
		assertEquals(200, r.status());
		assertFalse(r.json().get("ok").getAsBoolean());
		assertEquals(14, r.json().get("position").getAsInt(), "the offending token starts at index 14");
		assertFalse(r.json().get("message").getAsString().isEmpty());

		Result value = validate(textBody("xPos = abc"));
		assertFalse(value.json().get("ok").getAsBoolean());
		assertEquals(7, value.json().get("position").getAsInt(), "value errors point at the start of the value");
	}

	@Test
	void validateReportsWarningsForUnknownBlocks() {
		Result r = validate(textBody("Palette contains minecraft:notarealblock"));
		assertTrue(r.json().get("ok").getAsBoolean(), r.toString());
		JsonArray warnings = r.json().getAsJsonArray("warnings");
		assertEquals(1, warnings.size());
		assertTrue(warnings.get(0).getAsJsonObject().get("message").getAsString().contains("notarealblock"));
		assertEquals(17, warnings.get(0).getAsJsonObject().get("position").getAsInt());
	}

	@Test
	void validateKnowsOnlyTheCurrentSelectionName() {
		assertTrue(validate(textBody("Selection = current")).json().get("ok").getAsBoolean());
		Result other = validate(textBody("Selection = another"));
		assertFalse(other.json().get("ok").getAsBoolean(), other.toString());
	}

	@Test
	void validateFlagsSelectionOnlyFilters() {
		Result r = validate(textBody("Border = 1"));
		assertTrue(r.json().get("ok").getAsBoolean(), r.toString());
		assertTrue(r.json().get("selectionOnly").getAsBoolean());
	}

	@Test
	void validateHandlesMissingOrOverlongTextAndBadZone() {
		for (String body : new String[] {"{}", "{\"text\":5}", "{\"text\":null}",
				textBody("x".repeat(256 * 1024 + 1))}) {
			Result r = validate(body);
			assertEquals(200, r.status(), body.length() > 80 ? "long" : body);
			assertFalse(r.json().get("ok").getAsBoolean());
			assertEquals(0, r.json().get("position").getAsInt());
		}
		// Between 16 KiB and 256 KiB the request is read, but without scripts the parser refuses the length.
		Result tooLongForPlainFilters = validate(textBody("x".repeat(16 * 1024 + 1)));
		assertEquals(200, tooLongForPlainFilters.status());
		assertFalse(tooLongForPlainFilters.json().get("ok").getAsBoolean());
		assertEquals(16 * 1024, tooLongForPlainFilters.json().get("position").getAsInt());
		assertNull(tooLongForPlainFilters.json().get("code"), "a length error is not a script refusal");
		JsonObject zone = new JsonObject();
		zone.addProperty("text", "xPos = 1");
		zone.addProperty("zone", "Not/AZone");
		assertTrue(validate(zone.toString()).json().get("ok").getAsBoolean(), "an unknown zone falls back to the default");
		zone.addProperty("text", "xPos = 1");
		zone.addProperty("zone", "Europe/Berlin");
		assertTrue(validate(zone.toString()).json().get("ok").getAsBoolean());
	}

	@Test
	void validateAnEmptyFilterMatchesEverything() {
		Result r = validate(textBody(""));
		assertTrue(r.json().get("ok").getAsBoolean());
		assertEquals("", r.json().get("canonical").getAsString());
	}

	@Test
	void validateRejectsMalformedJson() {
		assertEquals(400, validate("not json").status());
		assertEquals(400, validate("[]").status());
	}

	// ------------------------------------------------------------------ authentication

	@Test
	void everyFilterRouteRequiresASession() {
		assertEquals(401, a.h.send(remote("POST", FILTER_VALIDATE).body(textBody("xPos = 1"))).status());
		assertEquals(401, a.h.send(remote("POST", FILTER_RUN).body(runBody("xPos = 1").toString())).status());
		assertEquals(401, a.h.send(remote("GET", FILTER_RESULT).query("id=" + "0".repeat(32))).status());
		assertEquals(0, a.w.jobs.list().size(), "an unauthenticated request must not create a job");
	}

	@Test
	void runNeedsTheCsrfToken() {
		String cookie = alice.cookieName() + "=" + alice.rawId();
		Result missing = a.h.send(remote("POST", FILTER_RUN).cookie(cookie).body(runBody("xPos = 1").toString()));
		assertEquals(403, missing.status());
		assertEquals("csrf_rejected", missing.error());
		Result validate = a.h.send(remote("POST", FILTER_VALIDATE).cookie(cookie).body(textBody("xPos = 1")));
		assertEquals(403, validate.status());
		assertEquals(0, a.w.jobs.list().size());
	}

	// ------------------------------------------------------------------ run: validation

	@Test
	void aBadFilterIsRefusedWith400() {
		for (String text : new String[] {"Nonsense = 1", "xPos >", "xPos = abc", "(xPos = 1", "xPos = 1)", "x".repeat(16 * 1024 + 1)}) {
			Result r = a.h.post(alice, FILTER_RUN, runBody(text).toString());
			assertEquals(400, r.status(), text);
			assertEquals("bad_filter", r.error(), text);
		}
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void aScriptFilterIsRefusedWith400WhenScriptsAreOff() {
		for (String text : new String[] {"Script = x", "Custom = \"true\""}) {
			Result r = a.h.post(alice, FILTER_RUN, runBody(text).toString());
			assertEquals(400, r.status(), text);
			assertEquals("scripts_disabled", r.error(), text);
		}
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void aBadRequestIsRefusedWith400() {
		JsonObject noText = new JsonObject();
		noText.addProperty("dimension", DIM);
		JsonObject noDimension = new JsonObject();
		noDimension.addProperty("text", "xPos = 1");
		JsonObject unknownDimension = runBody("xPos = 1");
		unknownDimension.addProperty("dimension", "minecraft:nope");
		JsonObject tooLong = runBody("x".repeat(256 * 1024 + 1));
		for (JsonObject body : List.of(noText, noDimension, unknownDimension, tooLong)) {
			Result r = a.h.post(alice, FILTER_RUN, body.toString());
			assertEquals(400, r.status(), body.toString().substring(0, Math.min(80, body.toString().length())));
			assertEquals("bad_filter_request", r.error());
		}
		assertEquals(400, a.h.post(alice, FILTER_RUN, "garbage").status());
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void aMalformedSelectionIsRefused() {
		for (String selection : new String[] {"!!!", "AAAA", Base64.getEncoder().encodeToString(new byte[] {2, 0, 0, 0, 0, 0})}) {
			JsonObject body = runBody("xPos = 1");
			body.addProperty("selection", selection);
			Result r = a.h.post(alice, FILTER_RUN, body.toString());
			assertEquals(400, r.status(), selection);
			assertEquals("bad_selection", r.error());
		}
	}

	@Test
	void referencingTheCurrentSelectionWithoutOneIsRefused() {
		Result r = a.h.post(alice, FILTER_RUN, runBody("Selection = current").toString());
		assertEquals(400, r.status());
		assertEquals("selection_required", r.error());

		JsonObject empty = runBody("xPos >= 0 AND Selection = current");
		empty.addProperty("selection", ApiHarness.encoded(new Selection()));
		// An empty selection is still a selection the filter can refer to; it simply matches nothing.
		assertEquals(202, a.h.post(alice, FILTER_RUN, empty.toString()).status());
	}

	@Test
	void onlySelectedWithoutASelectionIsRefused() {
		JsonObject body = runBody("xPos >= 0");
		body.addProperty("onlySelected", true);
		Result none = a.h.post(alice, FILTER_RUN, body.toString());
		assertEquals(400, none.status());
		assertEquals("empty_selection", none.error());

		body.addProperty("selection", ApiHarness.encoded(new Selection()));
		Result empty = a.h.post(alice, FILTER_RUN, body.toString());
		assertEquals(400, empty.status());
		assertEquals("empty_selection", empty.error());
		assertEquals(0, a.w.jobs.list().size());
	}

	// ------------------------------------------------------------------ run: results

	@Test
	void theJobResultCarriesCountsAndAResultId() throws Exception {
		JsonObject result = a.runFilter(alice, "xPos >= 3 AND xPos <= 5");

		assertEquals("filter", result.get("operation").getAsString());
		assertEquals(DIM, result.get("dimension").getAsString());
		assertEquals("xPos >= 3 AND xPos <= 5", result.get("filter").getAsString());
		assertEquals(3, result.get("chunksMatched").getAsLong());
		assertEquals(0, result.get("chunksUnreadable").getAsLong());
		assertEquals(0, result.get("chunksUnsupported").getAsLong());
		assertEquals(0, result.getAsJsonArray("problems").size());
		assertTrue(result.get("chunksScanned").getAsLong() >= 6, "the region 0.0 was scanned");
		assertTrue(result.get("regionsScanned").getAsInt() >= 1);
		assertEquals(0, result.get("regionsUnreadable").getAsInt());
		assertTrue(result.get("resultId").getAsString().matches("^[0-9a-f]{32}$"));
		assertEquals(List.of(3, 4, 5), matchedXs(alice, result));
	}

	@Test
	void anEmptyFilterMatchesEveryChunkAndTheSelectionRoundTrips() throws Exception {
		JsonObject result = a.runFilter(alice, "");
		assertEquals(9, result.get("chunksMatched").getAsLong());
		assertEquals(9, result.get("chunksScanned").getAsLong());
		assertEquals(2, result.get("regionsScanned").getAsInt());
		Selection selection = fetch(alice, result.get("resultId").getAsString());
		assertEquals(9, selection.selectedChunkCount());
		assertEquals(ALL_XS, ApiHarness.xsOf(selection));
	}

	@Test
	void aFilterThatMatchesNothingGivesAnEmptySelection() throws Exception {
		JsonObject result = a.runFilter(alice, "xPos > 1000");
		assertEquals(0, result.get("chunksMatched").getAsLong());
		assertTrue(fetch(alice, result.get("resultId").getAsString()).isEmpty());
	}

	@Test
	void theResultEndpointReturnsExactlyTheMatchedChunks() throws Exception {
		JsonObject result = a.runFilter(alice, "xPos = 1 OR xPos = 33 OR InhabitedTime = 1004");
		assertEquals(List.of(1, 4, 33), matchedXs(alice, result));
		assertEquals(3, result.get("chunksMatched").getAsLong());
	}

	@Test
	void aSelectionFilterRefersToTheSelectionOfTheRequest() throws Exception {
		Selection current = ApiHarness.chunks(0, 1, 2, 3, 40, 100);
		JsonObject result = a.runFilter(alice, "Selection = current", DIM, current);
		// Only chunks that exist in the world can match: 40 and 100 have no data.
		assertEquals(List.of(1, 2, 3), matchedXs(alice, result));

		JsonObject inverse = a.runFilter(alice, "Selection != current", DIM, current);
		assertEquals(List.of(0, 4, 5, 32, 33, 34), matchedXs(alice, inverse));
	}

	@Test
	void onlySelectedScansJustTheSelection() throws Exception {
		Selection current = ApiHarness.chunks(0, 2, 3, 4, 33);
		JsonObject body = runBody("xPos >= 3");
		body.addProperty("selection", ApiHarness.encoded(current));
		body.addProperty("onlySelected", true);
		JsonObject result = a.jobOk(alice, FILTER_RUN, body);
		assertEquals(List.of(3, 4, 33), matchedXs(alice, result));
		assertEquals(4, result.get("chunksScanned").getAsLong(), "chunks 2, 3, 4 and 33 only");

		// Without onlySelected the whole dimension is scanned.
		body.remove("onlySelected");
		JsonObject all = a.jobOk(alice, FILTER_RUN, body);
		assertEquals(List.of(3, 4, 5, 32, 33, 34), matchedXs(alice, all));
	}

	@Test
	void aPreviousResultCanNarrowTheNextRunWithoutBeingSentBack() throws Exception {
		JsonObject first = a.runFilter(alice, "xPos >= 2 AND xPos <= 33");
		assertEquals(List.of(2, 3, 4, 5, 32, 33), matchedXs(alice, first));

		JsonObject body = runBody("InhabitedTime >= 1003");
		body.addProperty("filterResultId", first.get("resultId").getAsString());
		body.addProperty("onlySelected", true);
		JsonObject second = a.jobOk(alice, FILTER_RUN, body);
		// Markers: x 3, 4, 5 have 1003..1005, x 32 and 33 have 2000 and 2001.
		assertEquals(List.of(3, 4, 5, 32, 33), matchedXs(alice, second));
		assertEquals(6, second.get("chunksScanned").getAsLong());

		body.addProperty("filterResultId", second.get("resultId").getAsString());
		body.addProperty("text", "xPos <= 4 AND Selection = current");
		JsonObject third = a.jobOk(alice, FILTER_RUN, body);
		assertEquals(List.of(3, 4), matchedXs(alice, third));
		// xPos <= 4 excludes region 1.0 by its prefilter, so only the three chunks of region 0.0 are evaluated.
		assertEquals(3, third.get("chunksScanned").getAsLong());
	}

	@Test
	void anUnknownOrForeignResultIdCannotNarrowARun() {
		JsonObject first = a.runFilter(alice, "xPos >= 2");
		String id = first.get("resultId").getAsString();
		for (String bad : new String[] {"0".repeat(32), "nope", "", id.toUpperCase(java.util.Locale.ROOT), id + "0"}) {
			JsonObject body = runBody("xPos >= 3");
			body.addProperty("filterResultId", bad);
			Result r = a.h.post(alice, FILTER_RUN, body.toString());
			assertEquals(400, r.status(), bad);
			assertEquals("bad_selection", r.error());
		}
		JsonObject foreign = runBody("xPos >= 3");
		foreign.addProperty("filterResultId", id);
		Result r = a.h.post(bob, FILTER_RUN, foreign.toString());
		assertEquals(400, r.status());
		assertEquals("bad_selection", r.error());
	}

	@Test
	void unreadableChunksAreCountedAndNeverMatched() throws Exception {
		// r.2.0 holds random bytes that do not decode as chunks.
		RegionFiles.write(a.dimDir.resolve("region"), 2, 0, 0, 1, 2);
		JsonObject result = a.runFilter(alice, "InhabitedTime >= 0");
		assertEquals(9, result.get("chunksMatched").getAsLong());
		assertEquals(3, result.get("chunksUnreadable").getAsLong());
		assertTrue(result.getAsJsonArray("problems").size() >= 1);
		assertTrue(result.getAsJsonArray("problems").get(0).getAsString().startsWith("r.2.0: "));
		assertEquals(ALL_XS, matchedXs(alice, result));
	}

	@Test
	void anUnreadableRegionFileIsReportedWithoutFailingTheJob() throws Exception {
		Files.write(a.dimDir.resolve("region").resolve("r.3.0.mca"), new byte[10_000]);
		JsonObject result = a.runFilter(alice, "xPos >= 0");
		assertEquals(9, result.get("chunksMatched").getAsLong());
	}

	@Test
	void theScanIsAReadOnlyOperation() {
		Map<String, byte[]> before = RegionFiles.snapshot(a.w.root);
		a.runFilter(alice, "xPos >= 3");
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.w.root));
		assertTrue(a.h.bridge.writes.isEmpty());
	}

	// ------------------------------------------------------------------ player filters

	@Test
	void theServerBridgeDefaultsHaveNoPlayerPoints() {
		de.mcaseserver.web.ServerBridge bare = new de.mcaseserver.web.ServerBridge() {
			@Override
			public de.mcaseserver.web.auth.OpSnapshot ops() {
				return de.mcaseserver.web.auth.OpSnapshot.EMPTY;
			}

			@Override
			public boolean onlineMode() {
				return true;
			}

			@Override
			public boolean notifyPlayer(java.util.UUID player, String message) {
				return false;
			}

			@Override
			public List<de.mcaseserver.web.world.DimensionInfo> dimensions() {
				return List.of();
			}

			@Override
			public double averageTickMillis() {
				return 0;
			}

			@Override
			public void runWorldWrite(de.mcaseserver.web.ops.WorldWrite write) {
			}
		};
		assertTrue(bare.playerLocations().isEmpty());
		assertTrue(bare.playerSpawns().isEmpty());
	}

	@Test
	void playerFiltersSeeNobodyWithoutPlayerPoints() throws Exception {
		assertTrue(a.h.bridge.playerLocations().isEmpty());
		assertTrue(a.h.bridge.playerSpawns().isEmpty());
		assertEquals(0, a.runFilter(alice, "PlayerLocation contains \"minecraft:the_nether\"").get("chunksMatched").getAsLong());
		assertEquals(0, a.runFilter(alice, "PlayerSpawn contains \"minecraft:the_nether\"").get("chunksMatched").getAsLong());
		JsonObject inverse = a.runFilter(alice, "PlayerLocation !contains \"minecraft:the_nether\"");
		assertEquals(9, inverse.get("chunksMatched").getAsLong());
	}

	@Test
	void playerLocationAndSpawnFiltersUseThePointsOfTheBridge() throws Exception {
		a.h.bridge.locations = List.of(new de.mcaseserver.core.filter.FilterContext.PlayerPoint(DIM, 4, 0),
				new de.mcaseserver.core.filter.FilterContext.PlayerPoint("minecraft:overworld", 5, 0));
		a.h.bridge.spawns = List.of(new de.mcaseserver.core.filter.FilterContext.PlayerPoint(DIM, 33, 0));

		assertEquals(List.of(4), matchedXs(alice, a.runFilter(alice, "PlayerLocation contains \"minecraft:the_nether\"")));
		assertEquals(List.of(5), matchedXs(alice, a.runFilter(alice, "PlayerLocation contains \"minecraft:overworld\"", DIM, null)));
		assertEquals(List.of(33), matchedXs(alice, a.runFilter(alice, "PlayerSpawn contains \"minecraft:the_nether\"")));
		assertEquals(List.of(0, 1, 2, 3, 5, 32, 33, 34),
				matchedXs(alice, a.runFilter(alice, "PlayerLocation !contains \"minecraft:the_nether\"")));
		assertEquals(List.of(4, 33), matchedXs(alice, a.runFilter(alice,
				"PlayerLocation contains \"minecraft:the_nether\" OR PlayerSpawn contains \"minecraft:the_nether\"")));
	}

	// ------------------------------------------------------------------ result store

	@Test
	void anotherAccountCannotFetchAResult() throws Exception {
		String id = a.runFilter(alice, "xPos >= 3").get("resultId").getAsString();
		assertEquals(200, a.h.getQ(alice, FILTER_RESULT + "?id=" + id).status());
		Result foreign = a.h.getQ(bob, FILTER_RESULT + "?id=" + id);
		assertEquals(404, foreign.status());
		assertEquals("not_found", foreign.error());
		// A second session of the same account sees it (results belong to the account, not the session).
		Sess aliceElsewhere = a.h.tokenSession(ALICE);
		assertEquals(200, a.h.getQ(aliceElsewhere, FILTER_RESULT + "?id=" + id).status());
	}

	@Test
	void malformedOrUnknownResultIdsAreNotFound() {
		for (String query : new String[] {"", "?id=", "?id=zzz", "?id=" + "0".repeat(32), "?id=" + "0".repeat(31),
				"?id=" + "0".repeat(33), "?id=../etc", "?id=" + "A".repeat(32)}) {
			Result r = a.h.getQ(alice, FILTER_RESULT + query);
			assertEquals(404, r.status(), query);
			assertEquals("not_found", r.error());
		}
	}

	@Test
	void aResultExpiresAfterThirtyMinutes() throws Exception {
		String id = a.runFilter(alice, "xPos >= 3").get("resultId").getAsString();
		a.h.clock.advance(Duration.ofMinutes(29));
		assertEquals(200, a.h.getQ(alice, FILTER_RESULT + "?id=" + id).status(), "still there after 29 minutes");

		a.h.clock.advance(Duration.ofMinutes(2));
		// The session idled out meanwhile; the result belongs to the account, so a fresh session asks again.
		Sess fresh = a.h.tokenSession(ALICE);
		Result expired = a.h.getQ(fresh, FILTER_RESULT + "?id=" + id);
		assertEquals(404, expired.status());
		assertEquals("not_found", expired.error());

		JsonObject body = runBody("xPos >= 3");
		body.addProperty("filterResultId", id);
		assertEquals("bad_selection", a.h.post(fresh, FILTER_RUN, body.toString()).error());
	}

	@Test
	void onlyTheEightNewestResultsAreKept() {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 9; i++) {
			ids.add(a.runFilter(alice, "xPos >= " + i).get("resultId").getAsString());
		}
		assertEquals(9, ids.stream().distinct().count());
		assertEquals(404, a.h.getQ(alice, FILTER_RESULT + "?id=" + ids.get(0)).status(), "the oldest was evicted");
		for (int i = 1; i < 9; i++) {
			assertEquals(200, a.h.getQ(alice, FILTER_RESULT + "?id=" + ids.get(i)).status(), "result " + i);
		}
	}

	@Test
	void theResultLimitIsPerAccount() {
		// 8 results per account are expected; FilterApi.store evicts across all accounts (8 in total).
		String aliceId = a.runFilter(alice, "xPos >= 3").get("resultId").getAsString();
		for (int i = 0; i < 8; i++) {
			a.runFilter(bob, "xPos >= " + i);
		}
		assertEquals(200, a.h.getQ(alice, FILTER_RESULT + "?id=" + aliceId).status(),
				"Bob's results must not evict Alice's");
	}

	@Test
	void expiredResultsAreDroppedWhenANewOneIsStored() {
		String old = a.runFilter(alice, "xPos >= 3").get("resultId").getAsString();
		a.h.clock.advance(Duration.ofMinutes(31));
		a.runFilter(a.h.tokenSession(ALICE), "xPos >= 4");
		assertNotNull(old);
		assertEquals(404, a.h.getQ(a.h.tokenSession(ALICE), FILTER_RESULT + "?id=" + old).status());
	}

	// ------------------------------------------------------------------ write gate and load

	@Test
	void aScanPausesWhileAWriteChangesTheDimension() throws Exception {
		a.gate.beginWrite(DIM, Duration.ofSeconds(1));
		boolean writing = true;
		try {
			Result r = a.h.post(alice, FILTER_RUN, runBody("xPos >= 3").toString());
			assertEquals(202, r.status());
			String jobId = r.json().get("id").getAsString();
			Thread.sleep(1500);
			JobManager.Snapshot waiting = a.w.jobs.get(jobId);
			assertNull(waiting.finished(), "the scan must wait while the dimension is written: " + waiting);

			// Whatever happens to the files during the write must not be seen by the scan: swap in a different file.
			Path file = a.region(0, 0);
			byte[] original = Files.readAllBytes(file);
			ChunkRegions.write(a.dimDir, 0, 0, ChunkRegions.DV_26_3, 5000, 20, 21);
			Thread.sleep(700);
			assertNull(a.w.jobs.get(jobId).finished());
			a.gate.endWrite();
			writing = false;

			JsonObject job = a.awaitJob(jobId);
			assertEquals("succeeded", job.get("state").getAsString(), job.toString());
			JsonObject result = job.getAsJsonObject("result");
			// The scan saw the files as they were after the write: chunks 20 and 21 of r.0.0.
			assertEquals(List.of(20, 21), matchedXs(alice, result.deepCopy()).stream().filter(x -> x < 32).toList());
			assertNotEquals(original.length, Files.size(file));
		} finally {
			if (writing) {
				a.gate.endWrite();
			}
		}
	}

	@Test
	void aScanOfAnotherDimensionIsNotHeldUpByAWrite() throws Exception {
		ChunkRegions.write(a.otherDir, 0, 0, ChunkRegions.DV_26_3, 7000, 0, 1);
		a.gate.beginWrite(DIM, Duration.ofSeconds(1));
		try {
			JsonObject result = a.runFilter(alice, "xPos >= 0", ApiHarness.OTHER, null);
			assertEquals(2, result.get("chunksMatched").getAsLong());
		} finally {
			a.gate.endWrite();
		}
	}

	@Test
	void aScanUnderServerLoadWaitsAndCanBeCancelled() throws Exception {
		a.h.bridge.tickMillis = 500.0;
		try {
			Result r = a.h.post(alice, FILTER_RUN, runBody("xPos >= 3").toString());
			assertEquals(202, r.status());
			String jobId = r.json().get("id").getAsString();
			long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
			while (!a.w.jobs.get(jobId).message().contains("paused") && System.nanoTime() < deadline) {
				Thread.sleep(20);
			}
			JobManager.Snapshot waiting = a.w.jobs.get(jobId);
			assertNull(waiting.finished(), waiting.toString());
			assertTrue(waiting.message().contains("paused"), waiting.message());
			assertTrue(a.w.jobs.cancel(jobId));
			JsonObject job = a.awaitJob(jobId);
			assertEquals("cancelled", job.get("state").getAsString(), job.toString());
		} finally {
			a.h.bridge.tickMillis = 1.0;
		}
	}

	@Test
	void theSessionOwnerIsRecordedOnTheJob() {
		Result r = a.h.post(alice, FILTER_RUN, runBody("xPos >= 3").toString());
		assertEquals(202, r.status());
		assertEquals("filter", r.json().get("type").getAsString());
		assertEquals("Alice", r.json().get("owner").getAsString());
		assertEquals(ALICE, a.w.jobs.get(r.json().get("id").getAsString()).owner());
		a.awaitJob(r.json().get("id").getAsString());
	}
}
