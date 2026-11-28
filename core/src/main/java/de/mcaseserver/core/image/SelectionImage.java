package de.mcaseserver.core.image;

import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Objects;
import java.util.PrimitiveIterator;
import java.util.zip.Deflater;

/**
 * Exports a selection as one PNG, like "Export selection as image" of MCA Selector: the image covers the bounding box
 * of the selected chunks, only selected chunks are visible, everything else is transparent. The pixels come from a
 * {@link RegionImageSource} (rendered region tiles), optionally blended with a second source (an overlay) at 50 %.
 *
 * <p>The image is written one region row at a time into a {@link StreamingPngWriter}, so memory use is one band of
 * {@code width * 512 / scale} pixels plus one region image per source, not the whole image. Size limits are checked
 * before anything is written.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.job.ExportImageSelectionJob), MIT License. Differences: the
 * image is streamed instead of held in memory (the original needs an {@code int[]} of the full size), the size is
 * limited by {@link Options#maxPixels()}, the scale can be reduced, a region without an image (source returns
 * {@code null}) stays transparent, and an inverted selection is not accepted (the caller materializes it with the
 * existing regions first).
 */
public final class SelectionImage {
	/** Blocks per chunk side. */
	private static final int CHUNK_BLOCKS = 16;
	/** Blocks per region side. */
	private static final int REGION_BLOCKS = 512;

	private SelectionImage() {
	}

	/** Supplies the image of a region. */
	@FunctionalInterface
	public interface RegionImageSource {
		/**
		 * The ARGB pixels of the region at the scale of the export, row by row: {@code 512 / scale} squared entries,
		 * the region's chunk (0,0) in the top left corner. {@code null} if there is no image (the region is then left
		 * transparent). The array is only read during the call sequence of one region.
		 */
		int[] pixels(RegionCoord region) throws IOException;
	}

	/** Receives progress and can cancel the export. */
	public interface Listener {
		Listener NONE = new Listener() {
		};

		/** Called after each band (region row) has been written. */
		default void progress(int rowsDone, int rowsTotal) {
		}

		/** Polled between regions; return true to stop. The output is then incomplete and must be discarded. */
		default boolean isCancelled() {
			return false;
		}
	}

	/**
	 * Settings of an export.
	 *
	 * @param scale            blocks per pixel: 1, 2, 4, 8 or 16 (a chunk is {@code 16 / scale} pixels wide)
	 * @param maxPixels        most pixels the image may have
	 * @param maxBandPixels    most pixels held in memory for one region row ({@code width * 512 / scale})
	 * @param compressionLevel {@link Deflater#DEFAULT_COMPRESSION} or 0 to 9
	 * @param overlayAlpha     opacity of the overlay source, greater than 0 and at most 1 (the original uses 0.5)
	 */
	public record Options(int scale, long maxPixels, long maxBandPixels, int compressionLevel, float overlayAlpha) {
		/** Default limit of the pixel count: 2^31, the limit of the original. */
		public static final long DEFAULT_MAX_PIXELS = 1L << 31;
		/** Default limit of one band: 64 Mi pixels (256 MiB). */
		public static final long DEFAULT_MAX_BAND_PIXELS = 1L << 26;

		public Options {
			if (scale < 1 || scale > CHUNK_BLOCKS || Integer.bitCount(scale) != 1) {
				throw new IllegalArgumentException("scale must be 1, 2, 4, 8 or 16: " + scale);
			}
			if (maxPixels < 1 || maxBandPixels < 1) {
				throw new IllegalArgumentException("limits must be positive");
			}
			if (!(overlayAlpha > 0f && overlayAlpha <= 1f)) {
				throw new IllegalArgumentException("overlay alpha must be in (0, 1]: " + overlayAlpha);
			}
		}

		/** Options with the default limits, default compression and the original's 50 % overlay. */
		public static Options of(int scale) {
			return new Options(scale, DEFAULT_MAX_PIXELS, DEFAULT_MAX_BAND_PIXELS, Deflater.DEFAULT_COMPRESSION, 0.5f);
		}

		public Options withMaxPixels(long newMaxPixels) {
			return new Options(scale, newMaxPixels, maxBandPixels, compressionLevel, overlayAlpha);
		}

		public Options withMaxBandPixels(long newMaxBandPixels) {
			return new Options(scale, maxPixels, newMaxBandPixels, compressionLevel, overlayAlpha);
		}

		public Options withOverlayAlpha(float newOverlayAlpha) {
			return new Options(scale, maxPixels, maxBandPixels, compressionLevel, newOverlayAlpha);
		}
	}

