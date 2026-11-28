package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.TagType;

/**
 * Shared implementation of the chunk renderers for the section layouts before 1.18: {@code Level.Sections} with
 * numeric block ids (1.9 up to 1.12) or with a palette and packed {@code BlockStates} (1.13 up to 1.17), and
 * {@code Level.Biomes} as a byte or int array. The original has one class per layout ({@code ChunkRenderer_15w32a},
 * {@code _17w47a}, {@code _18w06a}, {@code _19w36a}, {@code _20w17a}, {@code _21w06a}) that are copies of the same
 * algorithm; they are subclasses of this class and differ in the {@link BlockStorage}, the {@link BiomeStorage} and
 * whether the chunk may extend below y 0.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_9 .. java_1_17 ChunkRenderer_*), MIT License.
 *
 * <p>Differences to the original:
 * <ul>
 *   <li>Arrays are read with their real NBT types ({@code BlockStates} as long array, int {@code Biomes} as int
 *       array); the original reads all of them through byte arrays.</li>
 *   <li>The block data is validated when a section is first used: array lengths, a palette that is not empty and
 *       made of compounds, a {@code BlockStates} array that is present for palettes with more than one entry, and the
 *       length of {@code BlockStates}. Bits per block are taken from the palette size for the layouts that pad
 *       indices at long boundaries (the original takes them from the array length, wrong for 11-bit palettes, see
 *       docs/feature-inventory.md); for the spanning layout they come from the array length like in the original.
 *       A palette index outside the palette is detected on access. The original skips such sections or fails on
 *       access, partly rendering garbage.</li>
 *   <li>{@code ChunkRenderer_17w47a} used {@code yMax >> 4} instead of the height for the start height of the top
 *       section and so rendered above the height limit; the height is used here.</li>
 *   <li>{@code ChunkRenderer_21w06a.drawLayer} subtracted the minimum section height twice from the height when
 *       looking up the biome; it is subtracted once here.</li>
 *   <li>The numeric layout also reads the {@code Add} array of a section (block ids above 255); the original ignored
 *       it.</li>
 *   <li>Biome lookups in three-dimensional int arrays of {@code ChunkRenderer_21w06a} outside the array yield biome 0
 *       instead of failing.</li>
 *   <li>A section without {@code Palette} (e.g. a section of only light data), or without {@code Blocks} and
 *       {@code Data}, is skipped like in the original.</li>
 * </ul>
 */
abstract class LegacyChunkRenderer implements ChunkRenderer {
	/** How the blocks of a section are stored. */
	enum BlockStorage {
		/** {@code Blocks} (ids), {@code Data} (nibbles) and optional {@code Add} (nibbles); 1.9 up to 1.12. */
		NUMERIC_IDS,
		/** {@code Palette} and {@code BlockStates} with indices that span two longs; 1.13 up to 1.15. */
		PALETTE_SPANNING,
		/** {@code Palette} and {@code BlockStates} with indices that never span two longs; 1.16 and 1.17. */
		PALETTE_PADDED
	}

	/** How the biomes of the chunk are stored in {@code Level.Biomes}. */
	enum BiomeStorage {
		/** Byte array with 256 entries, one per column. */
		BYTES_PER_COLUMN,
		/** Int array with 256 entries, one per column. */
		INTS_PER_COLUMN,
		/** Int array with 1024 entries, one per 4x4x4 blocks of the height 0 to 255. */
		INTS_PER_QUART,
		/** Int array with one entry per 4x4x4 blocks from the lowest section up, without a length check. */
		INTS_PER_QUART_FROM_LOWEST_SECTION
	}

	/** Lowest and highest section y of a world with the maximum height range (-2032 to 2031). */
	private static final int MIN_SECTION_Y = -127;
	private static final int MAX_SECTION_Y = 126;
	private static final int DEFAULT_Y_POS = -4;

	private static final int BLOCKS_PER_SECTION = 4096;
	private static final int MIN_BLOCK_BITS = 4;
	private static final int MAX_BLOCK_BITS = 16;

	/** Water palette entry in the layout of the legacy palette colour mappings; never modified. */
	private static final CompoundTag WATER = water();

	private final BlockStorage blockStorage;
	private final BiomeStorage biomeStorage;

	/**
	 * @param blockStorage how blocks are stored
	 * @param biomeStorage how biomes are stored; {@link BiomeStorage#INTS_PER_QUART_FROM_LOWEST_SECTION} also lets
	 *                     the chunk extend below y 0 (the lowest section is {@code Level.yPos}), all other storages
	 *                     clamp the render height to 0..255
	 */
	LegacyChunkRenderer(BlockStorage blockStorage, BiomeStorage biomeStorage) {
		this.blockStorage = blockStorage;
		this.biomeStorage = biomeStorage;
	}

