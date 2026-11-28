package de.mcaseserver.web.tiles;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.render.RegionRenderer;
import de.mcaseserver.core.render.RenderSettings;
import de.mcaseserver.web.testsupport.WorldFixtures;
import de.mcaseserver.web.tiles.TileService.Tile;
import de.mcaseserver.web.world.DimensionInfo;
import de.mcaseserver.web.world.WorldPaths;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(120)
class TileServiceTest {
	private static final String DIM = "minecraft:overworld";
	private static final RegionRenderer RENDERER = new RegionRenderer();
	private static final long CACHE_BYTES = 256L << 20;
	private static final int LOD_COLOR = RegionRenderer.DEFAULT_LOD_COLOR;

	@TempDir
	Path dir;
	Path dimDir;
	Path regionDir;
	WorldPaths paths;
	TileService service;
	final AtomicBoolean loaded = new AtomicBoolean();
	final AtomicInteger loadPolls = new AtomicInteger();

	@BeforeEach
	void setUp() {
		dimDir = WorldFixtures.standardDimension(dir.resolve("world"));
		regionDir = dimDir.resolve("region");
		paths = new WorldPaths(List.of(new DimensionInfo(DIM, dimDir)));
		service = newService(1);
	}

	@AfterEach
	void tearDown() {
		service.close();
	}

	private TileService newService(int threads) {
		return new TileService(paths, RENDERER, threads, CACHE_BYTES, 32 << 20, () -> {
			loadPolls.incrementAndGet();
			return loaded.get() ? 500.0 : 1.0;
		}, 50.0);
	}

	private static Tile.Png png(Tile tile) {
		return assertInstanceOf(Tile.Png.class, tile);
	}