	/**
	 * Size and position of the image.
	 *
	 * @param minChunkX    smallest selected chunk x (absolute)
	 * @param minChunkZ    smallest selected chunk z
	 * @param widthChunks  chunks from the smallest to the largest selected x
	 * @param heightChunks chunks from the smallest to the largest selected z
	 * @param width        width of the image in pixels
	 * @param height       height of the image in pixels
	 */
	public record Plan(int minChunkX, int minChunkZ, int widthChunks, int heightChunks, int width, int height) {
		public long pixels() {
			return (long) width * height;
		}
	}

	/** Outcome of an export. */
	public record Result(boolean cancelled, Plan plan, int regionsDrawn, int regionsWithoutImage) {
	}

	/**
	 * Computes the bounding box of a selection and checks the size limits.
	 *
	 * @throws IllegalArgumentException if the selection is inverted (materialize it first) or empty, or the image would
	 *                                  exceed {@code options.maxPixels()}, {@code options.maxBandPixels()} or
	 *                                  {@link StreamingPngWriter#MAX_DIMENSION}
	 */
	public static Plan plan(Selection selection, Options options) {
		Objects.requireNonNull(selection, "selection");
		Objects.requireNonNull(options, "options");
		if (selection.isInverted()) {
			throw new IllegalArgumentException("an inverted selection has no bounding box; materialize it first");
		}
		long minX = Long.MAX_VALUE;
		long minZ = Long.MAX_VALUE;
		long maxX = Long.MIN_VALUE;
		long maxZ = Long.MIN_VALUE;
		for (RegionCoord region : selection.storedRegions()) {
			ChunkSet set = selection.storedChunks(region);
			PrimitiveIterator.OfInt indexes = set.iterator();
			while (indexes.hasNext()) {
				int index = indexes.nextInt();
				long cx = region.x() * 32L + (index & 31);
				long cz = region.z() * 32L + (index >> 5);
				minX = Math.min(minX, cx);
				maxX = Math.max(maxX, cx);
				minZ = Math.min(minZ, cz);
				maxZ = Math.max(maxZ, cz);
			}
		}
		if (minX == Long.MAX_VALUE) {
			throw new IllegalArgumentException("the selection is empty");
		}
		long chunkPixels = CHUNK_BLOCKS / options.scale();
		long widthChunks = maxX - minX + 1;
		long heightChunks = maxZ - minZ + 1;
		long width = widthChunks * chunkPixels;
		long height = heightChunks * chunkPixels;
		if (width > StreamingPngWriter.MAX_DIMENSION || height > StreamingPngWriter.MAX_DIMENSION) {
			throw new IllegalArgumentException(
					"image size " + width + "x" + height + " exceeds " + StreamingPngWriter.MAX_DIMENSION);
		}
		StreamingPngWriter.checkSize((int) width, (int) height, options.maxPixels());
		long bandPixels = width * Math.min(height, REGION_BLOCKS / options.scale());
		if (bandPixels > options.maxBandPixels()) {
			throw new IllegalArgumentException("a band of " + bandPixels + " pixels exceeds the limit of "
					+ options.maxBandPixels() + "; select a narrower area or a smaller scale");
		}
		return new Plan((int) minX, (int) minZ, (int) widthChunks, (int) heightChunks, (int) width, (int) height);
	}

