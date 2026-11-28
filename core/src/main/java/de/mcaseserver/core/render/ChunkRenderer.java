package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.CompoundTag;

/**
 * Draws the top view of one chunk into region-sized pixel buffers. One implementation exists per chunk layout; see
 * {@link ChunkRenderers}. Implementations are stateless and thread-safe.
 *
 * <p>All buffers are indexed {@code z * (512 / scale) + x} with chunk offsets {@code x}, {@code z} given in pixels of
 * the scaled image. {@code scale} is a power of two between 1 and 16; only every {@code scale}-th block column is
 * sampled.
 *
 * <p>Implementations throw a {@link RuntimeException} for malformed chunk data; callers draw the corrupted marker.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.ChunkRenderer), MIT License.
 */
public interface ChunkRenderer {

	/**
	 * Draws the topmost non-transparent block of every column.
	 *
	 * @param waterPixels   colour of the block below the water surface, only used if {@code water} is set
	 * @param terrainHeights height of the terrain surface, one per pixel
	 * @param waterHeights  height of the water surface, only used if {@code water} is set
	 * @param water         true to track water depth for water shading
	 * @param height        highest block y that is rendered
	 */
	void drawChunk(CompoundTag root, ColorMapping colorMapping, int x, int z, int scale, int[] pixelBuffer,
			int[] waterPixels, short[] terrainHeights, short[] waterHeights, boolean water, int height);

	/** Draws only the blocks of the horizontal layer at {@code height}. */
	void drawLayer(CompoundTag root, ColorMapping colorMapping, int x, int z, int scale, int[] pixelBuffer,
			int height);

	/** Draws the first block below the first overhead cover (cave view), starting at {@code height}. */
	void drawCaves(CompoundTag root, ColorMapping colorMapping, int x, int z, int scale, int[] pixelBuffer,
			short[] terrainHeights, int height);
}
