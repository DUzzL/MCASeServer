package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.WorldFixtures;
import de.mcaseserver.web.world.WorldPaths;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Hostile dimension ids and coordinates sent to the world API. {@code WorldPaths} is final and cannot observe file
 * accesses, so the oracle is indirect: valid, renderable region files exist at every location a traversal could reach
 * (the folder of the world, its parent, a sibling folder and a "DIM1" folder below the world), which means any
 * successful traversal would show up as a 200 PNG, a populated region list or a job with chunks. Every hostile request must
 * instead be answered 400.
 */
@Timeout(60)
class WorldPathTraversalApiTest {
	private static final String GOOD = "dim=minecraft:overworld";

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

	private static final String[] HOSTILE_DIMENSIONS = {"..", "../", "..%2F", "..%2f", "%2e%2e", "%2e%2e%2f", "%2e%2e/", "..%5c", "..%5C",
			"..\\", ".", "%2e", "./", "./minecraft:overworld", "minecraft:overworld/", "minecraft:overworld/.", "minecraft:overworld/..",
			"minecraft:overworld/../x", "minecraft:overworld/../outside", "minecraft:overworld%2F..", "minecraft:overworld%2F..%2Foutside",
			"minecraft:overworld%2f..%2f..", "minecraft:overworld%5C..%5Coutside", "minecraft%3Aoverworld%2F..%2F..%2Fserver",
			"..%2Foutside", "..%2F..%2Fserver", "%2e%2e%2foutside", "%2e%2e%2f%2e%2e%2fserver", "outside", "world", "DIM1", "DIM-1",
			"world/DIM1", "minecraft:overworld/DIM1", "minecraft:overworld/region", "minecraft:overworld/region/..",
			"%252e%252e%252f", "%252e%252e%255c", "minecraft:overworld%252F..", "minecraft:overworld%00", "minecraft:overworld%00.txt",
			"%00minecraft:overworld", "minecraft:overworld%20", "%20minecraft:overworld", "minecraft:overworld+", "+minecraft:overworld",
			"minecraft:overworld%0A", "minecraft:overworld%0D%0A", "minecraft:overworld%09", "minecraft:overworld%E2%80%8B",
			"minecraft%EF%BC%9Aoverworld", "%EF%BD%8Dinecraft:overworld", "%EF%BC%8E%EF%BC%8E%EF%BC%8F", "%C0%AE%C0%AE%C0%AF",
			"%E2%80%A5%2F", "MINECRAFT:OVERWORLD", "Minecraft:Overworld", "minecraft:Overworld", "minecraft", "overworld",
			"minecraft:", ":overworld", "minecraft:overworld:", "minecraft::overworld", "C:%5CWindows", "C:%5CWindows%5CSystem32",
			"C:/", "%2Fetc%2Fpasswd", "%2F", "/", "%5C", "%5C%5Cserver%5Cshare", "%5C%5C%3F%5CC:%5C", "~", "%7E", "%7Euser", "*", "?",
			"minecraft:*", "%2A", "null", "undefined", "[]", "%5B%5D", "%7B%7D", "dim", "$HOME", "%24%7BHOME%7D", "%25%32%65", "%",
			"%2", "%G0", "'", "%27%20OR%201%3D1", "%3Cscript%3E", "file:///etc/passwd", "file%3A%2F%2F%2Fetc%2Fpasswd",
			"minecraft:overworld;..", "minecraft:overworld%3B..%2F", "minecraft:overworld%23", "minecraft:overworld%26dim%3D..",
			"a".repeat(300), "a".repeat(900), "minecraft:overworld" + "a".repeat(900), "..%2F".repeat(150), "%2e%2e%2f".repeat(90)};

	private static String label(String raw) {
		return raw.length() > 100 ? raw.substring(0, 40) + "...(" + raw.length() + " chars)" : raw;
	}

	private static String decode(String raw) {
		try {
			return URLDecoder.decode(raw, StandardCharsets.UTF_8);
		} catch (IllegalArgumentException e) {
			return raw;
		}
	}

	// ------------------------------------------------------------------ dimension parameter

	@Test
	void hostileDimensionsAreNeverUnderstoodAsDimensionsByWorldPaths() throws IOException {
		WorldPaths paths = w.paths;
		for (String raw : HOSTILE_DIMENSIONS) {
			String value = decode(raw);
			assertFalse(paths.hasDimension(value), raw);
			for (WorldPaths.Kind kind : WorldPaths.Kind.values()) {
				assertNull(paths.regionFile(value, kind, -1, -1), raw);
				assertEquals(List.of(), paths.listRegions(value, kind), raw);
			}
		}
	}