	/**
	 * Writes the image of a selection as PNG.
	 *
	 * @param selection a selection that is not inverted and not empty
	 * @param base      the region images (the map)
	 * @param overlay   a second image per region that is blended over the map with {@code options.overlayAlpha()}
	 *                  (transparent pixels leave the map unchanged), or {@code null}
	 * @param out       target; not closed or flushed
	 * @return the outcome; if it is cancelled the PNG is incomplete
	 * @throws IllegalArgumentException if the selection is unusable or the limits are exceeded; nothing is written then
	 * @throws IllegalStateException    if a source returns an array of the wrong size
	 * @throws IOException              if writing fails or a source fails
	 */
	public static Result write(Selection selection, Options options, RegionImageSource base, RegionImageSource overlay,
			OutputStream out, Listener listener) throws IOException {
		Objects.requireNonNull(base, "base");
		Objects.requireNonNull(out, "out");
		Objects.requireNonNull(listener, "listener");
		Plan plan = plan(selection, options);
		int regionPixels = REGION_BLOCKS / options.scale();
		int chunkPixels = CHUNK_BLOCKS / options.scale();
		long originX = (long) plan.minChunkX() * chunkPixels;
		long originZ = (long) plan.minChunkZ() * chunkPixels;
		int firstRegionX = Math.floorDiv(plan.minChunkX(), 32);
		int lastRegionX = Math.floorDiv(plan.minChunkX() + plan.widthChunks() - 1, 32);
		int firstRegionZ = Math.floorDiv(plan.minChunkZ(), 32);
		int lastRegionZ = Math.floorDiv(plan.minChunkZ() + plan.heightChunks() - 1, 32);
		int rowsTotal = lastRegionZ - firstRegionZ + 1;
		int[] band = new int[(int) (plan.width() * (long) Math.min(plan.height(), regionPixels))];
		int drawn = 0;
		int withoutImage = 0;
		int rowsDone = 0;

		try (StreamingPngWriter writer = new StreamingPngWriter(out, plan.width(), plan.height(),
				options.compressionLevel(), options.maxPixels())) {
			for (int rz = firstRegionZ; rz <= lastRegionZ; rz++) {
				// image rows covered by this region row
				long top = Math.max((long) rz * regionPixels, originZ) - originZ;
				long bottom = Math.min((long) (rz + 1) * regionPixels, originZ + plan.height()) - originZ;
				int bandRows = (int) (bottom - top);
				Arrays.fill(band, 0, bandRows * plan.width(), 0);
				for (int rx = firstRegionX; rx <= lastRegionX; rx++) {
					if (listener.isCancelled()) {
						return new Result(true, plan, drawn, withoutImage);
					}
					RegionCoord region = new RegionCoord(rx, rz);
					ChunkSet chunks = selection.selectedChunks(region);
					if (chunks.isEmpty()) {
						continue;
					}
					int[] mapPixels = checked(base.pixels(region), region, regionPixels);
					if (mapPixels == null) {
						withoutImage++;
						continue;
					}
					int[] overlayPixels = overlay == null ? null : checked(overlay.pixels(region), region, regionPixels);
					copyChunks(band, plan.width(), (long) rx * regionPixels - originX, (long) rz * regionPixels - originZ - top,
							chunks, mapPixels, overlayPixels, regionPixels, chunkPixels, options.overlayAlpha());
					drawn++;
				}
				writer.writeRows(band, 0, bandRows);
				rowsDone++;
				listener.progress(rowsDone, rowsTotal);
				if (listener.isCancelled()) {
					return new Result(true, plan, drawn, withoutImage);
				}
			}
			writer.finish();
		}
		return new Result(false, plan, drawn, withoutImage);
	}

	private static int[] checked(int[] pixels, RegionCoord region, int regionPixels) {
		if (pixels != null && pixels.length != regionPixels * regionPixels) {
			throw new IllegalStateException("image of region " + region.x() + "," + region.z() + " has "
					+ pixels.length + " pixels, expected " + regionPixels * regionPixels);
		}
		return pixels;
	}

	/**
	 * Copies the selected chunks of a region into the band.
	 *
	 * @param offsetX x of the region's left edge in the image
	 * @param offsetY y of the region's top edge relative to the top row of the band
	 */
	private static void copyChunks(int[] band, int bandWidth, long offsetX, long offsetY, ChunkSet chunks, int[] map,
			int[] overlay, int regionPixels, int chunkPixels, float overlayAlpha) {
		for (int index = 0; index < ChunkSet.SIZE; index++) {
			if (!chunks.get(index)) {
				continue;
			}
			int srcX = (index & 31) * chunkPixels;
			int srcY = (index >> 5) * chunkPixels;
			for (int py = 0; py < chunkPixels; py++) {
				int src = (srcY + py) * regionPixels + srcX;
				int dst = (int) ((offsetY + srcY + py) * bandWidth + offsetX + srcX);
				for (int px = 0; px < chunkPixels; px++) {
					int pixel = map[src + px];
					band[dst + px] = overlay == null ? pixel : blend(pixel, overlay[src + px], overlayAlpha);
				}
			}
		}
	}

	/**
	 * Draws {@code top} over {@code bottom} (source-over, straight alpha) with the opacity of {@code top} multiplied by
	 * {@code alpha}, like {@code AlphaComposite.SRC_OVER} with an extra alpha. A transparent {@code top} leaves
	 * {@code bottom} unchanged.
	 */
	static int blend(int bottom, int top, float alpha) {
		int topAlpha = top >>> 24;
		if (topAlpha == 0) {
			return bottom;
		}
		float as = topAlpha / 255f * alpha;
		float ab = (bottom >>> 24) / 255f;
		float ar = as + ab * (1f - as);
		if (ar <= 0f) {
			return 0;
		}
		float wb = ab * (1f - as);
		int a = Math.round(ar * 255f);
		int r = channel(bottom >>> 16, top >>> 16, wb, as, ar);
		int g = channel(bottom >>> 8, top >>> 8, wb, as, ar);
		int b = channel(bottom, top, wb, as, ar);
		return (a << 24) | (r << 16) | (g << 8) | b;
	}

	private static int channel(int bottom, int top, float bottomWeight, float topWeight, float resultAlpha) {
		float c = ((bottom & 0xFF) * bottomWeight + (top & 0xFF) * topWeight) / resultAlpha;
		return Math.min(255, Math.max(0, Math.round(c)));
	}
}
