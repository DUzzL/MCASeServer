package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.CompoundTag;

/**
 * Chunk renderer for DataVersion 2834 (21w37a) and above, up to the next registered renderer.
 *
 * <p>Sections and {@code yPos} are inside the {@code Level} compound; palette entries have {@code Name} and
 * {@code Properties}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_18.ChunkRenderer_21w37a), MIT License.
 */
public final class ChunkRenderer_21w37a extends AnvilChunkRenderer {
	/** Water palette entry in the block layout of the matching colour mapping; never modified. */
	private static final CompoundTag WATER = water();

	public ChunkRenderer_21w37a() {
		super(true, WATER);
	}

	private static CompoundTag water() {
		CompoundTag water = new CompoundTag();
		water.putString("Name", "minecraft:water");
		return water;
	}
}
