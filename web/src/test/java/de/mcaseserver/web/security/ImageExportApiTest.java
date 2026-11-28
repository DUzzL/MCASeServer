package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.google.gson.JsonObject;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.api.ExportApi;
import de.mcaseserver.web.api.FilterApi;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import de.mcaseserver.web.testsupport.ChunkRegions;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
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
 * {@code POST /api/image-export} (selection as one PNG, optionally with an overlay) and the download of the
 * {@code .png} through {@code /api/exports/download}.
 */
@Timeout(180)
class ImageExportApiTest {
	private static final String DIM = WorldApiHarness.NETHER;
	private static final String IMAGE = ExportApi.IMAGE_PATH;
	private static final String DOWNLOAD = "/api/exports/download";
	private static final int DV = ChunkRegions.DV_26_3;
	private static final Duration RETENTION = Duration.ofHours(2);
	private static final long UNLIMITED = 1L << 40;

	@TempDir
	Path dir;
	WorldApiHarness w;
	SecurityHarness h;
	WriteGate gate;
	Sess alice;
	Path dimDir;
	Path exportDir;

	@BeforeEach
	void setUp() throws IOException {
		w = new WorldApiHarness(dir);
		h = w.h;
		gate = new WriteGate();
		dimDir = w.netherDir;
		exportDir = dir.resolve("data").resolve("exports");
		alice = h.tokenSession(ALICE);
		// Region 0.0: chunks 0, 1, 2 and 33 (x = 1, z = 1); region 1.0: chunks 0 and 1; values are 1000 + index.
		ChunkRegions.write(dimDir, 0, 0, DV, 1000, 0, 1, 2, 33);
		ChunkRegions.write(dimDir, 1, 0, DV, 1000, 0, 1);
		start(UNLIMITED);
	}

	@AfterEach
	void tearDown() {
		w.close();
	}

	private FilterApi filter;

	/** Registers the export (and filter) routes; the harness registers nothing of its own for them. */
	private ExportApi start(long maxExportBytes) {
		ExportApi api = new ExportApi(h.bridge, w.paths, w.jobs, h.events, exportDir, RETENTION, maxExportBytes, 32 << 20,
				50.0, gate, h.clock);
		api.register(h.router);
		filter = new FilterApi(h.bridge, w.paths, w.jobs, 32 << 20, 50.0, gate, h.clock);
		filter.register(h.router);
		api.useFilterResults(filter);
		return api;
	}

	// ------------------------------------------------------------------ helpers

	private static Selection chunks(int... xz) {
		Selection selection = new Selection();
		for (int i = 0; i < xz.length; i += 2) {
			selection.addChunk(new ChunkCoord(xz[i], xz[i + 1]));
		}
		return selection;
	}

	private static String encoded(Selection selection) {
		return Base64.getEncoder().encodeToString(SelectionCodec.encode(selection));
	}

	private static JsonObject body(Selection selection, Object scale) {
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("selection", encoded(selection));
		if (scale instanceof Number n) {
			body.addProperty("scale", n);
		} else if (scale != null) {
			body.addProperty("scale", scale.toString());
		}
		return body;
	}

	private static JsonObject overlayJson(String type, String min, String max) {
		JsonObject overlay = new JsonObject();
		overlay.addProperty("type", type);
		overlay.addProperty("min", min);
		overlay.addProperty("max", max);
		return overlay;
	}

	private JsonObject awaitJob(String id) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
		while (System.nanoTime() < deadline) {
			JobManager.Snapshot job = w.jobs.get(id);
			if (job != null && job.finished() != null) {
				return JobManager.toJson(job);
			}
			sleep(5);
		}
		throw new AssertionError("job " + id + " did not finish: " + w.jobs.get(id));
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	private JsonObject job(JsonObject body) {
		Result r = h.post(alice, IMAGE, body.toString());
		assertEquals(202, r.status(), r.toString());
		return awaitJob(r.json().get("id").getAsString());
	}

	private JsonObject ok(JsonObject body) {
		JsonObject job = job(body);
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		return job.getAsJsonObject("result");
	}

	private Path pngOf(JsonObject result) {
		return exportDir.resolve(result.get("exportId").getAsString() + ".png");
	}

	private BufferedImage image(JsonObject result) throws IOException {
		BufferedImage image = ImageIO.read(pngOf(result).toFile());
		assertNotNull(image, "the export is a PNG");
		return image;
	}

	private Set<String> exportDirFiles() throws IOException {
		Set<String> names = new TreeSet<>();
		if (Files.isDirectory(exportDir)) {
			try (Stream<Path> list = Files.list(exportDir)) {
				list.forEach(p -> names.add(p.getFileName().toString()));
			}
		}
		return names;
	}

	private Result download(Sess session, String id) {
		return h.getQ(session, DOWNLOAD + "?id=" + id);
	}

	private static int alpha(int argb) {
		return argb >>> 24;
	}

	private static boolean transparent(BufferedImage image, int x0, int y0, int width, int height) {
		for (int y = y0; y < y0 + height; y++) {
			for (int x = x0; x < x0 + width; x++) {
				if (alpha(image.getRGB(x, y)) != 0) {
					return false;
				}
			}
		}
		return true;
	}

	private static boolean sameBlock(BufferedImage a, BufferedImage b, int ax, int ay, int bx, int by, int size) {
		for (int y = 0; y < size; y++) {
			for (int x = 0; x < size; x++) {
				if (a.getRGB(ax + x, ay + y) != b.getRGB(bx + x, by + y)) {
					return false;
				}
			}
		}
		return true;
	}

	// ------------------------------------------------------------------ authentication and CSRF

