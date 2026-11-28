package de.mcaseserver.core.chunk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ChunkMergerTest {
	private static final ChunkRelocator KEEP = ChunkRelocator.keepingUuids();

	/** Makes every section of a chunk uniformly the given block. */
	private static void fill(CompoundTag root, String block) {
		ChunkFormat f = ChunkFormat.of(root.getInt("DataVersion", 0));
		CompoundTag body = f.body(root);
		for (Tag tag : body.getList(f.sectionsKey()).elements()) {
			CompoundTag section = (CompoundTag) tag;
			section.put("block_states", WritableChunks.blockStates(f, List.of(BlockState.plain(block)), new int[4096]));
		}
		body.put(f.blockEntitiesKey(), new ListTag());
		body.put(f.blockTicksKey(), new ListTag());
	}

	private static List<Integer> sectionYs(CompoundTag root) {
		ChunkFormat f = ChunkFormat.of(root.getInt("DataVersion", 0));
		List<Integer> ys = new ArrayList<>();
		for (Tag tag : f.body(root).getList(f.sectionsKey()).elements()) {
			ys.add(((CompoundTag) tag).getInt("Y", 99));
		}
		return ys;
	}

	private static CompoundTag section(CompoundTag root, int y) {
		ChunkFormat f = ChunkFormat.of(root.getInt("DataVersion", 0));
		for (Tag tag : f.body(root).getList(f.sectionsKey()).elements()) {
			if (((CompoundTag) tag).getInt("Y", 99) == y) {
				return (CompoundTag) tag;
			}
		}
		return null;
	}

	private static String uniformBlock(CompoundTag root, int y) {
		ChunkFormat f = ChunkFormat.of(root.getInt("DataVersion", 0));
		CompoundTag states = section(root, y).getCompound("block_states");
		assertEquals(1, states.getList("palette").size(), "section " + y + " is uniform");
		return f.blockId(states.getList("palette").get(0));
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 5023})
	void takesOnlyTheSectionsInTheRanges(int version) {
		CompoundTag destination = WritableChunks.region(version, 0, 0);
		fill(destination, "minecraft:gold_block");
		CompoundTag source = WritableChunks.region(version, 0, 0);
		ChunkMerger.mergeRegionChunk(source, destination, List.of(new SectionRange(-3, -3), new SectionRange(1, 2)), 0);

		List<Integer> ys = sectionYs(destination);
		assertEquals(24, ys.size());
		assertEquals(ys.stream().sorted().toList(), ys, "sorted by Y");
		assertEquals(24, ys.stream().distinct().count(), "no duplicates, although two ranges were given");
		assertEquals("minecraft:stone", uniformBlock(destination, -3));
		assertEquals("minecraft:air", uniformBlock(destination, 1));
		assertEquals("minecraft:air", uniformBlock(destination, 2));
		for (int y : new int[] {-4, -2, -1, 0, 3, 19}) {
			assertEquals("minecraft:gold_block", uniformBlock(destination, y), "section " + y);
		}
	}

	@Test
	void rangesAreInSourceCoordinatesWithAVerticalOffset() {
		CompoundTag destination = WritableChunks.region(5023, 0, 0);
		fill(destination, "minecraft:gold_block");
		CompoundTag source = WritableChunks.region(5023, 0, 0);
		assertTrue(KEEP.relocateRegionChunk(source, 0, 0, 2));
		// source sections -4 and -3 now sit at -2 and -1
		ChunkMerger.mergeRegionChunk(source, destination, List.of(new SectionRange(-4, -3)), 2);

		assertEquals(3, section(destination, -2).getCompound("block_states").getList("palette").size(),
				"the former source section -4");
		assertEquals("minecraft:stone", uniformBlock(destination, -1));
		for (int y : new int[] {-4, -3, 0, 5}) {
			assertEquals("minecraft:gold_block", uniformBlock(destination, y), "section " + y);
		}
		assertEquals(24, sectionYs(destination).size());
	}

	@Test
	void removesDestinationSectionsThatTheSourceDoesNotProvide() {
		CompoundTag destination = WritableChunks.region(5023, 0, 0);
		CompoundTag source = WritableChunks.region(5023, 0, 0);
		// the source has no section 2
		ListTag sections = source.getList("sections");
		for (int i = 0; i < sections.size(); i++) {
			if (sections.getCompound(i).getInt("Y", 99) == 2) {
				sections.remove(i);
				break;
			}
		}
		ChunkMerger.mergeRegionChunk(source, destination, List.of(new SectionRange(1, 3)), 0);
		assertEquals(23, sectionYs(destination).size());
		assertFalse(sectionYs(destination).contains(2));
	}

	@Test
	void mergesBlockEntitiesAndTicksBySection() {
		CompoundTag destination = WritableChunks.region(5023, 0, 0);
		CompoundTag source = WritableChunks.region(5023, 0, 0);
		// destination: chest in section 0 (y = 2), source: a second chest in section 5 (y = 82)
		CompoundTag farChest = new CompoundTag();
		farChest.putString("id", "minecraft:chest");
		farChest.putInt("x", 1);
		farChest.putInt("y", 82);
		farChest.putInt("z", 1);
		source.getList("block_entities").add(farChest);
		source.getList("block_ticks").getCompound(0).putInt("y", 84);

		ChunkMerger.mergeRegionChunk(source, destination, List.of(new SectionRange(5, 5)), 0);
		ListTag tiles = destination.getList("block_entities");
		assertEquals(2, tiles.size());
		assertEquals(2, tiles.getCompound(0).getInt("y", 0), "the chest outside the range stays");
		assertEquals(82, tiles.getCompound(1).getInt("y", 0), "the chest in the range is taken over");
		assertEquals(2, destination.getList("block_ticks").size(), "the destination tick at y = -60 stays");
		assertEquals(-60, destination.getList("block_ticks").getCompound(0).getInt("y", 0));
		assertEquals(84, destination.getList("block_ticks").getCompound(1).getInt("y", 0));
	}

	@Test
	void replacesTheTilesInTheZoneEvenIfTheSourceHasNone() {
		CompoundTag destination = WritableChunks.region(5023, 0, 0);
		CompoundTag source = WritableChunks.region(5023, 0, 0);
		source.put("block_entities", new ListTag());
		ChunkMerger.mergeRegionChunk(source, destination, List.of(new SectionRange(0, 0)), 0);
		assertEquals(0, destination.getList("block_entities").size());
	}

	@Test
	void mergesSectionIndexedLists() {
		CompoundTag destination = WritableChunks.region(5023, 0, 0);
		CompoundTag source = WritableChunks.region(5023, 0, 0);
		ListTag sourceLists = source.getList("PostProcessing");
		((ListTag) sourceLists.get(2)).add(new Tag.ShortTag((short) 7));
		ListTag destLists = destination.getList("PostProcessing");
		assertEquals(1, ((ListTag) destLists.get(8)).size());

		// section 4 is list index 8, section -2 is list index 2
		ChunkMerger.mergeRegionChunk(source, destination, List.of(new SectionRange(-2, -2), new SectionRange(4, 4)),
				0);
		assertEquals(1, ((ListTag) destination.getList("PostProcessing").get(2)).size());
		assertEquals(1, ((ListTag) destination.getList("PostProcessing").get(8)).size());

		// With an offset of 1 the zone is the source range + 1: source section 4 (list index 8, which holds a value)
		// arrives as section 5 (list index 9) and replaces destination section 5.
		CompoundTag destination2 = WritableChunks.region(5023, 0, 0);
		((ListTag) destination2.getList("PostProcessing").get(8)).clear();
		CompoundTag source2 = WritableChunks.region(5023, 0, 0);
		assertTrue(KEEP.relocateRegionChunk(source2, 0, 0, 1));
		ChunkMerger.mergeRegionChunk(source2, destination2, List.of(new SectionRange(4, 4)), 1);
		assertEquals(0, ((ListTag) destination2.getList("PostProcessing").get(8)).size());
		assertEquals(1, ((ListTag) destination2.getList("PostProcessing").get(9)).size());
	}

	@Test
	void mergesStructureChildrenByBoundingBox() {
		CompoundTag destination = WritableChunks.region(5023, 0, 0);
		CompoundTag source = WritableChunks.region(5023, 0, 0);
		// children: low = section -3 (y -40 .. -35), high = section 0 (y 0 .. 8)
		ChunkMerger.mergeRegionChunk(source, destination, List.of(new SectionRange(0, 0)), 0);
		ListTag children = destination.getCompound("structures").getCompound("starts").getCompound("minecraft:village")
				.getList("Children");
		assertEquals(2, children.size(), "the high child is replaced by the source's one, the low child stays");
		assertEquals(-40, children.getCompound(0).getIntArray("BB")[1]);
		assertEquals(0, children.getCompound(1).getIntArray("BB")[1]);

		// a zone that covers the start completely invalidates it in the destination, then the source brings it back
		CompoundTag dest2 = WritableChunks.region(5023, 0, 0);
		CompoundTag emptySource = WritableChunks.region(5023, 0, 0);
		emptySource.getCompound("structures").put("starts", new CompoundTag());
		ChunkMerger.mergeRegionChunk(emptySource, dest2, List.of(new SectionRange(-4, 0)), 0);
		CompoundTag start = dest2.getCompound("structures").getCompound("starts").getCompound("minecraft:village");
		assertEquals("INVALID", start.getString("id"));
	}

	@Test
	void startsAreCreatedFromTheSource() {
		CompoundTag destination = WritableChunks.region(5023, 0, 0);
		destination.getCompound("structures").put("starts", new CompoundTag());
		CompoundTag source = WritableChunks.region(5023, 0, 0);
		ChunkMerger.mergeRegionChunk(source, destination, List.of(new SectionRange(0, 0)), 0);
		CompoundTag village = destination.getCompound("structures").getCompound("starts")
				.getCompound("minecraft:village");
		assertNotNull(village);
		assertEquals(1, village.getList("Children").size(), "only the child in the range");
		assertEquals("minecraft:village", village.getString("id"));
	}

	@Test
	void refusesDifferentDataVersionsAndUnsupportedOnes() {
		CompoundTag a = WritableChunks.region(5023, 0, 0);
		CompoundTag b = WritableChunks.region(4189, 0, 0);
		assertThrows(ChunkFormatException.class, () -> ChunkMerger.mergeRegionChunk(a, b, List.of(SectionRange.ALL), 0));
		CompoundTag old = new CompoundTag();
		old.putInt("DataVersion", 2000);
		assertThrows(UnsupportedVersionException.class,
				() -> ChunkMerger.mergeRegionChunk(old, old.copy(), List.of(SectionRange.ALL), 0));
	}

	@Test
	void mergesEntitiesBySectionOfTheirPosition() {
		CompoundTag destination = WritableChunks.entities(5023, 0, 0);
		CompoundTag source = WritableChunks.entities(5023, 0, 0);
		// zombie y = 70 -> section 4, villager y = -30 -> section -2, frame y = 64.5 -> section 4, pig y = 5 -> 0
		ChunkMerger.mergeEntitiesChunk(source, destination, List.of(new SectionRange(-2, -2)), 0);
		ListTag entities = destination.getList("Entities");
		assertEquals(4, entities.size());
		assertEquals("minecraft:zombie", entities.getCompound(0).getString("id"));
		assertEquals("minecraft:villager", entities.getCompound(3).getString("id"), "taken from the source, last");

		CompoundTag destination2 = WritableChunks.entities(5023, 0, 0);
		ChunkMerger.mergeEntitiesChunk(WritableChunks.entities(5023, 0, 0), destination2,
				List.of(new SectionRange(100, 100)), 0);
		assertEquals(4, destination2.getList("Entities").size(), "nothing in the zone, nothing taken");
	}

	@Test
	void entitiesWithoutPositionAreKeptInTheDestinationAndIgnoredInTheSource() {
		CompoundTag destination = WritableChunks.entities(5023, 0, 0);
		CompoundTag nameless = new CompoundTag();
		nameless.putString("id", "minecraft:marker");
		destination.getList("Entities").add(nameless);
		CompoundTag source = WritableChunks.entities(5023, 0, 0);
		CompoundTag sourceNameless = new CompoundTag();
		sourceNameless.putString("id", "minecraft:marker2");
		source.getList("Entities").add(sourceNameless);
		ChunkMerger.mergeEntitiesChunk(source, destination, List.of(SectionRange.ALL), 0);
		ListTag entities = destination.getList("Entities");
		assertEquals(5, entities.size());
		assertEquals("minecraft:marker", entities.getCompound(0).getString("id"));
	}

	@Test
	void verticalOffsetAppliesToEntities() {
		CompoundTag destination = WritableChunks.entities(5023, 0, 0);
		CompoundTag source = WritableChunks.entities(5023, 0, 0);
		assertTrue(KEEP.relocateEntitiesChunk(source, 0, 0, 3));
		// The source zombie and item frame (section 4, y 70 and 64.5) are now in section 7. Range 4 with offset 3
		// takes them and replaces the destination's section 7, which holds nothing.
		ChunkMerger.mergeEntitiesChunk(source, destination, List.of(new SectionRange(4, 4)), 3);
		ListTag entities = destination.getList("Entities");
		assertEquals(6, entities.size());
		List<Double> zombieHeights = new ArrayList<>();
		for (Tag tag : entities.elements()) {
			CompoundTag entity = (CompoundTag) tag;
			if ("minecraft:zombie".equals(entity.getString("id"))) {
				zombieHeights.add(((DoubleTag) entity.getList("Pos").get(1)).value());
			}
		}
		assertEquals(List.of(70.0, 70.0 + 48), zombieHeights);
	}

	@Test
	void mergesPoiSections() {
		CompoundTag destination = WritableChunks.poi(5023, 0, 0);
		CompoundTag source = WritableChunks.poi(5023, 0, 0);
		source.getCompound("Sections").getCompound("0").getList("Records").getCompound(0).putString("type",
				"minecraft:bed");
		ChunkMerger.mergePoiChunk(source, destination, List.of(new SectionRange(0, 0)), 0);
		CompoundTag sections = destination.getCompound("Sections");
		assertEquals(3, sections.size());
		assertEquals("minecraft:bed", sections.getCompound("0").getList("Records").getCompound(0).getString("type"));
		assertEquals("minecraft:home", sections.getCompound("-4").getList("Records").getCompound(0).getString("type"));

		// a zone without a source section clears the destination section
		CompoundTag emptySource = WritableChunks.poi(5023, 0, 0);
		emptySource.getCompound("Sections").remove("18");
		CompoundTag dest2 = WritableChunks.poi(5023, 0, 0);
		ChunkMerger.mergePoiChunk(emptySource, dest2, List.of(new SectionRange(18, 18)), 0);
		assertFalse(dest2.getCompound("Sections").containsKey("18"));
		assertArrayEquals(new String[] {"-4", "0"}, dest2.getCompound("Sections").keySet().toArray(new String[0]));
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 3465, 5023})
	void emptyChunks(int version) {
		ChunkFormat f = ChunkFormat.of(version);
		CompoundTag region = ChunkMerger.newEmptyRegionChunk(5, -6, version, -4);
		CompoundTag body = f.body(region);
		assertEquals(version, region.getInt("DataVersion", 0));
		assertEquals(5, body.getInt("xPos", 0));
		assertEquals(-6, body.getInt("zPos", 0));
		assertEquals(f.statusText("full"), body.getString("Status"));
		assertEquals(!f.levelWrapped(), body.getNumber("yPos") != null);
		assertArrayEquals(new int[] {5, -6}, ChunkMerger.newEmptyEntitiesChunk(5, -6, version).getIntArray("Position"));
		assertEquals(0, ChunkMerger.newEmptyPoiChunk(version).getCompound("Sections").size());
		assertThrows(UnsupportedVersionException.class, () -> ChunkMerger.newEmptyRegionChunk(0, 0, 100, 0));
	}

	@Test
	void mergeIntoAnEmptyChunkGivesTheSourceSections() {
		CompoundTag destination = ChunkMerger.newEmptyRegionChunk(0, 0, 5023, -4);
		CompoundTag source = WritableChunks.region(5023, 0, 0);
		ChunkMerger.mergeRegionChunk(source, destination, List.of(new SectionRange(0, 0)), 0);
		assertEquals(List.of(0), sectionYs(destination));
		assertEquals(-4, destination.getInt("yPos", 0));
	}
}
