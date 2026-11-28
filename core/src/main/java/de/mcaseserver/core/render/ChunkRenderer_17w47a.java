package de.mcaseserver.core.render;

/**
 * Chunk renderer for DataVersion 1451 and above, up to the next registered renderer.
 *
 * <p>Palette and {@code BlockStates} with indices that span two longs; biomes are a byte array of 256 entries.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_13.ChunkRenderer_17w47a), MIT License.
 */
public final class ChunkRenderer_17w47a extends LegacyChunkRenderer {
	public ChunkRenderer_17w47a() {
		super(BlockStorage.PALETTE_SPANNING, BiomeStorage.BYTES_PER_COLUMN);
	}
}