	@Test
	void bothRoutesRequireASession() {
		Result export = h.send(remote("POST", IMAGE).body(body(chunks(0, 0), 1).toString()));
		assertEquals(401, export.status());
		assertEquals("unauthenticated", export.error());
		Result download = h.send(remote("GET", DOWNLOAD).query("id=" + "0".repeat(32)));
		assertEquals(401, download.status());
		assertEquals(0, w.jobs.list().size(), "an unauthenticated request must not create a job");
		assertTrue(h.events.ofType("export.created").isEmpty());
	}

	@Test
	void postNeedsTheCsrfToken() {
		String cookie = alice.cookieName() + "=" + alice.rawId();
		String json = body(chunks(0, 0), 1).toString();
		Result missing = h.send(remote("POST", IMAGE).cookie(cookie).body(json));
		assertEquals(403, missing.status());
		assertEquals("csrf_rejected", missing.error());
		Result wrong = h.send(remote("POST", IMAGE).cookie(cookie).header("x-csrf-token", "0".repeat(alice.csrf().length()))
				.body(json));
		assertEquals(403, wrong.status());
		assertEquals(0, w.jobs.list().size());
		assertTrue(h.bridge.flushes.isEmpty());
	}

	// ------------------------------------------------------------------ validation

	static Stream<Object> badScales() {
		return Stream.of(0, 3, 5, 6, 7, 9, 12, 17, 32, 64, 1024, -1, -2, -16, 2.5, 4.0000001, "4", "x", "", true);
	}

	@ParameterizedTest
	@MethodSource("badScales")
	void aBadScaleIsRefusedWith400(Object scale) {
		JsonObject body = body(chunks(0, 0), null);
		switch (scale) {
			case Number n -> body.addProperty("scale", n);
			case Boolean b -> body.addProperty("scale", b);
			default -> body.addProperty("scale", scale.toString());
		}
		Result r = h.post(alice, IMAGE, body.toString());
		assertEquals(400, r.status(), scale + " -> " + r);
		assertEquals("bad_image_request", r.error(), String.valueOf(scale));
		assertEquals(0, w.jobs.list().size());
		assertTrue(h.bridge.flushes.isEmpty());
	}

	@Test
	void aMissingScaleIsRefused() {
		Result r = h.post(alice, IMAGE, body(chunks(0, 0), null).toString());
		assertEquals(400, r.status());
		assertEquals("bad_image_request", r.error());
		JsonObject nullScale = body(chunks(0, 0), null);
		nullScale.add("scale", com.google.gson.JsonNull.INSTANCE);
		assertEquals("bad_image_request", h.post(alice, IMAGE, nullScale.toString()).error());
	}

	@ParameterizedTest
	@ValueSource(strings = {"\"height\":320", "\"height\":-65", "\"height\":1000", "\"height\":2147483648", "\"height\":1.5",
			"\"height\":\"100\"", "\"height\":true", "\"height\":[]", "\"mode\":\"CAVES\"", "\"mode\":\"\"",
			"\"mode\":\"foo\"", "\"mode\":\"default \"", "\"mode\":\"layers\""})
	void aBadHeightOrModeIsRefusedWith400(String field) {
		String json = body(chunks(0, 0), 1).toString();
		json = json.substring(0, json.length() - 1) + "," + field + "}";
		Result r = h.post(alice, IMAGE, json);
		assertEquals(400, r.status(), field + " -> " + r);
		assertEquals("bad_image_request", r.error(), field);
		assertEquals(0, w.jobs.list().size());
		assertTrue(h.bridge.flushes.isEmpty());
	}

	@Test
	void anUnknownOrMissingDimensionIsRefused() {
		JsonObject unknown = body(chunks(0, 0), 1);
		unknown.addProperty("dimension", "minecraft:the_end");
		assertEquals("bad_image_request", h.post(alice, IMAGE, unknown.toString()).error());
		JsonObject missing = body(chunks(0, 0), 1);
		missing.remove("dimension");
		assertEquals("bad_image_request", h.post(alice, IMAGE, missing.toString()).error());
		JsonObject traversal = body(chunks(0, 0), 1);
		traversal.addProperty("dimension", "../world");
		assertEquals(400, h.post(alice, IMAGE, traversal.toString()).status());
		assertEquals(0, w.jobs.list().size());
	}

	@Test
	void anEmptyOrBrokenSelectionIsRefused() {
		Result empty = h.post(alice, IMAGE, body(new Selection(), 1).toString());
		assertEquals(400, empty.status());
		assertEquals("empty_selection", empty.error());
		for (String selection : new String[] {"", "!!!", "AAAA", Base64.getEncoder().encodeToString(new byte[] {2, 0, 0, 0, 0, 0})}) {
			JsonObject body = body(chunks(0, 0), 1);
			body.addProperty("selection", selection);
			Result r = h.post(alice, IMAGE, body.toString());
			assertEquals(400, r.status(), selection + " -> " + r);
			assertEquals("bad_selection", r.error(), selection);
		}
		JsonObject noSelection = body(chunks(0, 0), 1);
		noSelection.remove("selection");
		assertEquals(400, h.post(alice, IMAGE, noSelection.toString()).status());
		JsonObject numeric = body(chunks(0, 0), 1);
		numeric.addProperty("selection", 12);
		assertEquals(400, h.post(alice, IMAGE, numeric.toString()).status());
		for (String raw : new String[] {"", "{}", "[]", "not json", "{\"dimension\":5}"}) {
			assertEquals(400, h.post(alice, IMAGE, raw).status(), raw);
		}
		assertEquals(0, w.jobs.list().size());
		assertTrue(h.bridge.flushes.isEmpty());
	}