	private static CompoundTag water() {
		CompoundTag water = new CompoundTag();
		water.putString("Name", "minecraft:water");
		return water;
	}

	@Override
	public void drawChunk(CompoundTag root, ColorMapping colorMapping, int x, int z, int scale, int[] pixelBuffer,
			int[] waterPixels, short[] terrainHeights, short[] waterHeights, boolean water, int height) {
		CompoundTag level = root.getCompound("Level");
		Frame frame = frame(level, height);
		if (frame == null) {
			return;
		}
		Section[] sections = indexSections(level, frame);
		if (sections == null) {
			return;
		}
		Biomes biomes = biomes(level, frame.yMin);
		int scaleBits = scaleBits(scale);

		for (int cx = 0; cx < 16; cx += scale) {
			zLoop:
			for (int cz = 0; cz < 16; cz += scale) {
				int pixelIndex = (z + (cz >> scaleBits)) * (512 >> scaleBits) + (x + (cx >> scaleBits));
				boolean waterDepth = false;
				for (int i = frame.absHeight >> 4; i >= 0; i--) {
					Section section = sections[i];
					// no section or nothing but transparent blocks --> nothing to do
					if (section == null || section.isEmpty(colorMapping)) {
						continue;
					}
					for (int cy = section.startHeight; cy >= 0; cy--) {
						int blockIndex = section.blockIndex(cx, cy, cz);
						if (section.isTransparent(colorMapping, blockIndex)) {
							continue;
						}
						Tag blockData = section.block(blockIndex);
						String biome = biomes.at(cx, section.sectionHeight + cy, cz);

						if (water) {
							if (!waterDepth) {
								pixelBuffer[pixelIndex] = colorMapping.getRGB(blockData, biome); // water color
								waterHeights[pixelIndex] = (short) (section.sectionHeight + cy); // height of highest water or terrain block
							}
							if (colorMapping.isWater(blockData)) {
								waterDepth = true;
								continue;
							} else if (colorMapping.isWaterlogged(blockData)) {
								pixelBuffer[pixelIndex] = colorMapping.getRGB(WATER, biome); // water color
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
		CompoundTag level = root.getCompound("Level");
		Frame frame = frame(level, height);
		if (frame == null) {
			return;
		}
		ListTag sections = level.getList("Sections");
		if (sections == null) {
			return;
		}

		int sectionY = frame.height >> 4;
		CompoundTag sectionTag = null;
		for (CompoundTag s : sections.iterateType(CompoundTag.class)) {
			int y = s.getInt("Y", frame.yMin - 1);
			if (y == sectionY) {
				sectionTag = s;
				break;
			}
		}
		if (sectionTag == null) {
			return;
		}
		int cy = frame.absHeight & 0xF;
		Section section = newSection(sectionTag, sectionY * 16, cy);
		if (section == null) {
			return;
		}

		Biomes biomes = biomes(level, frame.yMin);
		int scaleBits = scaleBits(scale);
		for (int cx = 0; cx < 16; cx += scale) {
			for (int cz = 0; cz < 16; cz += scale) {
				int blockIndex = section.blockIndex(cx, cy, cz);
				if (section.isTransparent(colorMapping, blockIndex)) {
					continue;
				}
				int pixelIndex = (z + (cz >> scaleBits)) * (512 >> scaleBits) + (x + (cx >> scaleBits));
				String biome = biomes.at(cx, frame.height, cz);
				pixelBuffer[pixelIndex] = colorMapping.getRGB(section.block(blockIndex), biome);
			}
		}
	}

	@Override
	public void drawCaves(CompoundTag root, ColorMapping colorMapping, int x, int z, int scale, int[] pixelBuffer,
			short[] terrainHeights, int height) {
		CompoundTag level = root.getCompound("Level");
		Frame frame = frame(level, height);
		if (frame == null) {
			return;
		}
		Section[] sections = indexSections(level, frame);
		if (sections == null) {
			return;
		}
		Biomes biomes = biomes(level, frame.yMin);
		int scaleBits = scaleBits(scale);

		for (int cx = 0; cx < 16; cx += scale) {
			zLoop:
			for (int cz = 0; cz < 16; cz += scale) {
				int pixelIndex = (z + (cz >> scaleBits)) * (512 >> scaleBits) + (x + (cx >> scaleBits));
				int ignored = 0;
				boolean doneSkipping = false;
				for (int i = frame.absHeight >> 4; i >= 0; i--) {
					Section section = sections[i];
					// no section --> nothing to do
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
						int blockIndex = section.blockIndex(cx, cy, cz);
						Tag blockData = section.block(blockIndex);

						if (!section.isTransparent(colorMapping, blockIndex) && !colorMapping.isFoliage(blockData)) {
							if (doneSkipping) {
								String biome = biomes.at(cx, section.sectionHeight + cy, cz);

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

	/** The vertical extent of a render: lowest section, render height and the number of sections to index. */
	private static final class Frame {
		/** Lowest section y; 0 unless the chunk may extend below y 0. */
		final int yMin;
		/** Render height, clamped to 0..255 unless the chunk may extend below y 0. */
		final int height;
		/** Render height relative to the lowest block. */
		final int absHeight;
		/** Number of sections from the lowest one up to the section of the render height. */
		final int sectionCount;

		Frame(int yMin, int height) {
			this.yMin = yMin;
			this.height = height;
			this.absHeight = height - yMin * 16;
			this.sectionCount = 1 + (height >> 4) - yMin;
		}
	}

	/** Returns the frame of a render, or {@code null} if nothing can be drawn. */
	private Frame frame(CompoundTag level, int height) {
		if (level == null) {
			return null;
		}
		Frame frame;
		if (biomeStorage == BiomeStorage.INTS_PER_QUART_FROM_LOWEST_SECTION) {
			int yMin = level.getInt("yPos", DEFAULT_Y_POS);
			if (yMin < MIN_SECTION_Y || yMin > MAX_SECTION_Y) {
				throw new MalformedChunkException("yPos " + yMin + " is outside the world height range");
			}
			frame = new Frame(yMin, height);
		} else {
			frame = new Frame(0, Math.max(0, Math.min(255, height)));
		}
		return frame.sectionCount <= 0 ? null : frame;
	}

	/**
	 * Indexes the sections from the lowest one up to the section of the render height.
	 *
	 * @return sections by index from the lowest section, entries are {@code null} for missing or skipped sections;
	 *         {@code null} if nothing can be drawn
	 */
	private Section[] indexSections(CompoundTag level, Frame frame) {
		ListTag sections = level.getList("Sections");
		if (sections == null || sections.elementType() != TagType.COMPOUND) {
			return null;
		}
		int yMax = frame.yMin + frame.sectionCount;
		CompoundTag[] indexedSections = new CompoundTag[frame.sectionCount];
		for (CompoundTag s : sections.iterateType(CompoundTag.class)) {
			int y = s.getInt("Y", frame.yMin - 1);
			if (y >= frame.yMin && y < yMax) {
				indexedSections[y - frame.yMin] = s;
			}
		}
		Section[] result = new Section[frame.sectionCount];
		for (int i = 0; i < result.length; i++) {
			if (indexedSections[i] != null) {
				// if we are in the section containing the highest y we need to render,
				// we calculate the highest y in the section with absHeight % 16
				// otherwise we start all the way at the top (15)
				int startHeight = frame.absHeight >> 4 == i ? frame.absHeight & 0xF : 15;
				result[i] = newSection(indexedSections[i], (i + frame.yMin) * 16, startHeight);
			}
		}
		return result;
	}

	/** Returns the validated section, or {@code null} if it has no block data and is skipped. */
	private Section newSection(CompoundTag section, int sectionHeight, int startHeight) {
		if (blockStorage == BlockStorage.NUMERIC_IDS) {
			return NumericSection.of(section, sectionHeight, startHeight);
		}
		return PaletteSection.of(section, sectionHeight, startHeight, blockStorage == BlockStorage.PALETTE_SPANNING);
	}

	/** One validated section with decoded access to its blocks. */
	private abstract static class Section {
		final int sectionHeight;
		final int startHeight;

		Section(int sectionHeight, int startHeight) {
			this.sectionHeight = sectionHeight;
			this.startHeight = startHeight;
		}

		/** An opaque index of the block at the section position, to be passed to the other methods. */
		abstract int blockIndex(int x, int y, int z);

		abstract Tag block(int blockIndex);

		abstract boolean isTransparent(ColorMapping colorMapping, int blockIndex);

		/** True if the section consists of one transparent block only, which is the case for most air sections. */
		boolean isEmpty(ColorMapping colorMapping) {
			return false;
		}
	}

	/** Section of numeric ids: {@code Blocks}, {@code Data} and {@code Add} are indexed by {@code y * 256 + z * 16 + x}. */
	private static final class NumericSection extends Section {
		private final byte[] blocks;
		private final byte[] data;
		// null if the section has no ids above 255
		private final byte[] add;

		private NumericSection(int sectionHeight, int startHeight, byte[] blocks, byte[] data, byte[] add) {
			super(sectionHeight, startHeight);
			this.blocks = blocks;
			this.data = data;
			this.add = add;
		}

		static NumericSection of(CompoundTag section, int sectionHeight, int startHeight) {
			if (!section.containsKey("Blocks") || !section.containsKey("Data")) {
				return null;
			}
			byte[] blocks = section.getByteArray("Blocks");
			byte[] data = section.getByteArray("Data");
			if (blocks == null || blocks.length != BLOCKS_PER_SECTION) {
				throw new MalformedChunkException("Blocks is not a byte array of " + BLOCKS_PER_SECTION);
			}
			if (data == null || data.length != BLOCKS_PER_SECTION / 2) {
				throw new MalformedChunkException("Data is not a byte array of " + BLOCKS_PER_SECTION / 2);
			}
			byte[] add = null;
			if (section.containsKey("Add")) {
				add = section.getByteArray("Add");
				if (add == null || add.length != BLOCKS_PER_SECTION / 2) {
					throw new MalformedChunkException("Add is not a byte array of " + BLOCKS_PER_SECTION / 2);
				}
			}
			return new NumericSection(sectionHeight, startHeight, blocks, data, add);
		}

		@Override
		int blockIndex(int x, int y, int z) {
			int index = y * 256 + z * 16 + x;
			int id = blocks[index] & 0xFF;
			if (add != null) {
				id |= nibble(add, index) << 8;
			}
			return id << 4 | nibble(data, index);
		}

		@Override
		Tag block(int blockIndex) {
			return NumericColorMapping.blockTag(blockIndex);
		}

		@Override
		boolean isTransparent(ColorMapping colorMapping, int blockIndex) {
			return colorMapping.isTransparent(block(blockIndex));
		}

		private static int nibble(byte[] array, int index) {
			return ((index & 1) == 0 ? array[index >> 1] : array[index >> 1] >> 4) & 0x0F;
		}
	}

	/** Section with a palette and packed palette indices in {@code BlockStates}. */
	private static final class PaletteSection extends Section {
		private final ListTag palette;
		// null if the section consists of palette[0] only
		private final long[] states;
		private final boolean spanning;
		private final int bits;
		private final int indexesPerLong;
		private final int cleanBits;
		// per palette entry: 0 = not asked yet, 1 = transparent, 2 = not transparent
		private final byte[] transparency;

		private PaletteSection(int sectionHeight, int startHeight, ListTag palette, long[] states, boolean spanning,
				int bits) {
			super(sectionHeight, startHeight);
			this.palette = palette;
			this.states = states;
			this.spanning = spanning;
			this.bits = bits;
			this.indexesPerLong = bits == 0 ? 0 : 64 / bits;
			this.cleanBits = (1 << bits) - 1;
			this.transparency = new byte[palette.size()];
		}

		static PaletteSection of(CompoundTag section, int sectionHeight, int startHeight, boolean spanning) {
			// sections of only light data have no palette
			if (!section.containsKey("Palette")) {
				return null;
			}
			ListTag palette = section.getList("Palette");
			if (palette == null || palette.isEmpty()) {
				throw new MalformedChunkException("section has no block palette");
			}
			if (palette.elementType() != TagType.COMPOUND) {
				throw new MalformedChunkException("block palette holds " + palette.elementType());
			}
			int size = palette.size();
			if (size > 1 << MAX_BLOCK_BITS) {
				throw new MalformedChunkException("block palette of " + size + " entries is too large");
			}

			long[] states = null;
			if (section.containsKey("BlockStates")) {
				states = section.getLongArray("BlockStates");
				if (states == null) {
					throw new MalformedChunkException("BlockStates is not a long array");
				}
			}
			if (states == null || states.length == 0) {
				if (size > 1) {
					throw new MalformedChunkException("section has no BlockStates for a palette of " + size);
				}
				return new PaletteSection(sectionHeight, startHeight, palette, null, spanning, 0);
			}

			int bits;
			if (spanning) {
				// bits per index follow from the array length: 4096 indices fill 64 longs per bit
				if (states.length % 64 != 0) {
					throw new MalformedChunkException("BlockStates has " + states.length + " longs, not a multiple of 64");
				}
				bits = states.length / 64;
				if (bits > MAX_BLOCK_BITS) {
					throw new MalformedChunkException("BlockStates with " + bits + " bits per block is too large");
				}
			} else {
				// bits per index as written by the game: at least 4, otherwise just enough for the palette size
				bits = Math.max(MIN_BLOCK_BITS, 32 - Integer.numberOfLeadingZeros(size - 1));
				int perLong = 64 / bits;
				int expected = (BLOCKS_PER_SECTION + perLong - 1) / perLong;
				if (states.length != expected) {
					throw new MalformedChunkException("BlockStates has " + states.length + " longs, expected "
							+ expected + " for a palette of " + size);
				}
			}
			return new PaletteSection(sectionHeight, startHeight, palette, states, spanning, bits);
		}

		@Override
		boolean isEmpty(ColorMapping colorMapping) {
			return states == null && isTransparent(colorMapping, 0);
		}

		@Override
		boolean isTransparent(ColorMapping colorMapping, int blockIndex) {
			byte known = transparency[blockIndex];
			if (known == 0) {
				known = colorMapping.isTransparent(palette.get(blockIndex)) ? (byte) 1 : (byte) 2;
				transparency[blockIndex] = known;
			}
			return known == 1;
		}

		@Override
		Tag block(int blockIndex) {
			return palette.get(blockIndex);
		}

		@Override
		int blockIndex(int x, int y, int z) {
			if (states == null) {
				return 0;
			}
			int index = y * 256 + z * 16 + x;
			int paletteIndex;
			if (spanning) {
				int bitIndex = index * bits;
				int longIndex = bitIndex >> 6;
				int startBit = bitIndex & 63;
				long value = states[longIndex] >>> startBit;
				if (startBit + bits > 64) {
					// the rest of the index is in the lowest bits of the next long
					value |= states[longIndex + 1] << (64 - startBit);
				}
				paletteIndex = (int) value & cleanBits;
			} else {
				int longIndex = index / indexesPerLong;
				int startBit = (index % indexesPerLong) * bits;
				paletteIndex = (int) (states[longIndex] >>> startBit) & cleanBits;
			}
			if (paletteIndex >= palette.size()) {
				throw new MalformedChunkException("block palette index " + paletteIndex + " is outside the palette of "
						+ palette.size());
			}
			return paletteIndex;
		}
	}

	private static final String[] BIOME_KEYS = biomeKeys();
	private static final Biomes NO_BIOMES = (x, y, z) -> BIOME_KEYS[0];

	private static String[] biomeKeys() {
		String[] keys = new String[256];
		for (int i = 0; i < keys.length; i++) {
			keys[i] = NumericColorMapping.biomeKey(i);
		}
		return keys;
	}

	/** Biome ids of a chunk by position; ids without a biome array or outside the array are 0 (ocean). */
	@FunctionalInterface
	private interface Biomes {
		/**
		 * @param y world y of the block
		 * @return the decimal biome id, as the colour mappings of these versions expect it
		 */
		String at(int x, int y, int z);
	}

	private Biomes biomes(CompoundTag level, int yMin) {
		return switch (biomeStorage) {
			case BYTES_PER_COLUMN -> bytesPerColumn(level.getByteArray("Biomes"));
			case INTS_PER_COLUMN -> intsPerColumn(level.getIntArray("Biomes"));
			case INTS_PER_QUART -> intsPerQuart(level.getIntArray("Biomes"));
			case INTS_PER_QUART_FROM_LOWEST_SECTION -> intsPerQuartFromLowestSection(level.getIntArray("Biomes"), yMin);
		};
	}

	private static Biomes bytesPerColumn(byte[] biomes) {
		if (biomes == null || biomes.length != 256) {
			return NO_BIOMES;
		}
		return (x, y, z) -> BIOME_KEYS[biomes[z * 16 + x] & 0xFF];
	}

	private static Biomes intsPerColumn(int[] biomes) {
		if (biomes == null || biomes.length != 256) {
			return NO_BIOMES;
		}
		return (x, y, z) -> biomeKey(biomes[z * 16 + x], 255);
	}

	private static Biomes intsPerQuart(int[] biomes) {
		if (biomes == null || biomes.length != 1024) {
			return NO_BIOMES;
		}
		return (x, y, z) -> biomeKey(biomes[((y >> 2) << 4) + ((z >> 2) << 2) + (x >> 2)], 255);
	}

	private static Biomes intsPerQuartFromLowestSection(int[] biomes, int yMin) {
		if (biomes == null) {
			return NO_BIOMES;
		}
		return (x, y, z) -> {
			int index = (((y - yMin * 16) >> 2) << 4) + ((z >> 2) << 2) + (x >> 2);
			return index < 0 || index >= biomes.length ? BIOME_KEYS[0] : biomeKey(biomes[index], 254);
		};
	}

	/** The key of a biome id; ids outside 0..{@code maxId} are 0, like in the original. */
	private static String biomeKey(int id, int maxId) {
		return BIOME_KEYS[id < 0 || id > maxId ? 0 : id];
	}
}
