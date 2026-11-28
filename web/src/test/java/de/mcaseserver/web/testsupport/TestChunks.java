package de.mcaseserver.web.testsupport;

import de.mcaseserver.core.chunk.BlockState;
import de.mcaseserver.core.chunk.ChunkFormat;
import de.mcaseserver.core.chunk.Heightmaps;
import de.mcaseserver.core.chunk.PalettedContainer;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import de.mcaseserver.core.nbt.Tag.ShortTag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import java.util.ArrayList;
import java.util.List;

/**
 * Hand-built chunks for the write support tests: a region chunk with 24 sections, block entities, ticks, structures and
 * heightmaps, an entities chunk and a poi chunk, in the layout of any writable DataVersion.
 */
public final class TestChunks {
	public static final int DV_21W37A = 2834;
	public static final int DV_21W43A = 2844;
	public static final int DV_1_18 = 2860;
	public static final int DV_1_19 = 3120;
	public static final int DV_1_20 = 3465;
	public static final int DV_1_20_5 = 3837;
	public static final int DV_1_21 = 4189;
	public static final int DV_26_3_S7 = 5009;
	public static final int DV_26_3 = 5023;

	/** The versions that cover every layout switch. */
	public static final List<Integer> LAYOUT_VERSIONS = List.of(DV_21W37A, DV_21W43A, DV_1_21, DV_26_3_S7, DV_26_3);

	private TestChunks() {
	}

	/** Index of the block at local position in a section: y * 256 + z * 16 + x. */
	public static int blockIndex(int x, int y, int z) {
		return y * 256 + z * 16 + x;
	}

	/** Local position of the chest in section 0. */
	public static final int CHEST_X = 1;
	public static final int CHEST_Y = 2;
	public static final int CHEST_Z = 3;

	/** A palette entry for the format. */
	public static Tag entry(ChunkFormat f, String id, String... properties) {
		List<BlockState> one = List.of(blockState(id, properties));
		ListTag palette = BlockState.toPalette(one, f);
		return palette.get(0);
	}

	public static BlockState blockState(String id, String... properties) {
		CompoundTag props = new CompoundTag();
		for (int i = 0; i + 1 < properties.length; i += 2) {
			props.putString(properties[i], properties[i + 1]);
		}
		return new BlockState(id, props);
	}

	/** Writes the palette and data of a container with the given states and indices into a section. */
	public static CompoundTag blockStates(ChunkFormat f, List<BlockState> palette, int[] indices) {
		CompoundTag container = new CompoundTag();
		ListTag paletteTag = BlockState.toPalette(palette, f);
		container.put("palette", paletteTag);
		List<Tag> entries = new ArrayList<>(paletteTag.elements());
		PalettedContainer packed = PalettedContainer.of(entries, indices, PalettedContainer.BLOCK_MIN_BITS);
		long[] data = packed.toData();
		if (data != null) {
			container.putLongArray("data", data);
		}
		return container;
	}

	public static CompoundTag biomes(List<String> palette, int[] indices) {
		CompoundTag container = new CompoundTag();
		ListTag paletteTag = new ListTag();
		List<Tag> entries = new ArrayList<>();
		for (String biome : palette) {
			paletteTag.add(new StringTag(biome));
			entries.add(new StringTag(biome));
		}
		container.put("palette", paletteTag);
		long[] data = PalettedContainer.of(entries, indices, PalettedContainer.BIOME_MIN_BITS).toData();
		if (data != null) {
			container.putLongArray("data", data);
		}
		return container;
	}

	public static CompoundTag section(ChunkFormat f, int y, List<BlockState> palette, int[] indices, boolean light) {
		CompoundTag section = new CompoundTag();
		section.putByte("Y", (byte) y);
		section.put("block_states", blockStates(f, palette, indices));
		int[] biomeIndices = new int[PalettedContainer.BIOME_ENTRIES];
		for (int i = 0; i < biomeIndices.length; i++) {
			biomeIndices[i] = y == -4 ? i % 2 : 0;
		}
		section.put("biomes", y == -4 ? biomes(List.of("minecraft:plains", "minecraft:forest"), biomeIndices)
				: biomes(List.of("minecraft:plains"), biomeIndices));
		if (light) {
			section.putByteArray("BlockLight", new byte[2048]);
			section.putByteArray("SkyLight", new byte[2048]);
		}
		return section;
	}

