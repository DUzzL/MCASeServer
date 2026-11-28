package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.TagType;

/**
 * Shared implementation of the chunk renderers for the section layout introduced in 1.18 (palette plus packed
 * indices per 16x16x16 section, no packing across long boundaries). The three original renderers
 * ({@code ChunkRenderer_21w37a}, {@code ChunkRenderer_21w43a}, {@code ChunkRenderer_26_3_snapshot_7}) are copies of
 * the same algorithm that only differ in where sections and {@code yPos} live and in the water palette entry; they
 * are subclasses of this class.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_18.ChunkRenderer_21w37a and following), MIT
 * License.
 *
 * <p>Differences to the original, none of which changes the output for valid chunks:
 * <ul>
 *   <li>The packed block data is validated up front for every section in the rendered range: the palette must exist
 *       and have a block entry type, data must be present for palettes with more than one entry, and its length must
 *       match the bits derived from the palette size. The original silently skips a section without palette, derives
 *       the bits from the array length and would then render garbage or fail only if the broken section is reached.
 *       A palette index outside the palette is detected on access, like in the original.</li>
 *   <li>{@code yPos} must lie in the section range of the world height limits, which bounds all allocations.</li>
 *   <li>For the 21w37a layout, {@code drawLayer} and {@code drawCaves} read {@code yPos} from {@code Level} like
 *       {@code drawChunk}; the original reads it from the root there, which only works while it is the default.</li>
 * </ul>
 * Bits per biome are derived from the biome palette size like vanilla does; the original derived them from the array
 * length, which is wrong for biome palettes of 5 to 8 and 17 to 32 entries (corrected here).
 */
abstract class AnvilChunkRenderer implements ChunkRenderer {
	/** Lowest and highest section y of a world with the maximum height range (-2032 to 2031). */
	private static final int MIN_SECTION_Y = -127;
	private static final int MAX_SECTION_Y = 126;
	private static final int DEFAULT_Y_POS = -4;

	private static final int BLOCKS_PER_SECTION = 4096;
	private static final int MIN_BLOCK_BITS = 4;
	private static final int MAX_BLOCK_BITS = 16;

	private final boolean levelWrapped;
	private final Tag waterDummy;

	/**
	 * @param levelWrapped true if sections and {@code yPos} are inside the {@code Level} compound (before 21w43a)
	 * @param waterDummy   palette entry in the layout of the matching colour mapping that stands for water
	 */
	AnvilChunkRenderer(boolean levelWrapped, Tag waterDummy) {
		this.levelWrapped = levelWrapped;
		this.waterDummy = waterDummy;
	}

	@Override
	public void drawChunk(CompoundTag root, ColorMapping colorMapping, int x, int z, int scale, int[] pixelBuffer,
			int[] waterPixels, short[] terrainHeights, short[] waterHeights, boolean water, int height) {
		Section[] sections = indexSections(root, height);
		if (sections == null) {
			return;
		}
		int yMin = yMin(root);
		int absHeight = height - yMin * 16;
		int scaleBits = scaleBits(scale);

		for (int cx = 0; cx < 16; cx += scale) {
			zLoop:
			for (int cz = 0; cz < 16; cz += scale) {
				int pixelIndex = (z + (cz >> scaleBits)) * (512 >> scaleBits) + (x + (cx >> scaleBits));
				boolean waterDepth = false;
				for (int i = absHeight >> 4; i >= 0; i--) {
					Section section = sections[i];
					// no section or no block palette --> nothing to do
					if (section == null || section.isEmpty(colorMapping)) {
						continue;
					}
					for (int cy = section.startHeight; cy >= 0; cy--) {
						int paletteIndex = section.paletteIndex(cx, cy, cz);
						if (section.isTransparent(colorMapping, paletteIndex)) {
							continue;
						}
						Tag blockData = section.palette.get(paletteIndex);

						String biome = section.biome(cx, cy, cz);

						if (water) {
							if (!waterDepth) {
								pixelBuffer[pixelIndex] = colorMapping.getRGB(blockData, biome); // water color
								waterHeights[pixelIndex] = (short) (section.sectionHeight + cy); // height of highest water or terrain block
							}
							if (colorMapping.isWater(blockData)) {
								waterDepth = true;
								continue;
							} else if (colorMapping.isWaterlogged(blockData)) {
								pixelBuffer[pixelIndex] = colorMapping.getRGB(waterDummy, biome); // water color
								waterPixels[pixelIndex] = colorMapping.getRGB(blockData, biome); // color of waterlogged block
								waterHeights[pixelIndex] = (short) (section.sectionHeight + cy);
								terrainHeights[pixelIndex] = (short) (section.sectionHeight + cy - 1); // "height" of bottom of water, which will just be 1 block lower for shading
								continue zLoop;
							} else {
								waterPixels[pixelIndex] = colorMapping.getRGB(blockData, biome); // color of block at bottom of water
							}
						} else {
							pixelBuffer[pixelIndex] = colorMapping.getRGB(blockData, biome);
						}
						terrainHeights[pixelIndex] = (short) (section.sectionHeight + cy);
						continue zLoop;
					}
				}
			}
		}
	}

