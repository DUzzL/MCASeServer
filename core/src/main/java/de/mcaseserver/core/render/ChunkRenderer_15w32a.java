package de.mcaseserver.core.render;

/**
 * Chunk renderer for DataVersion 100 and above, up to the next registered renderer.
 *
 * <p>Numeric block ids in {@code Level.Sections[].Blocks}, {@code Data} and {@code Add} (1.9 up to 1.12, and chunks without DataVersion); biomes are a byte array of 256 entries.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_9.ChunkRenderer_15w32a), MIT License.
 */
public final class ChunkRenderer_15w32a extends LegacyChunkRenderer {
	public ChunkRenderer_15w32a() {
		super(BlockStorage.NUMERIC_IDS, BiomeStorage.BYTES_PER_COLUMN);
	}
}
