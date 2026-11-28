package de.mcaseserver.core.image;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.image.SelectionImage.Options;
import de.mcaseserver.core.image.SelectionImage.Plan;
import de.mcaseserver.core.image.SelectionImage.RegionImageSource;
import de.mcaseserver.core.image.SelectionImage.Result;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SelectionImageTest {
	/** Colour of the pixel at world pixel position (x, z): unique per position (modulo 4096). */
	private static int colorAt(long x, long z) {
		return 0xFF000000 | (int) ((x & 0xFFF) << 12) | (int) (z & 0xFFF);
	}

	/** A source that renders {@link #colorAt} for the region. */
	private static RegionImageSource mapSource(int scale, List<RegionCoord> requested) {
		int size = 512 / scale;
		return region -> {
			requested.add(region);
			int[] pixels = new int[size * size];
			for (int y = 0; y < size; y++) {
				for (int x = 0; x < size; x++) {
					pixels[y * size + x] = colorAt((long) region.x() * size + x, (long) region.z() * size + y);
				}
			}
			return pixels;
		};
	}

	private static Selection selection(ChunkCoord... chunks) {
		Selection selection = new Selection();
		for (ChunkCoord chunk : chunks) {
			selection.addChunk(chunk);
		}
		return selection;
	}

	private static BufferedImage export(Selection selection, Options options, RegionImageSource base,
			RegionImageSource overlay) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		Result result = SelectionImage.write(selection, options, base, overlay, out, SelectionImage.Listener.NONE);
		assertFalse(result.cancelled());
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(out.toByteArray()));
		assertEquals(result.plan().width(), image.getWidth());
		assertEquals(result.plan().height(), image.getHeight());
		return image;
	}

	private static boolean selected(Selection selection, int chunkX, int chunkZ) {
		return selection.isChunkSelected(chunkX, chunkZ);
	}

	@ParameterizedTest
	@ValueSource(ints = {1, 2, 4, 8, 16})
	void onlySelectedChunksAreVisibleInTheBoundingBox(int scale) throws IOException {
		// chunks in four regions, including negative coordinates and region borders; (1, 0) is not symmetric to (0, 1)
		Selection selection = selection(new ChunkCoord(-2, -1), new ChunkCoord(1, 0), new ChunkCoord(31, 5),
				new ChunkCoord(32, 5), new ChunkCoord(33, 34), new ChunkCoord(-31, 40));
		List<RegionCoord> requested = new ArrayList<>();
		BufferedImage image = export(selection, Options.of(scale), mapSource(scale, requested), null);

		int chunkPx = 16 / scale;
		// bounding box: x -31..33, z -1..40
		assertEquals(65 * chunkPx, image.getWidth());
		assertEquals(42 * chunkPx, image.getHeight());
		long originX = -31L * chunkPx;
		long originZ = -1L * chunkPx;
		for (int y = 0; y < image.getHeight(); y++) {
			for (int x = 0; x < image.getWidth(); x++) {
				long wx = originX + x;
				long wz = originZ + y;
				int chunkX = (int) Math.floorDiv(wx, (long) chunkPx);
				int chunkZ = (int) Math.floorDiv(wz, (long) chunkPx);
				int expected = selected(selection, chunkX, chunkZ) ? colorAt(wx, wz) : 0;
				assertEquals(expected, image.getRGB(x, y), "pixel " + x + "," + y + " chunk " + chunkX + "," + chunkZ);
			}
		}
		// the map was only asked for regions that contain selected chunks, each once
		assertEquals(Set.of(new RegionCoord(-1, -1), new RegionCoord(0, 0), new RegionCoord(1, 0), new RegionCoord(1, 1),
				new RegionCoord(-1, 1)), Set.copyOf(requested));
		assertEquals(requested.size(), Set.copyOf(requested).size());
	}

	@Test
	void planGivesTheBoundingBox() {
		Selection selection = selection(new ChunkCoord(-3, 7), new ChunkCoord(10, -4));
		Plan plan = SelectionImage.plan(selection, Options.of(16));
		assertEquals(new Plan(-3, -4, 14, 12, 14, 12), plan);
		assertEquals(14L * 12, plan.pixels());
		assertEquals(new Plan(-3, -4, 14, 12, 14 * 8, 12 * 8), SelectionImage.plan(selection, Options.of(2)));
	}

	@Test
	void singleChunkAndSingleRegion() throws IOException {
		Selection single = selection(new ChunkCoord(5, 6));
		BufferedImage one = export(single, Options.of(16), mapSource(16, new ArrayList<>()), null);
		assertEquals(1, one.getWidth());
		assertEquals(1, one.getHeight());
		assertEquals(colorAt(5, 6), one.getRGB(0, 0));

		Selection region = new Selection();
		region.addRegion(new RegionCoord(-1, 2));
		BufferedImage full = export(region, Options.of(8), mapSource(8, new ArrayList<>()), null);
		assertEquals(64, full.getWidth());
		for (int y = 0; y < 64; y += 9) {
			for (int x = 0; x < 64; x += 7) {
				assertEquals(colorAt(-64L + x, 128L + y), full.getRGB(x, y));
			}
		}
	}

	@Test
	void bandsOfManyRegionRowsAreStitchedCorrectly() throws IOException {
		Selection selection = new Selection();
		for (int rx = -2; rx <= 2; rx++) {
			for (int rz = -3; rz <= 2; rz++) {
				selection.addRegion(new RegionCoord(rx, rz));
			}
		}
		List<RegionCoord> requested = new ArrayList<>();
		BufferedImage image = export(selection, Options.of(16), mapSource(16, requested), null);
		assertEquals(5 * 32, image.getWidth());
		assertEquals(6 * 32, image.getHeight());
		assertEquals(30, requested.size());
		for (int y = 0; y < image.getHeight(); y++) {
			for (int x = 0; x < image.getWidth(); x++) {
				assertEquals(colorAt(-64L + x, -96L + y), image.getRGB(x, y));
			}
		}
	}

	@Test
	void invertedSelectionIsHandledByMaterializing() throws IOException {
		Selection selection = selection(new ChunkCoord(0, 0), new ChunkCoord(3, 0));
		selection.invert();
		assertThrows(IllegalArgumentException.class, () -> SelectionImage.plan(selection, Options.of(16)));
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		assertThrows(IllegalArgumentException.class, () -> SelectionImage.write(selection, Options.of(16),
				mapSource(16, new ArrayList<>()), null, out, SelectionImage.Listener.NONE));
		assertEquals(0, out.size());

		Selection materialized = selection.materialize(Set.of(new RegionCoord(0, 0)));
		BufferedImage image = export(materialized, Options.of(16), mapSource(16, new ArrayList<>()), null);
		// everything of region 0,0 except the two chunks: bounding box 32 x 32
		assertEquals(32, image.getWidth());
		assertEquals(0, image.getRGB(0, 0));
		assertEquals(0, image.getRGB(3, 0));
		assertEquals(colorAt(1, 0), image.getRGB(1, 0));
		assertEquals(colorAt(31, 31), image.getRGB(31, 31));
	}

	@Test
	void emptySelectionIsRefused() {
		assertThrows(IllegalArgumentException.class, () -> SelectionImage.plan(new Selection(), Options.of(16)));
		Selection selection = selection(new ChunkCoord(1, 1));
		selection.removeChunk(new ChunkCoord(1, 1));
		assertThrows(IllegalArgumentException.class, () -> SelectionImage.plan(selection, Options.of(16)));
	}

	@Test
	void regionsWithoutImageStayTransparent() throws IOException {
		Selection selection = selection(new ChunkCoord(0, 0), new ChunkCoord(40, 0));
		RegionImageSource source = region -> region.x() == 0 ? null : mapSource(16, new ArrayList<>()).pixels(region);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		Result result = SelectionImage.write(selection, Options.of(16), source, null, out, SelectionImage.Listener.NONE);
		assertEquals(1, result.regionsDrawn());
		assertEquals(1, result.regionsWithoutImage());
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(out.toByteArray()));
		assertEquals(0, image.getRGB(0, 0));
		assertEquals(colorAt(40, 0), image.getRGB(40, 0));
	}

	// ---- overlay ---------------------------------------------------------------------------------------------------

	@Test
	void blendMatchesSourceOverWithHalfAlpha() {
		int blue = 0xFF0000FF;
		int red = 0xFFFF0000;
		assertEquals(0xFF800080, SelectionImage.blend(blue, red, 0.5f));
		assertEquals(blue, SelectionImage.blend(blue, 0x00FF0000, 0.5f), "transparent overlay leaves the map alone");
		assertEquals(red, SelectionImage.blend(blue, red, 1f));
		// transparent map: the overlay shows with its alpha halved
		assertEquals(0x80FF0000, SelectionImage.blend(0, red, 0.5f));
		// translucent overlay pixel: 0.8 * 0.5 = 0.4
		int translucent = SelectionImage.blend(blue, 0xCCFF0000, 0.5f);
		assertEquals(0xFF, translucent >>> 24);
		assertEquals(Math.round(255 * 0.4f), (translucent >>> 16) & 0xFF);
		assertEquals(Math.round(255 * 0.6f), translucent & 0xFF);
		// equal to java2d's SRC_OVER with an extra alpha of 0.5 on a translucent map pixel
		BufferedImage canvas = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
		canvas.setRGB(0, 0, 0x8000FF00);
		java.awt.Graphics2D g = canvas.createGraphics();
		g.setComposite(java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, 0.5f));
		BufferedImage top = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
		top.setRGB(0, 0, 0xFFFF0000);
		g.drawImage(top, 0, 0, null);
		g.dispose();
		int java2d = canvas.getRGB(0, 0);
		int ours = SelectionImage.blend(0x8000FF00, 0xFFFF0000, 0.5f);
		assertEquals(java2d >>> 24, ours >>> 24, 1);
		for (int shift : new int[] {16, 8, 0}) {
			assertEquals((java2d >>> shift) & 0xFF, (ours >>> shift) & 0xFF, 2, "shift " + shift);
		}
	}

	@Test
	void overlayIsBlendedOnlyWhereItHasPixels() throws IOException {
		Selection selection = selection(new ChunkCoord(0, 0), new ChunkCoord(1, 0), new ChunkCoord(0, 1));
		RegionImageSource base = region -> {
			int[] pixels = new int[32 * 32];
			java.util.Arrays.fill(pixels, 0xFF0000FF);
			return pixels;
		};
		// overlay: red on chunk (1, 0) only, also red on chunk (5, 5) which is not selected
		RegionImageSource overlay = region -> {
			int[] pixels = new int[32 * 32];
			pixels[1] = 0xFFFF0000;
			pixels[5 * 32 + 5] = 0xFFFF0000;
			return pixels;
		};
		BufferedImage image = export(selection, Options.of(16), base, overlay);
		assertEquals(2, image.getWidth());
		assertEquals(2, image.getHeight());
		assertEquals(0xFF0000FF, image.getRGB(0, 0));
		assertEquals(0xFF800080, image.getRGB(1, 0));
		assertEquals(0xFF0000FF, image.getRGB(0, 1));
		assertEquals(0, image.getRGB(1, 1));
		// a different overlay opacity
		BufferedImage opaque = export(selection, Options.of(16).withOverlayAlpha(1f), base, overlay);
		assertEquals(0xFFFF0000, opaque.getRGB(1, 0));
	}

	@Test
	void overlayAtHigherScalesCoversTheChunkPixels() throws IOException {
		Selection selection = selection(new ChunkCoord(0, 0));
		RegionImageSource base = region -> {
			int[] pixels = new int[128 * 128];
			java.util.Arrays.fill(pixels, 0xFF0000FF);
			return pixels;
		};
		RegionImageSource overlay = region -> {
			int[] pixels = new int[128 * 128];
			for (int y = 0; y < 4; y++) {
				for (int x = 0; x < 4; x++) {
					pixels[y * 128 + x] = 0xFFFF0000;
				}
			}
			return pixels;
		};
		BufferedImage image = export(selection, Options.of(4), base, overlay);
		assertEquals(4, image.getWidth());
		for (int y = 0; y < 4; y++) {
			for (int x = 0; x < 4; x++) {
				assertEquals(0xFF800080, image.getRGB(x, y));
			}
		}
	}

	// ---- limits ----------------------------------------------------------------------------------------------------

	@Test
	void pixelLimitIsEnforcedBeforeAnythingIsWritten() throws IOException {
		Selection selection = selection(new ChunkCoord(0, 0), new ChunkCoord(9, 9));
		AtomicInteger calls = new AtomicInteger();
		RegionImageSource counting = region -> {
			calls.incrementAndGet();
			return new int[32 * 32];
		};
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		// 10 x 10 = 100 pixels
		assertThrows(IllegalArgumentException.class, () -> SelectionImage.write(selection,
				Options.of(16).withMaxPixels(99), counting, null, out, SelectionImage.Listener.NONE));
		assertEquals(0, out.size());
		assertEquals(0, calls.get());
		SelectionImage.write(selection, Options.of(16).withMaxPixels(100), counting, null, out,
				SelectionImage.Listener.NONE);
		assertTrue(out.size() > 0);
	}

	@Test
	void imageDimensionLimit() {
		Selection selection = selection(new ChunkCoord(0, 0), new ChunkCoord(1_100_000, 0));
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> SelectionImage.plan(selection, Options.of(16).withMaxBandPixels(Long.MAX_VALUE)
						.withMaxPixels(Long.MAX_VALUE)));
		assertTrue(e.getMessage().contains("exceeds"), e.getMessage());
		Selection tall = selection(new ChunkCoord(0, -1_000_000), new ChunkCoord(0, 1_000_000));
		assertThrows(IllegalArgumentException.class, () -> SelectionImage.plan(tall, Options.of(16)));
		// 2^20 wide is allowed
		Selection widest = selection(new ChunkCoord(0, 0), new ChunkCoord((1 << 20) - 1, 0));
		Plan plan = SelectionImage.plan(widest, Options.of(16).withMaxBandPixels(Long.MAX_VALUE));
		assertEquals(1 << 20, plan.width());
	}

	@Test
	void bandLimitProtectsMemory() {
		// at scale 1 a region row is 512 pixels high: 2^20 wide would need 2 GiB of pixels
		Selection selection = selection(new ChunkCoord(0, 0), new ChunkCoord(60_000, 40));
		Options options = Options.of(1).withMaxPixels(Long.MAX_VALUE);
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> SelectionImage.plan(selection, options.withMaxBandPixels(1L << 24)));
		assertTrue(e.getMessage().contains("band"), e.getMessage());
		// a narrow area is fine at the same scale
		Selection narrow = selection(new ChunkCoord(0, 0), new ChunkCoord(100, 4000));
		SelectionImage.plan(narrow, options.withMaxBandPixels(1L << 24));
	}

	@Test
	void optionsAreChecked() {
		for (int scale : new int[] {0, 3, 32, -1, 6}) {
			assertThrows(IllegalArgumentException.class, () -> Options.of(scale));
		}
		assertThrows(IllegalArgumentException.class, () -> Options.of(1).withOverlayAlpha(0f));
		assertThrows(IllegalArgumentException.class, () -> Options.of(1).withOverlayAlpha(1.5f));
		assertThrows(IllegalArgumentException.class, () -> Options.of(1).withOverlayAlpha(Float.NaN));
		assertThrows(IllegalArgumentException.class, () -> Options.of(1).withMaxPixels(0));
	}

	@Test
	void wrongSizedSourceImagesAreRefused() {
		Selection selection = selection(new ChunkCoord(0, 0));
		assertThrows(IllegalStateException.class, () -> SelectionImage.write(selection, Options.of(16),
				region -> new int[10], null, new ByteArrayOutputStream(), SelectionImage.Listener.NONE));
		assertThrows(IllegalStateException.class, () -> SelectionImage.write(selection, Options.of(16),
				region -> new int[1024], region -> new int[1023], new ByteArrayOutputStream(),
				SelectionImage.Listener.NONE));
	}

	@Test
	void sourceFailuresPropagate() {
		Selection selection = selection(new ChunkCoord(0, 0));
		assertThrows(IOException.class, () -> SelectionImage.write(selection, Options.of(16), region -> {
			throw new IOException("tile unavailable");
		}, null, new ByteArrayOutputStream(), SelectionImage.Listener.NONE));
	}

	// ---- progress and cancel -----------------------------------------------------------------------------------------

	@Test
	void reportsProgressPerRegionRow() throws IOException {
		Selection selection = new Selection();
		selection.addRegion(new RegionCoord(0, 0));
		selection.addRegion(new RegionCoord(1, 2));
		List<int[]> reports = new ArrayList<>();
		SelectionImage.Listener listener = new SelectionImage.Listener() {
			@Override
			public void progress(int rowsDone, int rowsTotal) {
				reports.add(new int[] {rowsDone, rowsTotal});
			}
		};
		Result result = SelectionImage.write(selection, Options.of(16), mapSource(16, new ArrayList<>()), null,
				new ByteArrayOutputStream(), listener);
		assertEquals(3, reports.size());
		assertArrayEquals(new int[] {1, 3}, reports.get(0));
		assertArrayEquals(new int[] {3, 3}, reports.get(2));
		assertEquals(2, result.regionsDrawn());
	}

	@Test
	void cancelStopsTheExport() throws IOException {
		Selection selection = new Selection();
		for (int rz = 0; rz < 5; rz++) {
			selection.addRegion(new RegionCoord(0, rz));
		}
		AtomicInteger rows = new AtomicInteger();
		SelectionImage.Listener listener = new SelectionImage.Listener() {
			@Override
			public void progress(int rowsDone, int rowsTotal) {
				rows.set(rowsDone);
			}

			@Override
			public boolean isCancelled() {
				return rows.get() >= 2;
			}
		};
		List<RegionCoord> requested = new ArrayList<>();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		Result result = SelectionImage.write(selection, Options.of(16), mapSource(16, requested), null, out, listener);
		assertTrue(result.cancelled());
		assertEquals(2, requested.size());
		boolean readable;
		try {
			readable = ImageIO.read(new ByteArrayInputStream(out.toByteArray())) != null;
		} catch (IOException | RuntimeException e) {
			readable = false;
		}
		assertFalse(readable, "a cancelled export is an incomplete PNG");

		Result immediately = SelectionImage.write(selection, Options.of(16), mapSource(16, requested), null,
				new ByteArrayOutputStream(), new SelectionImage.Listener() {
					@Override
					public boolean isCancelled() {
						return true;
					}
				});
		assertTrue(immediately.cancelled());
		assertEquals(0, immediately.regionsDrawn());
	}
}