	static Stream<JsonObject> badOverlays() {
		JsonObject unknownType = overlayJson("Nope", "1", "2");
		JsonObject script = overlayJson("Script", "1", "2");
		JsonObject scriptConstant = overlayJson("SCRIPT", "1", "2");
		JsonObject noType = overlayJson("InhabitedTime", "1", "2");
		noType.remove("type");
		JsonObject noMin = overlayJson("InhabitedTime", "1", "2");
		noMin.remove("min");
		JsonObject noMax = overlayJson("InhabitedTime", "1", "2");
		noMax.remove("max");
		JsonObject inverted = overlayJson("InhabitedTime", "20", "10");
		JsonObject equal = overlayJson("InhabitedTime", "10", "10");
		JsonObject notNumber = overlayJson("InhabitedTime", "abc", "10");
		JsonObject negative = overlayJson("#Entities", "-1", "10");
		JsonObject zone = overlayJson("InhabitedTime", "1", "2");
		zone.addProperty("zone", "Mars/Base");
		JsonObject hugeHue = overlayJson("InhabitedTime", "1", "2");
		hugeHue.addProperty("minHue", 1e40);
		JsonObject badHueText = overlayJson("InhabitedTime", "1", "2");
		badHueText.addProperty("maxHue", "red");
		JsonObject blocksWithoutData = overlayJson("#Blocks", "1", "10");
		JsonObject blocksBadName = overlayJson("#Blocks", "1", "10");
		blocksBadName.addProperty("data", "Bad Name!");
		JsonObject pathWithoutData = overlayJson("Path", "0", "10");
		JsonObject pathBogus = overlayJson("Path", "0", "10");
		pathBogus.addProperty("data", "nowhere/x");
		JsonObject badDate = overlayJson("Timestamp", "2024-13-45", "2030-01-01");
		JsonObject numericType = new JsonObject();
		numericType.addProperty("type", 5);
		numericType.addProperty("min", "1");
		numericType.addProperty("max", "2");
		return Stream.of(unknownType, script, scriptConstant, noType, noMin, noMax, inverted, equal, notNumber, negative,
				zone, hugeHue, badHueText, blocksWithoutData, blocksBadName, pathWithoutData, pathBogus, badDate,
				numericType, new JsonObject());
	}

	@ParameterizedTest
	@MethodSource("badOverlays")
	void anInvalidOverlayIsRefusedWith400(JsonObject overlay) {
		JsonObject body = body(chunks(0, 0), 4);
		body.add("overlay", overlay);
		Result r = h.post(alice, IMAGE, body.toString());
		assertEquals(400, r.status(), overlay + " -> " + r);
		assertEquals("bad_overlay", r.error(), overlay.toString());
		assertEquals(0, w.jobs.list().size());
		assertTrue(h.bridge.flushes.isEmpty());
	}

	@Test
	void everyValidScaleModeAndHeightIsAccepted() {
		for (int scale : new int[] {1, 2, 4, 8, 16}) {
			assertEquals(202, h.post(alice, IMAGE, body(chunks(0, 0), scale).toString()).status(), "scale " + scale);
		}
		// An account keeps at most 8 exports, so the remaining requests come from other accounts.
		Sess bob = h.tokenSession(BOB);
		for (String mode : new String[] {"default", "caves", "layer"}) {
			JsonObject body = body(chunks(0, 0), 16);
			body.addProperty("mode", mode);
			body.addProperty("height", 100);
			assertEquals(202, h.post(bob, IMAGE, body.toString()).status(), mode);
		}
		Sess carol = h.tokenSession(SecurityHarness.CAROL);
		for (int height : new int[] {-64, 0, 319}) {
			JsonObject body = body(chunks(0, 0), 16);
			body.addProperty("height", height);
			assertEquals(202, h.post(carol, IMAGE, body.toString()).status(), "height " + height);
		}
	}

	// ------------------------------------------------------------------ the image

	@ParameterizedTest
	@ValueSource(ints = {1, 2, 4, 8, 16})
	void theImageIsTheBoundingBoxOfTheSelectionAtTheScale(int scale) throws IOException {
		// Chunks (0,0) and (2,1): three chunks wide and two chunks high.
		JsonObject result = ok(body(chunks(0, 0, 2, 1), scale));
		int chunkPixels = 16 / scale;
		BufferedImage image = image(result);
		assertEquals(3 * chunkPixels, image.getWidth());
		assertEquals(2 * chunkPixels, image.getHeight());
		assertEquals(image.getWidth(), result.get("width").getAsInt());
		assertEquals(image.getHeight(), result.get("height").getAsInt());
		assertEquals("image", result.get("operation").getAsString());
		assertEquals(DIM, result.get("dimension").getAsString());
		assertEquals(1, result.get("regionsDrawn").getAsInt());
		assertEquals(Files.size(pngOf(result)), result.get("archiveBytes").getAsLong());
		assertTrue(result.get("exportId").getAsString().matches("[0-9a-f]{32}"));
		assertNotNull(Instant.parse(result.get("expires").getAsString()));
		assertEquals(h.clock.instant().plus(RETENTION), Instant.parse(result.get("expires").getAsString()));
	}

	@Test
	void theBoundingBoxSpansRegionsAndNegativeCoordinates() throws IOException {
		// Chunks (-1,-1) and (33,2): 35 by 4 chunks across the regions -1.-1, 0.-1, -1.0, 0.0, 1.0.
		JsonObject result = ok(body(chunks(-1, -1, 33, 2), 8));
		BufferedImage image = image(result);
		assertEquals(35 * 2, image.getWidth());
		assertEquals(4 * 2, image.getHeight());
		// The selected corners are chunks without a rendered region or chunk: transparent.
		assertEquals(0, alpha(image.getRGB(0, 0)));
		assertTrue(result.get("regionsDrawn").getAsInt() >= 1);
	}

	@Test
	void aSingleChunkIsAnImageOfOneChunk() throws IOException {
		BufferedImage image = image(ok(body(chunks(0, 0), 1)));
		assertEquals(16, image.getWidth());
		assertEquals(16, image.getHeight());
		assertEquals(255, alpha(image.getRGB(8, 8)), "the chunk is rendered");
	}

