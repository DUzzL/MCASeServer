package de.mcaseserver.core.render;

/**
 * Chunk renderer for DataVersion 2529 and above, up to the next registered renderer.
 *
 * <p>Palette and {@code BlockStates} without indices spanning two longs (20w17a); biomes are an int array of 1024
 * entries. The height is limited to 0..255.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_16.ChunkRenderer_20w17a), MIT License.
 */
public class ChunkRenderer_20w17a extends LegacyChunkRenderer {
	public ChunkRenderer_20w17a() {
		super(BlockStorage.PALETTE_PADDED, BiomeStorage.INTS_PER_QUART);
	}
}
