package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionHeader;
import de.mcaseserver.core.version.DataVersions;
import de.mcaseserver.core.version.VersionRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.IntFunction;

/**
 * Renders one region (32x32 chunks, 512x512 blocks) into an ARGB image, one pixel per block, like MCA Selector's
 * map. Supports chunks of DataVersion {@value DataVersions#MIN_RENDER_DATA_VERSION} (Minecraft 1.9, and chunks
 * without DataVersion) and above.
 *
 * <p>The renderer never throws for bad chunk data: chunks that cannot be read or drawn show the corrupted marker and
 * are reported in the {@link RenderResult}; chunks of unsupported versions are filled with
 * {@link #UNSUPPORTED_VERSION_COLOR}. The only exception is {@link ColorMappingLoadException}, which signals a broken
 * installation and is never hidden behind chunk markers.
 *
 * <p>Instances are immutable and thread-safe; each call allocates its own buffers (about 2.5 MiB).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.tile.TileImage), MIT License. Differences: the image is a plain
 * {@code int[]}; chunks of unsupported versions are painted after shading so the colour is exact.
 */
public final class RegionRenderer {
	/** Edge length of a region image in pixels at scale 1. */
	public static final int REGION_SIZE = 512;
	public static final int CHUNK_SIZE = 16;
	public static final int CHUNKS_PER_SIDE = 32;
	/** Edge length of the header-only image: one pixel per chunk. */
	public static final int HEADER_IMAGE_SIZE = CHUNKS_PER_SIDE;

	/** Colour of chunks that exist in the header image, MCA Selector's default LOD colour (0, 0.64, 0). */
	public static final int DEFAULT_LOD_COLOR = 0xFF00A300;

	/**
	 * Colour of chunks whose DataVersion is below {@link DataVersions#MIN_RENDER_DATA_VERSION}: a neutral grey-purple
	 * (RGB 111, 106, 124) that no biome or block colour of the map resembles. Only chunks that store a DataVersion
	 * below 100 (or a negative one) are affected, which no Minecraft version writes. MCA Selector has no counterpart; it
	 * draws nothing for them (its null renderer).
	 */
	public static final int UNSUPPORTED_VERSION_COLOR = 0xFF6F6A7C;

	private static final short MARKER_HEIGHT = 64;

	private final VersionRegistry<ChunkRenderer> renderers;
	private final VersionRegistry<ColorMapping> colorMappings;

	/** Renderer with the bundled colour tables only. */
	public RegionRenderer() {
		this(FallbackColors.NONE);
	}

	/**
	 * Renderer that asks {@code fallback} for blocks the bundled colour tables do not know.
	 */
	public RegionRenderer(FallbackColors fallback) {
		this(ChunkRenderers.registry(), ColorMappings.registry(fallback));
	}

	RegionRenderer(VersionRegistry<ChunkRenderer> renderers, VersionRegistry<ColorMapping> colorMappings) {
		this.renderers = Objects.requireNonNull(renderers, "renderers");
		this.colorMappings = Objects.requireNonNull(colorMappings, "colorMappings");
	}

	/** Renders a region file into a 512x512 image. */
	public RenderResult render(RegionFileReader reader, RenderSettings settings) {
		Objects.requireNonNull(reader, "reader");
		return render(reader::read, settings, 1);
	}

	/**
	 * Renders a region from any source of chunks.
	 *
	 * @param chunks   returns the chunk in the slot with the given region index (0 to 1023, {@code z * 32 + x})
	 * @param settings render settings
	 */
	public RenderResult render(IntFunction<ChunkReadResult> chunks, RenderSettings settings) {
		return render(chunks, settings, 1);
	}

