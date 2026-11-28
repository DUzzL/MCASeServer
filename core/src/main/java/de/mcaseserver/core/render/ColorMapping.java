package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.Tag;

/**
 * Maps palette entries (block states) of one DataVersion range onto colours. Blocks are the raw palette tags of the
 * chunk, because the entry layout differs between versions: a compound with {@code Name}/{@code Properties} before
 * 26.3 snapshot 7, a plain string or a compound with {@code ""} or {@code id} and {@code properties} since.
 * Before 1.13 (DataVersion below 1451) a block is an {@link Tag.IntTag} holding {@code id << 4 | data}.
 *
 * <p>Implementations are thread-safe. Methods never return garbage for unexpected tag types; unknown blocks are
 * rendered white (black before 1.13).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.ColorMapping), MIT License.
 */
public interface ColorMapping {
	/** Default tints from the plains biome. */
	int DEFAULT_GRASS_TINT = 0x91bd59;
	int DEFAULT_FOLIAGE_TINT = 0x77ab2f;
	int DEFAULT_WATER_TINT = 0x3f76e4;

	/**
	 * Returns the opaque ARGB colour of a block.
	 *
	 * @param block palette entry
	 * @param biome biome name, or an empty string if unknown; before DataVersion 2834 the decimal biome id
	 */
	int getRGB(Tag block, String biome);

	boolean isFoliage(Tag block);

	boolean isTransparent(Tag block);

	boolean isWater(Tag block);

	boolean isWaterlogged(Tag block);
}
