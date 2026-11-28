package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.OTHER;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.web.api.ChunkApi;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.testsupport.ChunkRegions;
import de.mcaseserver.web.testsupport.RegionFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code GET /api/chunk}: the three parts of one chunk as typed JSON.
 *
 * <p>Nether: r.0.0 chunks x 0..5 (region, entities and poi, marker 1000 + index), r.1.0 chunks x 32..34.
 */
@Timeout(120)
class ChunkApiTest {
	private static final int DV = ChunkRegions.DV_26_3;
	private static final int MAX_CHUNK = ChunkCoord.MAX;
	private static final int MIN_CHUNK = ChunkCoord.MIN;
	private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

	@TempDir
	Path dir;
	ApiHarness a;

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, 1L << 30);
		new ChunkApi(a.w.paths, 32 << 20, a.gate).register(a.h.router);
		ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1, 2, 3, 4, 5);
		ChunkRegions.write(a.dimDir, 1, 0, DV, 2000, 0, 1, 2);
	}

	@AfterEach
	void tearDown() {
		a.close();
	}

	private Result get(String query) {
		return a.h.getQ(a.alice, "/api/chunk?" + query);
	}

	private Result chunk(String dim, int cx, int cz) {
		return get("dim=" + dim + "&cx=" + cx + "&cz=" + cz);
	}

	private static JsonObject part(Result r, String name) {
		return r.json().getAsJsonObject("parts").getAsJsonObject(name);
	}

	private static CompoundTag nbtOf(Result r, String part) {
		return ChunkTestJson.compound(part(r, part).getAsJsonObject("nbt"));
	}

	// ------------------------------------------------------------------ access and result

	@Test
	void aSessionIsRequired() {
		Result r = a.h.send(remote("GET", "/api/chunk").query("dim=" + DIM + "&cx=0&cz=0"));
		assertEquals(401, r.status());
		assertEquals("unauthenticated", r.error());
		assertFalse(r.bodyText().contains("parts"));
	}

	@Test
	void anExistingChunkReturnsAllThreePartsWithMetadata() {
		Result r = chunk(DIM, 3, 0);
		assertEquals(200, r.status(), r.toString());
		JsonObject json = r.json();
		assertEquals(DIM, json.get("dimension").getAsString());
		assertEquals(3, json.get("cx").getAsInt());
		assertEquals(0, json.get("cz").getAsInt());
		assertEquals(Set.of("region", "entities", "poi"), json.getAsJsonObject("parts").keySet());
		for (String name : new String[] {"region", "entities", "poi"}) {
			JsonObject part = part(r, name);
			assertTrue(part.get("exists").getAsBoolean(), name);
			assertTrue(SHA256.matcher(part.get("hash").getAsString()).matches(), name + " " + part.get("hash"));
			assertEquals("ZLIB", part.get("compression").getAsString(), name);
			assertFalse(part.get("external").getAsBoolean(), name);
			assertEquals(ChunkRegions.TIMESTAMP_BASE + 3, part.get("timestamp").getAsInt(), name);
			assertFalse(part.has("problem"), name);
			assertEquals(10, part.getAsJsonObject("nbt").get("t").getAsInt(), name + " root is a compound");
		}
	}

	@Test
	void theResponseIsNeverCached() {
		Result r = chunk(DIM, 0, 0);
		assertEquals(200, r.status());
		assertEquals("no-store", r.header("Cache-Control"));
	}

	@Test
	void theNbtDecodesToTheContentOfTheFiles() {
		for (int index : new int[] {0, 2, 5}) {
			Result r = chunk(DIM, index, 0);
			assertEquals(200, r.status(), r.toString());
			assertEquals(ChunkRegions.read(a.region(0, 0), index), nbtOf(r, "region"), "region " + index);
			assertEquals(ChunkRegions.read(a.entities(0, 0), index), nbtOf(r, "entities"), "entities " + index);
			assertEquals(ChunkRegions.read(a.poi(0, 0), index), nbtOf(r, "poi"), "poi " + index);
		}
		Result second = chunk(DIM, 33, 0);
		assertEquals(ChunkRegions.read(a.region(1, 0), 1), nbtOf(second, "region"));
		assertEquals(1001, nbtOf(chunk(DIM, 1, 0), "region").getLong("InhabitedTime", -1));
		assertEquals(2001, nbtOf(second, "region").getLong("InhabitedTime", -1));
	}

	@Test
	void aMissingChunkIsReportedAsAbsentWithTheAbsentHash() {
		// Empty slot of an existing file, an empty slot at the far end of a region and unknown regions: all absent.
		for (int[] at : new int[][] {{6, 0}, {31, 31}, {-1, -1}, {200, 200}}) {
			Result r = chunk(DIM, at[0], at[1]);
			assertEquals(200, r.status(), r.toString());
			for (String name : new String[] {"region", "entities", "poi"}) {
				JsonObject part = part(r, name);
				String where = at[0] + "," + at[1] + " " + name;
				assertFalse(part.get("exists").getAsBoolean(), where);
				assertEquals("absent", part.get("hash").getAsString(), where);
				assertFalse(part.has("nbt"), where);
				assertFalse(part.has("problem"), where);
			}
		}
	}

	@Test
	void partsAreIndependent() throws IOException {
		Files.delete(a.entities(0, 0));
		ChunkRegions.write(a.dimDir, 4, 0, DV, 4000, 0);
		Files.delete(a.poi(4, 0));
		Result first = chunk(DIM, 2, 0);
		assertTrue(part(first, "region").get("exists").getAsBoolean());
		assertFalse(part(first, "entities").get("exists").getAsBoolean());
		assertEquals("absent", part(first, "entities").get("hash").getAsString());
		assertTrue(part(first, "poi").get("exists").getAsBoolean());
		Result other = chunk(DIM, 128, 0);
		assertTrue(part(other, "region").get("exists").getAsBoolean());
		assertTrue(part(other, "entities").get("exists").getAsBoolean());
		assertFalse(part(other, "poi").get("exists").getAsBoolean());
	}

	@Test
	void theHashChangesWithTheStoredStreamAndOnlyThen() {
		String before = part(chunk(DIM, 1, 0), "region").get("hash").getAsString();
		assertEquals(before, part(chunk(DIM, 1, 0), "region").get("hash").getAsString(), "stable across reads");
		assertNotEquals(before, part(chunk(DIM, 2, 0), "region").get("hash").getAsString());
		ChunkRegions.write(a.dimDir, 0, 0, DV, 7000, 0, 1, 2, 3, 4, 5);
		assertNotEquals(before, part(chunk(DIM, 1, 0), "region").get("hash").getAsString());
	}

	@Test
	void theDimensionSelectsTheWorldFolders() {
		Result other = chunk(OTHER, 3, 0);
		assertEquals(200, other.status());
		assertFalse(part(other, "region").get("exists").getAsBoolean(), "the overworld has no chunk 3,0 here");
		assertEquals(OTHER, other.json().get("dimension").getAsString());
	}

	// ------------------------------------------------------------------ parameters

	@ParameterizedTest
	@ValueSource(strings = {"", "dim=" + DIM, "dim=" + DIM + "&cx=0", "dim=" + DIM + "&cz=0", "cx=0&cz=0",
			"dim=minecraft:the_end&cx=0&cz=0", "dim=&cx=0&cz=0", "dim=MINECRAFT:THE_NETHER&cx=0&cz=0",
			"dim=../world&cx=0&cz=0", "dim=" + DIM + "%00&cx=0&cz=0"})
	void missingOrUnknownParametersAreRefused(String query) {
		Result r = get(query);
		assertEquals(400, r.status(), query);
		assertEquals("bad_chunk_request", r.error(), query);
		assertFalse(r.bodyText().contains("parts"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"cx=1875040&cz=0", "cx=-1875040&cz=0", "cx=0&cz=1875040", "cx=0&cz=-1875040",
			"cx=99999999999&cz=0", "cx=2147483648&cz=0", "cx=00&cz=0", "cx=01&cz=0", "cx=+1&cz=0", "cx=-0&cz=0",
			"cx=1.0&cz=0", "cx=1e2&cz=0", "cx=abc&cz=0", "cx=&cz=0", "cx=0x10&cz=0", "cx=%201&cz=0", "cx=1&cx=1&cz=0",
			"cx=0&cz=%ZZ", "cx=-&cz=0"})
	void badCoordinatesAreRefused(String coordinates) {
		Result r = get("dim=" + DIM + "&" + coordinates);
		assertEquals(400, r.status(), coordinates);
		// Malformed numbers are rejected by the query parser (bad_request), a missing one by the endpoint.
		assertTrue(r.error().equals("bad_request") || r.error().equals("bad_chunk_request"), r.toString());
		assertFalse(r.bodyText().contains("parts"));
	}

	@Test
	void theLargestAndSmallestChunkCoordinatesAreAccepted() {
		for (int[] at : new int[][] {{MAX_CHUNK, MAX_CHUNK}, {MIN_CHUNK, MIN_CHUNK}, {MAX_CHUNK, MIN_CHUNK}, {0, 0}}) {
			Result r = chunk(DIM, at[0], at[1]);
			assertEquals(200, r.status(), at[0] + "," + at[1] + " " + r);
		}
		assertFalse(part(chunk(DIM, MAX_CHUNK, MAX_CHUNK), "region").get("exists").getAsBoolean());
	}

	@Test
	void theCoordinateJustOutsideTheWorldIsRefused() {
		assertEquals(200, chunk(DIM, MAX_CHUNK, 0).status());
		assertEquals(400, chunk(DIM, MAX_CHUNK + 1, 0).status());
		assertEquals(400, chunk(DIM, 0, -MAX_CHUNK - 1).status());
	}

	@Test
	void aChunkInARegionBeyondTheWorldLimitIsRefusedNotAnInternalError() {
		for (int cz : new int[] {MIN_CHUNK - 1, MIN_CHUNK - 31, -MAX_CHUNK}) {
			Result r = chunk(DIM, 0, cz);
			assertEquals(400, r.status(), "cz=" + cz + " " + r);
			Result x = chunk(DIM, cz, 0);
			assertEquals(400, x.status(), "cx=" + cz + " " + x);
		}
	}

	@Test
	void anOverlongQueryIsRefused() {
		Result r = get("dim=" + DIM + "&cx=0&cz=0&pad=" + "x".repeat(1100));
		assertEquals(400, r.status());
	}

	@Test
	void postIsNotRoutedToTheChunkEndpoint() {
		Result r = a.h.post(a.alice, "/api/chunk", "{}");
		assertTrue(r.status() == 404 || r.status() == 405, r.toString());
	}

	// ------------------------------------------------------------------ corrupt data

	@Test
	void aCorruptSlotIsReportedAsAProblemWithoutNbt() {
		// The entities file of region 0,0 holds random bytes in the slot of chunk 3; the other parts stay healthy.
		RegionFiles.write(a.dimDir.resolve("entities"), 0, 0, 3);

		Result r = chunk(DIM, 3, 0);

		assertEquals(200, r.status(), r.toString());
		JsonObject entities = part(r, "entities");
		assertTrue(entities.get("exists").getAsBoolean());
		assertTrue(entities.has("problem"), "a problem text is set");
		assertFalse(entities.get("problem").getAsString().isBlank());
		assertFalse(entities.has("nbt"));
		assertTrue(SHA256.matcher(entities.get("hash").getAsString()).matches(),
				"the stream is readable, so it has a hash: " + entities.get("hash"));
		assertTrue(part(r, "region").has("nbt"));
		assertFalse(part(r, "region").has("problem"));
		assertTrue(part(r, "poi").has("nbt"));
		assertFalse(part(chunk(DIM, 2, 0), "entities").get("exists").getAsBoolean(),
				"the other chunks of the replaced file are gone");
	}

	@Test
	void aTruncatedRegionFileIsReportedAsAProblem() throws IOException {
		Path file = a.region(0, 0);
		byte[] bytes = Files.readAllBytes(file);
		Files.write(file, java.util.Arrays.copyOf(bytes, 100));

		Result r = chunk(DIM, 1, 0);

		assertEquals(200, r.status(), r.toString());
		JsonObject region = part(r, "region");
		assertTrue(region.has("problem"), r.toString());
		assertFalse(region.has("nbt"));
		assertTrue(part(r, "entities").has("nbt"), "other parts are unaffected");
	}

	@Test
	void aSlotWhoseDataLiesBeyondTheEndOfTheFileIsReportedAsAProblem() throws IOException {
		Path file = a.region(0, 0);
		byte[] bytes = Files.readAllBytes(file);
		// The header is intact, the data of the last chunks is cut off.
		Files.write(file, java.util.Arrays.copyOf(bytes, RegionFormat.HEADER_BYTES + 1000));

		Result r = chunk(DIM, 5, 0);

		assertEquals(200, r.status(), r.toString());
		JsonObject region = part(r, "region");
		assertTrue(region.get("exists").getAsBoolean());
		assertTrue(region.has("problem"), r.toString());
		assertFalse(region.has("nbt"));
		assertNotEquals("absent", region.get("hash").getAsString());
	}

	@Test
	void readingNeverChangesTheFiles() {
		RegionFiles.write(a.dimDir.resolve("entities"), 0, 0, 3);
		Map<String, byte[]> before = RegionFiles.snapshot(a.dimDir);
		chunk(DIM, 3, 0);
		chunk(DIM, 4, 0);
		chunk(DIM, 77, 0);
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(a.dimDir));
	}

	@Test
	void aMissingRegionFolderYieldsAbsentParts() {
		ApiHarness.deleteTree(a.dimDir.resolve("region"));
		Result r = chunk(DIM, 0, 0);
		assertEquals(200, r.status(), r.toString());
		assertFalse(part(r, "region").get("exists").getAsBoolean());
		assertTrue(part(r, "entities").get("exists").getAsBoolean());
	}

	// ------------------------------------------------------------------ write gate

	@Test
	void whileAWriteRunsTheDimensionIsBusy() throws Exception {
		a.gate.beginWrite(DIM, Duration.ofSeconds(5));
		try {
			Result busy = chunk(DIM, 0, 0);
			assertEquals(503, busy.status(), busy.toString());
			assertEquals("busy", busy.error());
			assertEquals("5", busy.header("Retry-After"));
			assertFalse(busy.bodyText().contains("parts"));
			assertEquals(200, chunk(OTHER, 0, 0).status(), "another dimension is not affected");
		} finally {
			a.gate.endWrite();
		}
		assertEquals(200, chunk(DIM, 0, 0).status(), "readable again after the write");
	}

	@Test
	void everyReadReleasesTheGateAlsoForCorruptData() throws Exception {
		RegionFiles.write(a.dimDir.resolve("entities"), 0, 0, 3);
		for (int i = 0; i < 3; i++) {
			assertEquals(200, chunk(DIM, 3, 0).status());
		}
		// beginWrite waits for open readers and would throw if one had leaked.
		a.gate.beginWrite(DIM, Duration.ofMillis(300));
		a.gate.endWrite();
	}
}