	@Test
	void everyHostileDimensionIsRejectedOnEveryEndpoint() {
		int checked = 0;
		for (String raw : HOSTILE_DIMENSIONS) {
			String tile = "/api/tile?dim=" + raw + "&x=-1&z=-1&scale=8";
			Result t = get(tile);
			assertEquals(400, t.status(), label(raw));
			assertEquals("bad_tile_request", t.error());
			Result o = get("/api/overview?dim=" + raw + "&gx=-1&gz=0");
			assertEquals(400, o.status(), label(raw));
			assertEquals("bad_tile_request", o.error());
			Result r = get("/api/regions?dim=" + raw);
			assertEquals(400, r.status(), label(raw));
			assertEquals("unknown_dimension", r.error());
			Result j = h.post(alice, "/api/jobs", json("type", "stats", "dimension", decode(raw)));
			assertEquals(400, j.status(), label(raw));
			assertEquals("bad_job_request", j.error());
			checked++;
		}
		assertTrue(checked > 100);
		assertEquals(0, w.jobs.list().size(), "no job may have been created");
	}

	@Test
	void theDimensionMustBeAnExactMatchEvenWithExtraParameters() {
		assertEquals(400, get("/api/tile?dim=minecraft:overworld&dim=..&x=-1&z=-1&scale=8").status());
		assertEquals(400, get("/api/tile?dim=..&dim=minecraft:overworld&x=-1&z=-1&scale=8").status());
		assertEquals(400, get("/api/tile?x=-1&z=-1&scale=8&dim=minecraft:overworld%26dim%3D..").status());
		assertEquals(400, get("/api/tile?dim=minecraft:overworld&x=-1&z=-1&scale=8&dim=").status());
		assertEquals(400, get("/api/regions?dim=minecraft:overworld&dim=minecraft:the_nether").status());
	}

	@Test
	void sanityCheckTheSentinelRegionsAreReallyRenderable() {
		// Guards the oracle: if the sentinel layout stopped producing 200s, the traversal tests would prove nothing.
		for (Path sentinel : List.of(dir.resolve("server").resolve("region").resolve("r.-1.-1.mca"),
				w.outsideDir.resolve("region").resolve("r.-1.-1.mca"),
				w.worldDir.resolve("DIM1").resolve("region").resolve("r.-1.-1.mca"))) {
			assertTrue(sentinel.toFile().isFile(), sentinel.toString());
			assertEquals(WorldFixtures.lz4Region().length, sentinel.toFile().length());
		}
		assertEquals(200, get("/api/tile?" + GOOD + "&x=-1&z=-1&scale=8").status());
		assertEquals(2, get("/api/regions?" + GOOD).json().getAsJsonArray("regions").size());
	}

	@Test
	void overlongDimensionValuesAreRejectedByTheQueryLimit() {
		String longValue = "minecraft:overworld" + "a".repeat(2000);
		assertEquals(400, get("/api/tile?dim=" + longValue + "&x=-1&z=-1&scale=8").status());
		assertEquals(400, get("/api/regions?dim=" + longValue).status());
		assertEquals(400, get("/api/overview?dim=" + longValue + "&gx=-1&gz=0").status());
		assertEquals(400, h.post(alice, "/api/jobs", json("type", "stats", "dimension", longValue)).status());
		String huge = "a".repeat(200_000);
		assertEquals(400, get("/api/tile?dim=" + huge + "&x=-1&z=-1&scale=8").status());
		assertEquals(400, h.post(alice, "/api/jobs", json("type", "stats", "dimension", huge)).status());
	}

	@Test
	void hostileInputToJobsIsRejectedInEveryField() {
		for (String body : List.of(
				"{\"type\":\"stats\",\"dimension\":\"../world\"}",
				"{\"type\":\"stats\",\"dimension\":\"minecraft:overworld/../..\"}",
				"{\"type\":\"stats\",\"dimension\":\"minecraft:overworld\\u0000\"}",
				"{\"type\":\"stats\",\"dimension\":\"minecraft:overworld\\u202e\"}",
				"{\"type\":\"stats\",\"dimension\":{\"id\":\"minecraft:overworld\"}}",
				"{\"type\":\"stats\",\"dimension\":[\"minecraft:overworld\"]}",
				"{\"type\":\"stats\",\"dimension\":null}",
				"{\"type\":\"../stats\",\"dimension\":\"minecraft:overworld\"}",
				"{\"type\":\"stats\\u0000\",\"dimension\":\"minecraft:overworld\"}",
				"{\"dimension\":\"minecraft:overworld\",\"dimension\":\"../world\",\"type\":\"nope\"}")) {
			Result r = h.post(alice, "/api/jobs", body);
			assertEquals(400, r.status(), body);
		}
		assertEquals(0, w.jobs.list().size());
	}

	// ------------------------------------------------------------------ coordinates

	private static final String[] NOT_NUMBERS = {"1e3", "1E3", "1e0", "0x10", "0X1F", "0b11", "0o7", "1.0", "1.", ".5", "1,5", "1;5", "1_000",
			"+5", "%20%205", "%205", "5%20", "5%00", "%005", "5%0A", "5L", "5f", "NaN", "Infinity", "-Infinity", "--1", "-+1", "+-1", "-", "+",
			"%2B", "%2D", "%2B%2B5", "0x", "x", "abc", "null", "true", "%5B1%5D", "%7B%7D", "1%2F2", "..", "%2e%2e", "%2e%2e%2f1", "1%2F..%2F",
			"2147483648", "-2147483649", "4294967296", "99999999999", "-99999999999", "9".repeat(30), "-" + "9".repeat(30), "1".repeat(200),
			"0".repeat(50), "58595", "-58595", "100000", "-100000", "2147483647", "-2147483648", "%EF%BC%91e3", "%E2%85%A0", "%E2%91%A0",
			"%C2%B2", "%u0035", "%ZZ", "%", "5%", "%2", "' OR 1=1", "%27%20OR%201%3D1"};