	@Test
	void unselectedChunksAreTransparent() throws IOException {
		// Chunks 0 and 2 of region 0.0; chunk 1 between them exists in the world but is not selected.
		JsonObject result = ok(body(chunks(0, 0, 2, 0), 1));
		BufferedImage image = image(result);
		assertEquals(48, image.getWidth());
		assertEquals(16, image.getHeight());
		assertFalse(transparent(image, 0, 0, 16, 16), "chunk 0 is drawn");
		assertTrue(transparent(image, 16, 0, 16, 16), "chunk 1 is in the world but not selected");
		assertFalse(transparent(image, 32, 0, 16, 16), "chunk 2 is drawn");
		for (int y = 0; y < 16; y++) {
			for (int x = 0; x < 16; x++) {
				assertEquals(255, alpha(image.getRGB(x, y)), "chunk pixel " + x + "," + y);
			}
		}
	}

	@Test
	void aSelectedChunkThatIsNotInTheWorldIsTransparent() throws IOException {
		// Chunk 5 is selected but has no data; chunk 0 anchors the bounding box.
		BufferedImage image = image(ok(body(chunks(0, 0, 5, 0), 2)));
		assertEquals(6 * 8, image.getWidth());
		assertFalse(transparent(image, 0, 0, 8, 8));
		assertTrue(transparent(image, 5 * 8, 0, 8, 8));
		assertTrue(transparent(image, 8, 0, 4 * 8, 8), "unselected and absent chunks in between");
	}

	@Test
	void theSelectedChunksLookLikeTheMapTile() throws IOException {
		BufferedImage image = image(ok(body(chunks(0, 0, 2, 0, 1, 1), 1)));
		Result tile = h.getQ(alice, "/api/tile?dim=" + DIM + "&x=0&z=0&scale=1");
		assertEquals(200, tile.status(), tile.toString());
		BufferedImage map = ImageIO.read(new ByteArrayInputStream(tile.response.body()));
		// Image origin is chunk (0,0); chunk (2,0) is at x = 32, chunk (1,1) at x = 16, y = 16.
		assertTrue(sameBlock(image, map, 0, 0, 0, 0, 16), "chunk 0,0");
		assertTrue(sameBlock(image, map, 32, 0, 32, 0, 16), "chunk 2,0");
		assertTrue(sameBlock(image, map, 16, 16, 16, 16, 16), "chunk 1,1");
	}

	@Test
	void theMapSettingsAreAppliedToTheRendering() throws IOException {
		Selection selection = chunks(0, 0);
		BufferedImage normal = image(ok(body(selection, 1)));
		JsonObject low = body(selection, 1);
		low.addProperty("height", -60);
		BufferedImage cut = image(ok(low));
		assertEquals(normal.getWidth(), cut.getWidth());
		boolean differs = false;
		for (int y = 0; y < 16 && !differs; y++) {
			for (int x = 0; x < 16; x++) {
				differs |= normal.getRGB(x, y) != cut.getRGB(x, y);
			}
		}
		assertTrue(differs, "a render height below the surface changes the image");

		JsonObject flat = body(selection, 1);
		flat.addProperty("shade", false);
		flat.addProperty("water", false);
		flat.addProperty("altitude", false);
		assertEquals(255, alpha(image(ok(flat)).getRGB(3, 3)));
	}

	@Test
	void anInvertedSelectionCoversTheExistingRegions() throws IOException {
		Selection all = new Selection();
		all.invert();
		JsonObject result = ok(body(all, 16));
		BufferedImage image = image(result);
		// Regions 0.0 and 1.0 exist: 64 by 32 chunks, one pixel each.
		assertEquals(64, image.getWidth());
		assertEquals(32, image.getHeight());
		assertEquals(2, result.get("regionsDrawn").getAsInt());
		assertEquals(255, alpha(image.getRGB(0, 0)));
		assertEquals(0, alpha(image.getRGB(10, 10)), "a chunk that is not in the region file");
		assertEquals(255, alpha(image.getRGB(33, 0)));
	}

	// ------------------------------------------------------------------ overlay

	/** Expected result of drawing {@code top} with 50 % opacity over {@code bottom} (straight alpha). */
	private static int blend(int bottom, int top) {
		int topAlpha = top >>> 24;
		if (topAlpha == 0) {
			return bottom;
		}
		float as = topAlpha / 255f * 0.5f;
		float ab = (bottom >>> 24) / 255f;
		float ar = as + ab * (1f - as);
		float wb = ab * (1f - as);
		int a = Math.round(ar * 255f);
		int result = a << 24;
		for (int shift = 16; shift >= 0; shift -= 8) {
			float c = (((bottom >>> shift) & 0xFF) * wb + ((top >>> shift) & 0xFF) * as) / ar;
			result |= Math.min(255, Math.max(0, Math.round(c))) << shift;
		}
		return result;
	}

	private static void assertClose(int expected, int actual, String what) {
		for (int shift = 24; shift >= 0; shift -= 8) {
			int e = (expected >>> shift) & 0xFF;
			int a = (actual >>> shift) & 0xFF;
			if (Math.abs(e - a) > 1) {
				fail(what + ": expected " + Integer.toHexString(expected) + " but was " + Integer.toHexString(actual));
			}
		}
	}

