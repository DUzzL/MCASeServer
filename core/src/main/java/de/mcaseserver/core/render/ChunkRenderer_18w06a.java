package de.mcaseserver.core.render;

/**
 * Chunk renderer for DataVersion 1466 and above, up to the next registered renderer.
 *
 * <p>Palette and {@code BlockStates} with indices that span two longs; biomes are an int array of 256 entries.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_13.ChunkRenderer_18w06a), MIT License.
 */
public final class ChunkRenderer_18w06a extends LegacyChunkRenderer {
	public ChunkRenderer_18w06a() {
		super(BlockStorage.PALETTE_SPANNING, BiomeStorage.INTS_PER_COLUMN);
	}
}