	/**
	 * A region chunk with 24 sections ({@code -4} to {@code 19}): section -4 mixes stone, deepslate and an oak log with
	 * properties and has light, -3 is uniform stone, 0 has a chest at {@link #CHEST_X}/{@link #CHEST_Y}/
	 * {@link #CHEST_Z}, all others are air. Also a block entity, a block tick, a village structure, post processing
	 * data and heightmaps.
	 */
	public static CompoundTag region(int dataVersion, int cx, int cz) {
		ChunkFormat f = ChunkFormat.of(dataVersion);
		CompoundTag root = new CompoundTag();
		CompoundTag body = f.levelWrapped() ? new CompoundTag() : root;
		if (f.levelWrapped()) {
			root.put("Level", body);
		}
		root.putInt("DataVersion", dataVersion);
		body.putInt("xPos", cx);
		if (!f.levelWrapped()) {
			body.putInt("yPos", -4);
		}
		body.putInt("zPos", cz);
		body.putString("Status", f.statusText("full"));
		body.putLong("InhabitedTime", 1234L);
		body.putLong("LastUpdate", 5678L);
		body.putByte("isLightOn", (byte) 1);

		ListTag sections = new ListTag();
		int[] mixed = new int[4096];
		for (int i = 0; i < mixed.length; i++) {
			mixed[i] = i % 3;
		}
		sections.add(section(f, -4, List.of(BlockState.plain("minecraft:stone"), BlockState.plain("minecraft:deepslate"),
				blockState("minecraft:oak_log", "axis", "y")), mixed, true));
		sections.add(section(f, -3, List.of(BlockState.plain("minecraft:stone")), new int[4096], false));
		for (int y = -2; y <= 19; y++) {
			if (y == 0) {
				int[] indices = new int[4096];
				indices[blockIndex(CHEST_X, CHEST_Y, CHEST_Z)] = 1;
				sections.add(section(f, 0, List.of(BlockState.plain("minecraft:air"),
						blockState("minecraft:chest", "facing", "north")), indices, false));
			} else {
				sections.add(section(f, y, List.of(BlockState.plain("minecraft:air")), new int[4096], false));
			}
		}
		body.put(f.sectionsKey(), sections);

		ListTag tiles = new ListTag();
		CompoundTag chest = new CompoundTag();
		chest.putString("id", "minecraft:chest");
		chest.putInt("x", cx * 16 + CHEST_X);
		chest.putInt("y", CHEST_Y);
		chest.putInt("z", cz * 16 + CHEST_Z);
		chest.put("Items", new ListTag());
		tiles.add(chest);
		body.put(f.blockEntitiesKey(), tiles);

		ListTag ticks = new ListTag();
		CompoundTag tick = new CompoundTag();
		tick.putString("i", "minecraft:stone");
		tick.putInt("p", 0);
		tick.putInt("t", 10);
		tick.putInt("x", cx * 16 + 5);
		tick.putInt("y", -60);
		tick.putInt("z", cz * 16 + 6);
		ticks.add(tick);
		body.put(f.blockTicksKey(), ticks);
		body.put(f.fluidTicksKey(), new ListTag());

		body.put(f.structuresKey(), structures(f, cx, cz));
		body.put("PostProcessing", postProcessing());
		if (f.levelWrapped()) {
			body.put("Lights", postProcessing());
			body.put("ToBeTicked", postProcessing());
			body.put("LiquidsToBeTicked", postProcessing());
		}
		Heightmaps.recompute(root, f);
		return root;
	}

	/** 24 lists; list 8 (section 4) holds one position. */
	private static ListTag postProcessing() {
		ListTag lists = new ListTag();
		for (int i = 0; i < 24; i++) {
			ListTag list = new ListTag();
			if (i == 8) {
				list.add(new ShortTag((short) 3293));
			}
			lists.add(list);
		}
		return lists;
	}

	/** A village starting in this chunk (children in section -3 and 0) and a reference to a mineshaft nearby. */
	private static CompoundTag structures(ChunkFormat f, int cx, int cz) {
		CompoundTag structures = new CompoundTag();
		CompoundTag references = new CompoundTag();
		references.putLongArray("minecraft:mineshaft", new long[] {pack(cx + 1, cz - 2)});
		references.putLongArray("minecraft:village", new long[] {pack(cx, cz)});
		structures.put("References", references);

		CompoundTag starts = new CompoundTag();
		CompoundTag village = new CompoundTag();
		village.putString("id", "minecraft:village");
		village.putInt("ChunkX", cx);
		village.putInt("ChunkZ", cz);
		village.putIntArray("BB", new int[] {cx * 16, -40, cz * 16, cx * 16 + 15, 10, cz * 16 + 15});
		ListTag children = new ListTag();
		CompoundTag low = new CompoundTag();
		low.putString("id", "minecraft:jigsaw");
		low.putIntArray("BB", new int[] {cx * 16, -40, cz * 16, cx * 16 + 5, -35, cz * 16 + 5});
		low.putInt("PosX", cx * 16 + 2);
		low.putInt("PosY", -38);
		low.putInt("PosZ", cz * 16 + 2);
		ListTag junctions = new ListTag();
		CompoundTag junction = new CompoundTag();
		junction.putInt("source_x", cx * 16 + 3);
		junction.putInt("source_y", -37);
		junction.putInt("source_z", cz * 16 + 3);
		junctions.add(junction);
		low.put("junctions", junctions);
		children.add(low);
		CompoundTag high = new CompoundTag();
		high.putString("id", "minecraft:jigsaw");
		high.putIntArray("BB", new int[] {cx * 16 + 8, 0, cz * 16 + 8, cx * 16 + 12, 8, cz * 16 + 12});
		children.add(high);
		village.put("Children", children);
		ListTag processed = new ListTag();
		CompoundTag processedChunk = new CompoundTag();
		processedChunk.putInt("X", cx);
		processedChunk.putInt("Z", cz);
		processed.add(processedChunk);
		village.put("Processed", processed);
		starts.put("minecraft:village", village);
		structures.put(f.structureStartsKey(), starts);
		return structures;
	}

