package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import de.mcaseserver.core.McaseCore;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.WorldFixtures;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The world endpoints behind the full policy stack: sessions, CSRF, strict parameters, caching and jobs. */
@Timeout(120)
class WorldApiSecurityTest {
	private static final String D = "dim=minecraft:overworld";
	private static final String TILE = "/api/tile?" + D + "&x=-1&z=-1&scale=8";

	@TempDir
	Path dir;
	WorldApiHarness w;
	SecurityHarness h;
	Sess alice;

	@BeforeEach
	void setUp() throws IOException {
		w = new WorldApiHarness(dir);
		h = w.h;
		alice = h.tokenSession(ALICE);
	}

	@AfterEach
	void tearDown() {
		w.close();
	}

	private Result get(String path) {
		return h.getQ(alice, path);
	}

	private JsonObject findJob(String id) {
		JsonArray jobs = get("/api/jobs").json().getAsJsonArray("jobs");
		for (JsonElement job : jobs) {
			if (job.getAsJsonObject().get("id").getAsString().equals(id)) {
				return job.getAsJsonObject();
			}
		}
		return null;
	}

	private JsonObject awaitJob(String id, String state) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		while (System.nanoTime() < deadline) {
			JsonObject job = findJob(id);
			if (job != null && job.get("state").getAsString().equals(state)) {
				return job;
			}
			Thread.sleep(10);
		}
		throw new AssertionError("job " + id + " never reached " + state + ": " + findJob(id));
	}

	private String submit(String body) {
		Result r = h.post(alice, "/api/jobs", body);
		assertEquals(202, r.status(), r.toString());
		return r.json().get("id").getAsString();
	}

	// ------------------------------------------------------------------ authentication, CSRF, policy

	private static final List<String> GETS = List.of("/api/world", "/api/regions?" + D, TILE,
			"/api/overview?" + D + "&gx=-1&gz=0", "/api/jobs");

	@Test
	void everyWorldRouteRequiresASession() {
		for (String path : GETS) {
			Result none = h.send(SecurityHarness.withQuery(remote("GET", SecurityHarness.pathOf(path)), path));
			assertEquals(401, none.status(), path);
			assertEquals("unauthenticated", none.error(), path);
			assertNotNull(none.setCookie(), "a dead cookie is cleared: " + path);
			Result bogus = h.send(SecurityHarness.withQuery(remote("GET", SecurityHarness.pathOf(path)).cookie(alice.cookieName() + "=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"), path));
			assertEquals(401, bogus.status(), path);
		}
		for (String path : List.of("/api/jobs", "/api/jobs/cancel")) {
			Result post = h.send(remote("POST", path).body("{\"type\":\"stats\",\"dimension\":\"" + WorldApiHarness.OVERWORLD
					+ "\",\"id\":\"x\"}"));
			assertEquals(401, post.status(), path);
		}
		assertEquals(0, w.jobs.list().size(), "an unauthenticated submit must not create a job");
	}

	@Test
	void worldRoutesAnswerWithASessionAndSecurityHeaders() {
		for (String path : GETS) {
			Result r = get(path);
			assertTrue(r.status() == 200 || r.status() == 204, path + " -> " + r.status());
			assertEquals("nosniff", r.header("X-Content-Type-Options"), path);
			assertEquals(SecurityHarness.CSP, r.header("Content-Security-Policy"), path);
		}
	}

	@Test
	void postsNeedTheCsrfTokenOfTheSession() {
		String body = json("type", "stats", "dimension", WorldApiHarness.OVERWORLD);
		String cookie = alice.cookieName() + "=" + alice.rawId();
		Result missing = h.send(remote("POST", "/api/jobs").cookie(cookie).body(body));
		assertEquals(403, missing.status());
		assertEquals("csrf_rejected", missing.error());
		Result wrong = h.send(remote("POST", "/api/jobs").cookie(cookie).header("x-csrf-token", "0".repeat(alice.csrf().length()))
				.body(body));
		assertEquals(403, wrong.status());
		Result empty = h.send(remote("POST", "/api/jobs").cookie(cookie).header("x-csrf-token", "").body(body));
		assertEquals(403, empty.status());
		Sess bob = h.tokenSession(BOB);
		Result foreign = h.send(remote("POST", "/api/jobs").cookie(cookie).header("x-csrf-token", bob.csrf()).body(body));
		assertEquals(403, foreign.status(), "the token of another session is not valid");
		Result cancel = h.send(remote("POST", "/api/jobs/cancel").cookie(cookie).body("{\"id\":\"x\"}"));
		assertEquals(403, cancel.status());
		assertEquals(0, w.jobs.list().size(), "nothing must have been submitted");
	}

	@Test
	void postsNeedJsonAndAnAllowedOrigin() {
		String body = json("type", "stats", "dimension", WorldApiHarness.OVERWORLD);
		Result text = h.send(h.authed(alice, "POST", "/api/jobs").set("content-type", "text/plain").body(body));
		assertEquals(415, text.status());
		Result foreign = h.send(h.authed(alice, "POST", "/api/jobs").set("origin", "https://evil.example").body(body));
		assertEquals(403, foreign.status());
		Result none = h.send(h.authed(alice, "POST", "/api/jobs").without("origin").body(body));
		assertEquals(403, none.status());
		assertEquals(0, w.jobs.list().size());
	}

	@Test
	void restrictedAndRevokedSessionsAreRefused() throws IOException {
		w.close();
		w = new WorldApiHarness(dir.resolve("totp"), new SecurityHarness.Config().requireTotp(true));
		h = w.h;
		Sess restricted = h.tokenSession(ALICE);
		for (String path : GETS) {
			assertEquals(403, h.getQ(restricted, path).status(), path);
		}
		assertEquals(403, h.post(restricted, "/api/jobs", json("type", "stats", "dimension", WorldApiHarness.OVERWORLD)).status());

		w.close();
		w = new WorldApiHarness(dir.resolve("revoked"));
		h = w.h;
		Sess session = h.tokenSession(ALICE);
		assertEquals(200, h.get(session, "/api/world").status());
		h.setOps();
		for (String path : GETS) {
			assertEquals(401, h.getQ(session, path).status(), "a de-opped account loses access: " + path);
		}
	}

	@Test
	void worldRoutesAcceptOnlyTheirOwnMethods() {
		assertEquals(405, h.send(h.authed(alice, "POST", "/api/world")).status());
		assertEquals(405, h.send(h.authed(alice, "POST", "/api/tile")).status());
		assertEquals(405, h.send(h.authed(alice, "POST", "/api/regions")).status());
		assertEquals(405, h.send(h.authed(alice, "GET", "/api/jobs/cancel")).status());
		assertEquals(404, get("/api/tile/").status());
		assertEquals(404, get("/api/world/x").status());
	}

	// ------------------------------------------------------------------ session idle timer

	@Test
	void pollingTheJobListDoesNotKeepTheSessionAlive() {
		for (int minute = 1; minute < 30; minute++) {
			h.clock.advance(Duration.ofMinutes(1));
			assertEquals(200, get("/api/jobs").status(), "minute " + minute);
		}
		h.clock.advance(Duration.ofMinutes(1));
		assertEquals(401, get("/api/jobs").status(), "30 idle minutes after the last real request: logged out");
		assertEquals(401, get("/api/world").status(), "the session is gone for every route");
	}

	@Test
	void ordinaryWorldRequestsExtendTheIdleTimer() {
		for (int minute = 1; minute <= 45; minute++) {
			h.clock.advance(Duration.ofMinutes(1));
			assertEquals(200, get("/api/world").status(), "minute " + minute);
		}
		h.clock.advance(Duration.ofMinutes(29));
		assertEquals(200, get("/api/world").status());
	}

	@Test
	void aRealRequestBetweenPollsResetsTheTimerButPollsDoNot() {
		for (int minute = 1; minute <= 20; minute++) {
			h.clock.advance(Duration.ofMinutes(1));
			assertEquals(200, get("/api/jobs").status());
		}
		assertEquals(200, get("/api/regions?" + D).status(), "an active request at minute 20");
		for (int minute = 21; minute <= 49; minute++) {
			h.clock.advance(Duration.ofMinutes(1));
			assertEquals(200, get("/api/jobs").status(), "minute " + minute);
		}
		h.clock.advance(Duration.ofMinutes(1));
		assertEquals(401, get("/api/jobs").status(), "30 minutes after the request at minute 20");
	}

	// ------------------------------------------------------------------ /api/world and /api/regions

	@Test
	void worldListsOnlyTheReportedDimensions() {
		JsonObject world = get("/api/world").json();
		Set<String> dims = new HashSet<>();
		world.getAsJsonArray("dimensions").forEach(e -> dims.add(e.getAsString()));
		assertEquals(Set.of(WorldApiHarness.OVERWORLD, WorldApiHarness.NETHER), dims);
		assertEquals(McaseCore.MAX_TESTED_DATA_VERSION, world.get("maxDataVersion").getAsInt());
		assertEquals(-64, world.get("minRenderHeight").getAsInt());
		assertEquals(319, world.get("maxRenderHeight").getAsInt());
	}

	@Test
	void regionsListsTheRegionFilesOfOneDimension() throws IOException {
		Result r = get("/api/regions?" + D);
		assertEquals(200, r.status());
		assertEquals(WorldApiHarness.OVERWORLD, r.json().get("dimension").getAsString());
		JsonArray rows = r.json().getAsJsonArray("regions");
		assertEquals(2, rows.size());
		Set<String> seen = new HashSet<>();
		for (JsonElement element : rows) {
			JsonArray row = element.getAsJsonArray();
			assertEquals(4, row.size());
			int x = row.get(0).getAsInt();
			int z = row.get(1).getAsInt();
			seen.add(x + "," + z);
			Path file = w.regionDir().resolve("r." + x + "." + z + ".mca");
			assertEquals(Files.size(file), row.get(2).getAsLong());
			assertEquals(Files.getLastModifiedTime(file).toMillis(), row.get(3).getAsLong());
		}
		assertEquals(Set.of("-1,0", "-1,-1"), seen);
		assertEquals(0, get("/api/regions?dim=minecraft:the_nether").json().getAsJsonArray("regions").size());
		assertFalse(r.bodyText().contains("mca"), "file names are not exposed");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "dim=", "dim=minecraft:the_end", "dim=MINECRAFT:OVERWORLD", "dim=minecraft:overworld&dim=minecraft:overworld",
			"dim=minecraft:overworld%00", "dim=%ZZ", "x=1"})
	void regionsRejectsMissingOrUnknownDimensions(String query) {
		Result r = get("/api/regions?" + query);
		assertEquals(400, r.status(), query);
		assertEquals("unknown_dimension", r.error());
	}

	// ------------------------------------------------------------------ /api/tile

	@Test
	void aTileIsAPngWithAnEtagAndPrivateCaching() {
		Result r = get(TILE);
		assertEquals(200, r.status());
		assertEquals("image/png", r.response.contentType());
		assertEquals("private, no-cache", r.header("Cache-Control"));
		assertTrue(r.header("ETag").matches("\"[0-9a-f]{24}\""), r.header("ETag"));
		assertTrue(WorldFixtures.isPng(r.response.body()));
		BufferedImage image = WorldFixtures.decodePng(r.response.body());
		assertEquals(64, image.getWidth());
		assertEquals(64, image.getHeight());
		assertEquals("nosniff", r.header("X-Content-Type-Options"));
		Result again = get(TILE);
		assertArrayEquals(r.response.body(), again.response.body());
		assertEquals(r.header("ETag"), again.header("ETag"));
	}

	@Test
	void aMatchingEtagGivesAnEmptyNotModified() {
		String etag = get(TILE).header("ETag");
		Result match = h.send(SecurityHarness.withQuery(h.authed(alice, "GET", SecurityHarness.pathOf(TILE)), TILE).header("if-none-match", etag));
		assertEquals(304, match.status());
		assertEquals(0, match.response.body().length);
		assertEquals(etag, match.header("ETag"));
		assertEquals("private, no-cache", match.header("Cache-Control"));
		Result other = h.send(SecurityHarness.withQuery(h.authed(alice, "GET", SecurityHarness.pathOf(TILE)), TILE).header("if-none-match", "\"0123456789abcdef01234567\""));
		assertEquals(200, other.status());
		Result star = h.send(SecurityHarness.withQuery(h.authed(alice, "GET", SecurityHarness.pathOf(TILE)), TILE).header("if-none-match", "*"));
		assertEquals(200, star.status(), "only exact validators produce 304");
		Result differentTile = h.send(SecurityHarness.withQuery(h.authed(alice, "GET", "/api/tile"), "/api/tile?" + D + "&x=-1&z=0&scale=8").header("if-none-match", etag));
		assertEquals(200, differentTile.status(), "an etag of another tile never matches");
	}

	@Test
	void theEtagChangesWhenTheRegionFileChanges() throws IOException {
		String before = get(TILE).header("ETag");
		Path file = w.regionDir().resolve("r.-1.-1.mca");
		byte[] changed = WorldFixtures.deflateRegion();
		Files.write(file, changed);
		Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 10_000));
		Result after = h.send(SecurityHarness.withQuery(h.authed(alice, "GET", SecurityHarness.pathOf(TILE)), TILE).header("if-none-match", before));
		assertEquals(200, after.status(), "the old validator no longer matches");
		assertNotEquals(before, after.header("ETag"));
	}

	@Test
	void aMissingRegionIsNoContent() {
		for (String query : List.of(D + "&x=5&z=5&scale=1", D + "&x=58594&z=-58594&scale=16",
				"dim=minecraft:the_nether&x=-1&z=0&scale=1")) {
			Result r = get("/api/tile?" + query);
			assertEquals(204, r.status(), query);
			assertEquals(0, r.response.body().length);
		}
	}

	@Test
	void validRenderOptionsAreAccepted() {
		String base = "/api/tile?" + D + "&x=-1&z=-1&scale=16";
		String defaultTag = get(base).header("ETag");
		assertEquals(defaultTag, get(base + "&shade=1&water=1&altitude=1&mode=default&height=319").header("ETag"),
				"explicit defaults equal the implicit ones");
		Set<String> tags = new HashSet<>();
		tags.add(defaultTag);
		for (String extra : List.of("&shade=0", "&water=0", "&altitude=0", "&mode=caves", "&mode=layer&height=64",
				"&height=-64", "&height=0", "&height=100")) {
			Result r = get(base + extra);
			assertEquals(200, r.status(), extra);
			tags.add(r.header("ETag"));
		}
		assertEquals(9, tags.size(), "every option combination is a different tile");
		for (int scale : new int[] {1, 2, 4, 8, 16}) {
			assertEquals(200, get("/api/tile?" + D + "&x=-1&z=-1&scale=" + scale).status());
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"x=-1&z=-1&scale=8",
			"dim=&x=-1&z=-1&scale=8",
			"dim=minecraft:the_end&x=-1&z=-1&scale=8",
			"dim=minecraft:overworld&z=-1&scale=8",
			"dim=minecraft:overworld&x=-1&scale=8",
			"dim=minecraft:overworld&x=-1&z=-1",
			"dim=minecraft:overworld&x=&z=-1&scale=8",
			"dim=minecraft:overworld&x=-1&z=-1&scale=",
			"dim=minecraft:overworld&x=-1&z=-1&scale=0",
			"dim=minecraft:overworld&x=-1&z=-1&scale=3",
			"dim=minecraft:overworld&x=-1&z=-1&scale=5",
			"dim=minecraft:overworld&x=-1&z=-1&scale=6",
			"dim=minecraft:overworld&x=-1&z=-1&scale=12",
			"dim=minecraft:overworld&x=-1&z=-1&scale=17",
			"dim=minecraft:overworld&x=-1&z=-1&scale=32",
			"dim=minecraft:overworld&x=-1&z=-1&scale=-8",
			"dim=minecraft:overworld&x=-1&z=-1&scale=abc",
			"dim=minecraft:overworld&x=58595&z=0&scale=8",
			"dim=minecraft:overworld&x=0&z=-58595&scale=8",
			"dim=minecraft:overworld&x=99999999999&z=0&scale=8",
			"dim=minecraft:overworld&x=abc&z=0&scale=8",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&height=320",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&height=-65",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&height=abc",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&height=",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&height=99999999999",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&mode=foo",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&mode=CAVES",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&mode=",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&shade=yes",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&shade=2",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&shade=true",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&shade=",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&water=-1",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&altitude=on",
			"dim=minecraft:overworld&dim=minecraft:overworld&x=-1&z=-1&scale=8",
			"dim=minecraft:overworld&x=-1&x=-1&z=-1&scale=8",
			"dim=minecraft:overworld&x=-1&z=-1&z=-1&scale=8",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&scale=8",
			"dim=minecraft:overworld&x=-1&z=-1&scale=8&scale=3",
			"dim=minecraft:overworld&x=-1&z=-1&scale=3&scale=8"})
	void invalidTileRequestsAreBadRequests(String query) {
		Result r = get("/api/tile?" + query);
		assertEquals(400, r.status(), query);
		assertEquals("bad_tile_request", r.error());
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"height=10&height=20",
			"height=%ZZ",
			"mode=caves&mode=layer",
			"mode=%ZZ",
			"shade=0&shade=0",
			"shade=%ZZ",
			"water=%ZZ",
			"altitude=0&altitude=0"})
	void duplicatedOrMalformedOptionalParametersAreBadRequests(String option) {
		// Regression (fixed in phase 4): Request.query() returns null for "absent", "duplicated" and "malformed" alike, and WorldApi.settings()
		// maps null to the default for height, mode and the shade/water/altitude flags. A duplicated or undecodable
		// optional parameter is therefore silently ignored (200) instead of rejected like a duplicated x, z or scale.
		Result r = get(TILE + "&" + option);
		assertEquals(400, r.status(), option);
	}

	@Test
	void anOverlongQueryIsIgnoredCompletely() {
		String padding = "&pad=" + "a".repeat(1100);
		Result r = get(TILE + padding);
		assertEquals(400, r.status());
		assertEquals("bad_tile_request", r.error());
		Result overview = get("/api/overview?" + D + "&gx=-1&gz=0" + padding);
		assertEquals(400, overview.status());
		assertEquals(400, get("/api/regions?" + D + padding).status());
		assertEquals(200, get(TILE + "&pad=" + "a".repeat(20)).status(), "unknown short parameters are harmless");
	}

	@Test
	void parameterNamesAreCaseSensitiveAndExact() {
		assertEquals(400, get("/api/tile?DIM=minecraft:overworld&x=-1&z=-1&scale=8").status());
		assertEquals(400, get("/api/tile?dim=minecraft:overworld&X=-1&z=-1&scale=8").status());
		assertEquals(400, get("/api/tile?dim[]=minecraft:overworld&x=-1&z=-1&scale=8").status());
		assertEquals(400, get("/api/tile?%64im=minecraft:overworld%20&x=-1&z=-1&scale=8").status());
		assertEquals(400, get("/api/tile?%64im=minecraft:overworld&x=-1&z=-1&scale=8").status(),
				"parameter names are matched raw, never decoded");
	}

	// ------------------------------------------------------------------ /api/overview

	@Test
	void anOverviewIsA256PxPngOfTheGroup() {
		Result r = get("/api/overview?" + D + "&gx=-1&gz=0");
		assertEquals(200, r.status());
		assertEquals("image/png", r.response.contentType());
		BufferedImage image = WorldFixtures.decodePng(r.response.body());
		assertEquals(256, image.getWidth());
		assertEquals(256, image.getHeight());
		String etag = r.header("ETag");
		Result cached = h.send(SecurityHarness.withQuery(h.authed(alice, "GET", "/api/overview"), "/api/overview?" + D + "&gx=-1&gz=0").header("if-none-match", etag));
		assertEquals(304, cached.status());
	}

	@Test
	void anOverviewOfAnEmptyOrFarAwayGroupIsNoContent() {
		for (String query : List.of(D + "&gx=5&gz=5", D + "&gx=7325&gz=0", D + "&gx=0&gz=-7325", "dim=minecraft:the_nether&gx=-1&gz=0")) {
			assertEquals(204, get("/api/overview?" + query).status(), query);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"gx=-1&gz=0", "dim=minecraft:the_end&gx=-1&gz=0", "dim=minecraft:overworld&gz=0",
			"dim=minecraft:overworld&gx=-1", "dim=minecraft:overworld&gx=7326&gz=0", "dim=minecraft:overworld&gx=0&gz=-7326",
			"dim=minecraft:overworld&gx=2147483647&gz=0", "dim=minecraft:overworld&gx=-2147483648&gz=0",
			"dim=minecraft:overworld&gx=abc&gz=0", "dim=minecraft:overworld&gx=1&gx=1&gz=0",
			"dim=minecraft:overworld&gx=1&gz=1&gz=1", "dim=minecraft:overworld&gx=&gz=0"})
	void invalidOverviewRequestsAreBadRequests(String query) {
		Result r = get("/api/overview?" + query);
		assertEquals(400, r.status(), query);
		assertEquals("bad_tile_request", r.error());
	}

	// ------------------------------------------------------------------ jobs

	@Test
	void aStatsJobRoundTripSubmitPollResult() throws Exception {
		Result submitted = h.post(alice, "/api/jobs", json("type", "stats", "dimension", WorldApiHarness.OVERWORLD));
		assertEquals(202, submitted.status());
		JsonObject job = submitted.json();
		String id = job.get("id").getAsString();
		assertEquals("stats", job.get("type").getAsString());
		assertEquals("Alice", job.get("owner").getAsString());
		assertTrue(Set.of("queued", "running", "succeeded").contains(job.get("state").getAsString()));
		assertNotNull(job.get("created"));
		assertFalse(submitted.bodyText().contains(ALICE.toString()), "the account id is not exposed");

		JsonObject done = awaitJob(id, "succeeded");
		assertNotNull(done.get("finished"));
		JsonObject result = done.getAsJsonObject("result");
		assertEquals(2, result.get("regions").getAsInt());
		assertEquals(WorldFixtures.allocated(WorldFixtures.deflateRegion()) + WorldFixtures.allocated(WorldFixtures.lz4Region()),
				result.get("chunks").getAsLong());
		assertEquals(0, result.get("problemChunks").getAsLong());
		assertFalse(result.get("deep").getAsBoolean());

		h.clock.advance(Duration.ofSeconds(5));
		String deepId = submit(json("type", "stats", "dimension", WorldApiHarness.OVERWORLD).replace("}", ",\"deep\":true}"));
		JsonObject deep = awaitJob(deepId, "succeeded");
		assertEquals("stats-deep", deep.get("type").getAsString());
		assertTrue(deep.getAsJsonObject("result").getAsJsonObject("dataVersions").has("5023"));
		assertEquals(2, get("/api/jobs").json().getAsJsonArray("jobs").size());
		assertEquals(deepId, get("/api/jobs").json().getAsJsonArray("jobs").get(0).getAsJsonObject().get("id").getAsString(),
				"newest first");
	}

	@Test
	void aPausedJobCanBeCancelledOverTheApi() throws Exception {
		h.bridge.tickMillis = 1_000;
		String id = submit(json("type", "stats", "dimension", WorldApiHarness.OVERWORLD));
		JsonObject running = awaitJob(id, "running");
		assertTrue(running.get("message").getAsString().isEmpty() || running.get("message").getAsString().startsWith("paused"));
		Result cancel = h.post(alice, "/api/jobs/cancel", json("id", id));
		assertEquals(204, cancel.status());
		JsonObject cancelled = awaitJob(id, "cancelled");
		assertNotNull(cancelled.get("finished"));
		Result again = h.post(alice, "/api/jobs/cancel", json("id", id));
		assertEquals(404, again.status(), "a finished job cannot be cancelled");
		assertEquals("job_not_found", again.error());
	}

	@Test
	void cancellingUnknownJobsIsNotFound() {
		for (String body : List.of(json("id", "nope"), json("id", ""), json("id", "../../etc/passwd"), "{}", "{\"id\":5}",
				"{\"id\":null}", json("id", "x".repeat(65)))) {
			Result r = h.post(alice, "/api/jobs/cancel", body);
			assertEquals(404, r.status(), body);
			assertEquals("job_not_found", r.error());
		}
	}

	@Test
	void invalidJobRequestsAreRejectedWithoutCreatingJobs() {
		String ow = WorldApiHarness.OVERWORLD;
		for (String body : List.of(json("type", "stats"), json("dimension", ow), json("type", "delete", "dimension", ow),
				json("type", "stats-deep", "dimension", ow), json("type", "STATS", "dimension", ow),
				json("type", "stats", "dimension", "minecraft:the_end"), json("type", "stats", "dimension", ""),
				json("type", "stats", "dimension", "x".repeat(129)), json("type", "stats", "dimension", "../" + ow),
				"{\"type\":1,\"dimension\":2}", "{\"type\":[\"stats\"],\"dimension\":[\"" + ow + "\"]}")) {
			Result r = h.post(alice, "/api/jobs", body);
			assertEquals(400, r.status(), body);
			assertEquals("bad_job_request", r.error(), body);
		}
		for (String body : List.of("", "not json", "[]", "\"stats\"", "{", "{\"type\":\"stats\"} trailing",
				"{\"a\":{\"b\":{\"c\":{\"d\":{\"e\":{\"f\":{\"g\":{\"h\":{\"i\":1}}}}}}}}}")) {
			Result r = h.post(alice, "/api/jobs", body);
			assertEquals(400, r.status(), body);
		}
		assertEquals(0, w.jobs.list().size());
	}

	@Test
	void theJobQueueIsLimitedAndAnswersTooManyRequests() throws Exception {
		h.bridge.tickMillis = 1_000;
		String body = json("type", "stats", "dimension", WorldApiHarness.OVERWORLD);
		// The queue holds 32 jobs in total but 8 per account, so four accounts fill it.
		List<Sess> sessions = List.of(alice, h.tokenSession(BOB), h.tokenSession(SecurityHarness.CAROL),
				h.tokenSession(SecurityHarness.DAVE));
		List<String> ids = new java.util.ArrayList<>();
		List<Sess> owners = new java.util.ArrayList<>();
		for (Sess session : sessions) {
			for (int i = 0; i < 8; i++) {
				Result r = h.post(session, "/api/jobs", body);
				assertEquals(202, r.status(), r.toString());
				ids.add(r.json().get("id").getAsString());
				owners.add(session);
			}
		}
		Sess fifth = h.tokenSession(SecurityHarness.LONG);
		Result refused = h.post(fifth, "/api/jobs", body);
		assertEquals(429, refused.status());
		assertEquals("too_many_jobs", refused.error());
		assertEquals(32, get("/api/jobs").json().getAsJsonArray("jobs").size());
		for (int i = 0; i < ids.size(); i++) {
			assertEquals(204, h.post(owners.get(i), "/api/jobs/cancel", json("id", ids.get(i))).status());
		}
		for (String id : ids) {
			awaitJob(id, "cancelled");
		}
	}

	@Test
	void oneAccountIsLimitedToEightUnfinishedJobs() throws Exception {
		h.bridge.tickMillis = 1_000;
		String body = json("type", "stats", "dimension", WorldApiHarness.OVERWORLD);
		List<String> ids = new java.util.ArrayList<>();
		for (int i = 0; i < 8; i++) {
			ids.add(submit(body));
		}
		Result refused = h.post(alice, "/api/jobs", body);
		assertEquals(429, refused.status());
		assertEquals("too_many_jobs", refused.error());
		// Another operator can still queue work.
		Sess bob = h.tokenSession(BOB);
		assertEquals(202, h.post(bob, "/api/jobs", body).status());
		// A cancelled job that has not finished yet still counts for the account.
		assertEquals(204, h.post(alice, "/api/jobs/cancel", json("id", ids.get(0))).status());
		for (String id : ids) {
			h.post(alice, "/api/jobs/cancel", json("id", id));
		}
		for (String id : ids) {
			awaitJob(id, "cancelled");
		}
		assertEquals(202, h.post(alice, "/api/jobs", body).status(), "finished jobs free the account's slots");
	}

	@Test
	void onlyTheOwnerCanCancelAJob() throws Exception {
		h.bridge.tickMillis = 1_000;
		String id = submit(json("type", "stats", "dimension", WorldApiHarness.OVERWORLD));
		Sess bob = h.tokenSession(BOB);
		Result foreign = h.post(bob, "/api/jobs/cancel", json("id", id));
		assertEquals(404, foreign.status());
		assertEquals("job_not_found", foreign.error());
		String state = findJob(id).get("state").getAsString();
		assertNotEquals("cancelled", state);
		assertNotEquals("cancelling", state);
		assertEquals(204, h.post(alice, "/api/jobs/cancel", json("id", id)).status());
		awaitJob(id, "cancelled");
		assertEquals(404, h.post(alice, "/api/jobs/cancel", json("id", id)).status(), "finished jobs cannot be cancelled");
	}

	@Test
	void jobListIsVisibleToEveryOperatorWithoutLeakingInternals() throws Exception {
		String id = submit(json("type", "stats", "dimension", WorldApiHarness.OVERWORLD));
		awaitJob(id, "succeeded");
		Sess bob = h.tokenSession(BOB);
		Result r = h.getQ(bob, "/api/jobs");
		assertEquals(200, r.status());
		String text = r.bodyText();
		assertFalse(text.contains(ALICE.toString()));
		assertFalse(text.contains(dir.getFileName().toString()), "no file system paths in job data");
		assertNull(r.json().getAsJsonArray("jobs").get(0).getAsJsonObject().get("ownerId"));
	}
}