	private static boolean hasOpaque(BufferedImage image, int x0, int y0, int w, int h) {
		for (int y = y0; y < y0 + h; y++) {
			for (int x = x0; x < x0 + w; x++) {
				if ((image.getRGB(x, y) >>> 24) != 0) {
					return true;
				}
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ rendering

	@ParameterizedTest
	@ValueSource(ints = {1, 2, 4, 8, 16})
	void rendersARealRegionToAPngOfTheExpectedSize(int scale) {
		for (int[] region : new int[][] {{-1, 0}, {-1, -1}}) {
			Tile.Png tile = png(service.region(DIM, region[0], region[1], scale, RenderSettings.DEFAULT));
			assertTrue(WorldFixtures.isPng(tile.bytes()));
			BufferedImage image = WorldFixtures.decodePng(tile.bytes());
			assertEquals(512 / scale, image.getWidth());
			assertEquals(512 / scale, image.getHeight());
			if (region[1] == -1) {
				assertTrue(hasOpaque(image, 0, 0, image.getWidth(), image.getHeight()), "the lz4 fixture has terrain");
			}
		}
	}

	@Test
	void noPixelsAreDrawnWhereNoChunkExists() {
		// The lz4 fixture has terrain; the zlib fixture only holds air-only proto chunks (nothing to draw).
		byte[] file = WorldFixtures.lz4Region();
		BufferedImage image = WorldFixtures.decodePng(png(service.region(DIM, -1, -1, 1, RenderSettings.DEFAULT)).bytes());
		int drawn = 0;
		for (int index = 0; index < 1024; index++) {
			boolean opaque = hasOpaque(image, (index & 31) * 16, (index >> 5) * 16, 16, 16);
			if (opaque) {
				drawn++;
				assertTrue(WorldFixtures.isAllocated(file, index), "chunk index " + index + " has pixels but no data");
			}
		}
		assertTrue(drawn > 0 && drawn <= WorldFixtures.allocated(file));
		BufferedImage air = WorldFixtures.decodePng(png(service.region(DIM, -1, 0, 1, RenderSettings.DEFAULT)).bytes());
		assertFalse(hasOpaque(air, 0, 0, 512, 512), "air-only chunks draw nothing");
	}

	@Test
	void corruptedAndTinyRegionFilesStillRenderWithoutBlockingTheCaller() {
		WorldFixtures.write(regionDir.resolve("r.7.7.mca"), WorldFixtures.corruptedRegion());
		WorldFixtures.write(regionDir.resolve("r.8.8.mca"), new byte[0]);
		WorldFixtures.write(regionDir.resolve("r.9.9.mca"), new byte[100]);
		WorldFixtures.write(regionDir.resolve("r.10.10.mca"), WorldFixtures.emptyRegion());

		BufferedImage corrupted = WorldFixtures.decodePng(png(service.region(DIM, 7, 7, 1, RenderSettings.DEFAULT)).bytes());
		// Slots 2 and 3 fail to decode (marker), slot 0 points into the header (marker); slot 10 does not exist.
		for (int slot : new int[] {0, 2, 3}) {
			assertTrue(hasOpaque(corrupted, (slot & 31) * 16, (slot >> 5) * 16, 16, 16), "slot " + slot);
		}
		assertFalse(hasOpaque(corrupted, 10 * 16, 0, 16, 16));

		for (String name : new String[] {"8.8", "9.9", "10.10"}) {
			int x = Integer.parseInt(name.substring(0, name.indexOf('.')));
			int z = Integer.parseInt(name.substring(name.indexOf('.') + 1));
			BufferedImage empty = WorldFixtures.decodePng(png(service.region(DIM, x, z, 4, RenderSettings.DEFAULT)).bytes());
			assertEquals(128, empty.getWidth());
			assertFalse(hasOpaque(empty, 0, 0, 128, 128), "region " + name + " has no chunks");
		}
	}

	@Test
	void differentSettingsRenderDifferentImages() {
		byte[] normal = png(service.region(DIM, -1, -1, 4, RenderSettings.DEFAULT)).bytes();
		byte[] flat = png(service.region(DIM, -1, -1, 4, new RenderSettings(319, false, false, false, false, false)))
				.bytes();
		byte[] layer = png(service.region(DIM, -1, -1, 4, new RenderSettings(64, true, true, true, false, true))).bytes();
		assertFalse(java.util.Arrays.equals(normal, flat));
		assertFalse(java.util.Arrays.equals(normal, layer));
	}

	// ------------------------------------------------------------------ absent

	@Test
	void absentWhenThereIsNoRegionFile() {
		assertInstanceOf(Tile.Absent.class, service.region(DIM, 5, 5, 1, RenderSettings.DEFAULT));
		assertInstanceOf(Tile.Absent.class, service.region("minecraft:the_end", -1, 0, 1, RenderSettings.DEFAULT));
		assertInstanceOf(Tile.Absent.class, service.region(null, -1, 0, 1, RenderSettings.DEFAULT));
		assertInstanceOf(Tile.Absent.class, service.region(DIM, 58_595, 0, 1, RenderSettings.DEFAULT));
		assertInstanceOf(Tile.Absent.class,
				service.region(DIM, Integer.MIN_VALUE, Integer.MAX_VALUE, 1, RenderSettings.DEFAULT));
	}

	@Test
	void aDirectoryNamedLikeARegionIsAbsent() throws IOException {
		Files.createDirectories(regionDir.resolve("r.3.3.mca"));
		assertInstanceOf(Tile.Absent.class, service.region(DIM, 3, 3, 1, RenderSettings.DEFAULT));
	}

	@Test
	void aSymlinkedRegionFileIsAbsent() throws IOException {
		try {
			Files.createSymbolicLink(regionDir.resolve("r.4.4.mca"), regionDir.resolve("r.-1.0.mca"));
		} catch (UnsupportedOperationException | IOException | SecurityException e) {
			Assumptions.abort("symbolic links cannot be created here: " + e);
		}
		assertInstanceOf(Tile.Absent.class, service.region(DIM, 4, 4, 1, RenderSettings.DEFAULT));
	}

	@Test
	void aDeletedFileIsAbsentEvenIfItWasCached() throws IOException {
		png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT));
		Files.delete(regionDir.resolve("r.-1.0.mca"));
		assertInstanceOf(Tile.Absent.class, service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT));
	}

	// ------------------------------------------------------------------ ETag and cache

