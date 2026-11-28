package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.overlay.Overlay;
import de.mcaseserver.core.overlay.OverlayColors;
import de.mcaseserver.core.overlay.OverlayType;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.render.RegionRenderer;
import de.mcaseserver.web.api.OverlayApi;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.ChunkRegions;
import de.mcaseserver.web.testsupport.RegionFiles;
import de.mcaseserver.web.tiles.TileService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.IntUnaryOperator;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code GET /api/overlay} (colored tile) and {@code GET /api/overlay/values} (raw values of a region) with the full
 * policy stack, and {@code TileService.overlay} behind them.
 */
@Timeout(120)
class OverlayApiTest {
	private static final String DIM = WorldApiHarness.NETHER;
	private static final int DV = ChunkRegions.DV_26_3;
	private static final String TILE = "/api/overlay";
	private static final String VALUES = "/api/overlay/values";
	/** Values of the fixture chunks are 1000 + index; the bounds put them inside the gradient. */
	private static final String INHABITED = "type=InhabitedTime&min=990&max=1040";
	private static final Overlay INHABITED_OVERLAY = overlay(OverlayType.INHABITED_TIME, "990", "1040");
	/** Region 0.0 chunk indices that carry a value. */
	private static final int[] INDICES = {0, 1, 2, 33};

	@TempDir
	Path dir;
	WorldApiHarness w;
	SecurityHarness h;
	WriteGate gate;
	TileService tiles;
	Sess alice;
	Path dimDir;

	@BeforeEach
	void setUp() throws IOException {
		w = new WorldApiHarness(dir);
		h = w.h;
		gate = new WriteGate();
		tiles = new TileService(w.paths, new RegionRenderer(), 1, 64L << 20, 32 << 20, h.bridge::averageTickMillis, 50.0,
				gate);
		new OverlayApi(w.paths, tiles, 32 << 20, gate).register(h.router);
		alice = h.tokenSession(ALICE);
		dimDir = w.netherDir;
		ChunkRegions.write(dimDir, 0, 0, DV, 1000, INDICES);
		ChunkRegions.write(dimDir, -1, -1, DV, 1000, 31, 1023);
	}

	@AfterEach
	void tearDown() {
		tiles.close();
		w.close();
	}

	// ------------------------------------------------------------------ helpers

	private static Overlay overlay(OverlayType type, String min, String max) {
		return Overlay.parse(type, true, min, max, Overlay.DEFAULT_MIN_HUE, Overlay.DEFAULT_MAX_HUE, null,
				ZoneOffset.UTC);
	}

	private static String where(int x, int z, int scale) {
		return "dim=" + DIM + "&x=" + x + "&z=" + z + "&scale=" + scale;
	}

	private Result tile(int x, int z, int scale, String overlay) {
		return h.getQ(alice, TILE + "?" + where(x, z, scale) + "&" + overlay);
	}

	private Result tileQ(String query) {
		return h.getQ(alice, TILE + "?" + query);
	}

	private Result values(int x, int z, String overlay) {
		return h.getQ(alice, VALUES + "?dim=" + DIM + "&x=" + x + "&z=" + z + "&" + overlay);
	}

	private Result valuesQ(String query) {
		return h.getQ(alice, VALUES + "?" + query);
	}

	private Result withIfNoneMatch(String query, String etag) {
		return h.send(SecurityHarness.withQuery(h.authed(alice, "GET", TILE), TILE + "?" + query)
				.header("if-none-match", etag));
	}