	@Test
	void malformedOrOutOfRangeCoordinatesAreBadRequestsOnTilesAndOverviews() {
		for (String value : NOT_NUMBERS) {
			for (String name : List.of("x", "z")) {
				String other = name.equals("x") ? "z=-1" : "x=-1";
				Result r = get("/api/tile?" + GOOD + "&" + name + "=" + value + "&" + other + "&scale=8");
				assertEquals(400, r.status(), name + "=" + value);
				assertEquals("bad_tile_request", r.error());
			}
			for (String name : List.of("gx", "gz")) {
				String other = name.equals("gx") ? "gz=0" : "gx=-1";
				Result r = get("/api/overview?" + GOOD + "&" + name + "=" + value + "&" + other);
				assertEquals(400, r.status(), name + "=" + value);
			}
			Result scale = get("/api/tile?" + GOOD + "&x=-1&z=-1&scale=" + value);
			assertEquals(400, scale.status(), "scale=" + value);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"%2B5", "007", "-0", "%EF%BC%95", "-001"})
	void nonCanonicalIntegersAreBadRequests(String value) {
		// Regression (fixed in phase 4): Request.queryInt() uses Integer.parseInt, which accepts a leading '+', leading zeros, "-0" and non-ASCII
		// decimal digits (fullwidth, Arabic-Indic, Devanagari). Region file names allow only canonical integers, so
		// these values alias the canonical coordinate (same file, same cache entry) instead of being rejected. No path
		// traversal results (file names are computed from the parsed int), hence low severity.
		Result r = get("/api/tile?" + GOOD + "&x=" + value + "&z=-1&scale=8");
		assertEquals(400, r.status(), "x=" + value);
		Result overview = get("/api/overview?" + GOOD + "&gx=" + value + "&gz=0");
		assertEquals(400, overview.status(), "gx=" + value);
	}

	@Test
	void canonicalCoordinatesAtTheLimitsAreAccepted() {
		for (String x : List.of("58594", "-58594", "0", "-1", "1")) {
			int status = get("/api/tile?" + GOOD + "&x=" + x + "&z=0&scale=16").status();
			assertTrue(status == 200 || status == 204, x + " -> " + status);
		}
		assertEquals(204, get("/api/tile?" + GOOD + "&x=58594&z=58594&scale=16").status());
		assertEquals(204, get("/api/tile?" + GOOD + "&x=-58594&z=-58594&scale=16").status());
		assertEquals(204, get("/api/overview?" + GOOD + "&gx=7325&gz=-7325").status());
	}

	// ------------------------------------------------------------------ paths and authentication order

	@Test
	void traversalInTheRequestPathIsRefusedBeforeAnyRouting() {
		for (String path : List.of("/api/../api/world", "/api/world/..", "/api/world/../tile", "/api//world", "//api/world",
				"/api/world%2f..", "/api/%2e%2e/world", "/api/world%00", "/api/world\\..\\x", "/api/world;/..", "/api/./world",
				"/api/tile/../../etc/passwd", "/../etc/passwd", "/api/world/%2e%2e/")) {
			Result r = get(path);
			assertTrue(r.status() == 400 || r.status() == 404, path + " -> " + r.status());
			assertTrue(r.status() != 200, path);
		}
		assertEquals(400, get("/api/../api/world").status());
		assertEquals(400, get("/api/world/..").status());
		assertEquals(400, get("/api/%2e%2e/world").status());
	}

	@Test
	void hostileInputWithoutASessionIsAnsweredWith401NotWithValidationDetails() {
		for (String path : List.of("/api/tile?dim=../..&x=1e3&z=0x10&scale=3", "/api/regions?dim=..%2F..", "/api/overview?dim=..&gx=%2B5",
				"/api/tile?dim=" + "a".repeat(5000))) {
			Result r = h.send(SecurityHarness.withQuery(remote("GET", SecurityHarness.pathOf(path)), path));
			assertEquals(401, r.status(), path.length() > 100 ? "long" : path);
			assertEquals("unauthenticated", r.error());
		}
		Result post = h.send(remote("POST", "/api/jobs").body("{\"type\":\"stats\",\"dimension\":\"../..\"}"));
		assertEquals(401, post.status());
		assertEquals(0, w.jobs.list().size());
	}

	@Test
	void validRequestsStillWorkAfterAllTheHostileOnes() {
		for (String raw : HOSTILE_DIMENSIONS) {
			get("/api/tile?dim=" + raw + "&x=-1&z=-1&scale=8");
		}
		Result r = get("/api/tile?" + GOOD + "&x=-1&z=-1&scale=8");
		assertEquals(200, r.status());
		assertTrue(WorldFixtures.isPng(r.response.body()));
		assertEquals(2, get("/api/regions?" + GOOD).json().getAsJsonArray("regions").size());
	}
}