	@Test
	void anOverlayIsBlendedOverTheMapWhereValuesExist() throws IOException {
		Selection selection = chunks(0, 0, 1, 0, 2, 0);
		BufferedImage base = image(ok(body(selection, 1)));
		JsonObject withOverlay = body(selection, 1);
		withOverlay.add("overlay", overlayJson("InhabitedTime", "990", "1040"));
		JsonObject result = ok(withOverlay);
		BufferedImage blended = image(result);
		assertEquals(base.getWidth(), blended.getWidth());
		assertEquals(base.getHeight(), blended.getHeight());

		de.mcaseserver.core.overlay.Overlay overlay = de.mcaseserver.core.overlay.Overlay.parse(
				de.mcaseserver.core.overlay.OverlayType.INHABITED_TIME, true, "990", "1040",
				de.mcaseserver.core.overlay.Overlay.DEFAULT_MIN_HUE, de.mcaseserver.core.overlay.Overlay.DEFAULT_MAX_HUE,
				null, java.time.ZoneOffset.UTC);
		for (int chunk = 0; chunk < 3; chunk++) {
			int color = de.mcaseserver.core.overlay.OverlayColors.color(1000 + chunk, overlay);
			for (int y = 0; y < 16; y += 5) {
				for (int x = 0; x < 16; x += 5) {
					int px = chunk * 16 + x;
					assertNotEquals(base.getRGB(px, y), blended.getRGB(px, y), "pixel " + px + "," + y + " is overlaid");
					assertClose(blend(base.getRGB(px, y), color), blended.getRGB(px, y), "pixel " + px + "," + y);
				}
			}
		}
	}

	@Test
	void chunksWithoutAnOverlayValueKeepTheMapPixels() throws IOException {
		// Region 2.0 only has a region file: the poi path has no value there, so the overlay leaves the map alone.
		ChunkRegions.writeRegionOnly(dimDir, 2, 0, DV, 1000, 0);
		Selection selection = chunks(0, 0, 64, 0);
		BufferedImage base = image(ok(body(selection, 16)));
		JsonObject withOverlay = body(selection, 16);
		JsonObject overlay = overlayJson("Path", "0", "10000");
		overlay.addProperty("data", "poi/DataVersion");
		withOverlay.add("overlay", overlay);
		BufferedImage blended = image(ok(withOverlay));

		assertEquals(65, blended.getWidth());
		assertEquals(255, alpha(base.getRGB(64, 0)), "the map has the chunk");
		assertEquals(base.getRGB(64, 0), blended.getRGB(64, 0), "no overlay value, no change");
		assertNotEquals(base.getRGB(0, 0), blended.getRGB(0, 0), "chunk 0 has a value and is overlaid");
		assertEquals(0, alpha(blended.getRGB(30, 0)), "unselected pixels stay transparent");
	}

	@Test
	void theOverlayNeverShowsOnUnselectedChunks() throws IOException {
		JsonObject body = body(chunks(0, 0, 2, 0), 1);
		body.add("overlay", overlayJson("InhabitedTime", "990", "1040"));
		BufferedImage image = image(ok(body));
		assertTrue(transparent(image, 16, 0, 16, 16), "chunk 1 has an overlay value but is not selected");
	}

	@Test
	void theOverlayHueParametersAreUsed() throws IOException {
		Selection selection = chunks(0, 0);
		JsonObject plain = body(selection, 16);
		plain.add("overlay", overlayJson("InhabitedTime", "990", "1040"));
		JsonObject hued = body(selection, 16);
		JsonObject overlay = overlayJson("InhabitedTime", "990", "1040");
		overlay.addProperty("minHue", 0.1);
		overlay.addProperty("maxHue", 0.9);
		hued.add("overlay", overlay);
		assertNotEquals(image(ok(plain)).getRGB(0, 0), image(ok(hued)).getRGB(0, 0));
	}

	@Test
	void anOverlayWithEntitiesOfZoneAndPathTypesWorks() throws IOException {
		Selection selection = chunks(0, 0, 1, 0);
		JsonObject entities = overlayJson("#Entities", "0", "10");
		JsonObject timestamp = overlayJson("Timestamp", "2023-01-01", "2027-01-01");
		timestamp.addProperty("zone", "Europe/Berlin");
		JsonObject blocks = overlayJson("#Blocks", "0", "6000");
		blocks.addProperty("data", "minecraft:stone");
		JsonObject path = overlayJson("Path", "-10", "10");
		path.addProperty("data", "region/xPos");
		BufferedImage base = image(ok(body(selection, 16)));
		for (JsonObject overlay : List.of(entities, timestamp, blocks, path)) {
			JsonObject body = body(selection, 16);
			body.add("overlay", overlay);
			BufferedImage image = image(ok(body));
			assertEquals(2, image.getWidth(), overlay.toString());
			assertNotEquals(base.getRGB(0, 0), image.getRGB(0, 0), overlay.toString());
		}
	}

	@Test
	void anOverlayRegionWithoutAMapRegionStaysTransparent() throws IOException {
		// Region 3.0 does not exist at all: map and overlay are both absent.
		JsonObject body = body(chunks(96, 0), 16);
		body.add("overlay", overlayJson("InhabitedTime", "990", "1040"));
		JsonObject result = ok(body);
		assertEquals(0, result.get("regionsDrawn").getAsInt());
		assertEquals(0, alpha(image(result).getRGB(0, 0)));
	}

	// ------------------------------------------------------------------ filter result

	private String filterResult(Sess session, String text) {
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("text", text);
		Result r = h.post(session, "/api/filter/run", body.toString());
		assertEquals(202, r.status(), r.toString());
		JsonObject job = awaitJob(r.json().get("id").getAsString());
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		return job.getAsJsonObject("result").get("resultId").getAsString();
	}

	@Test
	void aFilterResultCanBeTheSelection() throws IOException {
		// xPos = 1: chunk 1 of region 0.0 (z = 0) and chunk 33 (z = 1): one chunk wide, two high.
		String id = filterResult(alice, "xPos = 1");
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("filterResultId", id);
		body.addProperty("scale", 2);
		JsonObject result = ok(body);
		BufferedImage image = image(result);
		assertEquals(8, image.getWidth());
		assertEquals(16, image.getHeight());
		assertEquals(255, alpha(image.getRGB(4, 4)));
		assertEquals(255, alpha(image.getRGB(4, 12)));
	}

	@Test
	void aFilterResultTakesPrecedenceOverASelection() throws IOException {
		String id = filterResult(alice, "xPos = 1 AND zPos = 0");
		JsonObject body = body(chunks(0, 0, 2, 0), 4);
		body.addProperty("filterResultId", id);
		BufferedImage image = image(ok(body));
		assertEquals(4, image.getWidth());
		assertEquals(4, image.getHeight());
	}