	/**
	 * Renders a region at a reduced size: only every {@code scale}-th block column is drawn, so the image is
	 * {@code 512 / scale} pixels wide.
	 *
	 * @param scale 1, 2, 4, 8 or 16
	 */
	public RenderResult render(IntFunction<ChunkReadResult> chunks, RenderSettings settings, int scale) {
		Objects.requireNonNull(chunks, "chunks");
		Objects.requireNonNull(settings, "settings");
		if (scale < 1 || scale > CHUNK_SIZE || Integer.bitCount(scale) != 1) {
			throw new IllegalArgumentException("scale must be 1, 2, 4, 8 or 16: " + scale);
		}

		int size = REGION_SIZE / scale;
		int chunkSize = CHUNK_SIZE / scale;
		int pixels = size * size;
		boolean waterShading = settings.shade() && settings.shadeWater() && !settings.renderCaves();

		int[] pixelBuffer = new int[pixels];
		int[] waterPixels = waterShading ? new int[pixels] : null;
		short[] terrainHeights = new short[pixels];
		short[] waterHeights = waterShading ? new short[pixels] : null;
		Buffers buffers = new Buffers(pixelBuffer, waterPixels, terrainHeights, waterHeights, scale);

		List<Integer> corrupted = new ArrayList<>();
		List<Integer> unsupported = new ArrayList<>();

		for (int index = 0; index < RegionFormat.CHUNKS_PER_REGION; index++) {
			int x = (index & (CHUNKS_PER_SIDE - 1)) * chunkSize;
			int z = (index >> 5) * chunkSize;

			ChunkReadResult result;
			try {
				result = chunks.apply(index);
			} catch (RuntimeException e) {
				result = null;
			}
			if (result instanceof ChunkReadResult.Absent) {
				continue;
			}
			if (!(result instanceof ChunkReadResult.Decoded decoded)) {
				// failed to read, or not decodable (raw data, a null result)
				drawMarker(buffers, x, z);
				corrupted.add(index);
				continue;
			}

			CompoundTag root = decoded.root();
			int dataVersion = DataVersions.of(root);
			ChunkRenderer renderer = dataVersion < DataVersions.MIN_RENDER_DATA_VERSION ? null : renderers.get(dataVersion);
			ColorMapping colorMapping = renderer == null ? null : colorMappings.get(dataVersion);
			if (colorMapping == null) {
				fillHeights(buffers, x, z);
				unsupported.add(index);
				continue;
			}

			try {
				drawChunk(renderer, colorMapping, root, x, z, settings, buffers);
			} catch (ColorMappingLoadException e) {
				throw e;
			} catch (RuntimeException e) {
				drawMarker(buffers, x, z);
				corrupted.add(index);
			}
		}

		if (settings.renderCaves()) {
			flatShade(pixelBuffer, terrainHeights, size);
		} else if (settings.shade() && !settings.renderLayerOnly()) {
			shade(pixelBuffer, waterPixels, terrainHeights, waterHeights, size, settings);
		}

		for (int index : unsupported) {
			fillArea(pixelBuffer, size, (index & (CHUNKS_PER_SIDE - 1)) * chunkSize, (index >> 5) * chunkSize,
					chunkSize, UNSUPPORTED_VERSION_COLOR);
		}
		return new RenderResult(size, pixelBuffer, corrupted, unsupported.size());
	}

	/**
	 * Renders the header-only image: a 32x32 image with one pixel per allocated chunk slot in
	 * {@link #DEFAULT_LOD_COLOR}, transparent elsewhere. It needs no chunk data.
	 */
	public static int[] renderHeaderOnly(RegionHeader header) {
		return renderHeaderOnly(header, DEFAULT_LOD_COLOR);
	}

	/**
	 * Renders the header-only image with a custom colour.
	 *
	 * @see #renderHeaderOnly(RegionHeader)
	 */
	public static int[] renderHeaderOnly(RegionHeader header, int lodColor) {
		Objects.requireNonNull(header, "header");
		int[] pixels = new int[RegionFormat.CHUNKS_PER_REGION];
		for (int i = 0; i < pixels.length; i++) {
			if (header.isAllocated(i)) {
				pixels[i] = lodColor;
			}
		}
		return pixels;
	}

	/** The 16x16 corrupted marker as straight ARGB, row by row. */
	public static int[] corruptedMarker() {
		return CorruptedMarker.copy();
	}

	private static void drawChunk(ChunkRenderer renderer, ColorMapping colorMapping, CompoundTag root, int x, int z,
			RenderSettings settings, Buffers b) {
		if (settings.renderCaves()) {
			renderer.drawCaves(root, colorMapping, x, z, b.scale, b.pixelBuffer, b.terrainHeights,
					settings.renderHeight());
		} else if (settings.renderLayerOnly()) {
			renderer.drawLayer(root, colorMapping, x, z, b.scale, b.pixelBuffer, settings.renderHeight());
		} else {
			renderer.drawChunk(root, colorMapping, x, z, b.scale, b.pixelBuffer, b.waterPixels, b.terrainHeights,
					b.waterHeights, settings.shade() && settings.shadeWater(), settings.renderHeight());
		}
	}