	public static long pack(int x, int z) {
		return ((long) z & 0xFFFFFFFFL) << 32 | ((long) x & 0xFFFFFFFFL);
	}

	/** An entities chunk with a zombie (UUID), a villager with memories, an item frame and a leashed pig. */
	public static CompoundTag entities(int dataVersion, int cx, int cz) {
		CompoundTag root = new CompoundTag();
		root.putInt("DataVersion", dataVersion);
		root.putIntArray("Position", new int[] {cx, cz});
		ListTag entities = new ListTag();

		CompoundTag zombie = new CompoundTag();
		zombie.putString("id", "minecraft:zombie");
		zombie.put("Pos", pos(cx * 16 + 4.5, 70.0, cz * 16 + 4.5));
		zombie.putIntArray("UUID", new int[] {1, 2, 3, 4});
		entities.add(zombie);

		CompoundTag villager = new CompoundTag();
		villager.putString("id", "minecraft:villager");
		villager.put("Pos", pos(cx * 16 + 8.5, -30.0, cz * 16 + 8.5));
		villager.putIntArray("UUID", new int[] {5, 6, 7, 8});
		CompoundTag brain = new CompoundTag();
		CompoundTag memories = new CompoundTag();
		CompoundTag home = new CompoundTag();
		home.putIntArray("pos", new int[] {cx * 16 + 2, 64, cz * 16 + 2});
		home.putString("dimension", "minecraft:overworld");
		memories.put("minecraft:home", home);
		brain.put("memories", memories);
		villager.put("Brain", brain);
		entities.add(villager);

		CompoundTag frame = new CompoundTag();
		frame.putString("id", "minecraft:item_frame");
		frame.put("Pos", pos(cx * 16 + 1.5, 64.5, cz * 16 + 1.5));
		frame.putInt("TileX", cx * 16 + 1);
		frame.putInt("TileY", 64);
		frame.putInt("TileZ", cz * 16 + 1);
		frame.putIntArray("UUID", new int[] {9, 10, 11, 12});
		entities.add(frame);

		CompoundTag pig = new CompoundTag();
		pig.putString("id", "minecraft:pig");
		pig.put("Pos", pos(cx * 16 + 3.5, 5.0, cz * 16 + 3.5));
		CompoundTag leash = new CompoundTag();
		leash.putInt("X", cx * 16 + 3);
		leash.putInt("Y", 6);
		leash.putInt("Z", cz * 16 + 3);
		pig.put("Leash", leash);
		ListTag passengers = new ListTag();
		CompoundTag rider = new CompoundTag();
		rider.putString("id", "minecraft:skeleton");
		rider.put("Pos", pos(cx * 16 + 3.5, 6.0, cz * 16 + 3.5));
		rider.putIntArray("UUID", new int[] {13, 14, 15, 16});
		passengers.add(rider);
		pig.put("Passengers", passengers);
		entities.add(pig);

		root.put("Entities", entities);
		return root;
	}

	public static ListTag pos(double x, double y, double z) {
		ListTag list = new ListTag();
		list.add(new DoubleTag(x));
		list.add(new DoubleTag(y));
		list.add(new DoubleTag(z));
		return list;
	}

	/** A poi chunk with records in sections -4, 0 and 18. */
	public static CompoundTag poi(int dataVersion, int cx, int cz) {
		CompoundTag root = new CompoundTag();
		root.putInt("DataVersion", dataVersion);
		CompoundTag sections = new CompoundTag();
		for (int y : new int[] {-4, 0, 18}) {
			CompoundTag section = new CompoundTag();
			section.putByte("Valid", (byte) 1);
			ListTag records = new ListTag();
			CompoundTag record = new CompoundTag();
			record.putIntArray("pos", new int[] {cx * 16 + 2, y * 16 + 3, cz * 16 + 4});
			record.putString("type", "minecraft:home");
			record.putInt("free_tickets", 1);
			records.add(record);
			section.put("Records", records);
			sections.put(Integer.toString(y), section);
		}
		root.put("Sections", sections);
		return root;
	}
}
