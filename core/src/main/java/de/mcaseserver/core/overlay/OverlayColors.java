package de.mcaseserver.core.overlay;

import de.mcaseserver.core.selection.ChunkSet;

/**
 * Colours of overlay values: a hue between {@code minHue} and {@code maxHue} at full saturation and brightness.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.tile.OverlayPool#getColorGrade and java.awt.Color#HSBtoRGB),
 * MIT License. A value at or below {@code min} gets the colour of {@code minHue}, a value at or above {@code max}
 * the colour of {@code maxHue}, a value in between interpolates the hue linearly (the hue wraps around 1). Colours
 * are opaque. Differences: values are 64 bits wide (the original truncates to 32 bits); a chunk without a value is
 * fully transparent (the original colours it like the value 0).
 */
public final class OverlayColors {
	/** Edge length of a region image at scale 1. */
	public static final int REGION_SIZE = 512;
	/** Edge length of a chunk in blocks. */
	public static final int CHUNK_SIZE = 16;
	/** Chunks per region side. */
	public static final int CHUNKS_PER_SIDE = 32;

	private OverlayColors() {
	}

	/**
	 * The colour of a value.
	 *
	 * @return opaque ARGB
	 * @throws IllegalArgumentException if the overlay has no usable bounds
	 */
	public static int color(long value, Overlay overlay) {
		requireValid(overlay);
		return color(value, overlay.min(), overlay.max(), overlay.minHue(), overlay.maxHue());
	}

	private static void requireValid(Overlay overlay) {
		if (overlay.min() == null || overlay.max() == null || overlay.min() >= overlay.max()) {
			throw new IllegalArgumentException("overlay needs min < max");
		}
	}

	private static int color(long value, int min, int max, float minHue, float maxHue) {
		if (value <= min) {
			return hsbToRgb(minHue);
		}
		if (value >= max) {
			return hsbToRgb(maxHue);
		}
		float percent = (float) (value - min) / (float) ((long) max - min);
		float hue = minHue + percent * (maxHue - minHue);
		return hsbToRgb(hue);
	}

	/** {@code java.awt.Color.HSBtoRGB(hue, 1, 1)} without AWT. */
	static int hsbToRgb(float hue) {
		float h = (hue - (float) Math.floor(hue)) * 6.0f;
		float f = h - (float) Math.floor(h);
		float q = 1.0f - f;
		// same operations as AWT, so that the rounding is identical
		float t = 1.0f - (1.0f - f);
		int r;
		int g;
		int b;
		switch ((int) h) {
			case 0 -> {
				r = 255;
				g = (int) (t * 255.0f + 0.5f);
				b = 0;
			}
			case 1 -> {
				r = (int) (q * 255.0f + 0.5f);
				g = 255;
				b = 0;
			}
			case 2 -> {
				r = 0;
				g = 255;
				b = (int) (t * 255.0f + 0.5f);
			}
			case 3 -> {
				r = 0;
				g = (int) (q * 255.0f + 0.5f);
				b = 255;
			}
			case 4 -> {
				r = (int) (t * 255.0f + 0.5f);
				g = 0;
				b = 255;
			}
			default -> {
				r = 255;
				g = 0;
				b = (int) (q * 255.0f + 0.5f);
			}
		}
		return 0xFF000000 | (r << 16) | (g << 8) | b;
	}

	/** Edge length in pixels of a region image at the scale (512 / scale). */
	public static int regionPixels(int scale) {
		requireScale(scale);
		return REGION_SIZE / scale;
	}

	private static void requireScale(int scale) {
		if (scale < 1 || scale > CHUNK_SIZE || Integer.bitCount(scale) != 1) {
			throw new IllegalArgumentException("scale must be 1, 2, 4, 8 or 16: " + scale);
		}
	}

	/**
	 * Renders the colours of a region as an image that lies 1:1 over the region image of the same scale: it is
	 * {@code 512 / scale} pixels wide and every chunk covers {@code 16 / scale} by {@code 16 / scale} pixels (at scale
	 * 16 one pixel per chunk). Chunks without a value are transparent (0).
	 *
	 * @param values the 1024 values, indexed by {@code x + 32 * z} of the chunk in the region
	 * @param has    the chunks that have a value
	 * @param scale  1, 2, 4, 8 or 16
	 * @return ARGB pixels, row by row
	 * @throws IllegalArgumentException if the overlay has no usable bounds, the scale is invalid or {@code values} does
	 *                                  not have 1024 entries
	 */
	public static int[] renderRegion(long[] values, ChunkSet has, Overlay overlay, int scale) {
		requireValid(overlay);
		requireScale(scale);
		if (values.length != ChunkSet.SIZE) {
			throw new IllegalArgumentException("values must have " + ChunkSet.SIZE + " entries");
		}
		int size = REGION_SIZE / scale;
		int chunkPixels = CHUNK_SIZE / scale;
		int min = overlay.min();
		int max = overlay.max();
		int[] pixels = new int[size * size];
		for (int cz = 0; cz < CHUNKS_PER_SIDE; cz++) {
			for (int cx = 0; cx < CHUNKS_PER_SIDE; cx++) {
				int index = cz * CHUNKS_PER_SIDE + cx;
				if (!has.get(index)) {
					continue;
				}
				int argb = color(values[index], min, max, overlay.minHue(), overlay.maxHue());
				for (int py = 0; py < chunkPixels; py++) {
					int row = (cz * chunkPixels + py) * size + cx * chunkPixels;
					for (int px = 0; px < chunkPixels; px++) {
						pixels[row + px] = argb;
					}
				}
			}
		}
		return pixels;
	}

	/** Renders the values of a computed region, see {@link #renderRegion(long[], ChunkSet, Overlay, int)}. */
	public static int[] renderRegion(RegionValues values, Overlay overlay, int scale) {
		return renderRegion(values.values(), values.has(), overlay, scale);
	}
}