	/** Draws the corrupted marker; its pixels count as terrain at sea level so that shading treats them as flat. */
	private static void drawMarker(Buffers b, int x, int z) {
		int size = REGION_SIZE / b.scale;
		for (int cx = 0; cx < CHUNK_SIZE; cx += b.scale) {
			for (int cz = 0; cz < CHUNK_SIZE; cz += b.scale) {
				int srcIndex = cz * CorruptedMarker.SIZE + cx;
				int dstIndex = (z + cz / b.scale) * size + (x + cx / b.scale);
				b.pixelBuffer[dstIndex] = CorruptedMarker.pixel(srcIndex);
				b.terrainHeights[dstIndex] = MARKER_HEIGHT;
				if (b.waterHeights != null) {
					b.waterHeights[dstIndex] = MARKER_HEIGHT;
				}
			}
		}
	}

	/** Gives an unsupported chunk the same flat height as the marker so that it does not shade its neighbours. */
	private static void fillHeights(Buffers b, int x, int z) {
		int size = REGION_SIZE / b.scale;
		int chunkSize = CHUNK_SIZE / b.scale;
		for (int cz = 0; cz < chunkSize; cz++) {
			for (int cx = 0; cx < chunkSize; cx++) {
				int dstIndex = (z + cz) * size + (x + cx);
				b.terrainHeights[dstIndex] = MARKER_HEIGHT;
				if (b.waterHeights != null) {
					b.waterHeights[dstIndex] = MARKER_HEIGHT;
				}
			}
		}
	}

	private static void fillArea(int[] pixelBuffer, int size, int x, int z, int chunkSize, int color) {
		for (int cz = 0; cz < chunkSize; cz++) {
			int row = (z + cz) * size + x;
			for (int cx = 0; cx < chunkSize; cx++) {
				pixelBuffer[row + cx] = color;
			}
		}
	}

	private static void flatShade(int[] pixelBuffer, short[] terrainHeights, int size) {
		int index = 0;
		for (int z = 0; z < size; z++) {
			for (int x = 0; x < size; x++, index++) {
				int altitudeShade = Math.max(-50, Math.min(50, terrainHeights[index] / 4));
				pixelBuffer[index] = PixelColors.shade(pixelBuffer[index], altitudeShade * 4);
			}
		}
	}

	private static void shade(int[] pixelBuffer, int[] waterPixels, short[] terrainHeights, short[] waterHeights,
			int size, RenderSettings settings) {
		short[] heights = waterHeights;
		if (!settings.shadeWater() || !settings.shade()) {
			heights = terrainHeights;
		}

		float altitudeShadeMultiplier = settings.shadeAltitude() ? 12f / 256f : 0f;

		int index = 0;
		for (int z = 0; z < size; z++) {
			for (int x = 0; x < size; x++, index++) {
				float xShade;
				float zShade;

				if (pixelBuffer[index] == 0) {
					continue;
				}

				if (terrainHeights[index] != heights[index]) {
					float ratio = 0.5f - 0.5f / 40f * (float) (heights[index] - terrainHeights[index]);
					pixelBuffer[index] = PixelColors.blend(pixelBuffer[index], waterPixels[index], ratio);
				} else {
					if (z == 0) {
						zShade = heights[index + size] - heights[index];
					} else if (z == size - 1) {
						zShade = heights[index] - heights[index - size];
					} else {
						zShade = (heights[index + size] - heights[index - size]) * 2;
					}

					if (x == 0) {
						xShade = heights[index + 1] - heights[index];
					} else if (x == size - 1) {
						xShade = heights[index] - heights[index - 1];
					} else {
						xShade = (heights[index + 1] - heights[index - 1]) * 2;
					}

					float shade = xShade + zShade;
					shade = Math.max(-8f, Math.min(8f, shade));

					// subtract 64 from height so altitude shade is 0 at sea level
					float altitudeShade = (heights[index] - 64f) * altitudeShadeMultiplier;
					altitudeShade = Math.max(-4f, Math.min(12f, altitudeShade));

					shade += altitudeShade;

					pixelBuffer[index] = PixelColors.shade(pixelBuffer[index], (int) (shade * 8f));
				}
			}
		}
	}

	/** The pixel buffers of one region render and the image scale. */
	@SuppressWarnings("ArrayRecordComponent")
	private record Buffers(int[] pixelBuffer, int[] waterPixels, short[] terrainHeights, short[] waterHeights,
			int scale) {
	}
}
