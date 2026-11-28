package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds synthetic chunks of the layouts before 1.18 ({@code Level.Sections}, numeric ids or palettes). */
final class LegacyTestChunks {
	/** Chunk layouts of the renderer steps. */
	enum Format {
		/** 1.12: {@code Blocks}/{@code Data}, byte biomes. */
		NUMERIC(1343, false, false, 0),
		/** 17w47a up to 18w05a: palette, indices span longs, byte biomes. */
		SPANNING_BYTE_BIOMES(1451, true, false, 0),
		/** 1.13: palette, indices span longs, int biomes per column. */
		SPANNING_COLUMN_BIOMES(1519, true, false, 0),
		/** 1.15: palette, indices span longs, int biomes per quart. */
		SPANNING_QUART_BIOMES(2230, true, false, 0),
		/** 1.16: palette, indices padded at long boundaries. */
		PADDED(2586, true, true, 0),
		/** 21w06a: like {@link #PADDED} but starting at yPos -4. */
		PADDED_FROM_Y_MIN(2700, true, true, -4),
		/** 21w15a up to 1.18 snapshots: like {@link #PADDED}, height limited to 0..255 again. */
		PADDED_21W15A(2750, true, true, 0);

		final int dataVersion;
		final boolean palette;
		final boolean padded;
		final int yMin;

		Format(int dataVersion, boolean palette, boolean padded, int yMin) {
			this.dataVersion = dataVersion;
			this.palette = palette;
			this.padded = padded;
			this.yMin = yMin;
		}

		/** Number of sections the chunk spans. */
		int sectionCount() {
			return yMin == 0 ? 16 : 24;
		}

		/** Entries of the biome array. */
		int biomeEntries() {
			return switch (this) {
				case NUMERIC, SPANNING_BYTE_BIOMES -> 256;
				case SPANNING_COLUMN_BIOMES -> 256;
				case SPANNING_QUART_BIOMES, PADDED, PADDED_21W15A -> 1024;
				case PADDED_FROM_Y_MIN -> 1536;
			};
		}

		boolean byteBiomes() {
			return this == NUMERIC || this == SPANNING_BYTE_BIOMES;
		}
	}

	/** A block with its numeric and its named form. */
	record Block(int id, int data, String name, Map<String, String> properties) {
		static Block of(int id, String name) {
			return new Block(id, 0, name, Map.of());
		}
	}

	static final Block AIR = Block.of(0, "minecraft:air");
	static final Block STONE = Block.of(1, "minecraft:stone");
	static final Block DIRT = Block.of(3, "minecraft:dirt");
	static final Block BEDROCK = Block.of(7, "minecraft:bedrock");
	static final Block GRASS = new Block(2, 0, "minecraft:grass_block", Map.of("snowy", "false"));
	static final Block WATER = new Block(9, 0, "minecraft:water", Map.of("level", "0"));
	static final Block LEAVES = new Block(18, 0, "minecraft:oak_leaves", Map.of("distance", "1", "persistent", "true"));

	private LegacyTestChunks() {
	}

	@FunctionalInterface
	interface Terrain {
		Block blockAt(int x, int y, int z);
	}

	/** Grass at {@code surface}, three blocks of dirt below it, stone below that and bedrock at the lowest block. */
	static Terrain flat(Format format, int surface) {
		int bottom = format.yMin * 16;
		return (x, y, z) -> {
			if (y == bottom) {
				return BEDROCK;
			}
			if (y > surface) {
				return AIR;
			}
			if (y == surface) {
				return GRASS;
			}
			return y >= surface - 3 ? DIRT : STONE;
		};
	}

	/** A chunk of the format with one biome id everywhere. */
	static CompoundTag chunk(Format format, Terrain terrain, int biome) {
		int[] biomes = new int[format.biomeEntries()];
		Arrays.fill(biomes, biome);
		return chunk(format, terrain, biomes);
	}

	/** A chunk of the format with the given raw biome ids. */
	static CompoundTag chunk(Format format, Terrain terrain, int[] biomes) {
		ListTag sections = new ListTag();
		for (int i = 0; i < format.sectionCount(); i++) {
			CompoundTag section = section(format, format.yMin + i, terrain);
			if (section != null) {
				sections.add(section);
			}
		}
		return wrap(format, sections, biomes);
	}

	static CompoundTag wrap(Format format, ListTag sections, int[] biomes) {
		CompoundTag level = new CompoundTag();
		level.putInt("xPos", 0);
		level.putInt("zPos", 0);
		level.putString("Status", "full");
		level.put("Sections", sections);
		if (format.byteBiomes()) {
			byte[] bytes = new byte[biomes.length];
			for (int i = 0; i < bytes.length; i++) {
				bytes[i] = (byte) biomes[i];
			}
			level.putByteArray("Biomes", bytes);
		} else {
			level.putIntArray("Biomes", biomes.clone());
		}
		if (format.yMin != 0) {
			level.putInt("yPos", format.yMin);
		}
		CompoundTag root = new CompoundTag();
		root.putInt("DataVersion", format.dataVersion);
		root.put("Level", level);
		return root;
	}

	static ListTag sections(CompoundTag chunk) {
		return chunk.getCompound("Level").getList("Sections");
	}

