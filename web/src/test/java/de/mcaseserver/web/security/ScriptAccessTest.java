package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.FILTER_RESULT;
import static de.mcaseserver.web.security.ApiHarness.FILTER_RUN;
import static de.mcaseserver.web.security.ApiHarness.FILTER_VALIDATE;
import static de.mcaseserver.web.security.ApiHarness.PLAN;
import static de.mcaseserver.web.security.ApiHarness.chunks;
import static de.mcaseserver.web.security.ApiHarness.planBody;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.BOB_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.api.ScriptAccess;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.security.SecurityHarness.Event;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.ChunkRegions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Groovy scripts in filters and change fields: off by configuration, then only after a password confirmation (step-up)
 * of the session; every use is audited with the SHA-256 of the text and a copy of the text is archived.
 *
 * <p>Nether: r.0.0 chunks x 0..5 and r.1.0 chunks x 32..34, all at z = 0.
 */
@Timeout(180)
class ScriptAccessTest {
	private static final int DV = ChunkRegions.DV_26_3;
	private static final String STEP_UP = "/api/auth/step-up";
	private static final String CUSTOM_FILTER = "Custom = \"chunkX >= 3 && chunkX <= 4\"";

	@TempDir
	Path dir;
	ApiHarness a;
	Path archive;

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, 1L << 30);
		archive = dir.resolve("scripts");
		ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1, 2, 3, 4, 5);
		ChunkRegions.write(a.dimDir, 1, 0, DV, 2000, 0, 1, 2);
	}

	@AfterEach
	void tearDown() {
		a.close();
	}

	private ScriptAccess enable() {
		ScriptAccess access = new ScriptAccess(true, a.h.clock, archive, a.h.events);
		a.filter.useScripts(access);
		a.ops.useScripts(access);
		return access;
	}

	private void stepUp(Sess session, String password) {
		Result r = a.h.post(session, STEP_UP, json("password", password));
		assertEquals(200, r.status(), r.toString());
	}

	private static JsonObject filterBody(String text) {
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("text", text);
		return body;
	}

	private static JsonObject changeBody(String fields, Selection selection) {
		JsonObject body = planBody("change", DIM, selection);
		body.addProperty("fields", fields);
		return body;
	}

	private Result validate(Sess session, String text) {
		return a.h.post(session, FILTER_VALIDATE, json("text", text));
	}

	private List<Integer> matchedXs(Sess session, JsonObject result) throws SelectionCodec.InvalidSelection {
		Result r = a.h.getQ(session, FILTER_RESULT + "?id=" + result.get("resultId").getAsString());
		assertEquals(200, r.status(), r.toString());
		return ApiHarness.xsOf(SelectionCodec.decode(Base64.getDecoder().decode(r.json().get("selection").getAsString())));
	}

	private static String sha256(String text) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
	}

	private List<String> archived() throws IOException {
		if (!Files.isDirectory(archive)) {
			return List.of();
		}
		try (Stream<Path> files = Files.list(archive)) {
			return files.map(p -> p.getFileName().toString()).sorted().toList();
		}
	}

	// ------------------------------------------------------------------ scripts off

	@Test
	void withScriptsOffAFilterIsRefusedWith400AndNothingIsAuditedOrArchived() throws Exception {
		for (String text : new String[] {"Custom = true", CUSTOM_FILTER, "xPos = 1 AND Script = \"def filter(c) { true }\""}) {
			Result r = a.h.post(a.alice, FILTER_RUN, filterBody(text).toString());
			assertEquals(400, r.status(), text);
			assertEquals("scripts_disabled", r.error(), text);
		}
		assertEquals(0, a.w.jobs.list().size());
		assertTrue(a.h.events.ofType("script.used").isEmpty());
		assertEquals(List.of(), archived());
	}

	@Test
	void withScriptsOffTheStepUpDoesNotHelpAndValidateReportsTheCode() {
		stepUp(a.alice, ALICE_PASSWORD);
		Result run = a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString());
		assertEquals(400, run.status());
		assertEquals("scripts_disabled", run.error());

		Result v = validate(a.alice, CUSTOM_FILTER);
		assertEquals(200, v.status());
		assertFalse(v.json().get("ok").getAsBoolean());
		assertEquals("scripts_disabled", v.json().get("code").getAsString());
	}

	@Test
	void anExplicitlyDisabledGateBehavesLikeTheDefault() {
		ScriptAccess off = new ScriptAccess(false, a.h.clock, archive, a.h.events);
		a.filter.useScripts(off);
		a.ops.useScripts(off);
		stepUp(a.alice, ALICE_PASSWORD);
		assertEquals("scripts_disabled", a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString()).error());
		Result change = a.h.post(a.alice, PLAN, changeBody("Custom = \"true\"", chunks(0, 0)).toString());
		assertEquals(400, change.status());
		assertEquals("scripts_disabled", change.error());

		ScriptAccess factoryOff = ScriptAccess.off();
		a.filter.useScripts(factoryOff);
		assertEquals("scripts_disabled", a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString()).error());
	}

	@Test
	void withScriptsOffPlainFiltersAndFieldsStillWork() throws Exception {
		JsonObject result = a.runFilter(a.alice, "xPos >= 3 AND xPos <= 4");
		assertEquals(List.of(3, 4), matchedXs(a.alice, result));
		assertEquals(200, validate(a.alice, "xPos = 1").status());
		assertNull(validate(a.alice, "xPos = 1").json().get("code"));
		assertFalse(a.plan(a.alice, changeBody("InhabitedTime = 5", chunks(0, 0))).get("planId").getAsString().isEmpty());
	}

	// ------------------------------------------------------------------ scripts on, no step-up

	@Test
	void scriptsOnWithoutStepUpAFilterIsRefusedWith403() {
		enable();
		Result r = a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString());
		assertEquals(403, r.status(), r.toString());
		assertEquals("scripts_require_step_up", r.error());
		assertEquals(0, a.w.jobs.list().size());
		assertTrue(a.h.events.ofType("script.used").isEmpty());
	}

	@Test
	void scriptsOnWithoutStepUpValidateReportsTheStepUpCode() {
		enable();
		Result v = validate(a.alice, CUSTOM_FILTER);
		assertEquals(200, v.status());
		assertFalse(v.json().get("ok").getAsBoolean());
		assertEquals("scripts_require_step_up", v.json().get("code").getAsString());
		assertEquals(0, v.json().get("position").getAsInt());
	}

	@Test
	void scriptsOnWithoutStepUpAChangeWithScriptFieldsIsRefusedWith403() {
		enable();
		for (String fields : new String[] {"Custom = \"true\"", "InhabitedTime = 1, Script = \"def apply(c) {}\""}) {
			Result r = a.h.post(a.alice, PLAN, changeBody(fields, chunks(0, 0)).toString());
			assertEquals(403, r.status(), fields);
			assertEquals("scripts_require_step_up", r.error(), fields);
		}
		assertEquals(0, a.w.jobs.list().size());
		assertTrue(a.h.events.ofType("ops.plan").isEmpty());
		assertTrue(a.h.events.ofType("script.used").isEmpty());
	}

	@Test
	void theStepUpBelongsToTheSessionNotToTheServer() {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		Result bob = a.h.post(a.bob, FILTER_RUN, filterBody(CUSTOM_FILTER).toString());
		assertEquals(403, bob.status(), "Bob did not confirm his password");
		assertEquals("scripts_require_step_up", bob.error());
		assertEquals(202, a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString()).status());
	}

	@Test
	void aFailedStepUpDoesNotUnlockScripts() {
		enable();
		Result failed = a.h.post(a.alice, STEP_UP, json("password", "definitely-the-wrong-password"));
		assertEquals(403, failed.status());
		assertEquals("scripts_require_step_up", a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString()).error());
	}

	@Test
	void plainFiltersNeedNoStepUpEvenWithScriptsOn() throws Exception {
		enable();
		JsonObject result = a.runFilter(a.alice, "xPos >= 3 AND xPos <= 4");
		assertEquals(List.of(3, 4), matchedXs(a.alice, result));
		assertTrue(a.h.events.ofType("script.used").isEmpty(), "no script, no script audit");
	}

	// ------------------------------------------------------------------ scripts on, after step-up

	@Test
	void afterStepUpACustomFilterRunsAndSelectsTheMatchingChunks() throws Exception {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		Result validated = validate(a.alice, CUSTOM_FILTER);
		assertTrue(validated.json().get("ok").getAsBoolean(), validated.toString());
		assertTrue(validated.json().get("canonical").getAsString().startsWith("Custom = "));

		JsonObject result = a.runFilter(a.alice, CUSTOM_FILTER);
		assertEquals(2, result.get("chunksMatched").getAsLong());
		assertEquals(9, result.get("chunksScanned").getAsLong());
		assertEquals(List.of(3, 4), matchedXs(a.alice, result));
	}

	@Test
	void aCustomFilterCombinesWithPlainFilters() throws Exception {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		JsonObject result = a.runFilter(a.alice, "xPos >= 4 AND Custom = \"chunkX <= 5\"");
		assertEquals(List.of(4, 5), matchedXs(a.alice, result));
	}

	@Test
	void everyScriptFilterRunIsAuditedWithItsHashAndTheTextIsArchived() throws Exception {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		a.runFilter(a.alice, CUSTOM_FILTER);
		a.runFilter(a.alice, CUSTOM_FILTER);
		String other = "Custom = \"chunkX == 0\"";
		a.runFilter(a.alice, other);

		List<Event> used = a.h.events.ofType("script.used");
		assertEquals(3, used.size(), used.toString());
		Event first = used.get(0);
		assertEquals("filter", first.details().get("kind"));
		assertEquals(sha256(CUSTOM_FILTER), first.details().get("sha256"));
		assertEquals(Integer.toString(CUSTOM_FILTER.length()), first.details().get("length"));
		assertEquals("Alice", first.name());
		assertEquals(SecurityHarness.ALICE, first.account());
		assertNotEquals(null, first.sessionTag());
		assertEquals(sha256(CUSTOM_FILTER), used.get(1).details().get("sha256"));
		assertEquals(sha256(other), used.get(2).details().get("sha256"));

		assertEquals(List.of(sha256(CUSTOM_FILTER) + ".txt", sha256(other) + ".txt").stream().sorted().toList(), archived());
		assertEquals(CUSTOM_FILTER,
				Files.readString(archive.resolve(sha256(CUSTOM_FILTER) + ".txt"), StandardCharsets.UTF_8));
		assertEquals(other, Files.readString(archive.resolve(sha256(other) + ".txt"), StandardCharsets.UTF_8));
	}

	@Test
	void theScriptTextNeverAppearsInTheAuditEvent() {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		a.runFilter(a.alice, CUSTOM_FILTER);
		for (Event event : a.h.events.ofType("script.used")) {
			for (String s : event.strings()) {
				assertFalse(s != null && s.contains("chunkX"), "the audit line carries the hash only: " + s);
			}
		}
	}

	@Test
	void validatingAScriptDoesNotCountAsUsingIt() {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		assertTrue(validate(a.alice, CUSTOM_FILTER).json().get("ok").getAsBoolean());
		assertTrue(a.h.events.ofType("script.used").isEmpty());
		assertEquals(0, a.w.jobs.list().size());
	}

	@Test
	void aScriptWithACompileErrorIsRefusedAsBadFilterAndIsNotAudited() {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		Result r = a.h.post(a.alice, FILTER_RUN, filterBody("Custom = \"1 +* 2\"").toString());
		assertEquals(400, r.status());
		assertEquals("bad_filter", r.error());
		assertTrue(a.h.events.ofType("script.used").isEmpty());
		assertEquals(List.of(), archivedQuietly());

		Result v = validate(a.alice, "Custom = \"1 +* 2\"");
		assertFalse(v.json().get("ok").getAsBoolean());
		assertTrue(v.json().get("message").getAsString().contains("invalid Custom script"), v.toString());
		assertNull(v.json().get("code"), "a compile error is not a refused script");
	}

	private List<String> archivedQuietly() {
		try {
			return archived();
		} catch (IOException e) {
			throw new AssertionError(e);
		}
	}

	@Test
	void theLongerTextLimitAppliesOnlyWithScripts() throws Exception {
		String padded = "Custom = \"" + "true" + " ".repeat(20_000) + "\"";
		// Scripts off: 16 KiB for filters.
		Result off = a.h.post(a.alice, FILTER_RUN, filterBody(padded).toString());
		assertEquals(400, off.status());

		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		JsonObject result = a.runFilter(a.alice, padded);
		assertEquals(9, result.get("chunksMatched").getAsLong());

		String tooLong = "Custom = \"" + "true" + " ".repeat(256 * 1024) + "\"";
		Result refused = a.h.post(a.alice, FILTER_RUN, filterBody(tooLong).toString());
		assertEquals(400, refused.status());
		assertEquals("bad_filter_request", refused.error(), "above 256 KiB the request is not even read");
	}

	@Test
	void anArchivedTextIsNotRewrittenAndAMissingArchiveFolderIsHandled() throws Exception {
		ScriptAccess access = new ScriptAccess(true, a.h.clock, null, a.h.events);
		a.filter.useScripts(access);
		stepUp(a.alice, ALICE_PASSWORD);
		JsonObject result = a.runFilter(a.alice, CUSTOM_FILTER);
		assertEquals(2, result.get("chunksMatched").getAsLong());
		List<Event> used = a.h.events.ofType("script.used");
		assertEquals(1, used.size(), "without an archive folder the use is still audited");
		assertEquals(sha256(CUSTOM_FILTER), used.get(0).details().get("sha256"));
		assertFalse(Files.exists(archive));
	}

	// ------------------------------------------------------------------ step-up window

	@Test
	void theStepUpExpiresAfterItsWindowAndScriptsAreRefusedAgain() {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		assertEquals(202, a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString()).status());

		a.h.clock.advance(Duration.ofMinutes(2).minusSeconds(1));
		assertEquals(202, a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString()).status(),
				"still inside the window");

		a.h.clock.advance(Duration.ofSeconds(1));
		Result expired = a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString());
		assertEquals(403, expired.status(), "the window of two minutes has ended");
		assertEquals("scripts_require_step_up", expired.error());
		assertEquals("scripts_require_step_up", validate(a.alice, CUSTOM_FILTER).json().get("code").getAsString());
		Result change = a.h.post(a.alice, PLAN, changeBody("Custom = \"true\"", chunks(0, 0)).toString());
		assertEquals("scripts_require_step_up", change.error());

		stepUp(a.alice, ALICE_PASSWORD);
		assertEquals(202, a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString()).status(),
				"a new confirmation opens a new window");
	}

	@Test
	void anotherSessionOfTheSameAccountIsNotSteppedUp() {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		Sess second = a.h.loginOk("Alice", ALICE_PASSWORD);
		Result r = a.h.post(second, FILTER_RUN, filterBody(CUSTOM_FILTER).toString());
		assertEquals(403, r.status());
		assertEquals("scripts_require_step_up", r.error());
	}

	@Test
	void aSteppedUpBobCannotUseAlicesStepUpAndViceVersa() {
		enable();
		stepUp(a.bob, BOB_PASSWORD);
		assertEquals(202, a.h.post(a.bob, FILTER_RUN, filterBody(CUSTOM_FILTER).toString()).status());
		assertEquals(403, a.h.post(a.alice, FILTER_RUN, filterBody(CUSTOM_FILTER).toString()).status());
		Event used = a.h.events.ofType("script.used").get(0);
		assertEquals("Bob", used.name());
		assertEquals(SecurityHarness.BOB, used.account());
	}

	// ------------------------------------------------------------------ change fields

	@Test
	void afterStepUpACustomChangeFieldPlansRunsAndIsAudited() throws Exception {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		String fields = "Custom = \"region.putLong('InhabitedTime', 4242L)\"";
		JsonObject plan = a.plan(a.alice, changeBody(fields, chunks(0, 0, 1)));
		assertFalse(plan.get("planId").getAsString().isEmpty(), plan.toString());
		assertEquals(2, plan.get("chunks").getAsLong());

		List<Event> used = a.h.events.ofType("script.used");
		assertEquals(1, used.size());
		assertEquals("fields", used.get(0).details().get("kind"));
		assertEquals(sha256(fields), used.get(0).details().get("sha256"));
		assertEquals(fields, Files.readString(archive.resolve(sha256(fields) + ".txt"), StandardCharsets.UTF_8));
		Event planned = a.h.events.ofType("ops.plan").get(0);
		assertEquals("true", planned.details().get("scripts"));

		JsonObject job = a.execute(plan.get("planId").getAsString());
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		assertEquals(4242L, ChunkRegions.read(a.region(0, 0), 0).getLong("InhabitedTime", -1));
		assertEquals(4242L, ChunkRegions.read(a.region(0, 0), 1).getLong("InhabitedTime", -1));
		assertNotEquals(4242L, ChunkRegions.read(a.region(0, 0), 2).getLong("InhabitedTime", -1));
	}

	@Test
	void plainChangeFieldsAreNotAuditedAsScripts() {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		JsonObject plan = a.plan(a.alice, changeBody("InhabitedTime = 5", chunks(0, 0)));
		assertFalse(plan.get("planId").getAsString().isEmpty());
		assertTrue(a.h.events.ofType("script.used").isEmpty());
		assertNull(a.h.events.ofType("ops.plan").get(0).details().get("scripts"));
	}

	@Test
	void aChangeTextAboveTheSixtyFourKiBLimitNeedsScripts() {
		// Two scripts of 40 000 characters each (one script may have 64 KiB): the whole text is above 64 KiB.
		String padded = "Custom = \"region.putLong('InhabitedTime', 9L)" + " ".repeat(40_000) + "\", Custom = \"false" + " ".repeat(40_000) + "\"";
		Result off = a.h.post(a.alice, PLAN, changeBody(padded, chunks(0, 0)).toString());
		assertEquals(400, off.status());
		assertEquals("bad_fields", off.error(), "the length is checked before the fields are read");

		enable();
		Result unconfirmed = a.h.post(a.alice, PLAN, changeBody(padded, chunks(0, 0)).toString());
		assertEquals("bad_fields", unconfirmed.error(), "a long text is a length error until the step-up opens scripts");
		stepUp(a.alice, ALICE_PASSWORD);
		JsonObject plan = a.plan(a.alice, changeBody(padded, chunks(0, 0)));
		assertFalse(plan.get("planId").getAsString().isEmpty());
	}

	@Test
	void aScriptChangeWithACompileErrorIsBadFields() {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		Result r = a.h.post(a.alice, PLAN, changeBody("Custom = \"1 +* 2\"", chunks(0, 0)).toString());
		assertEquals(400, r.status());
		assertEquals("bad_fields", r.error());
		assertTrue(a.h.events.ofType("script.used").isEmpty());
	}

	// ------------------------------------------------------------------ the selection of a script filter result

	@Test
	void theResultOfAScriptFilterCanBeUsedAsTheSelectionOfAnotherOperation() throws Exception {
		enable();
		stepUp(a.alice, ALICE_PASSWORD);
		JsonObject result = a.runFilter(a.alice, CUSTOM_FILTER);
		JsonObject body = planBody("delete", DIM);
		body.addProperty("filterResultId", result.get("resultId").getAsString());
		JsonObject plan = a.plan(a.alice, body);
		assertEquals(2, plan.get("chunks").getAsLong());
	}
}