	private static BufferedImage decode(Result r) throws IOException {
		assertEquals(200, r.status(), r.toString());
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(r.response.body()));
		assertNotNull(image, "the body is a PNG");
		return image;
	}

	/** Checks every pixel: a chunk with a value is one opaque square of its color, all others are transparent. */
	private static void assertPixels(BufferedImage image, int scale, Overlay overlay, Map<Integer, Long> expected) {
		int size = 512 / scale;
		assertEquals(size, image.getWidth());
		assertEquals(size, image.getHeight());
		int chunkPixels = 16 / scale;
		for (int cz = 0; cz < 32; cz++) {
			for (int cx = 0; cx < 32; cx++) {
				Long value = expected.get(cz * 32 + cx);
				int want = value == null ? 0 : OverlayColors.color(value, overlay);
				for (int py = 0; py < chunkPixels; py++) {
					for (int px = 0; px < chunkPixels; px++) {
						int argb = image.getRGB(cx * chunkPixels + px, cz * chunkPixels + py);
						boolean ok = value == null ? (argb >>> 24) == 0 : argb == want;
						if (!ok) {
							fail("chunk " + cx + "," + cz + " pixel " + px + "," + py + " at scale " + scale + ": got "
									+ Integer.toHexString(argb) + ", want " + (value == null ? "transparent"
											: Integer.toHexString(want)));
						}
					}
				}
			}
		}
	}

	private static Map<Integer, Long> inhabitedValues() {
		Map<Integer, Long> expected = new LinkedHashMap<>();
		for (int index : INDICES) {
			expected.put(index, 1000L + index);
		}
		return expected;
	}

	private static JsonArray valueArray(Result r) {
		assertEquals(200, r.status(), r.toString());
		JsonArray array = r.json().getAsJsonArray("values");
		assertEquals(1024, array.size());
		return array;
	}

	private static void assertDecimal(JsonArray values, int index, String expected) {
		JsonElement element = values.get(index);
		assertTrue(element.isJsonPrimitive() && element.getAsJsonPrimitive().isString(),
				"entry " + index + " must be a decimal string, not a JSON number: " + element);
		assertEquals(expected, element.getAsString(), "entry " + index);
	}

	private static void assertNullAt(JsonArray values, int index) {
		assertTrue(values.get(index).isJsonNull(), "entry " + index + " has no value: " + values.get(index));
	}

	/** Writes a region file with explicit chunk roots and header timestamps. */
	private static void writeRegion(Path folder, int rx, int rz, Map<Integer, CompoundTag> roots,
			IntUnaryOperator timestampOf) throws IOException {
		Slot[] slots = new Slot[RegionFormat.CHUNKS_PER_REGION];
		roots.forEach((index, root) -> slots[index] = RegionFileWriter.encode(root, CompressionType.ZLIB,
				timestampOf.applyAsInt(index), NbtLimits.DEFAULT));
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		RegionFileWriter.write(slots, out, null);
		Files.createDirectories(folder);
		Files.write(folder.resolve(RegionFormat.regionFileName(rx, rz)), out.toByteArray());
	}

	private Path regionFile(int rx, int rz) {
		return dimDir.resolve("region").resolve(RegionFormat.regionFileName(rx, rz));
	}

	// ------------------------------------------------------------------ session

	@Test
	void bothRoutesRequireASession() {
		Result tile = h.send(remote("GET", TILE).query(where(0, 0, 1) + "&" + INHABITED));
		assertEquals(401, tile.status());
		assertEquals("unauthenticated", tile.error());
		Result values = h.send(remote("GET", VALUES).query("dim=" + DIM + "&x=0&z=0&" + INHABITED));
		assertEquals(401, values.status());
		assertEquals("unauthenticated", values.error());
		assertNull(tile.response.headers().get("ETag"));
	}

	// ------------------------------------------------------------------ validation

	static Stream<String> invalidOverlays() {
		return Stream.of(
				// type
				"min=990&max=1040", "type=Nope&min=990&max=1040", "type=&min=990&max=1040",
				"type=Script&min=1&max=2", "type=SCRIPT&min=1&max=2", "type=InhabitedTime&min=990&max=1040&type=Timestamp",
				// bounds
				"type=InhabitedTime&max=1040", "type=InhabitedTime&min=990", "type=InhabitedTime&min=abc&max=1040",
				"type=InhabitedTime&min=990&max=", "type=InhabitedTime&min=1040&max=990",
				"type=InhabitedTime&min=990&max=990", "type=InhabitedTime&min=99999999999&max=100000000000",
				"type=InhabitedTime&min=1%20parsec&max=1040", "type=InhabitedTime&min=1%20year&max=99999999999%20years",
				"type=%23Entities&min=-1&max=10", "type=DataVersion&min=-5&max=10",
				"type=Timestamp&min=2024-13-45&max=2030-01-01", "type=Timestamp&min=99999999-01-01&max=2030-01-01",
				"type=Timestamp&min=yesterday&max=2030-01-01",
				// hue
				INHABITED + "&minHue=1.5", INHABITED + "&minHue=-0.1", INHABITED + "&minHue=abc",
				INHABITED + "&minHue=NaN", INHABITED + "&minHue=Infinity", INHABITED + "&maxHue=2",
				INHABITED + "&maxHue=-1", INHABITED + "&maxHue=", INHABITED + "&maxHue=1e40",
				// zone
				INHABITED + "&zone=Mars/Base", INHABITED + "&zone=",
				// data
				"type=%23Blocks&min=1&max=10", "type=%23Blocks&min=1&max=10&data=", "type=%23Blocks&min=1&max=10&data=Bad%20Name!",
				"type=%23Blocks&min=1&max=10&data=a,,b", "type=Path&min=0&max=10", "type=Path&min=0&max=10&data=bogus",
				"type=Path&min=0&max=10&data=nowhere/x", "type=Path&min=0&max=10&data=region/",
				"type=Path&min=0&max=10&data=region//x", "type=Path&min=0&max=10&data=region/a%5Cb");
	}

	@ParameterizedTest
	@MethodSource("invalidOverlays")
	void anInvalidOverlayIsRefusedBy400ForTilesAndValues(String overlay) {
		Result tile = tile(0, 0, 1, overlay);
		assertEquals(400, tile.status(), overlay + " -> " + tile);
		assertEquals("bad_overlay", tile.error(), overlay);
		Result values = values(0, 0, overlay);
		assertEquals(400, values.status(), overlay + " -> " + values);
		assertEquals("bad_overlay", values.error(), overlay);
		// Validation comes before any world access, even for a region that does not exist.
		assertEquals(400, tile(40, 40, 1, overlay).status(), overlay);
		assertEquals(400, values(40, 40, overlay).status(), overlay);
	}

	static Stream<String> invalidTileLocations() {
		String o = INHABITED;
		return Stream.of("x=0&z=0&scale=1&" + o, "dim=minecraft:the_end&x=0&z=0&scale=1&" + o,
				"dim=" + DIM + "&z=0&scale=1&" + o, "dim=" + DIM + "&x=0&scale=1&" + o,
				"dim=" + DIM + "&x=0&z=0&" + o, "dim=" + DIM + "&x=abc&z=0&scale=1&" + o,
				"dim=" + DIM + "&x=01&z=0&scale=1&" + o, "dim=" + DIM + "&x=-0&z=0&scale=1&" + o,
				"dim=" + DIM + "&x=0.5&z=0&scale=1&" + o, "dim=" + DIM + "&x=0&z=9999999&scale=1&" + o,
				"dim=" + DIM + "&x=-9999999&z=0&scale=1&" + o, "dim=" + DIM + "&x=0&z=0&scale=0&" + o,
				"dim=" + DIM + "&x=0&z=0&scale=3&" + o, "dim=" + DIM + "&x=0&z=0&scale=6&" + o,
				"dim=" + DIM + "&x=0&z=0&scale=32&" + o, "dim=" + DIM + "&x=0&z=0&scale=-1&" + o,
				"dim=" + DIM + "&x=0&z=0&scale=2.0&" + o, "dim=" + DIM + "&dim=" + DIM + "&x=0&z=0&scale=1&" + o,
				"dim=" + DIM + "&x=0&x=1&z=0&scale=1&" + o, "dim=../..&x=0&z=0&scale=1&" + o);
	}

	@ParameterizedTest
	@MethodSource("invalidTileLocations")
	void badTileLocationsAreRefusedBy400(String query) {
		Result r = tileQ(query);
		assertEquals(400, r.status(), query + " -> " + r);
		assertEquals("bad_overlay", r.error(), query);
	}

	@ParameterizedTest
	@ValueSource(strings = {"x=0&z=0", "dim=minecraft:the_end&x=0&z=0", "dim=minecraft:the_nether&z=0",
			"dim=minecraft:the_nether&x=0", "dim=minecraft:the_nether&x=abc&z=0", "dim=minecraft:the_nether&x=01&z=0",
			"dim=minecraft:the_nether&x=0&z=9999999", "dim=minecraft:the_nether&x=0&z=0&x=1", "dim=../..&x=0&z=0"})
	void badValueLocationsAreRefusedBy400(String location) {
		Result r = valuesQ(location + "&" + INHABITED);
		assertEquals(400, r.status(), location + " -> " + r);
		assertEquals("bad_overlay", r.error(), location);
	}

	@ParameterizedTest
	@ValueSource(ints = {1, 2, 4, 8, 16})
	void everyPowerOfTwoScaleIsAccepted(int scale) {
		assertEquals(200, tile(0, 0, scale, INHABITED).status());
	}

	@Test
	void aScriptOverlayNeverRunsAnything() {
		for (String type : new String[] {"Script", "script", "SCRIPT"}) {
			Result r = tile(0, 0, 1, "type=" + type + "&min=0&max=10&data=print(1)");
			assertEquals(400, r.status(), type);
			assertEquals("bad_overlay", r.error());
		}
		assertEquals(400, values(0, 0, "type=Script&min=0&max=10").status());
	}

	@Test
	void everyTypeNameSpellingOfTheDefinitionIsAccepted() {
		// Display name, constant name and compact lower case name denote the same type.
		for (String type : new String[] {"InhabitedTime", "INHABITED_TIME", "inhabitedtime"}) {
			Result r = values(0, 0, "type=" + type + "&min=990&max=1040");
			assertEquals(200, r.status(), type + " -> " + r);
			assertDecimal(valueArray(r), 0, "1000");
		}
	}

	// ------------------------------------------------------------------ absent regions

	@Test
	void aMissingRegionAnswers204() {
		for (int[] region : new int[][] {{5, 5}, {-7, 3}, {RegionFormat.MAX_REGION_COORD, -RegionFormat.MAX_REGION_COORD}}) {
			Result r = tile(region[0], region[1], 1, INHABITED);
			assertEquals(204, r.status(), r.toString());
			assertEquals(0, r.response.body().length);
		}
	}

	@Test
	void aRegionWithoutAnyValueAnswers204AndHasNullValues() throws IOException {
		// Valid region file without chunks.
		RegionFiles.write(dimDir.resolve("region"), 8, 8);
		// Zero length file.
		Files.createDirectories(dimDir.resolve("region"));
		Files.write(regionFile(9, 9), new byte[0]);
		// Chunks that cannot be decoded.
		RegionFiles.write(dimDir.resolve("region"), 10, 10, 0, 1);
		// File that is not a region at all.
		Files.write(regionFile(11, 11), new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10});
		for (int r = 8; r <= 11; r++) {
			Result tile = tile(r, r, 1, INHABITED);
			assertEquals(204, tile.status(), r + " -> " + tile);
			Result values = values(r, r, INHABITED);
			JsonArray array = valueArray(values);
			for (int i = 0; i < 1024; i++) {
				assertNullAt(array, i);
			}
		}
		assertEquals("ok", values(8, 8, INHABITED).json().get("status").getAsString());
		assertEquals("missing", values(9, 9, INHABITED).json().get("status").getAsString());
		JsonObject garbage = values(10, 10, INHABITED).json();
		assertEquals("ok", garbage.get("status").getAsString());
		assertEquals(2, garbage.get("unreadable").getAsInt());
		assertEquals("unreadable", values(11, 11, INHABITED).json().get("status").getAsString());
	}

	@Test
	void theValuesOfAMissingRegionAreAllNull() {
		Result r = values(5, 5, INHABITED);
		JsonArray array = valueArray(r);
		for (int i = 0; i < 1024; i++) {
			assertNullAt(array, i);
		}
		assertEquals("missing", r.json().get("status").getAsString());
		assertEquals(0, r.json().get("unreadable").getAsInt());
		assertEquals(0, r.json().get("unsupported").getAsInt());
		assertEquals("no-store", r.header("Cache-Control"));
	}

	// ------------------------------------------------------------------ tile contents

	@ParameterizedTest
	@ValueSource(ints = {1, 2, 4, 8, 16})
	void thePngHasTheSizeOfTheRegionTileAndTheColorsOfTheValues(int scale) throws IOException {
		Result r = tile(0, 0, scale, INHABITED);
		assertEquals(200, r.status(), r.toString());
		assertEquals("image/png", r.response.contentType());
		BufferedImage image = decode(r);
		assertPixels(image, scale, INHABITED_OVERLAY, inhabitedValues());

		// Same size as the map tile of the region at that scale.
		Result base = h.getQ(alice, "/api/tile?" + where(0, 0, scale));
		assertEquals(200, base.status(), base.toString());
		BufferedImage map = ImageIO.read(new ByteArrayInputStream(base.response.body()));
		assertEquals(map.getWidth(), image.getWidth());
		assertEquals(map.getHeight(), image.getHeight());
		assertEquals(OverlayColors.regionPixels(scale), image.getWidth());
	}

	@Test
	void chunksOfNegativeRegionsLandAtTheirLocalPosition() throws IOException {
		Overlay overlay = INHABITED_OVERLAY;
		BufferedImage image = decode(tile(-1, -1, 1, INHABITED));
		Map<Integer, Long> expected = new LinkedHashMap<>();
		expected.put(31, 1031L);
		expected.put(1023, 1000L + 1023);
		assertPixels(image, 1, overlay, expected);
	}

	@Test
	void theHueParametersChangeTheColors() throws IOException {
		String query = INHABITED + "&minHue=0.1&maxHue=0.9";
		Overlay overlay = Overlay.parse(OverlayType.INHABITED_TIME, true, "990", "1040", 0.1f, 0.9f, null, ZoneOffset.UTC);
		BufferedImage image = decode(tile(0, 0, 4, query));
		assertPixels(image, 4, overlay, inhabitedValues());
		BufferedImage plain = decode(tile(0, 0, 4, INHABITED));
		assertNotEquals(plain.getRGB(0, 0), image.getRGB(0, 0));
	}

	@Test
	void aValueAtOrBeyondTheBoundsGetsTheEndColors() throws IOException {
		// Bounds that the values are below / above.
		String low = "type=InhabitedTime&min=5000&max=6000";
		BufferedImage image = decode(tile(0, 0, 1, low));
		assertPixels(image, 1, overlay(OverlayType.INHABITED_TIME, "5000", "6000"), inhabitedValues());
		String high = "type=InhabitedTime&min=0&max=10";
		assertPixels(decode(tile(0, 0, 1, high)), 1, overlay(OverlayType.INHABITED_TIME, "0", "10"), inhabitedValues());
	}

	@Test
	void durationBoundsAreUnderstood() throws IOException {
		// 1 minute = 1200 ticks; the fixture values (1000..1033) lie below the minimum of 2 minutes.
		String query = "type=InhabitedTime&min=1%20minute&max=1%20hour";
		Overlay overlay = overlay(OverlayType.INHABITED_TIME, "1 minute", "1 hour");
		assertPixels(decode(tile(0, 0, 8, query)), 8, overlay, inhabitedValues());
	}

	@Test
	void thePngIsNotAMapTile() throws IOException {
		BufferedImage image = decode(tile(0, 0, 1, INHABITED));
		// A chunk without value is transparent, not black or map-colored.
		assertEquals(0, image.getRGB(5 * 16 + 3, 5 * 16 + 3) >>> 24);
		assertEquals(255, image.getRGB(3, 3) >>> 24);
	}

	// ------------------------------------------------------------------ types

	@Test
	void entitiesAreCountedInTheEntitiesFolder() throws IOException {
		ChunkRegions.write(dimDir, 2, 0, DV, 1000, 0, 1, 2);
		Map<Integer, CompoundTag> entities = new LinkedHashMap<>();
		CompoundTag full = ChunkRegions.entitiesChunk(DV, 2 * 32, 0);
		int expected = full.getList("Entities").size();
		assertTrue(expected > 0);
		entities.put(0, full);
		CompoundTag empty = ChunkRegions.entitiesChunk(DV, 2 * 32 + 1, 0);
		empty.put("Entities", new ListTag());
		entities.put(1, empty);
		// Slot 2 has a region chunk but no entities chunk.
		writeRegion(dimDir.resolve("entities"), 2, 0, entities, i -> 1);

		Result r = values(2, 0, "type=%23Entities&min=0&max=10");
		JsonArray values = valueArray(r);
		assertDecimal(values, 0, Integer.toString(expected));
		assertDecimal(values, 1, "0");
		assertDecimal(values, 2, "0");
		assertNullAt(values, 3);
		assertEquals("ok", r.json().get("status").getAsString());

		// The same call by display name and by constant name.
		assertDecimal(valueArray(values(2, 0, "type=ENTITY_AMOUNT&min=0&max=10")), 0, Integer.toString(expected));
		// And the tile colors follow.
		Map<Integer, Long> colors = new LinkedHashMap<>();
		colors.put(0, (long) expected);
		colors.put(1, 0L);
		colors.put(2, 0L);
		assertPixels(decode(tile(2, 0, 2, "type=%23Entities&min=0&max=10")), 2, overlay(OverlayType.ENTITY_AMOUNT, "0", "10"),
				colors);
	}

	@Test
	void theEntitiesFolderIsReadFromTheRightRegionOnly() throws IOException {
		// Region 3.0 has region chunks but its entities file belongs to region 4.0.
		ChunkRegions.writeRegionOnly(dimDir, 3, 0, DV, 1000, 0);
		ChunkRegions.write(dimDir, 4, 0, DV, 1000, 0);
		Result r = values(3, 0, "type=%23Entities&min=0&max=10");
		assertDecimal(valueArray(r), 0, "0");
		assertDecimal(valueArray(values(4, 0, "type=%23Entities&min=0&max=10")), 0,
				Integer.toString(ChunkRegions.entitiesChunk(DV, 4 * 32, 0).getList("Entities").size()));
	}

	@Test
	void theHeaderTimestampIsTheValueOfATimestampOverlay() throws IOException {
		Result r = values(0, 0, "type=Timestamp&min=1600000000&max=1800000000");
		JsonArray values = valueArray(r);
		for (int index : INDICES) {
			assertDecimal(values, index, Long.toString(ChunkRegions.TIMESTAMP_BASE + index));
		}
		assertNullAt(values, 3);
		Overlay overlay = overlay(OverlayType.TIMESTAMP, "1600000000", "1800000000");
		Map<Integer, Long> expected = new LinkedHashMap<>();
		for (int index : INDICES) {
			expected.put(index, (long) ChunkRegions.TIMESTAMP_BASE + index);
		}
		assertPixels(decode(tile(0, 0, 2, "type=Timestamp&min=1600000000&max=1800000000")), 2, overlay, expected);
	}

	@Test
	void timestampBoundsMayBeDatesInAZone() throws IOException {
		String query = "type=Timestamp&min=2023-01-01&max=2027-01-01&zone=Europe/Berlin";
		Overlay overlay = Overlay.parse(OverlayType.TIMESTAMP, true, "2023-01-01", "2027-01-01",
				Overlay.DEFAULT_MIN_HUE, Overlay.DEFAULT_MAX_HUE, null, ZoneId.of("Europe/Berlin"));
		Map<Integer, Long> expected = new LinkedHashMap<>();
		for (int index : INDICES) {
			expected.put(index, (long) ChunkRegions.TIMESTAMP_BASE + index);
		}
		assertPixels(decode(tile(0, 0, 4, query)), 4, overlay, expected);
		// The zone moves the bounds, so it is part of the cache key.
		String other = tile(0, 0, 4, query).header("ETag");
		String utc = tile(0, 0, 4, "type=Timestamp&min=2023-01-01&max=2027-01-01&zone=UTC").header("ETag");
		assertNotEquals(other, utc);
	}

	@Test
	void valuesBeyond2Pow53AreExactDecimalStrings() throws IOException {
		long big = (1L << 53) + 1;
		long[] lastUpdates = {big, Long.MAX_VALUE, Long.MIN_VALUE, -big, (1L << 53) - 1, 0};
		Map<Integer, CompoundTag> roots = new LinkedHashMap<>();
		for (int i = 0; i < lastUpdates.length; i++) {
			CompoundTag root = ChunkRegions.regionChunk(DV, 5 * 32 + i, 5 * 32, 7);
			root.putLong("LastUpdate", lastUpdates[i]);
			// The same value in InhabitedTime
			root.putLong("InhabitedTime", lastUpdates[i]);
			roots.put(i, root);
		}
		writeRegion(dimDir.resolve("region"), 5, 5, roots, i -> ChunkRegions.TIMESTAMP_BASE);

		for (String type : new String[] {"LastUpdate", "InhabitedTime"}) {
			Result r = values(5, 5, "type=" + type + "&min=0&max=100");
			JsonArray values = valueArray(r);
			for (int i = 0; i < lastUpdates.length; i++) {
				assertDecimal(values, i, Long.toString(lastUpdates[i]));
			}
			assertNullAt(values, lastUpdates.length);
			// The tile renders the same chunks: end colors for the huge values, no overflow or wrap-around.
			Overlay overlay = overlay(type.equals("LastUpdate") ? OverlayType.LAST_UPDATE : OverlayType.INHABITED_TIME, "0", "100");
			Map<Integer, Long> expected = new LinkedHashMap<>();
			for (int i = 0; i < lastUpdates.length; i++) {
				expected.put(i, lastUpdates[i]);
			}
			assertPixels(decode(tile(5, 5, 16, "type=" + type + "&min=0&max=100")), 16, overlay, expected);
		}
	}

	@Test
	void theLargestHeaderTimestampIsExact() throws IOException {
		Map<Integer, CompoundTag> roots = new LinkedHashMap<>();
		roots.put(0, ChunkRegions.regionChunk(DV, 6 * 32, 0, 1));
		roots.put(1, ChunkRegions.regionChunk(DV, 6 * 32 + 1, 0, 1));
		roots.put(2, ChunkRegions.regionChunk(DV, 6 * 32 + 2, 0, 1));
		writeRegion(dimDir.resolve("region"), 6, 0, roots, i -> i == 0 ? Integer.MAX_VALUE : i == 1 ? 0 : 1);
		JsonArray values = valueArray(values(6, 0, "type=Timestamp&min=0&max=2000000000"));
		assertDecimal(values, 0, "2147483647");
		assertDecimal(values, 1, "0");
		assertDecimal(values, 2, "1");
	}

	@Test
	void blockAmountsComeFromTheSections() {
		// Section -4: i % 3 selects stone, deepslate, oak log of 4096 blocks; section -3 is uniform stone (4096);
		// section 0 holds one chest.
		String stone = "type=%23Blocks&min=0&max=10000&data=minecraft:stone";
		assertDecimal(valueArray(values(0, 0, stone)), 0, "5462");
		assertDecimal(valueArray(values(0, 0, "type=%23Blocks&min=0&max=10000&data=chest")), 0, "1");
		assertDecimal(valueArray(values(0, 0, "type=%23Blocks&min=0&max=10000&data=stone%2C%20deepslate")), 0, "6827");
		assertDecimal(valueArray(values(0, 0, "type=%23Blocks&min=0&max=10000&data=minecraft:nothing")), 0, "0");
		assertDecimal(valueArray(values(0, 0, "type=%23Blocks&min=0&max=10000&data='minecraft:oak_log'")), 0, "1365");
	}

	@Test
	void otherTypesReadTheirChunkTags() {
		assertDecimal(valueArray(values(0, 0, "type=DataVersion&min=0&max=10000")), 0, Integer.toString(DV));
		assertDecimal(valueArray(values(0, 0, "type=%23TileEntities&min=0&max=10")), 0, "1");
		JsonArray average = valueArray(values(0, 0, "type=AverageHeight&min=-64&max=320"));
		long height = Long.parseLong(average.get(0).getAsString());
		assertTrue(height >= -40 && height <= -20, "the fixture surface is stone at the top of section -3: " + height);
	}

	@Test
	void aPathOverlayEvaluatesTheNbtPath() throws IOException {
		JsonArray xPos = valueArray(values(0, 0, "type=Path&min=-100&max=100&data=region/xPos"));
		assertDecimal(xPos, 0, "0");
		assertDecimal(xPos, 1, "1");
		assertDecimal(xPos, 2, "2");
		assertDecimal(xPos, 33, "1");
		assertDecimal(valueArray(values(-1, -1, "type=Path&min=-100&max=100&data=region/xPos")), 31, "-1");
		assertDecimal(valueArray(values(0, 0, "type=Path&min=0&max=100&data=region/sections.size")), 0, "24");
		assertDecimal(valueArray(values(0, 0, "type=Path&min=0&max=100&data=region/sections/%5B0%5D/Y")), 0, "-4");
		assertDecimal(valueArray(values(0, 0, "type=Path&min=0&max=100&data=region/InhabitedTime")), 2, "1002");
		// A path that leads nowhere gives 0, not "no value".
		assertDecimal(valueArray(values(0, 0, "type=Path&min=0&max=100&data=region/nothing/here")), 0, "0");

		Overlay overlay = Overlay.parse(OverlayType.PATH, true, "-100", "100", Overlay.DEFAULT_MIN_HUE,
				Overlay.DEFAULT_MAX_HUE, "region/xPos", ZoneOffset.UTC);
		Map<Integer, Long> expected = new LinkedHashMap<>();
		expected.put(0, 0L);
		expected.put(1, 1L);
		expected.put(2, 2L);
		expected.put(33, 1L);
		assertPixels(decode(tile(0, 0, 4, "type=Path&min=-100&max=100&data=region/xPos")), 4, overlay, expected);
	}

	@Test
	void aPathMayLeadIntoTheEntitiesAndPoiParts() {
		JsonArray position = valueArray(values(0, 0, "type=Path&min=0&max=10&data=entities/Position.size"));
		assertDecimal(position, 0, "2");
		JsonArray x = valueArray(values(0, 0, "type=Path&min=-100&max=100&data=entities/DataVersion"));
		assertDecimal(x, 0, Integer.toString(DV));
		JsonArray poi = valueArray(values(0, 0, "type=Path&min=0&max=10&data=poi/DataVersion"));
		assertDecimal(poi, 0, Integer.toString(DV));
	}

	// ------------------------------------------------------------------ cache and ETag

	@Test
	void theSameOverlayHasAStableETagAnd304() throws IOException {
		Result first = tile(0, 0, 4, INHABITED);
		assertEquals(200, first.status());
		String etag = first.header("ETag");
		assertNotNull(etag);
		assertTrue(etag.matches("\"[0-9a-f]{24}\""), etag);
		assertEquals("private, no-cache", first.header("Cache-Control"));

		Result again = tile(0, 0, 4, INHABITED);
		assertEquals(etag, again.header("ETag"));
		assertArrayEquals(first.response.body(), again.response.body());

		Result notModified = withIfNoneMatch(where(0, 0, 4) + "&" + INHABITED, etag);
		assertEquals(304, notModified.status(), notModified.toString());
		assertEquals(0, notModified.response.body().length);
		assertEquals(etag, notModified.header("ETag"));
		assertEquals("private, no-cache", notModified.header("Cache-Control"));

		Result stale = withIfNoneMatch(where(0, 0, 4) + "&" + INHABITED, "\"0000\"");
		assertEquals(200, stale.status());
		assertArrayEquals(first.response.body(), stale.response.body());

		// The parameter order does not matter.
		Result reordered = tileQ("type=InhabitedTime&max=1040&min=990&scale=4&z=0&x=0&dim=" + DIM);
		assertEquals(etag, reordered.header("ETag"));
	}

	@Test
	void aNotModifiedAnswerStillNeedsASession() {
		String etag = tile(0, 0, 4, INHABITED).header("ETag");
		Result r = h.send(remote("GET", TILE).query(where(0, 0, 4) + "&" + INHABITED).header("if-none-match", etag));
		assertEquals(401, r.status());
	}

	@Test
	void aChangedRegionFileGivesANewETagAndNewPixels() throws IOException {
		Result before = tile(0, 0, 1, INHABITED);
		String etag = before.header("ETag");
		assertPixels(decode(before), 1, INHABITED_OVERLAY, inhabitedValues());

		// One more chunk: the file size changes; the modification time is set explicitly.
		ChunkRegions.write(dimDir, 0, 0, DV, 1000, 0, 1, 2, 33, 40);
		Files.setLastModifiedTime(regionFile(0, 0), FileTime.fromMillis(System.currentTimeMillis() + 3_600_000));

		Result after = tile(0, 0, 1, INHABITED);
		assertEquals(200, after.status());
		assertNotEquals(etag, after.header("ETag"));
		Map<Integer, Long> expected = inhabitedValues();
		expected.put(40, 1040L);
		assertPixels(decode(after), 1, INHABITED_OVERLAY, expected);
		// The old ETag no longer validates.
		assertEquals(200, withIfNoneMatch(where(0, 0, 1) + "&" + INHABITED, etag).status());
	}

	@Test
	void aTouchedFileWithTheSameSizeGivesANewETag() throws IOException {
		String etag = tile(0, 0, 8, INHABITED).header("ETag");
		Files.setLastModifiedTime(regionFile(0, 0), FileTime.fromMillis(System.currentTimeMillis() + 7_200_000));
		String touched = tile(0, 0, 8, INHABITED).header("ETag");
		assertNotEquals(etag, touched);
	}

	@Test
	void aChangeOfTheEntitiesOrPoiFileAlsoInvalidatesTheTile() throws IOException {
		String query = "type=%23Entities&min=0&max=10";
		String etag = tile(0, 0, 8, query).header("ETag");
		for (String folder : new String[] {"entities", "poi"}) {
			Path file = dimDir.resolve(folder).resolve(RegionFormat.regionFileName(0, 0));
			Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 3_600_000));
			String next = tile(0, 0, 8, query).header("ETag");
			assertNotEquals(etag, next, folder);
			etag = next;
		}
	}

	@Test
	void anEntitiesChangeShowsInTheTile() throws IOException {
		String query = "type=%23Entities&min=0&max=10";
		Overlay overlay = overlay(OverlayType.ENTITY_AMOUNT, "0", "10");
		Map<Integer, Long> expected = new LinkedHashMap<>();
		for (int index : INDICES) {
			expected.put(index, 4L);
		}
		int perChunk = ChunkRegions.entitiesChunk(DV, 0, 0).getList("Entities").size();
		expected.replaceAll((k, v) -> (long) perChunk);
		assertPixels(decode(tile(0, 0, 8, query)), 8, overlay, expected);

		Map<Integer, CompoundTag> entities = new LinkedHashMap<>();
		for (int index : INDICES) {
			CompoundTag chunk = ChunkRegions.entitiesChunk(DV, index & 31, index >> 5);
			chunk.put("Entities", new ListTag());
			entities.put(index, chunk);
		}
		writeRegion(dimDir.resolve("entities"), 0, 0, entities, i -> 2);
		Files.setLastModifiedTime(dimDir.resolve("entities").resolve(RegionFormat.regionFileName(0, 0)),
				FileTime.fromMillis(System.currentTimeMillis() + 3_600_000));
		expected.replaceAll((k, v) -> 0L);
		assertPixels(decode(tile(0, 0, 8, query)), 8, overlay, expected);
	}

	@Test
	void differentOverlayParametersGiveDifferentTiles() throws IOException {
		String[] variants = {INHABITED, "type=InhabitedTime&min=990&max=1100", "type=InhabitedTime&min=980&max=1040",
				INHABITED + "&minHue=0.2", INHABITED + "&maxHue=0.5", INHABITED + "&zone=Europe/Berlin",
				"type=LastUpdate&min=990&max=1040", "type=Path&min=990&max=1040&data=region/InhabitedTime",
				"type=Path&min=990&max=1040&data=region/LastUpdate"};
		Set<String> etags = new HashSet<>();
		for (String variant : variants) {
			Result r = tile(0, 0, 1, variant);
			assertEquals(200, r.status(), variant + " -> " + r);
			assertTrue(etags.add(r.header("ETag")), "ETag must differ for " + variant);
		}
		// The scale and the region are part of the identity too.
		assertTrue(etags.add(tile(0, 0, 2, INHABITED).header("ETag")));
		assertTrue(etags.add(tile(-1, -1, 1, INHABITED).header("ETag")));

		// And the pixels differ where the definition changes the color.
		byte[] base = tile(0, 0, 1, INHABITED).response.body();
		assertFalse(java.util.Arrays.equals(base, tile(0, 0, 1, "type=InhabitedTime&min=990&max=1100").response.body()));
		assertFalse(java.util.Arrays.equals(base, tile(0, 0, 1, INHABITED + "&minHue=0.2").response.body()));
		// InhabitedTime and Path region/InhabitedTime show the same values with the same gradient.
		assertArrayEquals(base, tile(0, 0, 1, "type=Path&min=990&max=1040&data=region/InhabitedTime").response.body());
		// LastUpdate is 5678 in the fixture for chunks without own value: all end colors, a different image.
		assertFalse(java.util.Arrays.equals(base, tile(0, 0, 1, "type=LastUpdate&min=990&max=1040").response.body()));
	}

	@Test
	void anInvalidatedCacheDoesNotChangeTheAnswer() throws IOException {
		Result first = tile(0, 0, 2, INHABITED);
		tiles.invalidateAll();
		Result second = tile(0, 0, 2, INHABITED);
		assertEquals(first.header("ETag"), second.header("ETag"));
		assertArrayEquals(first.response.body(), second.response.body());
	}

	// ------------------------------------------------------------------ write gate

	@Test
	void whileTheDimensionIsWrittenTilesAndValuesAnswer503() throws Exception {
		gate.beginWrite(DIM, Duration.ofSeconds(1));
		try {
			Result tile = tile(0, 0, 1, INHABITED);
			assertEquals(503, tile.status(), tile.toString());
			assertEquals("busy", tile.error());
			assertEquals("2", tile.header("Retry-After"));
			Result values = values(0, 0, INHABITED);
			assertEquals(503, values.status(), values.toString());
			assertEquals("busy", values.error());
			assertEquals("5", values.header("Retry-After"));
			assertFalse(values.json().has("values"));

			// A request that is invalid stays a 400, a missing region is still not served as data.
			assertEquals(400, tile(0, 0, 1, "type=Nope&min=1&max=2").status());
			assertEquals(400, values(0, 0, "type=Nope&min=1&max=2").status());
		} finally {
			gate.endWrite();
		}
		// Nothing was cached from the refused request.
		Result tile = tile(0, 0, 1, INHABITED);
		assertEquals(200, tile.status());
		assertPixels(decode(tile), 1, INHABITED_OVERLAY, inhabitedValues());
		assertDecimal(valueArray(values(0, 0, INHABITED)), 0, "1000");
	}

	@Test
	void aWriteToOneDimensionDoesNotBlockTheOther() throws Exception {
		gate.beginWrite(DIM, Duration.ofSeconds(1));
		try {
			String query = "dim=" + WorldApiHarness.OVERWORLD + "&x=-1&z=-1&scale=16&type=DataVersion&min=0&max=100000";
			Result tile = tileQ(query);
			assertNotEquals(503, tile.status(), tile.toString());
			Result values = valuesQ("dim=" + WorldApiHarness.OVERWORLD + "&x=-1&z=-1&type=DataVersion&min=0&max=100000");
			assertEquals(200, values.status(), values.toString());
		} finally {
			gate.endWrite();
		}
	}

	@Test
	void theTileServiceAnswersAbsentPngAndBusyDirectly() throws Exception {
		assertInstanceOf(TileService.Tile.Absent.class, tiles.overlay(DIM, 5, 5, 1, INHABITED_OVERLAY, "k"));
		TileService.Tile png = tiles.overlay(DIM, 0, 0, 1, INHABITED_OVERLAY, "k");
		assertInstanceOf(TileService.Tile.Png.class, png);
		assertEquals(512, ImageIO.read(new ByteArrayInputStream(((TileService.Tile.Png) png).bytes())).getWidth());
		gate.beginWrite(DIM, Duration.ofSeconds(1));
		try {
			assertInstanceOf(TileService.Tile.Busy.class, tiles.overlay(DIM, 0, 0, 2, INHABITED_OVERLAY, "other"));
		} finally {
			gate.endWrite();
		}
	}

	// ------------------------------------------------------------------ the world is never changed

	@Test
	void readingOverlaysNeverChangesTheWorldFiles() throws IOException {
		Path file = regionFile(0, 0);
		byte[] before = Files.readAllBytes(file);
		FileTime time = Files.getLastModifiedTime(file);
		tile(0, 0, 1, INHABITED);
		values(0, 0, INHABITED);
		tile(0, 0, 1, "type=%23Entities&min=0&max=10");
		assertArrayEquals(before, Files.readAllBytes(file));
		assertEquals(time, Files.getLastModifiedTime(file));
		assertTrue(h.bridge.flushes.isEmpty(), "overlays read live, they never flush the world");
	}
}
