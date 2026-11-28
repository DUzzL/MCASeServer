package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.OpsTestSupport.assertSameSlot;
import static de.mcaseserver.core.ops.OpsTestSupport.readAllRaw;
import static de.mcaseserver.core.ops.WriteOpsSupport.apply;
import static de.mcaseserver.core.ops.WriteOpsSupport.idx;
import static de.mcaseserver.core.ops.WriteOpsSupport.read;
import static de.mcaseserver.core.ops.WriteOpsSupport.regionFile;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.BlockState;
import de.mcaseserver.core.chunk.ChunkFormat;
import de.mcaseserver.core.chunk.ChunkRelocator;
import de.mcaseserver.core.chunk.Heightmaps;
import de.mcaseserver.core.chunk.SectionRange;
import de.mcaseserver.core.chunk.WritableChunks;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.ByteArrayTag;
import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.ops.WriteOpsSupport.Chunk;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImportOperationTest {
	private static final int DV = WritableChunks.DV_26_3;

	@TempDir
	Path tmp;
	World src;
	World dst;

	@BeforeEach
	void setUp() throws IOException {
		src = World.create(tmp.resolve("src"));
		dst = World.create(tmp.resolve("dst"));
	}

	private ImportOperation op(ImportOptions options) {
		return new ImportOperation(src.folders(), dst.folders(), options, LIMITS, new Random(11));
	}

	/** Plans every target region first, then applies all plans; returns the warnings. */
	private List<String> importAll(ImportOperation operation, World target) throws Exception {
		List<RegionChanges> plans = new ArrayList<>();
		for (RegionCoord region : operation.targetRegions()) {
			plans.add(operation.changesFor(region));
		}
		List<String> warnings = new ArrayList<>();
		for (RegionChanges plan : plans) {
			assertEquals(List.of(), plan.problems());
			warnings.addAll(plan.warnings());
			if (!plan.changes().isEmpty()) {
				apply(target, plan);
			}
		}
		return warnings;
	}

	private Path region(World w, int rx, int rz) {
		return regionFile(w.folders().region(), rx, rz);
	}

	private Path entities(World w, int rx, int rz) {
		return regionFile(w.folders().entities(), rx, rz);
	}

	private Path poi(World w, int rx, int rz) {
		return regionFile(w.folders().poi(), rx, rz);
	}

	private static void normalizeUuids(Tag tag) {
		if (tag instanceof CompoundTag compound) {
			int[] uuid = compound.getIntArray("UUID");
			if (uuid != null) {
				java.util.Arrays.fill(uuid, 0);
			}
			for (String key : compound.keySet()) {
				normalizeUuids(compound.get(key));
			}
		} else if (tag instanceof ListTag list) {
			list.elements().forEach(ImportOperationTest::normalizeUuids);
		}
	}

	// ---- raw copies ----

	@Test
	void copiesChunksRawAndTakesExternalFilesFromTheSource() throws Exception {
		Chunk big = Chunk.of(DV, 2, 0).compressed(CompressionType.NONE);
		big.region().put("padding", new ByteArrayTag(randomBytes(1_200_000)));
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(0, Chunk.of(DV, 0, 0).compressed(CompressionType.GZIP));
		chunks.put(1, Chunk.of(DV, 1, 0).compressed(CompressionType.LZ4));
		chunks.put(2, big);
		WriteOpsSupport.writeRegion(src, 0, 0, chunks);
		Path sourceMcc = src.folders().region().resolve("c.2.0.mcc");
		assertTrue(Files.exists(sourceMcc));
		// a stale external file in the target world must not be used
		Files.write(dst.folders().region().resolve("c.2.0.mcc"), new byte[] {1, 2, 3});

		ImportOperation operation = op(ImportOptions.plain(0, 0, 0, false));
		assertEquals(List.of(new RegionCoord(0, 0)), operation.targetRegions());
		RegionChanges plan = operation.changesFor(new RegionCoord(0, 0));
		assertEquals(List.of(), plan.problems());
		assertEquals(List.of(), plan.warnings());
		assertEquals(3, plan.chunksAffected());
		assertEquals(3, plan.effects().size());
		apply(dst, plan);

		for (Path[] pair : new Path[][] {{region(src, 0, 0), region(dst, 0, 0)},
				{entities(src, 0, 0), entities(dst, 0, 0)}, {poi(src, 0, 0), poi(dst, 0, 0)}}) {
			var before = readAllRaw(pair[0]);
			var after = readAllRaw(pair[1]);
			for (int i = 0; i < 1024; i++) {
				assertSameSlot(before[i], after[i], pair[1].getParent().getFileName() + " slot " + i);
			}
		}
		assertArrayEquals(Files.readAllBytes(sourceMcc), Files.readAllBytes(dst.folders().region().resolve("c.2.0.mcc")));
	}

	@Test
	void unsupportedVersionsAreCopiedRawWithoutOffset() throws Exception {
		CompoundTag old = new CompoundTag();
		old.putInt("DataVersion", 1343);
		old.putLong("Weird", 1);
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(0, new Chunk(old, null, null, CompressionType.ZLIB, 3));
		chunks.put(1, Chunk.of(DV, 1, 0).regionOnly());
		WriteOpsSupport.writeRegion(src, 0, 0, chunks);
		ImportOperation operation = op(ImportOptions.plain(0, 0, 0, false));
		RegionChanges plan = operation.changesFor(new RegionCoord(0, 0));
		assertEquals(List.of(), plan.warnings());
		apply(dst, plan);
		assertEquals(old, read(region(dst, 0, 0), 0));
	}

	// ---- moving ----

	@Test
	void offsetImportRelocatesChunksAcrossRegionBorders() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0));
		chunks.put(idx(31, 31), Chunk.of(DV, 31, 31));
		chunks.put(idx(5, 5), Chunk.of(DV, 5, 5));
		WriteOpsSupport.writeRegion(src, 0, 0, chunks);

		ImportOperation operation = op(ImportOptions.plain(17, 9, 0, false));
		assertEquals(List.of(new RegionCoord(0, 0), new RegionCoord(0, 1), new RegionCoord(1, 0),
				new RegionCoord(1, 1)), operation.targetRegions());
		List<String> warnings = importAll(operation, dst);
		assertEquals(List.of(), warnings);

		for (int[] move : new int[][] {{0, 0}, {31, 31}, {5, 5}}) {
			int tx = move[0] + 17;
			int tz = move[1] + 9;
			RegionCoord target = new ChunkCoordHelper(tx, tz).region();
			int index = idx(tx, tz);
			CompoundTag expectedRegion = WritableChunks.region(DV, move[0], move[1]);
			assertTrue(ChunkRelocator.keepingUuids().relocateRegionChunk(expectedRegion, 17, 9, 0));
			assertEquals(expectedRegion, read(region(dst, target.x(), target.z()), index), "region part of " + tx + "," + tz);

			CompoundTag expectedEntities = WritableChunks.entities(DV, move[0], move[1]);
			assertTrue(ChunkRelocator.keepingUuids().relocateEntitiesChunk(expectedEntities, 17, 9, 0));
			CompoundTag actualEntities = read(entities(dst, target.x(), target.z()), index);
			assertNotEquals(expectedEntities, actualEntities, "UUIDs were renewed");
			normalizeUuids(expectedEntities);
			normalizeUuids(actualEntities);
			assertEquals(expectedEntities, actualEntities);

			CompoundTag expectedPoi = WritableChunks.poi(DV, move[0], move[1]);
			assertTrue(ChunkRelocator.keepingUuids().relocatePoiChunk(expectedPoi, 17, 9, 0));
			assertEquals(expectedPoi, read(poi(dst, target.x(), target.z()), index));
		}
		// nothing else was written
		assertEquals(3, WriteOpsSupport.count(region(dst, 0, 0)) + WriteOpsSupport.count(region(dst, 1, 1))
				+ (Files.exists(region(dst, 1, 0)) ? WriteOpsSupport.count(region(dst, 1, 0)) : 0)
				+ (Files.exists(region(dst, 0, 1)) ? WriteOpsSupport.count(region(dst, 0, 1)) : 0));
		// the source stays as it was
		assertEquals(WritableChunks.region(DV, 5, 5), read(region(src, 0, 0), idx(5, 5)));
	}

	/** Small helper to find the region of a chunk position. */
	private record ChunkCoordHelper(int x, int z) {
		RegionCoord region() {
			return new RegionCoord(x >> 5, z >> 5);
		}
	}

	@Test
	void negativeOffsetsAndTimestampsAndCompressionTravelWithTheChunk() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0).compressed(CompressionType.GZIP).stamped(4321));
		WriteOpsSupport.writeRegion(src, 0, 0, chunks);
		importAll(op(ImportOptions.plain(-1, -1, 0, false)), dst);
		var decoded = WriteOpsSupport.readDecoded(region(dst, -1, -1), idx(-1, -1));
		assertEquals(CompressionType.GZIP, decoded.compression());
		assertEquals(4321, decoded.timestamp());
		assertEquals(-1, decoded.root().getInt("xPos", 99));
		assertEquals(-1, decoded.root().getInt("zPos", 99));
	}

	@Test
	void verticalOffsetShiftsSectionsAndRecomputesHeightmaps() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(0, Chunk.of(DV, 0, 0));
		WriteOpsSupport.writeRegion(src, 0, 0, chunks);
		importAll(op(ImportOptions.plain(0, 0, 3, false)), dst);

		CompoundTag root = read(region(dst, 0, 0), 0);
		ListTag sections = root.getList("sections");
		assertEquals(-1, sections.getCompound(0).getInt("Y", 99), "former -4");
		assertEquals(21, sections.size());
		// the chest moved up three sections; the block entity and the heightmap follow
		assertEquals(WritableChunks.CHEST_Y + 48, root.getList("block_entities").getCompound(0).getInt("y", 0));
		long[] surface = root.getCompound("Heightmaps").getLongArray("WORLD_SURFACE");
		CompoundTag recomputed = root.copy();
		recomputed.getCompound("Heightmaps").remove("WORLD_SURFACE");
		assertTrue(Heightmaps.recompute(recomputed, ChunkFormat.of(DV)));
		assertArrayEquals(recomputed.getCompound("Heightmaps").getLongArray("WORLD_SURFACE"), surface);
		assertNotEquals(WritableChunks.region(DV, 0, 0).getCompound("Heightmaps"), root.getCompound("Heightmaps"));
	}

	@Test
	void entityUuidsAreRenewedReproducibly() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(0, Chunk.of(DV, 0, 0));
		WriteOpsSupport.writeRegion(src, 0, 0, chunks);
		importAll(op(ImportOptions.plain(1, 0, 0, false)), dst);
		int[] first = read(entities(dst, 0, 0), idx(1, 0)).getList("Entities").getCompound(0).getIntArray("UUID");
		assertFalse(java.util.Arrays.equals(new int[] {1, 2, 3, 4}, first));

		World other = World.create(tmp.resolve("other"));
		new ImportOperation(src.folders(), other.folders(), ImportOptions.plain(1, 0, 0, false), LIMITS,
				new Random(11));
		ImportOperation again = new ImportOperation(src.folders(), other.folders(),
				ImportOptions.plain(1, 0, 0, false), LIMITS, new Random(11));
		RegionChanges plan = again.changesFor(new RegionCoord(0, 0));
		apply(other, plan);
		assertArrayEquals(first,
				read(entities(other, 0, 0), idx(1, 0)).getList("Entities").getCompound(0).getIntArray("UUID"));
	}

	// ---- existing chunks ----

	@Test
	void overwriteFalseKeepsExistingChunks() throws Exception {
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(0, Chunk.of(DV, 0, 0));
		sourceChunks.put(1, Chunk.of(DV, 1, 0));
		sourceChunks.put(2, Chunk.of(DV, 2, 0));
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);
		Chunk mine = Chunk.of(DV, 0, 0);
		mine.region().putLong("InhabitedTime", 1);
		Map<Integer, Chunk> targetChunks = new HashMap<>();
		targetChunks.put(0, mine);
		targetChunks.put(2, new Chunk(null, WritableChunks.entities(DV, 2, 0), null, CompressionType.ZLIB, 9));
		WriteOpsSupport.writeRegion(dst, 0, 0, targetChunks);
		var regionBefore = readAllRaw(region(dst, 0, 0));
		var entitiesBefore = readAllRaw(entities(dst, 0, 0));

		importAll(op(ImportOptions.plain(0, 0, 0, false)), dst);
		var regionAfter = readAllRaw(region(dst, 0, 0));
		assertSameSlot(regionBefore[0], regionAfter[0], "existing chunk stays");
		assertInstanceOf(ChunkReadResult.Absent.class, regionAfter[2], "a chunk with any part counts as existing");
		assertEquals(WritableChunks.region(DV, 1, 0), read(region(dst, 0, 0), 1), "the missing chunk is imported");
		assertSameSlot(entitiesBefore[2], readAllRaw(entities(dst, 0, 0))[2], "entities of chunk 2 stay");
	}

	@Test
	void overwriteReplacesWholeChunksIncludingMissingParts() throws Exception {
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(0, Chunk.of(DV, 0, 0));
		sourceChunks.put(2, Chunk.of(DV, 2, 0).regionOnly());
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);
		Chunk mine = Chunk.of(DV, 0, 0);
		mine.region().putLong("InhabitedTime", 1);
		Map<Integer, Chunk> targetChunks = new HashMap<>();
		targetChunks.put(0, mine);
		targetChunks.put(2, Chunk.of(DV, 2, 0));
		WriteOpsSupport.writeRegion(dst, 0, 0, targetChunks);

		importAll(op(ImportOptions.plain(0, 0, 0, true)), dst);
		assertEquals(WritableChunks.region(DV, 0, 0), read(region(dst, 0, 0), 0));
		assertEquals(WritableChunks.region(DV, 2, 0), read(region(dst, 0, 0), 2));
		assertNull(read(entities(dst, 0, 0), 2), "the target's entities do not stay with the new terrain");
		assertNull(read(poi(dst, 0, 0), 2));
		assertEquals(WritableChunks.entities(DV, 0, 0), read(entities(dst, 0, 0), 0));
	}

	@Test
	void selectionsLimitWhatIsImported() throws Exception {
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		for (int i = 0; i < 4; i++) {
			sourceChunks.put(i, Chunk.of(DV, i, 0));
		}
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);

		Function<RegionCoord, ChunkSet> onlyTwo = r -> r.equals(new RegionCoord(0, 0)) ? OpsTestSupport.set(1, 2) : null;
		importAll(op(new ImportOptions(0, 0, 0, true, onlyTwo, null, null)), dst);
		assertNull(read(region(dst, 0, 0), 0));
		assertEquals(WritableChunks.region(DV, 1, 0), read(region(dst, 0, 0), 1));
		assertEquals(WritableChunks.region(DV, 2, 0), read(region(dst, 0, 0), 2));
		assertNull(read(region(dst, 0, 0), 3));

		World other = World.create(tmp.resolve("other"));
		Function<RegionCoord, ChunkSet> sourceTwo = r -> OpsTestSupport.set(3);
		ImportOperation operation = new ImportOperation(src.folders(), other.folders(),
				new ImportOptions(1, 0, 0, true, null, sourceTwo, null), LIMITS);
		importAll(operation, other);
		assertEquals(1, WriteOpsSupport.count(region(other, 0, 0)));
		assertEquals(4, read(region(other, 0, 0), 4).getInt("xPos", 0));

		ImportOperation none = new ImportOperation(src.folders(), other.folders(),
				new ImportOptions(0, 0, 0, true, r -> null, null, null), LIMITS);
		assertEquals(List.of(), none.targetRegions());
		ImportOperation noSource = new ImportOperation(src.folders(), other.folders(),
				new ImportOptions(0, 0, 0, true, null, r -> ChunkSet.EMPTY, null), LIMITS);
		assertEquals(List.of(), noSource.targetRegions());
	}

	// ---- section ranges ----

	private static void fill(CompoundTag root, String block) {
		ChunkFormat f = ChunkFormat.of(root.getInt("DataVersion", 0));
		for (Tag tag : root.getList("sections").elements()) {
			((CompoundTag) tag).put("block_states",
					WritableChunks.blockStates(f, List.of(BlockState.plain(block)), new int[4096]));
		}
	}

	@Test
	void sectionRangesAreMergedIntoExistingChunks() throws Exception {
		Chunk existing = Chunk.of(DV, 0, 0);
		fill(existing.region(), "minecraft:gold_block");
		Map<Integer, Chunk> targetChunks = new HashMap<>();
		targetChunks.put(0, existing);
		WriteOpsSupport.writeRegion(dst, 0, 0, targetChunks);
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(0, Chunk.of(DV, 0, 0));
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);

		ImportOptions options = new ImportOptions(0, 0, 0, true, null, null, List.of(new SectionRange(-3, -3),
				new SectionRange(0, 0)));
		List<String> warnings = importAll(op(options), dst);
		assertEquals(List.of(), warnings);

		CompoundTag root = read(region(dst, 0, 0), 0);
		ChunkFormat f = ChunkFormat.of(DV);
		ListTag sections = root.getList("sections");
		assertEquals(24, sections.size());
		for (Tag tag : sections.elements()) {
			CompoundTag section = (CompoundTag) tag;
			int y = section.getInt("Y", 99);
			ListTag palette = section.getCompound("block_states").getList("palette");
			String first = f.blockId(palette.get(0));
			if (y == -3) {
				assertEquals("minecraft:stone", first);
			} else if (y == 0) {
				assertEquals(2, palette.size(), "the source section with the chest");
			} else {
				assertEquals("minecraft:gold_block", first, "section " + y);
			}
		}
		// the heightmaps describe the merged chunk
		CompoundTag expectedHeightmaps = root.copy();
		Heightmaps.recompute(expectedHeightmaps, f);
		assertEquals(expectedHeightmaps.getCompound("Heightmaps"), root.getCompound("Heightmaps"));
		// the chest is in the merged zone
		assertEquals(1, root.getList("block_entities").size());
		// the other fields of the existing chunk stay
		assertEquals(1234L, root.getLong("InhabitedTime", 0));
	}

	@Test
	void sectionRangesCreateMissingChunks() throws Exception {
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(1, Chunk.of(DV, 1, 0));
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);
		ImportOptions options = new ImportOptions(0, 0, 0, false, null, null, List.of(new SectionRange(0, 0)));
		importAll(op(options), dst);

		CompoundTag root = read(region(dst, 0, 0), 1);
		assertEquals(1, root.getList("sections").size());
		assertEquals(0, root.getList("sections").getCompound(0).getInt("Y", 99));
		for (String key : List.of("WORLD_SURFACE", "OCEAN_FLOOR", "MOTION_BLOCKING", "MOTION_BLOCKING_NO_LEAVES")) {
			assertEquals(37, root.getCompound("Heightmaps").getLongArray(key).length,
					"width of the whole dimension, not of one section: " + key);
		}
		assertEquals(1, root.getInt("xPos", 99));
		assertEquals(-4, root.getInt("yPos", 99));
		assertEquals("minecraft:full", root.getString("Status"));
		assertEquals(DV, root.getInt("DataVersion", 0));
		// entities: only those in section 0 (y 0..15): the pig at y = 5 and its rider
		ListTag entities = read(entities(dst, 0, 0), 1).getList("Entities");
		assertEquals(1, entities.size());
		assertEquals("minecraft:pig", entities.getCompound(0).getString("id"));
		// poi: only the section 0 entry
		assertEquals(List.of("0"), List.copyOf(read(poi(dst, 0, 0), 1).getCompound("Sections").keySet()));
	}

	@Test
	void sectionRangesWithVerticalOffset() throws Exception {
		Chunk existing = Chunk.of(DV, 0, 0);
		fill(existing.region(), "minecraft:gold_block");
		Map<Integer, Chunk> targetChunks = new HashMap<>();
		targetChunks.put(0, existing);
		WriteOpsSupport.writeRegion(dst, 0, 0, targetChunks);
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(0, Chunk.of(DV, 0, 0));
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);

		// source section -4 (mixed blocks) arrives as section -2
		ImportOptions options = new ImportOptions(0, 0, 2, true, null, null, List.of(new SectionRange(-4, -4)));
		importAll(op(options), dst);
		CompoundTag root = read(region(dst, 0, 0), 0);
		CompoundTag minusTwo = null;
		for (Tag tag : root.getList("sections").elements()) {
			if (((CompoundTag) tag).getInt("Y", 99) == -2) {
				minusTwo = (CompoundTag) tag;
			}
		}
		assertEquals(3, minusTwo.getCompound("block_states").getList("palette").size());
		assertEquals(24, root.getList("sections").size());
	}

	@Test
	void mergingIntoAChunkOfAnotherDataVersionIsSkipped() throws Exception {
		Map<Integer, Chunk> targetChunks = new HashMap<>();
		targetChunks.put(0, Chunk.of(WritableChunks.DV_1_21, 0, 0));
		WriteOpsSupport.writeRegion(dst, 0, 0, targetChunks);
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(0, Chunk.of(DV, 0, 0));
		sourceChunks.put(1, Chunk.of(DV, 1, 0));
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);
		var before = readAllRaw(region(dst, 0, 0));
		ImportOptions options = new ImportOptions(0, 0, 0, true, null, null, List.of(SectionRange.ALL));
		List<String> warnings = importAll(op(options), dst);
		assertEquals(1, warnings.size());
		assertTrue(warnings.getFirst().contains("DataVersion differs"), warnings.toString());
		assertSameSlot(before[0], readAllRaw(region(dst, 0, 0))[0], "the target chunk is untouched");
		assertEquals(5023, read(region(dst, 0, 0), 1).getInt("DataVersion", 0), "the other chunk was imported");
	}

	// ---- problems ----

	@Test
	void unsupportedSourceChunksAreSkippedWithAWarningWhenTheyHaveToBeMoved() throws Exception {
		CompoundTag old = new CompoundTag();
		old.putInt("DataVersion", 2000);
		old.putInt("xPos", 0);
		old.putInt("zPos", 0);
		CompoundTag newer = new CompoundTag();
		newer.putInt("DataVersion", 5024);
		newer.putInt("xPos", 2);
		newer.putInt("zPos", 0);
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(0, new Chunk(old, null, null, CompressionType.ZLIB, 3));
		sourceChunks.put(1, Chunk.of(DV, 1, 0).regionOnly());
		sourceChunks.put(2, new Chunk(newer, null, null, CompressionType.ZLIB, 3));
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);

		List<String> warnings = importAll(op(ImportOptions.plain(1, 0, 0, false)), dst);
		assertEquals(2, warnings.size(), warnings.toString());
		assertTrue(warnings.stream().anyMatch(w -> w.contains("DataVersion 2000")), warnings.toString());
		assertTrue(warnings.stream().anyMatch(w -> w.contains("DataVersion 5024")), warnings.toString());
		assertNull(read(region(dst, 0, 0), 1), "not moved");
		assertNull(read(region(dst, 0, 0), 3));
		assertEquals(2, read(region(dst, 0, 0), 2).getInt("xPos", 0));
	}

	@Test
	void unreadableSourceChunksAreSkipped() throws Exception {
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(0, Chunk.of(DV, 0, 0).regionOnly());
		sourceChunks.put(1, Chunk.of(DV, 1, 0).regionOnly());
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);
		byte[] bytes = Files.readAllBytes(region(src, 0, 0));
		int location = ((bytes[0] & 0xFF) << 24) | ((bytes[1] & 0xFF) << 16) | ((bytes[2] & 0xFF) << 8) | (bytes[3] & 0xFF);
		int start = (location >>> 8) * RegionFormat.SECTOR_BYTES + RegionFormat.CHUNK_HEADER_BYTES;
		for (int i = 0; i < 40; i++) {
			bytes[start + i] = (byte) 0xAB;
		}
		Files.write(region(src, 0, 0), bytes);

		List<String> warnings = importAll(op(ImportOptions.plain(0, 1, 0, false)), dst);
		assertEquals(1, warnings.size(), warnings.toString());
		assertTrue(warnings.getFirst().contains("chunk 0,0"), warnings.getFirst());
		assertNull(read(region(dst, 0, 0), idx(0, 1)));
		assertEquals(1, read(region(dst, 0, 0), idx(1, 1)).getInt("xPos", 0));
	}

	@Test
	void unreadableTargetSlotThatMustBeKeptIsAProblem() throws Exception {
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(0, Chunk.of(DV, 0, 0).regionOnly());
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);
		Map<Integer, Chunk> targetChunks = new HashMap<>();
		targetChunks.put(5, Chunk.of(DV, 5, 0).regionOnly());
		targetChunks.put(6, Chunk.of(DV, 6, 0).regionOnly());
		WriteOpsSupport.writeRegion(dst, 0, 0, targetChunks);
		byte[] bytes = Files.readAllBytes(region(dst, 0, 0));
		int location = (1000 << 8) | 1;
		bytes[5 * 4] = (byte) (location >>> 24);
		bytes[5 * 4 + 1] = (byte) (location >>> 16);
		bytes[5 * 4 + 2] = (byte) (location >>> 8);
		bytes[5 * 4 + 3] = (byte) location;
		Files.write(region(dst, 0, 0), bytes);

		RegionChanges plan = op(ImportOptions.plain(0, 0, 0, false)).changesFor(new RegionCoord(0, 0));
		assertEquals(1, plan.problems().size(), plan.problems().toString());
		assertEquals(List.of(), plan.changes());
		// overwriting the broken slot makes the problem go away
		World other = World.create(tmp.resolve("other"));
		assertEquals(List.of(), new ImportOperation(src.folders(), other.folders(), ImportOptions.plain(0, 0, 0, true),
				LIMITS).changesFor(new RegionCoord(0, 0)).problems());
	}

	@Test
	void partsThatNeitherSideHasAreNotTouched() throws Exception {
		// the source has no poi at all
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(0, new Chunk(WritableChunks.region(DV, 0, 0), WritableChunks.entities(DV, 0, 0), null,
				CompressionType.ZLIB, 5));
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);
		RegionChanges plain = op(ImportOptions.plain(0, 0, 0, false)).changesFor(new RegionCoord(0, 0));
		assertEquals(2, plain.effects().size(), "region and entities, no phantom poi file");
		assertEquals(List.of(), plain.problems());
		assertTrue(plain.effects().stream().noneMatch(e -> e.file().startsWith(dst.folders().poi())));

		// the target has a poi file with a damaged bystander slot; it is not rewritten, so that slot does not matter
		Map<Integer, Chunk> targetChunks = new HashMap<>();
		targetChunks.put(5, Chunk.of(DV, 5, 0));
		targetChunks.put(6, Chunk.of(DV, 6, 0));
		WriteOpsSupport.writeRegion(dst, 0, 0, targetChunks);
		byte[] bytes = Files.readAllBytes(poi(dst, 0, 0));
		int broken = (1000 << 8) | 1;
		bytes[6 * 4] = (byte) (broken >>> 24);
		bytes[6 * 4 + 1] = (byte) (broken >>> 16);
		bytes[6 * 4 + 2] = (byte) (broken >>> 8);
		bytes[6 * 4 + 3] = (byte) broken;
		Files.write(poi(dst, 0, 0), bytes);
		RegionChanges plan = op(ImportOptions.plain(0, 0, 0, false)).changesFor(new RegionCoord(0, 0));
		assertEquals(List.of(), plan.problems());
		assertEquals(2, plan.effects().size());
		apply(dst, plan);
		assertEquals(WritableChunks.region(DV, 0, 0), read(region(dst, 0, 0), 0));
	}

	@Test
	void emptyRegionFilesAndFarOffsetsGiveNoTargets() throws Exception {
		Files.write(region(src, 3, 3), new byte[8192]);
		assertEquals(List.of(), op(ImportOptions.plain(0, 0, 0, true)).targetRegions());
		Map<Integer, Chunk> sourceChunks = new HashMap<>();
		sourceChunks.put(0, Chunk.of(DV, 0, 0).regionOnly());
		WriteOpsSupport.writeRegion(src, 0, 0, sourceChunks);
		assertEquals(List.of(), op(ImportOptions.plain(ImportOptions.MAX_OFFSET_CHUNKS, 0, 0, true)).targetRegions(),
				"beyond the world border");
		assertThrows(IllegalArgumentException.class, () -> op(ImportOptions.plain(0, 0, 0, true))
				.changesFor(new RegionCoord(100_000, 0)));
	}

	@Test
	void optionValidation() {
		assertThrows(IllegalArgumentException.class, () -> ImportOptions.plain(0, 0, 25, false));
		assertThrows(IllegalArgumentException.class, () -> ImportOptions.plain(0, 0, -25, false));
		assertThrows(IllegalArgumentException.class, () -> ImportOptions.plain(4_000_001, 0, 0, false));
		assertThrows(IllegalArgumentException.class, () -> ImportOptions.plain(0, -4_000_001, 0, false));
		assertThrows(IllegalArgumentException.class,
				() -> new ImportOptions(0, 0, 0, false, null, null, List.of()));
		ImportOptions.plain(4_000_000, -4_000_000, 24, true);
		assertTrue(ImportOptions.plain(0, 0, 0, true).isPureCopy());
		assertFalse(ImportOptions.plain(1, 0, 0, true).isPureCopy());
		assertFalse(new ImportOptions(0, 0, 0, true, null, null, List.of(SectionRange.ALL)).isPureCopy());
	}

	// ---- same folder, real data ----

	@Test
	void importingWithinOneWorldWorksWhenAllPlansAreComputedFirst() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0));
		chunks.put(idx(1, 0), Chunk.of(DV, 1, 0));
		WriteOpsSupport.writeRegion(dst, 0, 0, chunks);
		ImportOperation operation = new ImportOperation(dst.folders(), dst.folders(),
				ImportOptions.plain(32, 0, 0, false), LIMITS, new Random(1));
		assertTrue(operation.sameFolders());
		importAll(operation, dst);

		assertEquals(WritableChunks.region(DV, 0, 0), read(region(dst, 0, 0), idx(0, 0)), "the original stays");
		CompoundTag copy = read(region(dst, 1, 0), idx(32, 0));
		assertEquals(32, copy.getInt("xPos", 0));
		CompoundTag expected = WritableChunks.region(DV, 0, 0);
		ChunkRelocator.keepingUuids().relocateRegionChunk(expected, 32, 0, 0);
		assertEquals(expected, copy);
	}

	@Test
	void movesTheRealFixtureRegionByAWholeRegion() throws Exception {
		String name = "deflate/r.-1.0.mca";
		Path file = region(src, -1, 0);
		try (InputStream in = getClass().getResourceAsStream("/fixtures/world26_3/" + name)) {
			Files.write(file, in.readAllBytes());
		}
		var original = readAllRaw(file);
		ImportOperation operation = op(ImportOptions.plain(32, 0, 0, false));
		assertEquals(List.of(new RegionCoord(0, 0)), operation.targetRegions());
		assertEquals(List.of(), importAll(operation, dst));

		int moved = 0;
		for (int i = 0; i < 1024; i++) {
			if (original[i] instanceof ChunkReadResult.Absent) {
				continue;
			}
			CompoundTag expected = ((ChunkReadResult.Decoded) readFixture(file, -1, 0, i)).root();
			assertTrue(ChunkRelocator.keepingUuids().relocateRegionChunk(expected, 32, 0, 0));
			assertEquals(expected, read(region(dst, 0, 0), i), "chunk " + i);
			moved++;
		}
		assertTrue(moved >= 10);
		assertEquals(moved, WriteOpsSupport.count(region(dst, 0, 0)));
	}

	private static ChunkReadResult readFixture(Path file, int rx, int rz, int index) throws IOException {
		try (var reader = de.mcaseserver.core.region.RegionFileReader.openAs(file, rx, rz, LIMITS)) {
			return reader.read(index);
		}
	}

	private static byte[] randomBytes(int length) {
		byte[] data = new byte[length];
		new Random(5).nextBytes(data);
		return data;
	}
}
