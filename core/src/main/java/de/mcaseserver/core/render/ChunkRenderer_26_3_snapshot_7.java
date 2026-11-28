package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.CompoundTag;

/**
 * Chunk renderer for DataVersion 5009 (26.3 snapshot 7) and above.
 *
 * <p>Sections and {@code yPos} are at the chunk root; palette entries are strings or compounds with {@code ""} or
 * {@code id} and {@code properties}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_26.ChunkRenderer_26_3_snapshot_7), MIT License.
 */
public final class ChunkRenderer_26_3_snapshot_7 extends AnvilChunkRenderer {
	/** Water palette entry in the block layout of the matching colour mapping; never modified. */
	private static final CompoundTag WATER = water();

	public ChunkRenderer_26_3_snapshot_7() {
		super(false, WATER);
	}

	private static CompoundTag water() {
		CompoundTag water = new CompoundTag();
		water.putString("", "minecraft:water");
		return water;
	}
}