	@Test
	void anUnknownOrForeignFilterResultIsABadSelection() {
		String id = filterResult(alice, "xPos = 1");
		for (String bad : new String[] {"0".repeat(32), "nope", id + "x"}) {
			JsonObject body = new JsonObject();
			body.addProperty("dimension", DIM);
			body.addProperty("filterResultId", bad);
			body.addProperty("scale", 2);
			Result r = h.post(alice, IMAGE, body.toString());
			assertEquals(400, r.status(), bad + " -> " + r);
			assertEquals("bad_selection", r.error(), bad);
		}
		JsonObject body = new JsonObject();
		body.addProperty("dimension", DIM);
		body.addProperty("filterResultId", id);
		body.addProperty("scale", 2);
		Result foreign = h.post(h.tokenSession(BOB), IMAGE, body.toString());
		assertEquals(400, foreign.status(), foreign.toString());
		assertEquals("bad_selection", foreign.error());
	}

	// ------------------------------------------------------------------ size limits

	@Test
	void anImageAboveOneGigapixelFailsWithoutFiles() throws IOException {
		// 65552 x 65552 pixels at scale 1: inside the dimension limit but above 2^30 pixels.
		JsonObject job = job(body(chunks(0, 0, 4096, 4096), 1));

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertTrue(job.get("message").getAsString().startsWith("Bild zu groß"), job.get("message").getAsString());
		assertFalse(job.has("result"), job.toString());
		assertEquals(Set.of(), exportDirFiles(), "no png, tmp or owner file");
		assertTrue(h.events.ofType("export.created").isEmpty());
	}

	@Test
	void anImageBeyondTheMaximumDimensionFailsWithoutFiles() throws IOException {
		JsonObject job = job(body(chunks(0, 0, 70_000, 0), 1));
		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertTrue(job.get("message").getAsString().startsWith("Bild zu groß"), job.get("message").getAsString());
		assertEquals(Set.of(), exportDirFiles());
	}

	@Test
	void theSameFarApartSelectionWorksAtASmallerScale() throws IOException {
		// 4097 x 4097 pixels at scale 16.
		JsonObject result = ok(body(chunks(0, 0, 4096, 4096), 16));
		BufferedImage image = image(result);
		assertEquals(4097, image.getWidth());
		assertEquals(4097, image.getHeight());
		assertEquals(255, alpha(image.getRGB(0, 0)));
		assertEquals(0, alpha(image.getRGB(4096, 4096)), "that region has no data");
	}

	// ------------------------------------------------------------------ cancellation and the write gate

