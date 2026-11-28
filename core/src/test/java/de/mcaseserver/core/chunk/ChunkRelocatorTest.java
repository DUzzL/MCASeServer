package de.mcaseserver.core.chunk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import de.mcaseserver.core.nbt.Tag.IntTag;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class ChunkRelocatorTest {
	private static final ChunkRelocator KEEP = ChunkRelocator.keepingUuids();

	// ---- region chunk ----

	@ParameterizedTest
	@ValueSource(ints = {2834, 2844, 2860, 3120, 3465, 3837, 4189, 5009, 5023})
	void regionChunkRoundTripRestoresTheOriginal(int version) {
		CompoundTag original = WritableChunks.region(version, 3, -5);
		CompoundTag moved = original.copy();
		assertTrue(KEEP.relocateRegionChunk(moved, 7, -3, 0));
		assertNotEquals(original, moved);
		assertTrue(KEEP.relocateRegionChunk(moved, -7, 3, 0));
		assertEquals(original, moved);
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 5023})
	void entitiesAndPoiChunksRoundTrip(int version) {
		CompoundTag entities = WritableChunks.entities(version, 3, -5);
		CompoundTag movedEntities = entities.copy();
		assertTrue(KEEP.relocateEntitiesChunk(movedEntities, -20, 40, 0));
		assertNotEquals(entities, movedEntities);
		assertTrue(KEEP.relocateEntitiesChunk(movedEntities, 20, -40, 0));
		assertEquals(entities, movedEntities);

		CompoundTag poi = WritableChunks.poi(version, 3, -5);
		CompoundTag movedPoi = poi.copy();
		assertTrue(KEEP.relocatePoiChunk(movedPoi, 1, 2, 0));
		assertNotEquals(poi, movedPoi);
		assertTrue(KEEP.relocatePoiChunk(movedPoi, -1, -2, 0));
		assertEquals(poi, movedPoi);
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 5023})
	void regionChunkFieldsMove(int version) {
		ChunkFormat f = ChunkFormat.of(version);
		CompoundTag root = WritableChunks.region(version, 3, -5);
		assertTrue(KEEP.relocateRegionChunk(root, 7, -3, 0));
		CompoundTag body = f.body(root);
		assertEquals(10, body.getInt("xPos", 0));
		assertEquals(-8, body.getInt("zPos", 0));
		if (!f.levelWrapped()) {
			assertEquals(-4, body.getInt("yPos", 0), "yPos is the dimension minimum and does not move");
		}

		CompoundTag chest = body.getList(f.blockEntitiesKey()).getCompound(0);
		assertEquals(10 * 16 + WritableChunks.CHEST_X, chest.getInt("x", 0));
		assertEquals(WritableChunks.CHEST_Y, chest.getInt("y", 0));
		assertEquals(-8 * 16 + WritableChunks.CHEST_Z, chest.getInt("z", 0));

		CompoundTag tick = body.getList(f.blockTicksKey()).getCompound(0);
		assertEquals(10 * 16 + 5, tick.getInt("x", 0));
		assertEquals(-8 * 16 + 6, tick.getInt("z", 0));

		CompoundTag structures = body.getCompound(f.structuresKey());
		long[] mineshaft = structures.getCompound("References").getLongArray("minecraft:mineshaft");
		assertEquals(WritableChunks.pack(4 + 7, -7 - 3), mineshaft[0]);
		CompoundTag village = structures.getCompound(f.structureStartsKey()).getCompound("minecraft:village");
		assertEquals(10, village.getInt("ChunkX", 0));
		assertEquals(-8, village.getInt("ChunkZ", 0));
		assertArrayEquals(new int[] {160, -40, -128, 175, 10, -113}, village.getIntArray("BB"));
		CompoundTag child = village.getList("Children").getCompound(0);
		assertEquals(10 * 16 + 2, child.getInt("PosX", 0));
		assertEquals(-8 * 16 + 2, child.getInt("PosZ", 0));
		assertEquals(10 * 16 + 3, child.getList("junctions").getCompound(0).getInt("source_x", 0));
		assertEquals(10, village.getList("Processed").getCompound(0).getInt("X", 0));
		assertEquals(-8, village.getList("Processed").getCompound(0).getInt("Z", 0));
	}

	@Test
	void invalidStartsAreSkipped() {
		ChunkFormat f = ChunkFormat.of(5023);
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		CompoundTag starts = root.getCompound("structures").getCompound("starts");
		CompoundTag invalid = new CompoundTag();
		invalid.putString("id", "INVALID");
		invalid.putInt("ChunkX", 99);
		starts.put("minecraft:invalid", invalid);
		assertTrue(KEEP.relocateRegionChunk(root, 1, 1, 0));
		assertEquals(99, starts.getCompound("minecraft:invalid").getInt("ChunkX", 0));
		assertEquals(5023, f.dataVersion());
	}

	@Test
	void verticalOffsetShiftsSectionsAndDropsThoseOutsideTheRange() {
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		assertTrue(KEEP.relocateRegionChunk(root, 0, 0, 2));
		List<Integer> ys = new ArrayList<>();
		for (Tag tag : root.getList("sections").elements()) {
			ys.add(((CompoundTag) tag).getInt("Y", 99));
		}
		// -4..19 shifted by 2 and clipped to the chunk range -4..19: the two highest sections are dropped
		assertEquals(-2, ys.getFirst());
		assertEquals(19, ys.getLast());
		assertEquals(22, ys.size());
		assertEquals(-4, root.getInt("yPos", 0));
		CompoundTag first = root.getList("sections").getCompound(0);
		CompoundTag second = root.getList("sections").getCompound(1);
		assertEquals(3, first.getCompound("block_states").getList("palette").size(), "former section -4");
		assertEquals(1, second.getCompound("block_states").getList("palette").size(), "former section -3");
	}

	@Test
	void verticalOffsetShiftsPostProcessingAndPoi() {
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		assertTrue(KEEP.relocateRegionChunk(root, 0, 0, 3));
		ListTag post = root.getList("PostProcessing");
		assertEquals(24, post.size());
		assertEquals(0, ((ListTag) post.get(8)).size());
		assertEquals(1, ((ListTag) post.get(11)).size());

		CompoundTag poi = WritableChunks.poi(5023, 0, 0);
		assertTrue(KEEP.relocatePoiChunk(poi, 0, 0, 3));
		CompoundTag sections = poi.getCompound("Sections");
		assertEquals(List.of("-1", "3", "21"), new ArrayList<>(sections.keySet()));
		int[] pos = sections.getCompound("-1").getList("Records").getCompound(0).getIntArray("pos");
		assertEquals(-4 * 16 + 3 + 48, pos[1]);
	}

	@Test
	void poiKeepsNegativeSectionsAndDropsOnlyOutOfWindow() {
		CompoundTag poi = WritableChunks.poi(5023, 0, 0);
		assertTrue(KEEP.relocatePoiChunk(poi, 0, 0, 0));
		assertEquals(3, poi.getCompound("Sections").size(), "all sections kept without vertical offset");
		assertTrue(KEEP.relocatePoiChunk(poi, 0, 0, -24));
		// -4 -> -28, 0 -> -24, 18 -> -6: all inside the storable window
		assertEquals(3, poi.getCompound("Sections").size());
	}

	@Test
	void levelLayoutShiftsTheLegacyLists() {
		CompoundTag root = WritableChunks.region(2834, 0, 0);
		assertTrue(KEEP.relocateRegionChunk(root, 0, 0, 1));
		CompoundTag level = root.getCompound("Level");
		for (String key : List.of("Lights", "ToBeTicked", "LiquidsToBeTicked", "PostProcessing")) {
			assertEquals(1, ((ListTag) level.getList(key).get(9)).size(), key);
			assertEquals(0, ((ListTag) level.getList(key).get(8)).size(), key);
		}
	}

	@Test
	void noVerticalOffsetLeavesSectionsUntouched() {
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		ListTag before = root.getList("sections").copy();
		assertTrue(KEEP.relocateRegionChunk(root, 4, 4, 0));
		assertEquals(before, root.getList("sections"));
	}

	@Test
	void protoChunkEntitiesMoveToo() {
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		ListTag proto = new ListTag();
		CompoundTag zombie = new CompoundTag();
		zombie.putString("id", "minecraft:zombie");
		zombie.put("Pos", WritableChunks.pos(1.5, 2.5, 3.5));
		proto.add(zombie);
		root.put("entities", proto);
		assertTrue(KEEP.relocateRegionChunk(root, 1, 0, 1));
		ListTag pos = root.getList("entities").getCompound(0).getList("Pos");
		assertEquals(17.5, ((DoubleTag) pos.get(0)).value());
		assertEquals(18.5, ((DoubleTag) pos.get(1)).value());
	}

	// ---- failure modes ----

	@Test
	void refusesUnsupportedVersions() {
		for (int version : new int[] {2833, 2000, 100, 5024, 6000}) {
			CompoundTag root = new CompoundTag();
			root.putInt("DataVersion", version);
			root.putInt("xPos", 0);
			root.putInt("zPos", 0);
			assertThrows(UnsupportedVersionException.class, () -> KEEP.relocateRegionChunk(root, 1, 1, 0), "" + version);
			assertThrows(UnsupportedVersionException.class, () -> KEEP.relocateEntitiesChunk(root, 1, 1, 0));
			assertThrows(UnsupportedVersionException.class, () -> KEEP.relocatePoiChunk(root, 1, 1, 0));
		}
		assertThrows(UnsupportedVersionException.class, () -> KEEP.relocateRegionChunk(new CompoundTag(), 1, 1, 0));
	}

	@Test
	void reportsChunksWithoutPositions() {
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		root.remove("xPos");
		assertFalse(KEEP.relocateRegionChunk(root, 1, 1, 0));
		CompoundTag level = WritableChunks.region(2834, 0, 0);
		level.remove("Level");
		assertFalse(KEEP.relocateRegionChunk(level, 1, 1, 0));
		CompoundTag entities = WritableChunks.entities(5023, 0, 0);
		entities.remove("Position");
		assertFalse(KEEP.relocateEntitiesChunk(entities, 1, 1, 0));
		CompoundTag poi = WritableChunks.poi(5023, 0, 0);
		poi.remove("Sections");
		assertFalse(KEEP.relocatePoiChunk(poi, 1, 1, 0));
	}

	@Test
	void overflowingOffsetsAreRejected() {
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		assertThrows(ArithmeticException.class, () -> KEEP.relocateRegionChunk(root, Integer.MAX_VALUE, 0, 0));
	}

	// ---- entities ----

	@Test
	void entitiesMoveWithTheirReferences() {
		CompoundTag root = WritableChunks.entities(5023, 3, -5);
		assertTrue(KEEP.relocateEntitiesChunk(root, 7, -3, 1));
		assertArrayEquals(new int[] {10, -8}, root.getIntArray("Position"));
		ListTag entities = root.getList("Entities");

		ListTag zombiePos = entities.getCompound(0).getList("Pos");
		assertEquals(10 * 16 + 4.5, ((DoubleTag) zombiePos.get(0)).value());
		assertEquals(86.0, ((DoubleTag) zombiePos.get(1)).value());
		assertEquals(-8 * 16 + 4.5, ((DoubleTag) zombiePos.get(2)).value());

		CompoundTag villager = entities.getCompound(1);
		int[] home = villager.getCompound("Brain").getCompound("memories").getCompound("minecraft:home")
				.getIntArray("pos");
		assertArrayEquals(new int[] {10 * 16 + 2, 80, -8 * 16 + 2}, home);

		CompoundTag frame = entities.getCompound(2);
		assertEquals(10 * 16 + 1, frame.getInt("TileX", 0));
		assertEquals(80, frame.getInt("TileY", 0));
		assertEquals(-8 * 16 + 1, frame.getInt("TileZ", 0));

		CompoundTag pig = entities.getCompound(3);
		assertEquals(10 * 16 + 3, pig.getCompound("Leash").getInt("X", 0));
		assertEquals(22, pig.getCompound("Leash").getInt("Y", 0));
		ListTag riderPos = pig.getList("Passengers").getCompound(0).getList("Pos");
		assertEquals(10 * 16 + 3.5, ((DoubleTag) riderPos.get(0)).value());
	}

	@Test
	void uuidsAreKeptOrRenewedFromTheGivenSource() {
		CompoundTag kept = WritableChunks.entities(5023, 0, 0);
		assertTrue(KEEP.relocateEntitiesChunk(kept, 1, 1, 0));
		assertArrayEquals(new int[] {1, 2, 3, 4}, kept.getList("Entities").getCompound(0).getIntArray("UUID"));

		CompoundTag renewed = WritableChunks.entities(5023, 0, 0);
		assertTrue(new ChunkRelocator(new Random(42)).relocateEntitiesChunk(renewed, 1, 1, 0));
		int[] zombie = renewed.getList("Entities").getCompound(0).getIntArray("UUID");
		assertFalse(java.util.Arrays.equals(new int[] {1, 2, 3, 4}, zombie));
		int[] rider = renewed.getList("Entities").getCompound(3).getList("Passengers").getCompound(0)
				.getIntArray("UUID");
		assertFalse(java.util.Arrays.equals(new int[] {13, 14, 15, 16}, rider), "passengers get new UUIDs too");

		CompoundTag again = WritableChunks.entities(5023, 0, 0);
		assertTrue(new ChunkRelocator(new Random(42)).relocateEntitiesChunk(again, 1, 1, 0));
		assertEquals(renewed, again, "the same seed gives the same UUIDs");
	}

	@ParameterizedTest
	@ValueSource(strings = {"minecraft:dolphin|TreasurePosX", "minecraft:phantom|AX", "minecraft:shulker|APX",
			"minecraft:turtle|HomePosX", "minecraft:turtle|TravelPosX", "minecraft:vex|BoundX",
			"minecraft:item_frame|TileX", "minecraft:glow_item_frame|TileX", "minecraft:painting|TileX",
			"minecraft:leash_knot|TileX"})
	void positionFieldsOfEntityTypes(String spec) {
		String id = spec.substring(0, spec.indexOf('|'));
		String key = spec.substring(spec.indexOf('|') + 1);
		String base = key.substring(0, key.length() - 1);
		CompoundTag entity = new CompoundTag();
		entity.putString("id", id);
		entity.putInt(base + "X", 5);
		entity.putInt(base + "Y", 6);
		entity.putInt(base + "Z", 7);
		CompoundTag root = entityChunk(entity);
		assertTrue(KEEP.relocateEntitiesChunk(root, 1, 2, 1));
		CompoundTag moved = root.getList("Entities").getCompound(0);
		assertEquals(21, moved.getInt(base + "X", 0));
		assertEquals(22, moved.getInt(base + "Y", 0));
		assertEquals(39, moved.getInt(base + "Z", 0));
	}

	@ParameterizedTest
	@ValueSource(strings = {"minecraft:wandering_trader|WanderTarget", "minecraft:shulker_bullet|Owner",
			"minecraft:shulker_bullet|Target", "minecraft:end_crystal|BeamTarget", "minecraft:pillager|PatrolTarget",
			"minecraft:ravager|PatrolTarget", "minecraft:evoker|PatrolTarget"})
	void nestedXyzOfEntityTypes(String spec) {
		String id = spec.substring(0, spec.indexOf('|'));
		String key = spec.substring(spec.indexOf('|') + 1);
		CompoundTag target = new CompoundTag();
		target.putInt("X", 5);
		target.putInt("Y", 6);
		target.putInt("Z", 7);
		CompoundTag entity = new CompoundTag();
		entity.putString("id", id);
		entity.put(key, target);
		CompoundTag root = entityChunk(entity);
		assertTrue(KEEP.relocateEntitiesChunk(root, 1, 2, 0));
		CompoundTag moved = root.getList("Entities").getCompound(0).getCompound(key);
		assertEquals(21, moved.getInt("X", 0));
		assertEquals(6, moved.getInt("Y", 0));
		assertEquals(39, moved.getInt("Z", 0));
	}

	@Test
	void arrayPositionsOfNewerEntities() {
		CompoundTag ghast = new CompoundTag();
		ghast.putString("id", "minecraft:happy_ghast");
		ghast.putIntArray("home_pos", new int[] {1, 2, 3});
		CompoundTag cushion = new CompoundTag();
		cushion.putString("id", "minecraft:cushion");
		cushion.putIntArray("block_pos", new int[] {1, 2, 3});
		CompoundTag sniffer = new CompoundTag();
		sniffer.putString("id", "minecraft:sniffer");
		CompoundTag brain = new CompoundTag();
		CompoundTag memories = new CompoundTag();
		CompoundTag explored = new CompoundTag();
		ListTag value = new ListTag();
		CompoundTag one = new CompoundTag();
		one.putIntArray("pos", new int[] {4, 5, 6});
		value.add(one);
		explored.put("value", value);
		memories.put("minecraft:sniffer_explored_positions", explored);
		brain.put("memories", memories);
		sniffer.put("Brain", brain);

		CompoundTag root = WritableChunks.entities(5023, 0, 0);
		ListTag list = new ListTag();
		list.add(ghast);
		list.add(cushion);
		list.add(sniffer);
		root.put("Entities", list);
		assertTrue(KEEP.relocateEntitiesChunk(root, 1, 1, 1));
		assertArrayEquals(new int[] {17, 18, 19}, list.getCompound(0).getIntArray("home_pos"));
		assertArrayEquals(new int[] {17, 18, 19}, list.getCompound(1).getIntArray("block_pos"));
		assertArrayEquals(new int[] {20, 21, 22}, one.getIntArray("pos"));
	}

	// ---- items ----

	private static CompoundTag compass(int version, int[] pos) {
		CompoundTag item = new CompoundTag();
		item.putString("id", "minecraft:compass");
		if (version >= 3821) {
			CompoundTag target = new CompoundTag();
			target.putIntArray("pos", pos);
			CompoundTag tracker = new CompoundTag();
			tracker.put("target", target);
			CompoundTag components = new CompoundTag();
			components.put("minecraft:lodestone_tracker", tracker);
			item.put("components", components);
		} else if (version >= 3819) {
			CompoundTag target = new CompoundTag();
			target.putIntArray("pos", pos);
			CompoundTag components = new CompoundTag();
			components.put("minecraft:lodestone_target", target);
			item.put("components", components);
		} else {
			CompoundTag lodestone = new CompoundTag();
			lodestone.putInt("X", pos[0]);
			lodestone.putInt("Y", pos[1]);
			lodestone.putInt("Z", pos[2]);
			CompoundTag tag = new CompoundTag();
			tag.put("LodestonePos", lodestone);
			item.put("tag", tag);
		}
		return item;
	}

	private static int[] lodestone(int version, CompoundTag item) {
		if (version >= 3821) {
			return item.getCompound("components").getCompound("minecraft:lodestone_tracker").getCompound("target")
					.getIntArray("pos");
		}
		if (version >= 3819) {
			return item.getCompound("components").getCompound("minecraft:lodestone_target").getIntArray("pos");
		}
		CompoundTag pos = item.getCompound("tag").getCompound("LodestonePos");
		return new int[] {pos.getInt("X", 0), pos.getInt("Y", 0), pos.getInt("Z", 0)};
	}

	@ParameterizedTest
	@ValueSource(ints = {2860, 3818, 3819, 3821, 4189, 5023})
	void compassLodestonePositionInDroppedItems(int version) {
		CompoundTag entity = new CompoundTag();
		entity.putString("id", "minecraft:item");
		entity.put("Item", compass(version, new int[] {1, 2, 3}));
		CompoundTag root = WritableChunks.entities(version, 0, 0);
		ListTag list = new ListTag();
		list.add(entity);
		root.put("Entities", list);
		assertTrue(KEEP.relocateEntitiesChunk(root, 1, 2, 1));
		assertArrayEquals(new int[] {17, 18, 35}, lodestone(version, list.getCompound(0).getCompound("Item")));
	}

	@Test
	void compassInsideContainerItemsAndMissingTarget() {
		// 3819 and later: items inside minecraft:container
		CompoundTag inner = new CompoundTag();
		CompoundTag slot = new CompoundTag();
		slot.putInt("slot", 0);
		slot.put("item", compass(4189, new int[] {1, 2, 3}));
		ListTag container = new ListTag();
		container.add(slot);
		CompoundTag components = new CompoundTag();
		components.put("minecraft:container", container);
		inner.putString("id", "minecraft:shulker_box");
		inner.put("components", components);
		CompoundTag entity = new CompoundTag();
		entity.putString("id", "minecraft:item");
		entity.put("Item", inner);

		// a compass with a tracker without target must not fail (the original throws a NullPointerException)
		CompoundTag bare = new CompoundTag();
		bare.putString("id", "minecraft:compass");
		CompoundTag bareComponents = new CompoundTag();
		bareComponents.put("minecraft:lodestone_tracker", new CompoundTag());
		bare.put("components", bareComponents);
		CompoundTag second = new CompoundTag();
		second.putString("id", "minecraft:item");
		second.put("Item", bare);

		CompoundTag root = WritableChunks.entities(4189, 0, 0);
		ListTag list = new ListTag();
		list.add(entity);
		list.add(second);
		root.put("Entities", list);
		assertTrue(KEEP.relocateEntitiesChunk(root, 1, 0, 0));
		assertArrayEquals(new int[] {17, 2, 3}, lodestone(4189, slot.getCompound("item")));

		// pre 1.20.5: BlockEntityTag.Items
		CompoundTag legacyInner = new CompoundTag();
		legacyInner.putString("id", "minecraft:chest");
		CompoundTag blockEntityTag = new CompoundTag();
		ListTag items = new ListTag();
		items.add(compass(2860, new int[] {1, 2, 3}));
		blockEntityTag.put("Items", items);
		CompoundTag tag = new CompoundTag();
		tag.put("BlockEntityTag", blockEntityTag);
		legacyInner.put("tag", tag);
		CompoundTag legacyEntity = new CompoundTag();
		legacyEntity.putString("id", "minecraft:item");
		legacyEntity.put("Item", legacyInner);
		CompoundTag legacyRoot = WritableChunks.entities(2860, 0, 0);
		ListTag legacyList = new ListTag();
		legacyList.add(legacyEntity);
		legacyRoot.put("Entities", legacyList);
		assertTrue(KEEP.relocateEntitiesChunk(legacyRoot, 0, 1, 0));
		assertArrayEquals(new int[] {1, 2, 19}, lodestone(2860, items.getCompound(0)));
	}

	// ---- block entities ----

	@Test
	void blockEntitySpecials() {
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		ListTag tiles = root.getList("block_entities");

		CompoundTag nest = new CompoundTag();
		nest.putString("id", "minecraft:bee_nest");
		nest.putInt("x", 1);
		nest.putInt("y", 2);
		nest.putInt("z", 3);
		CompoundTag flower = new CompoundTag();
		flower.putInt("X", 4);
		flower.putInt("Y", 5);
		flower.putInt("Z", 6);
		nest.put("FlowerPos", flower);
		CompoundTag bee = new CompoundTag();
		CompoundTag beeEntity = new CompoundTag();
		beeEntity.putString("id", "minecraft:bee");
		beeEntity.put("Pos", WritableChunks.pos(1.0, 2.0, 3.0));
		bee.put("EntityData", beeEntity);
		ListTag bees = new ListTag();
		bees.add(bee);
		nest.put("Bees", bees);
		tiles.add(nest);

		CompoundTag gateway = new CompoundTag();
		gateway.putString("id", "minecraft:end_gateway");
		CompoundTag exit = new CompoundTag();
		exit.putInt("X", 7);
		exit.putInt("Y", 8);
		exit.putInt("Z", 9);
		gateway.put("ExitPortal", exit);
		tiles.add(gateway);

		CompoundTag structureBlock = new CompoundTag();
		structureBlock.putString("id", "minecraft:structure_block");
		structureBlock.putInt("posX", 1);
		structureBlock.putInt("posY", 2);
		structureBlock.putInt("posZ", 3);
		tiles.add(structureBlock);

		CompoundTag spawner = new CompoundTag();
		spawner.putString("id", "minecraft:mob_spawner");
		ListTag potentials = new ListTag();
		CompoundTag potential = new CompoundTag();
		CompoundTag spawnEntity = new CompoundTag();
		spawnEntity.putString("id", "minecraft:zombie");
		spawnEntity.put("Pos", WritableChunks.pos(1.0, 2.0, 3.0));
		potential.put("Entity", spawnEntity);
		potentials.add(potential);
		spawner.put("SpawnPotentials", potentials);
		tiles.add(spawner);

		assertTrue(KEEP.relocateRegionChunk(root, 1, 1, 0));
		assertEquals(17, nest.getInt("x", 0));
		assertEquals(20, flower.getInt("X", 0));
		assertEquals(22, flower.getInt("Z", 0));
		assertEquals(17.0, ((DoubleTag) beeEntity.getList("Pos").get(0)).value());
		assertEquals(23, exit.getInt("X", 0));
		assertEquals(25, exit.getInt("Z", 0));
		assertEquals(17, structureBlock.getInt("posX", 0));
		assertEquals(19, structureBlock.getInt("posZ", 0));
		assertEquals(17.0, ((DoubleTag) spawnEntity.getList("Pos").get(0)).value());
	}

	@Test
	void keepsIntegerTagTypes() {
		CompoundTag entity = new CompoundTag();
		entity.putString("id", "minecraft:arrow");
		entity.putShort("xTile", (short) 5);
		entity.putShort("yTile", (short) 6);
		entity.putShort("zTile", (short) 7);
		CompoundTag root = entityChunk(entity);
		assertTrue(KEEP.relocateEntitiesChunk(root, 1, 1, 0));
		CompoundTag moved = root.getList("Entities").getCompound(0);
		assertEquals(new Tag.ShortTag((short) 21), moved.get("xTile"));
		assertFalse(moved.get("xTile") instanceof IntTag);
	}

	private static CompoundTag entityChunk(CompoundTag... entities) {
		CompoundTag root = WritableChunks.entities(5023, 0, 0);
		ListTag list = new ListTag();
		for (CompoundTag entity : entities) {
			list.add(entity);
		}
		root.put("Entities", list);
		return root;
	}
}
