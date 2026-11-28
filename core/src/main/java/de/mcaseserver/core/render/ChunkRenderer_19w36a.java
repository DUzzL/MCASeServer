package de.mcaseserver.core.render;

/**
 * Chunk renderer for DataVersion 2203 and above, up to the next registered renderer.
 *
 * <p>Palette and {@code BlockStates} with indices that span two longs; biomes are an int array of 1024 entries.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_15.ChunkRenderer_19w36a), MIT License.
 */
public final class ChunkRenderer_19w36a extends LegacyChunkRenderer {
	public ChunkRenderer_19w36a() {
		super(BlockStorage.PALETTE_SPANNING, BiomeStorage.INTS_PER_QUART);
	}
}
