package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntBinaryOperator;

/** Builds synthetic chunks of all three layouts and a PPM writer for inspecting rendered images. */
final class TestChunks {
	/** Chunk layouts of the renderer steps. */
	enum Layout {
		/** 2834 to 2843: sections and yPos inside {@code Level}, palette entries {@code Name}/{@code Properties}. */
		LEVEL(2834),
		/** 2844 to 5008: sections at the root, palette entries {@code Name}/{@code Properties}. */
		ROOT(2844),
		/** 5009 and above: palette entries are strings or compounds with {@code id}/{@code properties}. */
		COMPACT(5023);

		final int dataVersion;

		Layout(int dataVersion) {
			this.dataVersion = dataVersion;
		}
	}

	record Block(String id, Map<String, String> properties) {
		static Block of(String id) {
			return new Block(id, Map.of());
		}
	}

	static final Block AIR = Block.of("minecraft:air");
	static final Block STONE = Block.of("minecraft:stone");
	static final Block DIRT = Block.of("minecraft:dirt");
	static final Block BEDROCK = Block.of("minecraft:bedrock");
	static final Block GRASS = new Block("minecraft:grass_block", Map.of("snowy", "false"));
	static final Block WATER = new Block("minecraft:water", Map.of("level", "0"));
	static final Block WATERLOGGED_SLAB = new Block("minecraft:oak_slab",
			Map.of("type", "bottom", "waterlogged", "true"));

	static final int SECTIONS = 24;
	static final int Y_MIN_SECTION = -4;

	private TestChunks() {
	}

	/** Voxel source: block at world coordinates (x and z in 0..15, y in -64..319). */
	@FunctionalInterface
	interface Terrain {
		Block blockAt(int x, int y, int z);
	}

	/** Terrain with a grass surface at {@code surface(x, z)}, dirt below, stone below that and bedrock at the bottom. */
	static Terrain hills(IntBinaryOperator surface, int seaLevel) {
		return (x, y, z) -> {
			int top = surface.applyAsInt(x, z);
			if (y == -64) {
				return BEDROCK;
			}
			if (y > top) {
				return y <= seaLevel ? WATER : AIR;
			}
			if (y == top) {
				return GRASS;
			}
			return y >= top - 3 ? DIRT : STONE;
		};
	}

	static Terrain flat(int surface) {
		return hills((x, z) -> surface, Integer.MIN_VALUE);
	}

	static CompoundTag chunk(Layout layout, Terrain terrain) {
		ListTag sections = new ListTag();
		for (int i = 0; i < SECTIONS; i++) {
			sections.add(section(layout, Y_MIN_SECTION + i, terrain));
		}
		return wrap(layout, layout.dataVersion, sections);
	}

	/** Wraps a section list into a chunk of the layout. */
	static CompoundTag wrap(Layout layout, int dataVersion, ListTag sections) {
		CompoundTag root = new CompoundTag();
		root.putInt("DataVersion", dataVersion);
		boolean wrapped = layout == Layout.LEVEL;
		CompoundTag holder = wrapped ? new CompoundTag() : root;
		holder.putInt("yPos", Y_MIN_SECTION);
		holder.putString("Status", "minecraft:full");
		holder.put(layout == Layout.LEVEL ? "Sections" : "sections", sections);
		if (wrapped) {
			root.put("Level", holder);
		}
		return root;
	}

	static CompoundTag section(Layout layout, int sectionY, Terrain terrain) {
		List<Block> palette = new ArrayList<>();
		Map<Block, Integer> ids = new LinkedHashMap<>();
		int[] voxels = new int[4096];
		for (int y = 0; y < 16; y++) {
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					Block block = terrain.blockAt(x, sectionY * 16 + y, z);
					Integer id = ids.get(block);
					if (id == null) {
						id = palette.size();
						palette.add(block);
						ids.put(block, id);
					}
					voxels[y * 256 + z * 16 + x] = id;
				}
			}
		}
		CompoundTag blockStates = new CompoundTag();
		blockStates.put("palette", paletteTag(layout, palette));
		if (palette.size() > 1) {
			int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
			blockStates.putLongArray("data", pack(voxels, bits));
		}
		CompoundTag biomePalette = new CompoundTag();
		ListTag biomes = new ListTag();
		biomes.add(new Tag.StringTag("minecraft:plains"));
		biomePalette.put("palette", biomes);

		CompoundTag section = new CompoundTag();
		section.putByte("Y", (byte) sectionY);
		section.put("block_states", blockStates);
		section.put("biomes", biomePalette);
		return section;
	}

	static ListTag paletteTag(Layout layout, List<Block> palette) {
		ListTag list = new ListTag();
		// NBT lists are homogeneous: the game writes plain strings only if no entry has properties
		boolean plain = palette.stream().allMatch(block -> block.properties().isEmpty());
		for (Block block : palette) {
			list.add(blockTag(layout, block, plain));
		}
		return list;
	}

	static Tag blockTag(Layout layout, Block block) {
		return blockTag(layout, block, block.properties().isEmpty());
	}

	private static Tag blockTag(Layout layout, Block block, boolean plain) {
		if (layout == Layout.COMPACT) {
			if (plain) {
				return new Tag.StringTag(block.id());
			}
			CompoundTag compound = new CompoundTag();
			compound.putString("id", block.id());
			compound.put("properties", properties(block));
			return compound;
		}
		CompoundTag compound = new CompoundTag();
		compound.putString("Name", block.id());
		if (!block.properties().isEmpty()) {
			compound.put("Properties", properties(block));
		}
		return compound;
	}

	private static CompoundTag properties(Block block) {
		CompoundTag properties = new CompoundTag();
		for (Map.Entry<String, String> property : block.properties().entrySet()) {
			properties.putString(property.getKey(), property.getValue());
		}
		return properties;
	}

	/** Packs indices like the game: no value spans two longs, lowest bits first. */
	static long[] pack(int[] values, int bits) {
		int perLong = 64 / bits;
		long[] data = new long[(values.length + perLong - 1) / perLong];
		for (int i = 0; i < values.length; i++) {
			data[i / perLong] |= ((long) values[i]) << ((i % perLong) * bits);
		}
		return data;
	}

	/** The sections list of a chunk of the layout. */
	static ListTag sections(Layout layout, CompoundTag chunk) {
		return layout == Layout.LEVEL ? chunk.getCompound("Level").getList("Sections") : chunk.getList("sections");
	}

	/** Writes the image as binary PPM, compositing transparent pixels over a dark grey background. */
	static void writePpm(Path file, int[] pixels, int width) throws IOException {
		Files.createDirectories(file.getParent());
		int height = pixels.length / width;
		byte[] header = ("P6\n" + width + " " + height + "\n255\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
		byte[] rgb = new byte[pixels.length * 3];
		int background = 0x30;
		for (int i = 0; i < pixels.length; i++) {
			int argb = pixels[i];
			int a = argb >>> 24;
			int r = (((argb >> 16) & 0xFF) * a + background * (255 - a)) / 255;
			int g = (((argb >> 8) & 0xFF) * a + background * (255 - a)) / 255;
			int b = ((argb & 0xFF) * a + background * (255 - a)) / 255;
			rgb[i * 3] = (byte) r;
			rgb[i * 3 + 1] = (byte) g;
			rgb[i * 3 + 2] = (byte) b;
		}
		try (OutputStream out = Files.newOutputStream(file)) {
			out.write(header);
			out.write(rgb);
		}
	}
}
