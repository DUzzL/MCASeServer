package de.mcaseserver.core.chunk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.ByteTag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import de.mcaseserver.core.region.CompressionType;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ChunkEditsTest {

	private static ChunkParts parts(CompoundTag region) {
		return new ChunkParts(new ChunkParts.Part(region, CompressionType.ZLIB, 100), null, null);
	}

	private static ChunkParts parts(CompoundTag region, CompoundTag entities, CompoundTag poi) {
		return new ChunkParts(new ChunkParts.Part(region, CompressionType.ZLIB, 100),
				entities == null ? null : new ChunkParts.Part(entities, CompressionType.GZIP, 200),
				poi == null ? null : new ChunkParts.Part(poi, CompressionType.NONE, 300));
	}

	private static CompoundTag body(CompoundTag root) {
		ChunkFormat f = ChunkFormat.of(root.getInt("DataVersion", 0));
		return f.body(root);
	}

	private static CompoundTag section(CompoundTag root, int y) {
		ChunkFormat f = ChunkFormat.of(root.getInt("DataVersion", 0));
		for (Tag tag : body(root).getList(f.sectionsKey()).elements()) {
			if (((CompoundTag) tag).getInt("Y", 99) == y) {
				return (CompoundTag) tag;
			}
		}
		return null;
	}

	/** The block ids of all 4096 positions of a section. */
	private static String[] blocks(CompoundTag root, int y) {
		ChunkFormat f = ChunkFormat.of(root.getInt("DataVersion", 0));
		CompoundTag states = section(root, y).getCompound("block_states");
		PalettedContainer container = PalettedContainer.decode(states.getList("palette"), states.getLongArray("data"),
				4096, 4);
		String[] ids = new String[4096];
		for (int i = 0; i < ids.length; i++) {
			ids[i] = f.blockId(container.entryAt(i));
		}
		return ids;
	}

	private static Map<String, BlockReplacement> replace(String from, BlockReplacement to) {
		Map<String, BlockReplacement> map = new LinkedHashMap<>();
		map.put(from, to);
		return map;
	}

	// ---- scalar fields ----

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 5023})
	void dataVersionChangeOnlyTouchesPartsThatStoreOne(int version) {
		CompoundTag region = WritableChunks.region(version, 0, 0);
		CompoundTag entities = WritableChunks.entities(version, 0, 0);
		CompoundTag poi = WritableChunks.poi(version, 0, 0);
		poi.remove("DataVersion");
		ChunkParts chunk = parts(region, entities, poi);
		ChunkEdits.setDataVersion(chunk, 3000, false);
		assertEquals(3000, region.getInt("DataVersion", 0));
		assertEquals(3000, entities.getInt("DataVersion", 0));
		assertNull(poi.get("DataVersion"));
		ChunkEdits.setDataVersion(chunk, 3001, true);
		assertEquals(3001, poi.getInt("DataVersion", 0));
		assertEquals(3001, region.getInt("DataVersion", 0));
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 5023})
	void inhabitedTimeAndLastUpdate(int version) {
		CompoundTag region = WritableChunks.region(version, 0, 0);
		ChunkParts chunk = parts(region);
		ChunkEdits.setInhabitedTime(chunk, 99L, false);
		ChunkEdits.setLastUpdate(chunk, 98L, false);
		assertEquals(99L, body(region).getLong("InhabitedTime", 0));
		assertEquals(98L, body(region).getLong("LastUpdate", 0));

		body(region).remove("InhabitedTime");
		body(region).remove("LastUpdate");
		ChunkEdits.setInhabitedTime(chunk, 5L, false);
		ChunkEdits.setLastUpdate(chunk, 6L, false);
		assertNull(body(region).get("InhabitedTime"), "change mode does not create the tag");
		assertNull(body(region).get("LastUpdate"));
		ChunkEdits.setInhabitedTime(chunk, 5L, true);
		ChunkEdits.setLastUpdate(chunk, 6L, true);
		assertEquals(new Tag.LongTag(5L), body(region).get("InhabitedTime"));
		assertEquals(new Tag.LongTag(6L), body(region).get("LastUpdate"));
	}

	@Test
	void statusIsWrittenInTheSpellingOfTheVersion() {
		for (int version : new int[] {2834, 2860, 3206, 3207, 3300, 3465, 5023}) {
			CompoundTag region = WritableChunks.region(version, 0, 0);
			ChunkEdits.setStatus(parts(region), "features", false, false);
			assertEquals(version >= 3207 ? "minecraft:features" : "features", body(region).getString("Status"),
					"" + version);
		}
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		ChunkEdits.setStatus(parts(region), "my_mod:custom", true, false);
		assertEquals("my_mod:custom", body(region).getString("Status"));
		body(region).remove("Status");
		ChunkEdits.setStatus(parts(region), "full", false, false);
		assertNull(body(region).get("Status"));
		ChunkEdits.setStatus(parts(region), "full", false, true);
		assertEquals("minecraft:full", body(region).getString("Status"));
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 5023})
	void lightPopulatedIsAByte(int version) {
		CompoundTag region = WritableChunks.region(version, 0, 0);
		ChunkEdits.setLightPopulated(parts(region), (byte) 0, false);
		assertEquals(new ByteTag((byte) 0), body(region).get("isLightOn"));
		body(region).remove("isLightOn");
		ChunkEdits.setLightPopulated(parts(region), (byte) 1, false);
		assertNull(body(region).get("isLightOn"));
		ChunkEdits.setLightPopulated(parts(region), (byte) 1, true);
		assertEquals(new ByteTag((byte) 1), body(region).get("isLightOn"));
	}

	@Test
	void compressionAndTimestampApplyToAllParts() {
		ChunkParts chunk = parts(WritableChunks.region(5023, 0, 0), WritableChunks.entities(5023, 0, 0),
				WritableChunks.poi(5023, 0, 0));
		ChunkEdits.setCompression(chunk, CompressionType.LZ4);
		ChunkEdits.setTimestamp(chunk, 4242);
		for (ChunkParts.Part part : new ChunkParts.Part[] {chunk.region(), chunk.entities(), chunk.poi()}) {
			assertEquals(CompressionType.LZ4, part.compression());
			assertEquals(4242, part.timestamp());
		}
	}

	// ---- biomes ----

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 5023})
	void biomeIsSetOnEverySectionWithoutDataArray(int version) {
		CompoundTag region = WritableChunks.region(version, 0, 0);
		ChunkEdits.setBiome(parts(region), "minecraft:desert", false);
		for (int y = -4; y <= 19; y++) {
			CompoundTag biomes = section(region, y).getCompound("biomes");
			assertEquals(1, biomes.getList("palette").size(), "section " + y);
			assertEquals("minecraft:desert", biomes.getList("palette").getString(0));
			assertNull(biomes.get("data"), "uniform container has no data");
		}
	}

	@Test
	void biomeChangeSkipsSectionsWithoutBiomesAndForceCreatesThem() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		section(region, 3).remove("biomes");
		ChunkEdits.setBiome(parts(region), "minecraft:desert", false);
		assertNull(section(region, 3).get("biomes"));
		ChunkEdits.setBiome(parts(region), "minecraft:mushroom_fields", true);
		assertEquals("minecraft:mushroom_fields",
				section(region, 3).getCompound("biomes").getList("palette").getString(0));
	}

	// ---- blocks ----

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 5009, 5023})
	void replacesBlocksAndRebuildsThePalette(int version) {
		CompoundTag region = WritableChunks.region(version, 0, 0);
		ChunkParts chunk = parts(region);
		assertTrue(ChunkEdits.replaceBlocks(chunk,
				replace("minecraft:stone", BlockReplacement.ofName("minecraft:gold_block", null))));

		String[] mixed = blocks(region, -4);
		for (int i = 0; i < 4096; i++) {
			String expected = switch (i % 3) {
				case 0 -> "minecraft:gold_block";
				case 1 -> "minecraft:deepslate";
				default -> "minecraft:oak_log";
			};
			assertEquals(expected, mixed[i], "index " + i);
		}
		CompoundTag uniform = section(region, -3).getCompound("block_states");
		assertEquals(1, uniform.getList("palette").size());
		assertNull(uniform.get("data"), "a uniform section has no data array");
		assertEquals("minecraft:gold_block", blocks(region, -3)[100]);
		// untouched sections are not rewritten
		assertEquals(body(WritableChunks.region(version, 0, 0)).getList(ChunkFormat.of(version).sectionsKey()).getCompound(10),
				section(region, 6));
	}

	@ParameterizedTest
	@ValueSource(ints = {2860, 5023})
	void replacingBlocksRecomputesHeightmapsAndRemovesLight(int version) {
		CompoundTag region = WritableChunks.region(version, 0, 0);
		ChunkParts chunk = parts(region);
		assertTrue(ChunkEdits.replaceBlocks(chunk,
				replace("minecraft:stone", BlockReplacement.ofName("minecraft:air", null))));
		// the uniform stone section -3 became air: the highest block of most columns is now in section -4
		long[] surface = body(region).getCompound("Heightmaps").getLongArray("WORLD_SURFACE");
		assertEquals(15, (surface[0] & 0x1FF), "column 0: the top block of section -4 is air now, the one below is a log");
		assertNull(section(region, -4).get("BlockLight"));
		assertNull(section(region, -4).get("SkyLight"));
		assertEquals(new ByteTag((byte) 0), body(region).get("isLightOn"));
	}

	@Test
	void replacesWithAFullStateInAnyKeySpelling() {
		for (int version : new int[] {2860, 5023}) {
			ChunkFormat f = ChunkFormat.of(version);
			CompoundTag state = new CompoundTag();
			// pre-5009 spelling for one, 5009 spelling for the other; both must work for every version
			state.putString(version == 2860 ? "id" : "Name", "minecraft:oak_log");
			CompoundTag props = new CompoundTag();
			props.putString("axis", "x");
			state.put(version == 2860 ? "properties" : "Properties", props);

			CompoundTag region = WritableChunks.region(version, 0, 0);
			assertTrue(ChunkEdits.replaceBlocks(parts(region), replace("minecraft:stone",
					BlockReplacement.ofState(state, null))));
			ListTag palette = section(region, -4).getCompound("block_states").getList("palette");
			// stone is gone; log (axis y), log (axis x), deepslate remain in some order
			boolean foundX = false;
			boolean foundY = false;
			for (Tag entry : palette.elements()) {
				BlockState parsed = BlockState.of(entry);
				if (parsed.id().equals("minecraft:oak_log")) {
					String axis = parsed.properties().getString("axis");
					foundX |= "x".equals(axis);
					foundY |= "y".equals(axis);
				}
				if (version >= 5009 && entry instanceof CompoundTag compound) {
					assertTrue(compound.containsKey("id") || compound.containsKey(""), "5009 spelling: " + compound);
					assertFalse(compound.containsKey("Name"));
				}
				if (version < 5009) {
					assertTrue(((CompoundTag) entry).containsKey("Name"));
					assertFalse(((CompoundTag) entry).containsKey("id"));
				}
			}
			assertTrue(foundX && foundY, "version " + version);
			assertEquals(f.compactPalettes(), palette.get(0) instanceof CompoundTag c && !c.containsKey("Name"));
		}
	}

	@Test
	void compactPalettesUseStringsWhenNothingHasProperties() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		assertTrue(ChunkEdits.replaceBlocks(parts(region),
				replace("minecraft:oak_log", BlockReplacement.ofName("minecraft:stone", null))));
		ListTag palette = section(region, -4).getCompound("block_states").getList("palette");
		assertEquals(de.mcaseserver.core.nbt.TagType.STRING, palette.elementType());
		assertEquals(2, palette.size(), "stone and deepslate; the log entry is gone and stone merged");
	}

	@Test
	void blockEntitiesAreRemovedOrReplaced() {
		CompoundTag region = WritableChunks.region(5023, 3, -2);
		assertEquals(1, region.getList("block_entities").size());
		// chest -> stone: the block entity goes away
		assertTrue(ChunkEdits.replaceBlocks(parts(region),
				replace("minecraft:chest", BlockReplacement.ofName("minecraft:stone", null))));
		assertEquals(0, region.getList("block_entities").size());

		// chest -> barrel with data: the old block entity is replaced, not duplicated
		CompoundTag again = WritableChunks.region(5023, 3, -2);
		CompoundTag tile = new CompoundTag();
		tile.putString("id", "minecraft:barrel");
		tile.putString("CustomName", "x");
		assertTrue(ChunkEdits.replaceBlocks(parts(again),
				replace("minecraft:chest", BlockReplacement.ofName("minecraft:barrel", tile))));
		ListTag tiles = again.getList("block_entities");
		assertEquals(1, tiles.size());
		CompoundTag barrel = tiles.getCompound(0);
		assertEquals("minecraft:barrel", barrel.getString("id"));
		assertEquals(3 * 16 + WritableChunks.CHEST_X, barrel.getInt("x", 0));
		assertEquals(WritableChunks.CHEST_Y, barrel.getInt("y", 0));
		assertEquals(-2 * 16 + WritableChunks.CHEST_Z, barrel.getInt("z", 0));
		assertNull(tile.get("x"), "the replacement data of the field is not modified");
	}

	@Test
	void newBlockEntitiesGetOnePerReplacedBlock() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		CompoundTag tile = new CompoundTag();
		tile.putString("id", "minecraft:chest");
		assertTrue(ChunkEdits.replaceBlocks(parts(region),
				replace("minecraft:deepslate", BlockReplacement.ofName("minecraft:chest", tile))));
		// deepslate occupies every third position of section -4
		assertEquals(1 + 1365, region.getList("block_entities").size());
	}

	@Test
	void nothingMatchingLeavesTheChunkUntouched() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		CompoundTag before = region.copy();
		assertFalse(ChunkEdits.replaceBlocks(parts(region),
				replace("minecraft:diamond_block", BlockReplacement.ofName("minecraft:stone", null))));
		assertEquals(before, region);
		// replacing a block by itself changes nothing either
		assertFalse(ChunkEdits.replaceBlocks(parts(region),
				replace("minecraft:stone", BlockReplacement.ofName("minecraft:stone", null))));
		assertEquals(before, region);
	}

	@Test
	void idsAreComparedForEqualityNotAsRegularExpressions() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		CompoundTag before = region.copy();
		assertFalse(ChunkEdits.replaceBlocks(parts(region),
				replace("minecraft:st.*", BlockReplacement.ofName("minecraft:gold_block", null))));
		assertEquals(before, region);
	}

	@Test
	void replacingAirFillsMissingSections() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		ListTag sections = region.getList("sections");
		for (int i = 0; i < sections.size(); i++) {
			if (sections.getCompound(i).getInt("Y", 99) == 5) {
				sections.remove(i);
				break;
			}
		}
		assertNull(section(region, 5));
		assertTrue(ChunkEdits.replaceBlocks(parts(region),
				replace("minecraft:air", BlockReplacement.ofName("minecraft:glass", null))));
		assertNotNull(section(region, 5), "the missing section was created and filled");
		assertEquals("minecraft:glass", blocks(region, 5)[0]);
		assertEquals("minecraft:glass", blocks(region, 7)[4095]);
		assertEquals(24, region.getList("sections").size());
		assertEquals("minecraft:chest", blocks(region, 0)[WritableChunks.blockIndex(1, 2, 3)], "chest stays");
		List<Integer> ys = region.getList("sections").elements().stream().map(t -> ((CompoundTag) t).getInt("Y", 99))
				.toList();
		assertEquals(ys.stream().sorted().toList(), ys);
	}

	@Test
	void customBlockIdsAreReplaced() {
		CompoundTag region = WritableChunks.region(2860, 0, 0);
		section(region, 2).put("block_states", WritableChunks.blockStates(ChunkFormat.of(2860),
				List.of(BlockState.plain("mod:thing")), new int[4096]));
		assertTrue(ChunkEdits.replaceBlocks(parts(region),
				replace("mod:thing", BlockReplacement.ofName("minecraft:stone", null))));
		assertEquals("minecraft:stone", blocks(region, 2)[0]);
	}

	@Test
	void malformedPalettesAreReportedNotRepaired() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		region.getList("sections").getCompound(0).getCompound("block_states").remove("data");
		assertThrows(ChunkFormatException.class, () -> ChunkEdits.replaceBlocks(parts(region),
				replace("minecraft:stone", BlockReplacement.ofName("minecraft:gold_block", null))));
	}

	// ---- entities and sections ----

	@Test
	void deleteEntitiesRemovesEntitiesChunkAndProtoEntities() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		ListTag proto = new ListTag();
		CompoundTag zombie = new CompoundTag();
		zombie.putString("id", "minecraft:zombie");
		zombie.put("Pos", WritableChunks.pos(1, 100, 1));
		proto.add(zombie);
		region.put("entities", proto);
		CompoundTag entities = WritableChunks.entities(5023, 0, 0);
		ChunkEdits.deleteEntities(parts(region, entities, null), null);
		assertEquals(0, entities.getList("Entities").size());
		assertEquals(0, region.getList("entities").size());
	}

	@Test
	void deleteEntitiesInRangesUsesTheFloorOfTheHeight() {
		CompoundTag entities = WritableChunks.entities(5023, 0, 0);
		// villager y = -30 -> section -2; make the zombie y = -0.5 -> section -1 (floor), not 0
		entities.getList("Entities").getCompound(0).put("Pos", WritableChunks.pos(1, -0.5, 1));
		ChunkEdits.deleteEntities(parts(WritableChunks.region(5023, 0, 0), entities, null),
				List.of(new SectionRange(-2, -1)));
		ListTag list = entities.getList("Entities");
		assertEquals(2, list.size());
		assertEquals("minecraft:item_frame", list.getCompound(0).getString("id"));
		assertEquals("minecraft:pig", list.getCompound(1).getString("id"));
	}

	@Test
	void deleteEntitiesInLevelLayout() {
		CompoundTag region = WritableChunks.region(2834, 0, 0);
		ListTag list = new ListTag();
		CompoundTag zombie = new CompoundTag();
		zombie.putString("id", "minecraft:zombie");
		list.add(zombie);
		region.getCompound("Level").put("Entities", list);
		ChunkEdits.deleteEntities(parts(region), null);
		assertEquals(0, region.getCompound("Level").getList("Entities").size());
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 3300, 3465, 5023})
	void deleteSectionsEmptiesBlocksAndResetsTheStatus(int version) {
		ChunkFormat f = ChunkFormat.of(version);
		CompoundTag region = WritableChunks.region(version, 0, 0);
		CompoundTag entities = WritableChunks.entities(version, 0, 0);
		ChunkParts chunk = parts(region, entities, null);
		assertTrue(ChunkEdits.deleteSections(chunk, List.of(new SectionRange(-4, -3))));
		assertEquals(f.statusText("features"), body(region).getString("Status"));
		for (int y : new int[] {-4, -3}) {
			CompoundTag states = section(region, y).getCompound("block_states");
			assertEquals(1, states.getList("palette").size());
			assertEquals("minecraft:air", f.blockId(states.getList("palette").get(0)));
			assertNull(states.get("data"));
			assertNull(section(region, y).get("BlockLight"));
		}
		assertNotNull(section(region, -4).get("SkyLight"), "sky light stays");
		assertNotNull(section(region, -4).getCompound("biomes").get("data"), "biomes stay");
		assertEquals("minecraft:chest", blocks(region, 0)[WritableChunks.blockIndex(1, 2, 3)]);
	}

	@Test
	void deleteSectionsOnlyProcessesFinishedChunks() {
		for (String status : new String[] {"minecraft:features", "minecraft:biomes", "empty", "my:custom"}) {
			CompoundTag region = WritableChunks.region(5023, 0, 0);
			body(region).putString("Status", status);
			CompoundTag before = region.copy();
			assertFalse(ChunkEdits.deleteSections(parts(region), List.of(SectionRange.ALL)), status);
			assertEquals(before, region, status);
		}
		for (String status : new String[] {"minecraft:full", "full", "minecraft:light", "minecraft:spawn",
				"minecraft:initialize_light"}) {
			CompoundTag region = WritableChunks.region(5023, 0, 0);
			body(region).putString("Status", status);
			assertTrue(ChunkEdits.deleteSections(parts(region), List.of(SectionRange.ALL)), status);
		}
		CompoundTag noStatus = WritableChunks.region(5023, 0, 0);
		noStatus.remove("Status");
		assertFalse(ChunkEdits.deleteSections(parts(noStatus), List.of(SectionRange.ALL)));
	}

	@Test
	void fixStatusPromotesEmptyChunksWithSections() {
		for (int version : new int[] {2834, 2860, 5023}) {
			ChunkFormat f = ChunkFormat.of(version);
			CompoundTag region = WritableChunks.region(version, 0, 0);
			body(region).putString("Status", f.statusText("empty"));
			ChunkEdits.fixStatus(parts(region));
			assertEquals(f.statusText("full"), body(region).getString("Status"));

			CompoundTag noSections = WritableChunks.region(version, 0, 0);
			body(noSections).putString("Status", f.statusText("empty"));
			body(noSections).put(f.sectionsKey(), new ListTag());
			ChunkEdits.fixStatus(parts(noSections));
			assertEquals(f.statusText("empty"), body(noSections).getString("Status"));

			CompoundTag missing = WritableChunks.region(version, 0, 0);
			body(missing).remove("Status");
			ChunkEdits.fixStatus(parts(missing));
			assertNull(body(missing).get("Status"), "a missing status no longer fails");
		}
	}

	@Test
	void fixHeightmapsRestoresThem() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		CompoundTag expected = region.getCompound("Heightmaps").copy();
		region.put("Heightmaps", new CompoundTag());
		ChunkEdits.fixHeightmaps(parts(region));
		assertEquals(expected, region.getCompound("Heightmaps"));
	}

	// ---- structures, retrogen, blending, light ----

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 5023})
	void deleteStructureReferencesRemovesAllSpellings(int version) {
		ChunkFormat f = ChunkFormat.of(version);
		CompoundTag region = WritableChunks.region(version, 0, 0);
		CompoundTag structures = body(region).getCompound(f.structuresKey());
		structures.getCompound("References").putLongArray("Village", new long[] {1});
		structures.getCompound(f.structureStartsKey()).put("Village", new CompoundTag());
		ChunkEdits.deleteStructureReferences(parts(region), List.of("minecraft:village"));
		assertNull(structures.getCompound("References").get("minecraft:village"));
		assertNull(structures.getCompound("References").get("Village"));
		assertNotNull(structures.getCompound("References").get("minecraft:mineshaft"));
		assertEquals(0, structures.getCompound(f.structureStartsKey()).size());

		ChunkEdits.deleteStructureReferences(parts(region), List.of("mineshaft"));
		assertEquals(0, structures.getCompound("References").size());
		assertEquals("village", ChunkEdits.canonicalStructure("minecraft:Village"));
	}

	@Test
	void preventRetrogenRemovesRetrogenData() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		region.put("below_zero_retrogen", new CompoundTag());
		body(region).putString("Status", "minecraft:carvers");
		ChunkEdits.preventRetrogen(parts(region));
		assertNull(region.get("below_zero_retrogen"));
		assertEquals("minecraft:full", region.getString("Status"));
	}

	@Test
	void forceBlendFollowsTheVersionWindows() {
		// 2834 to 2843: no such mechanism
		CompoundTag level = WritableChunks.region(2834, 0, 0);
		CompoundTag levelBefore = level.copy();
		ChunkEdits.forceBlend(parts(level));
		assertEquals(levelBefore, level);

		for (int version : new int[] {2844, 2860, 4316, 4324, 5023}) {
			CompoundTag region = WritableChunks.region(version, 0, 0);
			ChunkEdits.forceBlend(parts(region));
			CompoundTag blending = region.getCompound("blending_data");
			assertNotNull(blending, "" + version);
			assertEquals(-4, blending.getInt("min_section", 99));
			assertEquals(20, blending.getInt("max_section", 99));
			assertNull(region.get("Heightmaps"));
			assertNull(region.get("isLightOn"));
		}
		for (int version : new int[] {4317, 4320, 4323}) {
			CompoundTag region = WritableChunks.region(version, 0, 0);
			ChunkEdits.forceBlend(parts(region));
			assertEquals(4189, region.getInt("DataVersion", 0), "" + version);
			assertNull(region.get("blending_data"));
			assertNotNull(region.get("Heightmaps"));
		}
	}

	@Test
	void forceBlendWidensTheSectionRange() {
		CompoundTag region = WritableChunks.region(5023, 0, 0);
		CompoundTag extra = region.getList("sections").getCompound(0).copy();
		extra.putByte("Y", (byte) 24);
		region.getList("sections").add(extra);
		ChunkEdits.forceBlend(parts(region));
		assertEquals(24, region.getCompound("blending_data").getInt("max_section", 0));
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 5023})
	void removeLightingInfo(int version) {
		CompoundTag region = WritableChunks.region(version, 0, 0);
		ChunkEdits.removeLightingInfo(parts(region));
		assertEquals(new ByteTag((byte) 0), body(region).get("isLightOn"));
		assertNull(section(region, -4).get("BlockLight"));
		assertNull(section(region, -4).get("SkyLight"));
	}

	@Test
	void fixStructureReferencesPointsFarReferencesBackToTheChunk() {
		CompoundTag region = WritableChunks.region(5023, 3, -5);
		CompoundTag references = region.getCompound("structures").getCompound("References");
		references.putLongArray("minecraft:far", new long[] {WritableChunks.pack(3 + 9, -5), WritableChunks.pack(3 + 8,
				-5 - 8)});
		ChunkEdits.fixStructureReferences(parts(region));
		long[] far = references.getLongArray("minecraft:far");
		assertEquals(WritableChunks.pack(3, -5), far[0]);
		assertEquals(WritableChunks.pack(3 + 8, -5 - 8), far[1], "exactly 8 away is fine");
		assertArrayEquals(new long[] {WritableChunks.pack(4, -7)}, references.getLongArray("minecraft:mineshaft"));
	}

	// ---- versions ----

	@Test
	void editsRefuseUnsupportedVersions() {
		for (int version : new int[] {2833, 100, 5024}) {
			CompoundTag region = new CompoundTag();
			region.putInt("DataVersion", version);
			region.putString("Status", "full");
			region.putInt("xPos", 0);
			ChunkParts chunk = parts(region);
			assertThrows(UnsupportedVersionException.class, chunk::format, "" + version);
			assertThrows(UnsupportedVersionException.class, () -> ChunkEdits.setStatus(chunk, "full", false, true));
			assertThrows(UnsupportedVersionException.class, () -> ChunkEdits.fixHeightmaps(chunk));
			assertThrows(UnsupportedVersionException.class, () -> ChunkEdits.preventRetrogen(chunk));
		}
	}

	@Test
	void formatLookup() {
		assertTrue(ChunkFormat.isWritable(2834));
		assertTrue(ChunkFormat.isWritable(5023));
		assertFalse(ChunkFormat.isWritable(2833));
		assertFalse(ChunkFormat.isWritable(5024));
		assertTrue(ChunkFormat.of(2843).levelWrapped());
		assertFalse(ChunkFormat.of(2844).levelWrapped());
		assertFalse(ChunkFormat.of(3206).statusNamespaced());
		assertTrue(ChunkFormat.of(3207).statusNamespaced());
		assertFalse(ChunkFormat.of(5008).compactPalettes());
		assertTrue(ChunkFormat.of(5009).compactPalettes());
		assertEquals("full", ChunkFormat.bareStatus("minecraft:full"));
		assertEquals("full", ChunkFormat.bareStatus("full"));
		assertEquals(new StringTag("minecraft:stone"), WritableChunks.entry(ChunkFormat.of(5023), "minecraft:stone"));
	}
}