	private void waitForTemp() throws IOException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (exportDirFiles().stream().noneMatch(n -> n.endsWith(".png.tmp"))) {
			assertTrue(System.nanoTime() < deadline, "the export never started writing: " + exportDirFiles());
			sleep(5);
		}
	}

	@Test
	void aCancelledImageExportLeavesNoFiles() throws Exception {
		gate.beginWrite(DIM, Duration.ofSeconds(1));
		String id;
		try {
			Result r = h.post(alice, IMAGE, body(chunks(0, 0, 2, 0), 1).toString());
			assertEquals(202, r.status(), r.toString());
			id = r.json().get("id").getAsString();
			waitForTemp();
			assertTrue(w.jobs.cancel(id));
			JsonObject job = awaitJob(id);
			assertEquals("cancelled", job.get("state").getAsString(), job.toString());
		} finally {
			gate.endWrite();
		}
		assertEquals(Set.of(), exportDirFiles(), "no .png, .png.tmp or .owner may remain");
		assertTrue(h.events.ofType("export.created").isEmpty(), "a cancelled export is not announced");
	}

	@Test
	void anImageExportWaitsForAWriteAndThenDrawsTheRegions() throws Exception {
		gate.beginWrite(DIM, Duration.ofSeconds(1));
		String id;
		try {
			Result r = h.post(alice, IMAGE, body(chunks(0, 0), 1).toString());
			assertEquals(202, r.status(), r.toString());
			id = r.json().get("id").getAsString();
			waitForTemp();
			assertEquals("running", JobManager.toJson(w.jobs.get(id)).get("state").getAsString());
		} finally {
			gate.endWrite();
		}
		JsonObject job = awaitJob(id);
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		JsonObject result = job.getAsJsonObject("result");
		assertEquals(1, result.get("regionsDrawn").getAsInt(), "the region was read after the write, not skipped");
		assertEquals(255, alpha(image(result).getRGB(8, 8)));
	}

	@Test
	void aFinishedExportDoesNotHoldTheGate() throws Exception {
		ok(body(chunks(0, 0), 4));
		gate.beginWrite(DIM, Duration.ofMillis(200));
		gate.endWrite();
	}

	// ------------------------------------------------------------------ flushing and audit

	@Test
	void everyImageExportFlushesTheDimensionExactlyOnce() {
		assertTrue(h.bridge.flushes.isEmpty());
		ok(body(chunks(0, 0, 33, 0), 4));
		assertEquals(List.of(DIM), h.bridge.flushes, "one flush although the image spans two region files");
		JsonObject withOverlay = body(chunks(0, 0, 33, 0), 4);
		withOverlay.add("overlay", overlayJson("InhabitedTime", "990", "1040"));
		ok(withOverlay);
		assertEquals(List.of(DIM, DIM), h.bridge.flushes);
	}

	@Test
	void theFlushHappensBeforeTheRegionsAreRead() throws IOException {
		h.bridge.onFlush = () -> ChunkRegions.write(dimDir, 0, 0, DV, 1000, 0, 1, 2, 33, 9);
		BufferedImage image = image(ok(body(chunks(9, 0), 16)));
		assertEquals(1, image.getWidth());
		assertEquals(255, alpha(image.getRGB(0, 0)), "chunk 9 only exists after the flush");
	}

	@Test
	void aFailingFlushFailsTheJobAndLeavesNoFiles() throws IOException {
		h.bridge.flushFailure = new IllegalStateException("save failed in /secret/path");
		JsonObject job = job(body(chunks(0, 0), 1));
		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertEquals("IllegalStateException", job.get("message").getAsString());
		assertFalse(job.toString().contains("/secret"));
		assertEquals(Set.of(), exportDirFiles());
		assertTrue(h.events.ofType("export.created").isEmpty());
		assertEquals(1, h.bridge.flushes.size());
	}

	@Test
	void theCreatedEventNamesTheImageKind() throws IOException {
		JsonObject result = ok(body(chunks(0, 0, 2, 0), 2));
		assertEquals(1, h.events.ofType("export.created").size());
		SecurityHarness.Event event = h.events.ofType("export.created").get(0);
		assertEquals(ALICE, event.account());
		assertEquals("Alice", event.name());
		assertEquals(Map.of("dimension", DIM, "kind", "image", "bytes", Long.toString(Files.size(pngOf(result)))),
				event.details());
	}

	// ------------------------------------------------------------------ download

	@Test
	void theDownloadStreamsThePng() throws IOException {
		JsonObject result = ok(body(chunks(0, 0, 2, 0), 1));
		String id = result.get("exportId").getAsString();

		Result r = download(alice, id);

		assertEquals(200, r.status(), r.toString());
		assertEquals(pngOf(result), r.response.file());
		assertEquals("image/png", r.response.contentType());
		assertEquals("no-store", r.header("Cache-Control"));
		String disposition = r.header("Content-Disposition");
		assertNotNull(disposition);
		assertTrue(disposition.matches("attachment; filename=\"mcaseserver-export-\\d{8}-\\d{6}\\.png\""), disposition);
		assertTrue(Files.size(pngOf(result)) > 8);
		byte[] signature = Files.readAllBytes(pngOf(result));
		assertEquals((byte) 0x89, signature[0]);
		assertEquals('P', signature[1]);
	}

	@Test
	void anotherAccountCannotDownloadTheImage() {
		String id = ok(body(chunks(0, 0), 1)).get("exportId").getAsString();
		Result bob = download(h.tokenSession(BOB), id);
		assertEquals(404, bob.status());
		assertEquals("not_found", bob.error());
		assertNull(bob.response.file());
		assertTrue(h.events.ofType("export.download").isEmpty());
		assertEquals(200, download(alice, id).status());
	}

	@Test
	void aMissingOwnerFileMakesTheImageUndownloadable() throws IOException {
		String id = ok(body(chunks(0, 0), 1)).get("exportId").getAsString();
		Files.delete(exportDir.resolve(id + ".owner"));
		assertEquals(404, download(alice, id).status());
	}

	@Test
	void theDownloadEmitsAnAuditEvent() {
		String id = ok(body(chunks(0, 0), 1)).get("exportId").getAsString();
		assertEquals(200, download(alice, id).status());
		assertEquals(1, h.events.ofType("export.download").size());
		SecurityHarness.Event event = h.events.ofType("export.download").get(0);
		assertEquals(ALICE, event.account());
		assertEquals(Map.of("exportId", id), event.details());
	}

	@Test
	void theTemporaryPngCannotBeDownloaded() throws IOException {
		Files.createDirectories(exportDir);
		String id = "ab".repeat(16);
		Files.write(exportDir.resolve(id + ".png.tmp"), new byte[] {1, 2, 3});
		Files.writeString(exportDir.resolve(id + ".owner"), ALICE.toString(), StandardCharsets.UTF_8);
		assertEquals(404, download(alice, id).status());
	}

	@Test
	void aSymlinkedPngIsNotServed() throws IOException {
		Files.createDirectories(exportDir);
		Path secret = Files.write(dir.resolve("secret.png"), "secret".getBytes(StandardCharsets.UTF_8));
		String id = "cd".repeat(16);
		try {
			Files.createSymbolicLink(exportDir.resolve(id + ".png"), secret);
		} catch (UnsupportedOperationException | IOException | SecurityException e) {
			// Symbolic links are not available in this environment.
			return;
		}
		Files.writeString(exportDir.resolve(id + ".owner"), ALICE.toString(), StandardCharsets.UTF_8);
		Result r = download(alice, id);
		assertEquals(404, r.status(), r.toString());
		assertNull(r.response.file());
	}

	@Test
	void imagesAndZipsAreServedUnderTheirOwnTypes() throws IOException {
		JsonObject image = ok(body(chunks(0, 0), 1));
		JsonObject zipBody = new JsonObject();
		zipBody.addProperty("dimension", DIM);
		zipBody.addProperty("selection", encoded(chunks(0, 0)));
		Result zipJob = h.post(alice, ExportApi.EXPORT_PATH, zipBody.toString());
		assertEquals(202, zipJob.status(), zipJob.toString());
		JsonObject zip = awaitJob(zipJob.json().get("id").getAsString()).getAsJsonObject("result");
		assertEquals("application/zip", download(alice, zip.get("exportId").getAsString()).response.contentType());
		assertEquals("image/png", download(alice, image.get("exportId").getAsString()).response.contentType());
	}

	// ------------------------------------------------------------------ retention

	private void touch(Path file, Instant when) throws IOException {
		Files.setLastModifiedTime(file, FileTime.from(when));
	}

	@Test
	void anExpiredPngIsNotFoundAndPurgedWithItsOwnerFileByTheNextExport() throws IOException {
		String old = ok(body(chunks(0, 0), 1)).get("exportId").getAsString();
		Path png = exportDir.resolve(old + ".png");
		touch(png, h.clock.instant());
		assertEquals(200, download(alice, old).status());

		// The panel session idles out after 30 minutes, so each step uses a fresh one.
		h.clock.advance(RETENTION.minusMinutes(1));
		assertEquals(200, download(h.tokenSession(ALICE), old).status(), "still within the retention");
		h.clock.advance(Duration.ofMinutes(2));
		alice = h.tokenSession(ALICE);
		Result expired = download(alice, old);
		assertEquals(404, expired.status());
		assertEquals("not_found", expired.error());
		assertTrue(Files.exists(png), "the file stays until the next purge");

		String fresh = ok(body(chunks(0, 0), 1)).get("exportId").getAsString();

		assertFalse(Files.exists(png), "the next export purges expired images");
		assertFalse(Files.exists(exportDir.resolve(old + ".owner")), "and their owner file");
		assertEquals(Set.of(fresh + ".png", fresh + ".owner"), exportDirFiles());
		assertEquals(200, download(alice, fresh).status());
	}

	@Test
	void aZipExportPurgesExpiredPngsToo() throws IOException {
		String old = ok(body(chunks(0, 0), 1)).get("exportId").getAsString();
		touch(exportDir.resolve(old + ".png"), h.clock.instant());
		h.clock.advance(RETENTION.plusMinutes(1));
		alice = h.tokenSession(ALICE);
		JsonObject zipBody = new JsonObject();
		zipBody.addProperty("dimension", DIM);
		zipBody.addProperty("selection", encoded(chunks(0, 0)));
		Result r = h.post(alice, ExportApi.EXPORT_PATH, zipBody.toString());
		assertEquals(202, r.status());
		awaitJob(r.json().get("id").getAsString());
		assertFalse(Files.exists(exportDir.resolve(old + ".png")));
		assertFalse(Files.exists(exportDir.resolve(old + ".owner")));
	}

	@Test
	void expiredPngsAndStaleTempFilesArePurgedWhenTheApiStarts() throws IOException {
		Files.createDirectories(exportDir);
		Path expired = Files.write(exportDir.resolve("11".repeat(16) + ".png"), new byte[] {1});
		Path expiredOwner = Files.writeString(exportDir.resolve("11".repeat(16) + ".owner"), ALICE.toString());
		Path fresh = Files.write(exportDir.resolve("22".repeat(16) + ".png"), new byte[] {1});
		Path freshOwner = Files.writeString(exportDir.resolve("22".repeat(16) + ".owner"), ALICE.toString());
		Path staleTemp = Files.write(exportDir.resolve("33".repeat(16) + ".png.tmp"), new byte[] {1});
		Path recentTemp = Files.write(exportDir.resolve("44".repeat(16) + ".png.tmp"), new byte[] {1});
		Path orphanOwner = Files.writeString(exportDir.resolve("55".repeat(16) + ".owner"), ALICE.toString());
		Path other = Files.write(exportDir.resolve("notes.txt"), new byte[] {1});
		touch(expired, h.clock.instant().minus(RETENTION).minusSeconds(60));
		touch(fresh, h.clock.instant().minus(RETENTION).plusSeconds(60));
		touch(staleTemp, h.clock.instant().minus(Duration.ofHours(1)).minusSeconds(60));
		touch(recentTemp, h.clock.instant().minus(Duration.ofMinutes(30)));
		touch(orphanOwner, h.clock.instant().minus(Duration.ofHours(1)).minusSeconds(60));
		touch(other, h.clock.instant().minus(Duration.ofDays(30)));

		new ExportApi(h.bridge, w.paths, w.jobs, h.events, exportDir, RETENTION, UNLIMITED, 32 << 20, 50.0, gate, h.clock);

		assertFalse(Files.exists(expired));
		assertFalse(Files.exists(expiredOwner), "owner file of an expired image");
		assertTrue(Files.exists(fresh));
		assertTrue(Files.exists(freshOwner));
		assertFalse(Files.exists(staleTemp), "leftover of an interrupted image export");
		assertTrue(Files.exists(recentTemp), "may belong to a running export");
		assertFalse(Files.exists(orphanOwner), "an old owner file without an archive");
		assertTrue(Files.exists(other), "only archives and temp files are purged");
	}

	// ------------------------------------------------------------------ the world is not touched

	@Test
	void exportingAnImageNeverChangesTheWorldFiles() throws IOException {
		Path region = dimDir.resolve("region").resolve("r.0.0.mca");
		byte[] before = Files.readAllBytes(region);
		FileTime time = Files.getLastModifiedTime(region);
		JsonObject body = body(chunks(0, 0, 33, 0), 2);
		body.add("overlay", overlayJson("InhabitedTime", "990", "1040"));
		ok(body);
		assertArrayEquals(before, Files.readAllBytes(region));
		assertEquals(time, Files.getLastModifiedTime(region));
	}

	// ------------------------------------------------------------------ strictness

	@Test
	void aMistypedModeIsNotSilentlyTakenAsTheDefault() {
		JsonObject body = body(chunks(0, 0), 1);
		body.addProperty("mode", 5);
		Result r = h.post(alice, IMAGE, body.toString());
		assertEquals(400, r.status(), "mode 5 is not default, caves or layer: " + r);
	}

	@Test
	void aMistypedOverlayIsNotSilentlyIgnored() {
		JsonObject body = body(chunks(0, 0), 1);
		body.addProperty("overlay", "InhabitedTime");
		Result r = h.post(alice, IMAGE, body.toString());
		assertEquals(400, r.status(), "an overlay that is not an object must not be dropped: " + r);
	}

	@Test
	void anOutOfRangeOverlayHueIsRefusedLikeOnTheTileRoute() {
		JsonObject overlay = overlayJson("InhabitedTime", "990", "1040");
		overlay.addProperty("minHue", 5);
		JsonObject body = body(chunks(0, 0), 1);
		body.add("overlay", overlay);
		Result r = h.post(alice, IMAGE, body.toString());
		assertEquals(400, r.status(), "/api/overlay answers 400 bad_overlay for a hue outside 0..1: " + r);
	}
}