	@Override
	public void drawLayer(CompoundTag root, ColorMapping colorMapping, int x, int z, int scale, int[] pixelBuffer,
			int height) {
		ListTag sections = sectionList(root);
		if (sections == null) {
			return;
		}
		int yMin = yMin(root);

		CompoundTag sectionTag = null;
		for (CompoundTag s : sections.iterateType(CompoundTag.class)) {
			int y = s.getInt("Y", yMin - 1);
			if (y == height >> 4) {
				sectionTag = s;
				break;
			}
		}
		if (sectionTag == null) {
			return;
		}
		int absHeight = height - yMin * 16;
		Section section = Section.of(sectionTag, 0, absHeight & 0xF);
		if (section == null) {
			return;
		}

		int scaleBits = scaleBits(scale);
		int cy = absHeight & 0xF;
		for (int cx = 0; cx < 16; cx += scale) {
			for (int cz = 0; cz < 16; cz += scale) {
				int paletteIndex = section.paletteIndex(cx, cy, cz);
				if (section.isTransparent(colorMapping, paletteIndex)) {
					continue;
				}
				Tag blockData = section.palette.get(paletteIndex);
				int pixelIndex = (z + (cz >> scaleBits)) * (512 >> scaleBits) + (x + (cx >> scaleBits));
				String biome = section.biome(cx, cy, cz);
				pixelBuffer[pixelIndex] = colorMapping.getRGB(blockData, biome);
			}
		}
	}

	@Override
	public void drawCaves(CompoundTag root, ColorMapping colorMapping, int x, int z, int scale, int[] pixelBuffer,
			short[] terrainHeights, int height) {
		Section[] sections = indexSections(root, height);
		if (sections == null) {
			return;
		}
		int yMin = yMin(root);
		int absHeight = height - yMin * 16;
		int scaleBits = scaleBits(scale);

		for (int cx = 0; cx < 16; cx += scale) {
			zLoop:
			for (int cz = 0; cz < 16; cz += scale) {
				int pixelIndex = (z + (cz >> scaleBits)) * (512 >> scaleBits) + (x + (cx >> scaleBits));
				int ignored = 0;
				boolean doneSkipping = false;
				for (int i = absHeight >> 4; i >= 0; i--) {
					Section section = sections[i];
					// no section or no block palette --> nothing to do
					if (section == null) {
						continue;
					}
					if (section.isEmpty(colorMapping)) {
						// a section of transparent blocks only ends the skipping of overhead cover in every layer
						if (ignored > 0) {
							doneSkipping = true;
						}
						continue;
					}
					for (int cy = section.startHeight; cy >= 0; cy--) {
						int paletteIndex = section.paletteIndex(cx, cy, cz);
						Tag blockData = section.palette.get(paletteIndex);

						if (!section.isTransparent(colorMapping, paletteIndex) && !colorMapping.isFoliage(blockData)) {
							if (doneSkipping) {
								String biome = section.biome(cx, cy, cz);

								pixelBuffer[pixelIndex] = colorMapping.getRGB(blockData, biome);
								terrainHeights[pixelIndex] = (short) (section.sectionHeight + cy);
								continue zLoop;
							}
							ignored++;
						} else if (ignored > 0) {
							doneSkipping = true;
						}
					}
				}
			}
		}
	}

	private static int scaleBits(int scale) {
		return 31 - Integer.numberOfLeadingZeros(scale);
	}