	/** The section at y, or {@code null} for air-only sections (the game does not store them before 1.14). */
	private static CompoundTag section(Format format, int sectionY, Terrain terrain) {
		Block[] voxels = new Block[4096];
		boolean any = false;
		for (int y = 0; y < 16; y++) {
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					Block block = terrain.blockAt(x, sectionY * 16 + y, z);
					voxels[y * 256 + z * 16 + x] = block;
					any |= !block.equals(AIR);
				}
			}
		}
		if (!any) {
			if (format.palette) {
				// since 1.14 sections that only carry light data are stored without blocks
				CompoundTag light = new CompoundTag();
				light.putByte("Y", (byte) sectionY);
				light.putByteArray("BlockLight", new byte[2048]);
				return light;
			}
			return null;
		}
		if (!format.palette) {
			return numericSection(sectionY, voxels);
		}
		List<Block> palette = new ArrayList<>();
		Map<Block, Integer> ids = new LinkedHashMap<>();
		int[] indices = new int[4096];
		for (int i = 0; i < voxels.length; i++) {
			Integer id = ids.get(voxels[i]);
			if (id == null) {
				id = palette.size();
				palette.add(voxels[i]);
				ids.put(voxels[i], id);
			}
			indices[i] = id;
		}
		return paletteSection(format, sectionY, palette, indices);
	}

	static CompoundTag numericSection(int sectionY, Block[] voxels) {
		byte[] blocks = new byte[4096];
		byte[] data = new byte[2048];
		byte[] add = new byte[2048];
		boolean hasAdd = false;
		for (int i = 0; i < 4096; i++) {
			blocks[i] = (byte) voxels[i].id();
			int high = voxels[i].id() >> 8;
			hasAdd |= high != 0;
			setNibble(add, i, high);
			setNibble(data, i, voxels[i].data());
		}
		CompoundTag section = new CompoundTag();
		section.putByte("Y", (byte) sectionY);
		section.putByteArray("Blocks", blocks);
		section.putByteArray("Data", data);
		if (hasAdd) {
			section.putByteArray("Add", add);
		}
		return section;
	}

	private static void setNibble(byte[] array, int index, int value) {
		int shift = (index & 1) == 0 ? 0 : 4;
		array[index >> 1] = (byte) ((array[index >> 1] & ~(0xF << shift)) | (value & 0xF) << shift);
	}

	/** A palette section whose voxel {@code i} (y * 256 + z * 16 + x) holds palette entry {@code indices[i]}. */
	static CompoundTag paletteSection(Format format, int sectionY, List<Block> palette, int[] indices) {
		ListTag list = new ListTag();
		for (Block block : palette) {
			CompoundTag entry = new CompoundTag();
			entry.putString("Name", block.name());
			if (!block.properties().isEmpty()) {
				CompoundTag properties = new CompoundTag();
				block.properties().forEach(properties::putString);
				entry.put("Properties", properties);
			}
			list.add(entry);
		}
		int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
		CompoundTag section = new CompoundTag();
		section.putByte("Y", (byte) sectionY);
		section.put("Palette", list);
		section.putLongArray("BlockStates", format.padded ? TestChunks.pack(indices, bits) : packSpanning(indices, bits));
		section.putByteArray("BlockLight", new byte[2048]);
		return section;
	}

	/** The block as the colour mapping of the format sees it: an int tag for numeric ids, else a palette compound. */
	static Tag blockTag(Format format, Block block) {
		if (!format.palette) {
			return NumericColorMapping.blockTag(block.id() << 4 | block.data());
		}
		CompoundTag entry = new CompoundTag();
		entry.putString("Name", block.name());
		if (!block.properties().isEmpty()) {
			CompoundTag properties = new CompoundTag();
			block.properties().forEach(properties::putString);
			entry.put("Properties", properties);
		}
		return entry;
	}

	/** Packs like 1.13 to 1.15: indices follow each other without gaps and may span two longs. */
	static long[] packSpanning(int[] values, int bits) {
		long[] data = new long[values.length * bits / 64];
		for (int i = 0; i < values.length; i++) {
			long bitIndex = (long) i * bits;
			int longIndex = (int) (bitIndex >>> 6);
			int offset = (int) (bitIndex & 63);
			data[longIndex] |= ((long) values[i]) << offset;
			if (offset + bits > 64) {
				data[longIndex + 1] |= ((long) values[i]) >>> (64 - offset);
			}
		}
		return data;
	}

	/** Palette entries named {@code t:b0}, {@code t:b1}, ... that {@link #testColors()} colours distinctly. */
	static List<Block> testPalette(int size) {
		List<Block> palette = new ArrayList<>();
		for (int i = 0; i < size; i++) {
			palette.add(Block.of(0, "t:b" + i));
		}
		return palette;
	}

	/** Fallback colours for {@link #testPalette(int)}: a distinct non-zero colour per index. */
	static FallbackColors testColors() {
		return blockId -> blockId.startsWith("t:b") ? (Integer.parseInt(blockId.substring(3)) + 1) * 3857 : 0;
	}

	static int testColor(int paletteIndex) {
		return 0xFF000000 | (paletteIndex + 1) * 3857;
	}

}