	@Test
	void etagIsStrongQuotedAndStableForAnUnchangedFile() {
		Tile.Png first = png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT));
		Tile.Png second = png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT));
		assertEquals(first.etag(), second.etag());
		assertTrue(first.etag().matches("\"[0-9a-f]{24}\""), first.etag());
		try (TileService other = newService(1)) {
			assertEquals(first.etag(), png(other.region(DIM, -1, 0, 8, RenderSettings.DEFAULT)).etag(),
					"the etag must not depend on the service instance");
		}
	}

	@Test
	void etagDiffersPerRegionScaleAndSettings() {
		String base = png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT)).etag();
		assertNotEquals(base, png(service.region(DIM, -1, 0, 4, RenderSettings.DEFAULT)).etag());
		assertNotEquals(base, png(service.region(DIM, -1, -1, 8, RenderSettings.DEFAULT)).etag());
		assertNotEquals(base,
				png(service.region(DIM, -1, 0, 8, new RenderSettings(100, true, true, true, false, false))).etag());
		assertNotEquals(base,
				png(service.region(DIM, -1, 0, 8, new RenderSettings(319, false, true, true, false, false))).etag());
		assertNotEquals(base,
				png(service.region(DIM, -1, 0, 8, new RenderSettings(319, true, true, true, true, false))).etag());
	}

	@Test
	void etagAndImageChangeWhenTheFileContentChanges() throws IOException {
		Path file = regionDir.resolve("r.-1.0.mca");
		Tile.Png before = png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT));
		FileTime originalTime = Files.getLastModifiedTime(file);
		Files.write(file, WorldFixtures.lz4Region());
		Files.setLastModifiedTime(file, FileTime.fromMillis(originalTime.toMillis() + 10_000));
		Tile.Png after = png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT));
		assertNotEquals(before.etag(), after.etag());
		assertFalse(java.util.Arrays.equals(before.bytes(), after.bytes()), "the new content must be rendered");
	}

	@Test
	void etagChangesWhenOnlyTheModificationTimeChanges() throws IOException {
		Path file = regionDir.resolve("r.-1.0.mca");
		String before = png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT)).etag();
		Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 5_000));
		assertNotEquals(before, png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT)).etag());
	}

	@Test
	void etagChangesWhenOnlyTheSizeChanges() throws IOException {
		Path file = regionDir.resolve("r.-1.0.mca");
		FileTime time = Files.getLastModifiedTime(file);
		String before = png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT)).etag();
		byte[] grown = java.util.Arrays.copyOf(WorldFixtures.deflateRegion(), WorldFixtures.deflateRegion().length + 4096);
		Files.write(file, grown);
		Files.setLastModifiedTime(file, time);
		assertNotEquals(before, png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT)).etag());
	}

	@Test
	void secondRequestIsServedFromTheMemoryCache() {
		Tile.Png first = png(service.region(DIM, -1, 0, 4, RenderSettings.DEFAULT));
		int pollsAfterFirst = loadPolls.get();
		assertTrue(pollsAfterFirst > 0, "the first request went through the render worker");
		Tile.Png second = png(service.region(DIM, -1, 0, 4, RenderSettings.DEFAULT));
		assertSame(first.bytes(), second.bytes(), "a cache hit hands out the cached array");
		assertEquals(pollsAfterFirst, loadPolls.get(), "a cache hit must not enter the render queue");
	}

	@Test
	void invalidateAllForcesAFreshRenderingWithIdenticalContent() {
		Tile.Png first = png(service.region(DIM, -1, 0, 4, RenderSettings.DEFAULT));
		service.invalidateAll();
		int polls = loadPolls.get();
		Tile.Png second = png(service.region(DIM, -1, 0, 4, RenderSettings.DEFAULT));
		assertTrue(loadPolls.get() > polls, "must be rendered again");
		assertNotSame(first.bytes(), second.bytes());
		assertArrayEquals(first.bytes(), second.bytes(), "rendering is deterministic");
		assertEquals(first.etag(), second.etag());
	}

	@Test
	void concurrentIdenticalRequestsAllGetTheSameBytes() throws Exception {
		int threads = 20;
		CountDownLatch start = new CountDownLatch(1);
		List<Future<Tile>> futures = new ArrayList<>();
		try (ExecutorService callers = Executors.newFixedThreadPool(threads)) {
			for (int i = 0; i < threads; i++) {
				futures.add(callers.submit(() -> {
					start.await();
					return service.region(DIM, -1, -1, 2, RenderSettings.DEFAULT);
				}));
			}
			start.countDown();
			Tile.Png reference = null;
			for (Future<Tile> future : futures) {
				Tile.Png result = png(future.get(60, TimeUnit.SECONDS));
				if (reference == null) {
					reference = result;
				}
				assertArrayEquals(reference.bytes(), result.bytes());
				assertEquals(reference.etag(), result.etag());
			}
		}
	}

	@Test
	void concurrentRequestsForDifferentTilesDoNotMixResults() throws Exception {
		List<Future<Tile>> a = new ArrayList<>();
		List<Future<Tile>> b = new ArrayList<>();
		try (ExecutorService callers = Executors.newFixedThreadPool(16)) {
			for (int i = 0; i < 12; i++) {
				a.add(callers.submit(() -> service.region(DIM, -1, 0, 4, RenderSettings.DEFAULT)));
				b.add(callers.submit(() -> service.region(DIM, -1, -1, 4, RenderSettings.DEFAULT)));
			}
			byte[] expectedA = png(a.get(0).get(60, TimeUnit.SECONDS)).bytes();
			byte[] expectedB = png(b.get(0).get(60, TimeUnit.SECONDS)).bytes();
			assertFalse(java.util.Arrays.equals(expectedA, expectedB));
			for (int i = 0; i < 12; i++) {
				assertArrayEquals(expectedA, png(a.get(i).get(60, TimeUnit.SECONDS)).bytes());
				assertArrayEquals(expectedB, png(b.get(i).get(60, TimeUnit.SECONDS)).bytes());
			}
		}
	}

	// ------------------------------------------------------------------ server load and overload

	@Test
	void noRenderingStartsWhileTheServerIsUnderLoadAndWorkResumesAfterwards() throws Exception {
		loaded.set(true);
		try (ExecutorService callers = Executors.newSingleThreadExecutor()) {
			Future<Tile> pending = callers.submit(() -> service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT));
			Thread.sleep(1500);
			assertFalse(pending.isDone(), "the render must wait while the tick time is above the threshold");
			assertTrue(loadPolls.get() >= 2, "the worker must poll the load while waiting");
			loaded.set(false);
			Tile.Png result = png(pending.get(10, TimeUnit.SECONDS));
			assertEquals(64, WorldFixtures.decodePng(result.bytes()).getWidth());
		}
	}

	@Test
	void cachedTilesAreServedEvenWhileTheServerIsUnderLoad() {
		Tile.Png first = png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT));
		loaded.set(true);
		assertTimeoutPreemptively(Duration.ofSeconds(2),
				() -> assertSame(first.bytes(), png(service.region(DIM, -1, 0, 8, RenderSettings.DEFAULT)).bytes()));
	}

	@Test
	void aFullQueueAnswersBusyImmediatelyInsteadOfBlocking() throws Exception {
		int queued = 128 + 1; // one running task plus the queue capacity
		for (int i = 0; i <= queued; i++) {
			WorldFixtures.write(regionDir.resolve("r." + (100 + i) + ".0.mca"), WorldFixtures.emptyRegion());
		}
		loaded.set(true);
		List<Future<Tile>> accepted = new ArrayList<>();
		try (ExecutorService callers = Executors.newFixedThreadPool(queued + 2)) {
			for (int i = 0; i < queued; i++) {
				int x = 100 + i;
				accepted.add(callers.submit(() -> service.region(DIM, x, 0, 16, RenderSettings.DEFAULT)));
			}
			Thread.sleep(2000);
			for (Future<Tile> future : accepted) {
				assertFalse(future.isDone(), "all accepted requests wait for the load to drop");
			}
			int overflowX = 100 + queued;
			Future<Tile> overflow = callers.submit(() -> service.region(DIM, overflowX, 0, 16, RenderSettings.DEFAULT));
			assertInstanceOf(Tile.Busy.class, overflow.get(5, TimeUnit.SECONDS));

			loaded.set(false);
			for (Future<Tile> future : accepted) {
				assertInstanceOf(Tile.Png.class, future.get(30, TimeUnit.SECONDS));
			}
			// The rejected request must not leave a stuck in-flight entry behind.
			Future<Tile> retry = callers.submit(() -> service.region(DIM, overflowX, 0, 16, RenderSettings.DEFAULT));
			assertInstanceOf(Tile.Png.class, retry.get(10, TimeUnit.SECONDS));
		}
	}

	@Test
	void theLoadPauseIsBoundedSoRequestsNeverWaitForever() {
		loaded.set(true);
		long start = System.nanoTime();
		Tile tile = assertTimeoutPreemptively(Duration.ofSeconds(18),
				() -> service.region(DIM, -1, 0, 16, RenderSettings.DEFAULT));
		long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
		assertInstanceOf(Tile.Png.class, tile);
		assertTrue(elapsedMs >= 9_000, "the pause lasts up to the cap before work starts anyway: " + elapsedMs + " ms");
	}

	/**
	 * Regression: a server that stays above the threshold (a large modpack) made every queued render wait the full
	 * pause again, so with one render thread only the first tiles of a view arrived within the request timeout and the
	 * map showed nothing but its background.
	 */
	@Test
	void sustainedLoadStillDeliversEveryTileOfAView() throws Exception {
		loaded.set(true);
		ExecutorService callers = Executors.newFixedThreadPool(4);
		try {
			List<Future<Tile>> view = new ArrayList<>();
			for (int scale : new int[] {16, 8}) {
				for (int z : new int[] {0, -1}) {
					view.add(callers.submit(() -> service.region(DIM, -1, z, scale, RenderSettings.DEFAULT)));
				}
			}
			for (Future<Tile> tile : view) {
				png(tile.get(30, TimeUnit.SECONDS));
			}
		} finally {
			callers.shutdownNow();
		}
	}

	@Test
	void overviewsDoNotWaitForTheServerLoad() {
		loaded.set(true);
		Tile tile = assertTimeoutPreemptively(Duration.ofSeconds(4), () -> service.overview(DIM, -1, -1));
		png(tile);
	}

	@Test
	void aRenderErrorIsReportedAsFailedNotAsBusy() throws IOException {
		Path file = regionDir.resolve("r.-1.0.mca");
		Assumptions.assumeTrue(file.getFileSystem().supportedFileAttributeViews().contains("posix"));
		Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("---------"));
		try {
			assertInstanceOf(Tile.Failed.class, service.region(DIM, -1, 0, 16, RenderSettings.DEFAULT));
		} finally {
			Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
		}
	}

	@Test
	void requestsAfterCloseAreBusyNotExceptions() {
		png(service.region(DIM, -1, 0, 16, RenderSettings.DEFAULT));
		service.close();
		assertInstanceOf(Tile.Png.class, service.region(DIM, -1, 0, 16, RenderSettings.DEFAULT), "cached stays served");
		assertInstanceOf(Tile.Busy.class, service.region(DIM, -1, -1, 16, RenderSettings.DEFAULT));
	}

	// ------------------------------------------------------------------ overview

	private static int argb(BufferedImage image, int x, int y) {
		return image.getRGB(x, y);
	}

	private void assertLodBlock(BufferedImage image, byte[] region, int dx, int dz) {
		for (int index = 0; index < 1024; index++) {
			int px = dx * 32 + (index & 31);
			int pz = dz * 32 + (index >> 5);
			int expected = WorldFixtures.isAllocated(region, index) ? LOD_COLOR : 0;
			int actual = argb(image, px, pz);
			if (expected == 0) {
				assertEquals(0, actual >>> 24, "pixel " + px + "," + pz + " must be transparent");
			} else {
				assertEquals(expected, actual, "pixel " + px + "," + pz);
			}
		}
	}

	private static void assertTransparentBlock(BufferedImage image, int dx, int dz) {
		assertFalse(hasOpaque(image, dx * 32, dz * 32, 32, 32), "block " + dx + "," + dz + " must be empty");
	}

	@Test
	void overviewOfAGroupMarksExactlyTheExistingChunks() {
		put("r.-8.0.mca", WorldFixtures.lz4Region());
		Tile.Png tile = png(service.overview(DIM, -1, 0));
		BufferedImage image = WorldFixtures.decodePng(tile.bytes());
		assertEquals(256, image.getWidth());
		assertEquals(256, image.getHeight());
		assertLodBlock(image, WorldFixtures.deflateRegion(), 7, 0);
		assertLodBlock(image, WorldFixtures.lz4Region(), 0, 0);
		for (int dz = 0; dz < 8; dz++) {
			for (int dx = 0; dx < 8; dx++) {
				if (dz != 0 || (dx != 0 && dx != 7)) {
					assertTransparentBlock(image, dx, dz);
				}
			}
		}
	}

	@Test
	void overviewPlacesNegativeRegionsInTheFlooredGroup() {
		BufferedImage image = WorldFixtures.decodePng(png(service.overview(DIM, -1, -1)).bytes());
		assertEquals(256, image.getWidth());
		assertLodBlock(image, WorldFixtures.lz4Region(), 7, 7);
		for (int dz = 0; dz < 8; dz++) {
			for (int dx = 0; dx < 8; dx++) {
				if (dz != 7 || dx != 7) {
					assertTransparentBlock(image, dx, dz);
				}
			}
		}
	}

	@Test
	void overviewIgnoresRegionFilesOutsideTheWorldAtTheEdges() {
		put("r.58594.0.mca", WorldFixtures.deflateRegion());
		put("r.58595.0.mca", WorldFixtures.deflateRegion());
		put("r.-58594.0.mca", WorldFixtures.deflateRegion());
		put("r.-58595.0.mca", WorldFixtures.deflateRegion());
		BufferedImage east = WorldFixtures.decodePng(png(service.overview(DIM, 7324, 0)).bytes());
		assertLodBlock(east, WorldFixtures.deflateRegion(), 2, 0);
		assertTransparentBlock(east, 3, 0);
		BufferedImage west = WorldFixtures.decodePng(png(service.overview(DIM, -7325, 0)).bytes());
		assertLodBlock(west, WorldFixtures.deflateRegion(), 6, 0);
		assertTransparentBlock(west, 5, 0);
	}

	@Test
	void overviewOfAGroupOutsideTheWorldIsAbsent() {
		put("r.58600.0.mca", WorldFixtures.deflateRegion());
		put("r.0.58600.mca", WorldFixtures.deflateRegion());
		assertInstanceOf(Tile.Absent.class, service.overview(DIM, 7325, 0));
		assertInstanceOf(Tile.Absent.class, service.overview(DIM, 0, 7325));
		assertInstanceOf(Tile.Absent.class, service.overview(DIM, -7326, 0));
		assertInstanceOf(Tile.Absent.class, service.overview(DIM, Integer.MAX_VALUE, 0));
		assertInstanceOf(Tile.Absent.class, service.overview(DIM, 0, Integer.MIN_VALUE));
		assertInstanceOf(Tile.Absent.class, service.overview(DIM, Integer.MAX_VALUE / 8 + 1, 0));
		assertInstanceOf(Tile.Absent.class, service.overview(DIM, Integer.MIN_VALUE / 8 - 1, 0));
	}

	@Test
	void overviewOfAnEmptyGroupOrUnknownDimensionIsAbsent() {
		assertInstanceOf(Tile.Absent.class, service.overview(DIM, 3, 3));
		assertInstanceOf(Tile.Absent.class, service.overview("minecraft:the_end", -1, 0));
		assertInstanceOf(Tile.Absent.class, service.overview(null, -1, 0));
	}

	@Test
	void overviewEtagTracksEveryRegionOfTheGroup() throws IOException {
		Tile.Png first = png(service.overview(DIM, -1, 0));
		assertEquals(first.etag(), png(service.overview(DIM, -1, 0)).etag());
		assertSame(first.bytes(), png(service.overview(DIM, -1, 0)).bytes());
		put("r.-5.5.mca", WorldFixtures.lz4Region());
		Tile.Png added = png(service.overview(DIM, -1, 0));
		assertNotEquals(first.etag(), added.etag(), "a new region file changes the group");
		Path file = regionDir.resolve("r.-5.5.mca");
		Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 3_000));
		assertNotEquals(added.etag(), png(service.overview(DIM, -1, 0)).etag());
		Files.delete(file);
		assertEquals(first.etag(), png(service.overview(DIM, -1, 0)).etag(), "back to the original group content");
	}

	@Test
	void overviewDoesNotNeedReadableChunkData() {
		// Only the header counts: a region whose chunk data is garbage still shows its chunks.
		byte[] file = WorldFixtures.corruptedRegion();
		put("r.-8.0.mca", file);
		BufferedImage image = WorldFixtures.decodePng(png(service.overview(DIM, -1, 0)).bytes());
		assertLodBlock(image, file, 0, 0);
	}

	private void put(String name, byte[] bytes) {
		WorldFixtures.write(regionDir.resolve(name), bytes);
	}
}