	private ListTag sectionList(CompoundTag root) {
		if (levelWrapped) {
			CompoundTag level = root.getCompound("Level");
			return level == null ? null : level.getList("Sections");
		}
		return root.getList("sections");
	}

	/** Lowest section y of the chunk; throws if it lies outside the possible world height range. */
	private int yMin(CompoundTag root) {
		CompoundTag holder = levelWrapped ? root.getCompound("Level") : root;
		int yMin = holder == null ? DEFAULT_Y_POS : holder.getInt("yPos", DEFAULT_Y_POS);
		if (yMin < MIN_SECTION_Y || yMin > MAX_SECTION_Y) {
			throw new MalformedChunkException("yPos " + yMin + " is outside the world height range");
		}
		return yMin;
	}

	/**
	 * Indexes and validates all sections from the lowest one up to the section of {@code height}.
	 *
	 * @return sections by index from {@code yMin}, entries are {@code null} for missing sections or sections without
	 *         block states; {@code null} if nothing can be drawn
	 */
	private Section[] indexSections(CompoundTag root, int height) {
		ListTag sections = sectionList(root);
		if (sections == null || sections.elementType() != TagType.COMPOUND) {
			return null;
		}
		int yMin = yMin(root);
		int yMax = 1 + (height >> 4);
		int sMax = yMax - yMin;
		if (sMax <= 0) {
			return null;
		}
		int absHeight = height - yMin * 16;

		CompoundTag[] indexedSections = new CompoundTag[sMax];
		for (CompoundTag s : sections.iterateType(CompoundTag.class)) {
			int y = s.getInt("Y", yMin - 1);
			if (y >= yMin && y < yMax) {
				indexedSections[y - yMin] = s;
			}
		}
		Section[] result = new Section[sMax];
		for (int i = 0; i < sMax; i++) {
			if (indexedSections[i] != null) {
				// if we are in the section containing the highest y we need to render,
				// we calculate the highest y in the section with absHeight % 16
				// otherwise we start all the way at the top (15)
				int startHeight = absHeight >> 4 == i ? absHeight & 0xF : 15;
				// height of the section in blocks
				result[i] = Section.of(indexedSections[i], (i + yMin) * 16, startHeight);
			}
		}
		return result;
	}

	/** One validated section with decoded access to blocks and biomes. */
	private static final class Section {
		final int startHeight;
		final int sectionHeight;

		final ListTag palette;
		// null if the section consists of palette[0] only
		private final long[] blockData;
		private final int bits;
		private final int indexesPerLong;
		private final int cleanBits;
		// per palette entry: 0 = not asked yet, 1 = transparent, 2 = not transparent
		private final byte[] transparency;

		private final ListTag biomePalette;
		private final long[] biomeData;
		private final int biomeBits;
		private final int biomeCleanBits;
		private final int biomeIndexesPerLong;

		private Section(int sectionHeight, int startHeight, ListTag palette, long[] blockData, int bits,
				ListTag biomePalette, long[] biomeData) {
			this.sectionHeight = sectionHeight;
			this.startHeight = startHeight;
			this.palette = palette;
			this.blockData = blockData;
			this.bits = bits;
			this.indexesPerLong = bits == 0 ? 0 : 64 / bits;
			this.cleanBits = (1 << bits) - 1;
			this.transparency = new byte[palette.size()];
			this.biomePalette = biomePalette;
			this.biomeData = biomeData;
			// Bits per biome as in vanilla (Strategy#getConfigurationForPaletteSize): ceil(log2(palette size)), no minimum.
			// The original derived them from the array length, which is wrong for palettes of 5..8 and 17..32 entries.
			int biomePaletteSize = biomePalette == null ? 0 : biomePalette.size();
			this.biomeBits = biomeData == null || biomePaletteSize <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(biomePaletteSize - 1);
			this.biomeCleanBits = (1 << biomeBits) - 1;
			this.biomeIndexesPerLong = biomeBits == 0 ? 0 : 64 / biomeBits;
			if (biomeBits > 0 && biomeData.length != (64 + biomeIndexesPerLong - 1) / biomeIndexesPerLong) {
				throw new MalformedChunkException("biome data has " + biomeData.length + " longs, expected "
						+ (64 + biomeIndexesPerLong - 1) / biomeIndexesPerLong + " for " + biomePaletteSize + " palette entries");
			}
		}

