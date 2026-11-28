package de.mcaseserver.core.render;

/**
 * Chunk renderer for DataVersion 2694 and above, up to the next registered renderer.
 *
 * <p>Palette and {@code BlockStates} without indices spanning two longs; the chunk starts at {@code Level.yPos} (default -4) and biomes are an int array with one entry per 4x4x4 blocks from there up.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_17.ChunkRenderer_21w06a), MIT License.
 */
public final class ChunkRenderer_21w06a extends LegacyChunkRenderer {
	public ChunkRenderer_21w06a() {
		super(BlockStorage.PALETTE_PADDED, BiomeStorage.INTS_PER_QUART_FROM_LOWEST_SECTION);
	}
}
