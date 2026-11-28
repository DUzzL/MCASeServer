package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.OpsTestSupport.assertSameSlot;
import static de.mcaseserver.core.ops.OpsTestSupport.readAllRaw;
import static de.mcaseserver.core.ops.WriteOpsSupport.apply;
import static de.mcaseserver.core.ops.WriteOpsSupport.idx;
import static de.mcaseserver.core.ops.WriteOpsSupport.read;
import static de.mcaseserver.core.ops.WriteOpsSupport.regionFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.ChunkRelocator;
import de.mcaseserver.core.chunk.WritableChunks;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.Tag.ByteArrayTag;
import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.ops.WriteOpsSupport.Chunk;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SwapOperationTest {
	private static final int DV = WritableChunks.DV_26_3;

	@TempDir
	Path tmp;
	World world;

	@BeforeEach
	void setUp() throws IOException {
		world = World.create(tmp);
	}

	private SwapOperation swap(int ax, int az, int bx, int bz) {
		return new SwapOperation(world.folders(), new ChunkCoord(ax, az), new ChunkCoord(bx, bz), LIMITS);
	}

	private Path region(int rx, int rz) {
		return regionFile(world.folders().region(), rx, rz);
	}

	private Path entities(int rx, int rz) {
		return regionFile(world.folders().entities(), rx, rz);
	}

	private Path poi(int rx, int rz) {
		return regionFile(world.folders().poi(), rx, rz);
	}

	private void write(int rx, int rz, Map<Integer, Chunk> chunks) throws IOException {
		WriteOpsSupport.writeRegion(world, rx, rz, chunks);
	}

	@Test
	void swapsTwoChunksOfOneRegionAndBackAgain() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(1, 2), Chunk.of(DV, 1, 2).compressed(CompressionType.GZIP).stamped(111));
		chunks.put(idx(30, 5), Chunk.of(DV, 30, 5).compressed(CompressionType.LZ4).stamped(222));
		chunks.put(idx(7, 7), Chunk.of(DV, 7, 7));
		write(0, 0, chunks);
		var regionBefore = readAllRaw(region(0, 0));
		var entitiesBefore = readAllRaw(entities(0, 0));

		RegionChanges plan = swap(1, 2, 30, 5).changes();
		assertEquals(List.of(), plan.problems());
		assertEquals(2, plan.chunksAffected());
		assertEquals(new RegionCoord(0, 0), plan.region());
		assertEquals(3, plan.effects().size(), "region, entities and poi");
		apply(world, plan);

		// the chunk now at (30, 5) is the old (1, 2) moved there; compression and timestamp travel with it
		CompoundTag expectedAtB = WritableChunks.region(DV, 1, 2);
		assertTrue(ChunkRelocator.keepingUuids().relocateRegionChunk(expectedAtB, 29, 3, 0));
		var atB = WriteOpsSupport.readDecoded(region(0, 0), idx(30, 5));
		assertEquals(expectedAtB, atB.root());
		assertEquals(CompressionType.GZIP, atB.compression());
		assertEquals(111, atB.timestamp());
		CompoundTag expectedEntitiesAtB = WritableChunks.entities(DV, 1, 2);
		assertTrue(ChunkRelocator.keepingUuids().relocateEntitiesChunk(expectedEntitiesAtB, 29, 3, 0));
		assertEquals(expectedEntitiesAtB, read(entities(0, 0), idx(30, 5)), "entity UUIDs are kept");
		CompoundTag expectedPoiAtB = WritableChunks.poi(DV, 1, 2);
		assertTrue(ChunkRelocator.keepingUuids().relocatePoiChunk(expectedPoiAtB, 29, 3, 0));
		assertEquals(expectedPoiAtB, read(poi(0, 0), idx(30, 5)));

		var atA = WriteOpsSupport.readDecoded(region(0, 0), idx(1, 2));
		assertEquals(CompressionType.LZ4, atA.compression());
		assertEquals(222, atA.timestamp());
		assertEquals(1, atA.root().getInt("xPos", 99));
		assertEquals(2, atA.root().getInt("zPos", 99));
		assertSameSlot(regionBefore[idx(7, 7)], readAllRaw(region(0, 0))[idx(7, 7)], "the bystander is not touched");
		assertSameSlot(entitiesBefore[idx(7, 7)], readAllRaw(entities(0, 0))[idx(7, 7)], "bystander entities");

		// and back
		apply(world, swap(1, 2, 30, 5).changes());
		assertEquals(WritableChunks.region(DV, 1, 2), read(region(0, 0), idx(1, 2)));
		assertEquals(WritableChunks.region(DV, 30, 5), read(region(0, 0), idx(30, 5)));
		assertEquals(WritableChunks.entities(DV, 1, 2), read(entities(0, 0), idx(1, 2)));
		assertEquals(WritableChunks.poi(DV, 30, 5), read(poi(0, 0), idx(30, 5)));
		var restored = WriteOpsSupport.readDecoded(region(0, 0), idx(1, 2));
		assertEquals(CompressionType.GZIP, restored.compression());
		assertEquals(111, restored.timestamp());
	}

	@Test
	void swapsAcrossTwoRegionsInOneChangeSet() throws Exception {
		Map<Integer, Chunk> west = new HashMap<>();
		west.put(idx(31, 0), Chunk.of(DV, 31, 0));
		west.put(idx(0, 0), Chunk.of(DV, 0, 0));
		write(0, 0, west);
		Map<Integer, Chunk> east = new HashMap<>();
		east.put(idx(32, 0), Chunk.of(DV, 32, 0));
		east.put(idx(40, 9), Chunk.of(DV, 40, 9));
		write(1, 0, east);
		var westBefore = readAllRaw(region(0, 0));
		var eastBefore = readAllRaw(region(1, 0));

		SwapOperation operation = swap(31, 0, 32, 0);
		assertEquals(List.of(new RegionCoord(0, 0), new RegionCoord(1, 0)), List.copyOf(operation.regions()));
		RegionChanges plan = operation.changes();
		assertEquals(List.of(), plan.problems());
		assertEquals(6, plan.effects().size(), "all three files of both regions");
		assertEquals(6, OpsTestSupport.writes(plan).size());
		apply(world, plan);

		CompoundTag movedWest = WritableChunks.region(DV, 32, 0);
		assertTrue(ChunkRelocator.keepingUuids().relocateRegionChunk(movedWest, -1, 0, 0));
		assertEquals(movedWest, read(region(0, 0), idx(31, 0)));
		CompoundTag movedEast = WritableChunks.region(DV, 31, 0);
		assertTrue(ChunkRelocator.keepingUuids().relocateRegionChunk(movedEast, 1, 0, 0));
		assertEquals(movedEast, read(region(1, 0), idx(32, 0)));
		assertSameSlot(westBefore[0], readAllRaw(region(0, 0))[0], "bystander in the west");
		assertSameSlot(eastBefore[idx(40, 9)], readAllRaw(region(1, 0))[idx(40, 9)], "bystander in the east");
	}

	@Test
	void movesAChunkIntoAnEmptyPositionAndCreatesFiles() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(3, 3), Chunk.of(DV, 3, 3));
		write(0, 0, chunks);
		// (170, 170) lies in region (5, 5), which has no files at all
		RegionChanges plan = swap(3, 3, 170, 170).changes();
		assertEquals(List.of(), plan.problems());
		assertEquals(1, plan.chunksAffected());
		apply(world, plan);
		CompoundTag moved = WritableChunks.region(DV, 3, 3);
		assertTrue(ChunkRelocator.keepingUuids().relocateRegionChunk(moved, 167, 167, 0));
		assertEquals(moved, read(region(5, 5), idx(170, 170)));
		assertNotNull(read(entities(5, 5), idx(170, 170)));
		assertNotNull(read(poi(5, 5), idx(170, 170)));
		// the old files are gone: they would be empty
		assertFalse(Files.exists(region(0, 0)));
		assertFalse(Files.exists(entities(0, 0)));
	}

	@Test
	void partsThatOneChunkLacksAreRemovedFromItsNewPosition() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(1, 1), Chunk.of(DV, 1, 1));
		chunks.put(idx(2, 2), Chunk.of(DV, 2, 2).regionOnly());
		write(0, 0, chunks);
		apply(world, swap(1, 1, 2, 2).changes());
		assertNotNull(read(region(0, 0), idx(1, 1)));
		assertNull(read(entities(0, 0), idx(1, 1)), "the chunk now at (1, 1) has no entities");
		assertNotNull(read(entities(0, 0), idx(2, 2)));
		assertNull(read(poi(0, 0), idx(1, 1)));
	}

	@Test
	void levelLayoutIsSupported() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(1, 1), Chunk.of(WritableChunks.DV_21W37A, 1, 1).regionOnly());
		chunks.put(idx(2, 2), Chunk.of(WritableChunks.DV_21W37A, 2, 2).regionOnly());
		write(0, 0, chunks);
		apply(world, swap(1, 1, 2, 2).changes());
		CompoundTag fromSecond = WritableChunks.region(WritableChunks.DV_21W37A, 2, 2);
		assertTrue(ChunkRelocator.keepingUuids().relocateRegionChunk(fromSecond, -1, -1, 0));
		assertEquals(fromSecond, read(region(0, 0), idx(1, 1)));
		CompoundTag fromFirst = WritableChunks.region(WritableChunks.DV_21W37A, 1, 1);
		assertTrue(ChunkRelocator.keepingUuids().relocateRegionChunk(fromFirst, 1, 1, 0));
		assertEquals(fromFirst, read(region(0, 0), idx(2, 2)));
	}

	@Test
	void externalFilesFollowTheirChunks() throws Exception {
		Chunk big = Chunk.of(DV, 1, 1).compressed(CompressionType.NONE).regionOnly();
		byte[] padding = new byte[1_200_000];
		new Random(2).nextBytes(padding);
		big.region().put("padding", new ByteArrayTag(padding));
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(1, 1), big);
		chunks.put(idx(2, 2), Chunk.of(DV, 2, 2).regionOnly());
		write(0, 0, chunks);
		Path oldMcc = world.folders().region().resolve("c.1.1.mcc");
		Path newMcc = world.folders().region().resolve("c.2.2.mcc");
		assertTrue(Files.exists(oldMcc));

		RegionChanges plan = swap(1, 1, 2, 2).changes();
		assertEquals(List.of(), plan.problems());
		apply(world, plan);
		assertFalse(Files.exists(oldMcc));
		assertTrue(Files.exists(newMcc));
		CompoundTag moved = read(region(0, 0), idx(2, 2));
		assertEquals(2, moved.getInt("xPos", 0));
		assertEquals(1_200_000, moved.getByteArray("padding").length);
	}

	// ---- refusals ----

	@Test
	void refusesChunksOfUnsupportedVersions() throws Exception {
		CompoundTag old = new CompoundTag();
		old.putInt("DataVersion", 2000);
		old.putInt("xPos", 1);
		old.putInt("zPos", 1);
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(1, 1), new Chunk(old, null, null, CompressionType.ZLIB, 5));
		chunks.put(idx(2, 2), Chunk.of(DV, 2, 2).regionOnly());
		write(0, 0, chunks);
		var before = readAllRaw(region(0, 0));
		RegionChanges plan = swap(1, 1, 2, 2).changes();
		assertEquals(1, plan.problems().size(), plan.problems().toString());
		assertTrue(plan.problems().getFirst().contains("DataVersion 2000"), plan.problems().toString());
		assertEquals(List.of(), plan.changes());
		for (int i = 0; i < 1024; i++) {
			assertSameSlot(before[i], readAllRaw(region(0, 0))[i], "slot " + i);
		}
	}

	@Test
	void refusesUnreadableChunks() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(1, 1), Chunk.of(DV, 1, 1).regionOnly());
		chunks.put(idx(2, 2), Chunk.of(DV, 2, 2).regionOnly());
		chunks.put(idx(3, 3), Chunk.of(DV, 3, 3).regionOnly());
		write(0, 0, chunks);
		byte[] bytes = Files.readAllBytes(region(0, 0));
		int index = idx(2, 2);
		int location = ((bytes[index * 4] & 0xFF) << 24) | ((bytes[index * 4 + 1] & 0xFF) << 16)
				| ((bytes[index * 4 + 2] & 0xFF) << 8) | (bytes[index * 4 + 3] & 0xFF);
		int start = (location >>> 8) * RegionFormat.SECTOR_BYTES + RegionFormat.CHUNK_HEADER_BYTES;
		for (int i = 0; i < 30; i++) {
			bytes[start + i] = (byte) 0xCD;
		}
		Files.write(region(0, 0), bytes);
		RegionChanges plan = swap(1, 1, 2, 2).changes();
		assertEquals(1, plan.problems().size(), plan.problems().toString());
		assertEquals(List.of(), plan.changes());

		// a damaged location entry of a bystander in a file that has to be rewritten
		World other = World.create(tmp.resolve("other"));
		Map<Integer, Chunk> map = new HashMap<>();
		map.put(idx(1, 1), Chunk.of(DV, 1, 1).regionOnly());
		map.put(idx(2, 2), Chunk.of(DV, 2, 2).regionOnly());
		map.put(idx(3, 3), Chunk.of(DV, 3, 3).regionOnly());
		WriteOpsSupport.writeRegion(other, 0, 0, map);
		byte[] header = Files.readAllBytes(regionFile(other.folders().region(), 0, 0));
		int broken = (1000 << 8) | 1;
		int slot = idx(3, 3) * 4;
		header[slot] = (byte) (broken >>> 24);
		header[slot + 1] = (byte) (broken >>> 16);
		header[slot + 2] = (byte) (broken >>> 8);
		header[slot + 3] = (byte) broken;
		Files.write(regionFile(other.folders().region(), 0, 0), header);
		RegionChanges bystander = new SwapOperation(other.folders(), new ChunkCoord(1, 1), new ChunkCoord(2, 2), LIMITS)
				.changes();
		assertEquals(1, bystander.problems().size(), bystander.problems().toString());
	}

	@Test
	void invalidArguments() {
		assertThrows(IllegalArgumentException.class, () -> swap(1, 1, 1, 1));
		assertThrows(IllegalArgumentException.class, () -> swap(0, 0, 100_000_000, 0));
		assertThrows(NullPointerException.class, () -> new SwapOperation(world.folders(), null, new ChunkCoord(0, 0),
				LIMITS));
	}

	@Test
	void twoEmptyPositionsAreNothingToDo() throws Exception {
		RegionChanges plan = swap(1, 1, 2, 2).changes();
		assertEquals(List.of(), plan.changes());
		assertEquals(List.of(), plan.problems());
		assertEquals(0, plan.chunksAffected());
	}
}