		/** Returns the validated section, or {@code null} if it has no {@code block_states} and is skipped. */
		static Section of(CompoundTag section, int sectionHeight, int startHeight) {
			if (!section.containsKey("block_states")) {
				return null;
			}
			CompoundTag blockStates = section.getCompound("block_states");
			if (blockStates == null) {
				throw new MalformedChunkException("block_states is not a compound");
			}
			ListTag palette = blockStates.getList("palette");
			if (palette == null || palette.isEmpty()) {
				throw new MalformedChunkException("block_states has no palette");
			}
			if (palette.elementType() != TagType.COMPOUND && palette.elementType() != TagType.STRING) {
				throw new MalformedChunkException("block palette holds " + palette.elementType());
			}
			long[] blockData = null;
			int bits = 0;
			int size = palette.size();
			if (size > 1) {
				blockData = blockStates.getLongArray("data");
				if (blockData == null) {
					throw new MalformedChunkException("block_states has no data for a palette of " + size);
				}
				// bits per index as written by the game: at least 4, otherwise just enough for the palette size
				bits = Math.max(MIN_BLOCK_BITS, 32 - Integer.numberOfLeadingZeros(size - 1));
				if (bits > MAX_BLOCK_BITS) {
					throw new MalformedChunkException("block palette of " + size + " entries is too large");
				}
				int perLong = 64 / bits;
				int expected = (BLOCKS_PER_SECTION + perLong - 1) / perLong;
				if (blockData.length != expected) {
					throw new MalformedChunkException("block data has " + blockData.length + " longs, expected "
							+ expected + " for a palette of " + size);
				}
			}

			CompoundTag biomes = section.getCompound("biomes");
			ListTag biomePalette = biomes == null ? null : biomes.getList("palette");
			long[] biomeData = biomes == null ? null : biomes.getLongArray("data");
			return new Section(sectionHeight, startHeight, palette, blockData, bits, biomePalette, biomeData);
		}

		/** True if the section consists of one transparent block only, which is the case for most air sections. */
		boolean isEmpty(ColorMapping colorMapping) {
			return blockData == null && isTransparent(colorMapping, 0);
		}

		/** Asks the colour mapping once per palette entry instead of once per block. */
		boolean isTransparent(ColorMapping colorMapping, int paletteIndex) {
			byte known = transparency[paletteIndex];
			if (known == 0) {
				known = colorMapping.isTransparent(palette.get(paletteIndex)) ? (byte) 1 : (byte) 2;
				transparency[paletteIndex] = known;
			}
			return known == 1;
		}

		/** Palette index of the block at the section position. */
		int paletteIndex(int x, int y, int z) {
			if (blockData == null) {
				return 0;
			}
			int index = y * 256 + z * 16 + x;
			int blockStatesIndex = index / indexesPerLong;
			int startBit = (index % indexesPerLong) * bits;
			int paletteIndex = (int) (blockData[blockStatesIndex] >>> startBit) & cleanBits;
			if (paletteIndex >= palette.size()) {
				throw new MalformedChunkException("block palette index " + paletteIndex + " is outside the palette of "
						+ palette.size());
			}
			return paletteIndex;
		}

		String biome(int x, int y, int z) {
			if (biomePalette == null || biomePalette.isEmpty()) {
				return "";
			}
			if (biomeBits == 0) {
				return biomeName(0);
			}
			int index = (y >> 2 & 0xF) * 16 + (z >> 2 & 0xF) * 4 + (x >> 2 & 0xF);
			int biomeIndex = index / biomeIndexesPerLong;
			int startBit = (index % biomeIndexesPerLong) * biomeBits;
			if (biomeIndex >= biomeData.length) {
				throw new MalformedChunkException("biome data is too short");
			}
			int paletteIndex = (int) (biomeData[biomeIndex] >> startBit) & biomeCleanBits;
			if (paletteIndex >= biomePalette.size()) {
				return "";
			}
			return biomeName(paletteIndex);
		}

		private String biomeName(int index) {
			String name = biomePalette.get(index) instanceof Tag.StringTag s ? s.value() : null;
			return name == null ? "" : name;
		}
	}
}
