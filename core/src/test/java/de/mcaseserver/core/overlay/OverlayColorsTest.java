package de.mcaseserver.core.overlay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import de.mcaseserver.core.selection.ChunkSet;
import java.awt.Color;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OverlayColorsTest {
	/** Verbatim copy of {@code OverlayPool.getColorGrade} of the original (using AWT's HSBtoRGB). */
	private static int originalColorGrade(int value, int min, int max, float minHue, float maxHue) {
		if (value <= min) {
			return Color.HSBtoRGB(minHue, 1, 1);
		}
		if (value >= max) {
			return Color.HSBtoRGB(maxHue, 1, 1);
		}
		float percent = (float) (value - min) / (max - min);
		float hue = minHue + percent * (maxHue - minHue);
		return Color.HSBtoRGB(hue, 1, 1);
	}

	private static Overlay overlay(int min, int max, float minHue, float maxHue) {
		return new Overlay(OverlayType.DATA_VERSION, true, min, max, null, null, minHue, maxHue, List.of(), null, null);
	}

	@Test
	void hsbMatchesAwtForAllHues() {
		for (int i = -2000; i <= 3000; i++) {
			float hue = i / 1000f;
			assertEquals(Color.HSBtoRGB(hue, 1, 1), OverlayColors.hsbToRgb(hue), "hue " + hue);
		}
		Random random = new Random(7);
		for (int i = 0; i < 200_000; i++) {
			float hue = (random.nextFloat() - 0.5f) * 8f;
			assertEquals(Color.HSBtoRGB(hue, 1, 1), OverlayColors.hsbToRgb(hue), "hue " + hue);
		}
		assertEquals(0xFFFF0000, OverlayColors.hsbToRgb(0f));
		assertEquals(0xFF0000FF, OverlayColors.hsbToRgb(0.6666667f));
	}

	@Test
	void colorMatchesTheOriginalFormula() {
		Random random = new Random(11);
		for (int i = 0; i < 100_000; i++) {
			int min = random.nextInt(2000) - 1000;
			int max = min + 1 + random.nextInt(100_000);
			float minHue = random.nextFloat() * 2f - 0.5f;
			float maxHue = random.nextFloat() * 2f - 0.5f;
			int value = min - 10 + random.nextInt(max - min + 20);
			Overlay overlay = overlay(min, max, minHue, maxHue);
			assertEquals(originalColorGrade(value, min, max, minHue, maxHue), OverlayColors.color(value, overlay),
					"value " + value + " in " + min + ".." + max);
		}
	}

	@Test
	void defaultBlueToRedGradient() {
		Overlay overlay = overlay(0, 100, Overlay.DEFAULT_MIN_HUE, Overlay.DEFAULT_MAX_HUE);
		assertEquals(0xFF0000FF, OverlayColors.color(0, overlay));
		assertEquals(0xFF0000FF, OverlayColors.color(-50, overlay));
		assertEquals(0xFFFF0000, OverlayColors.color(100, overlay));
		assertEquals(0xFFFF0000, OverlayColors.color(Long.MAX_VALUE, overlay));
		assertEquals(0xFF0000FF, OverlayColors.color(Long.MIN_VALUE, overlay));
		assertEquals(originalColorGrade(50, 0, 100, Overlay.DEFAULT_MIN_HUE, Overlay.DEFAULT_MAX_HUE),
				OverlayColors.color(50, overlay));
	}

	@Test
	void wideRangeDoesNotOverflow() {
		Overlay overlay = overlay(Integer.MIN_VALUE, Integer.MAX_VALUE, 0f, 0.5f);
		int mid = OverlayColors.color(0, overlay);
		assertEquals(Color.HSBtoRGB(0.25f, 1, 1), mid);
	}

	@Test
	void invalidOverlaysCannotBeColoured() {
		Overlay noBounds = new Overlay(OverlayType.DATA_VERSION, true, null, null, null, null, 0f, 1f, List.of(), null,
				null);
		assertThrows(IllegalArgumentException.class, () -> OverlayColors.color(1, noBounds));
		assertThrows(IllegalArgumentException.class, () -> OverlayColors.color(1, overlay(5, 5, 0f, 1f)));
		assertThrows(IllegalArgumentException.class,
				() -> OverlayColors.renderRegion(new long[1024], new ChunkSet(), overlay(9, 3, 0f, 1f), 1));
	}

	@ParameterizedTest
	@ValueSource(ints = {1, 2, 4, 8, 16})
	void regionImageLiesOverTheRegionTile(int scale) {
		long[] values = new long[1024];
		ChunkSet has = new ChunkSet();
		// chunk (1, 0) = index 1 and chunk (0, 2) = index 64 have values, everything else none
		values[1] = 100;
		values[64] = 0;
		has.set(1);
		has.set(64);
		Overlay overlay = overlay(0, 100, Overlay.DEFAULT_MIN_HUE, Overlay.DEFAULT_MAX_HUE);
		int[] pixels = OverlayColors.renderRegion(values, has, overlay, scale);
		int size = 512 / scale;
		int chunk = 16 / scale;
		assertEquals(size * size, pixels.length);
		assertEquals(size, OverlayColors.regionPixels(scale));
		int red = 0xFFFF0000;
		int blue = 0xFF0000FF;
		int opaque = 0;
		for (int y = 0; y < size; y++) {
			for (int x = 0; x < size; x++) {
				int expected = 0;
				if (x / chunk == 1 && y / chunk == 0) {
					expected = red;
				} else if (x / chunk == 0 && y / chunk == 2) {
					expected = blue;
				}
				assertEquals(expected, pixels[y * size + x], "pixel " + x + "," + y);
				if (expected != 0) {
					opaque++;
				}
			}
		}
		assertEquals(2 * chunk * chunk, opaque);
	}

	@Test
	void rejectsBadScalesAndArrays() {
		Overlay overlay = overlay(0, 1, 0f, 1f);
		for (int scale : new int[] {0, -1, 3, 32, 6}) {
			assertThrows(IllegalArgumentException.class,
					() -> OverlayColors.renderRegion(new long[1024], new ChunkSet(), overlay, scale));
		}
		assertThrows(IllegalArgumentException.class,
				() -> OverlayColors.renderRegion(new long[10], new ChunkSet(), overlay, 1));
	}
}
