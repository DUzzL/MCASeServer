package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.OpsTestSupport.assertSameSlot;
import static de.mcaseserver.core.ops.OpsTestSupport.readAllRaw;
import static de.mcaseserver.core.ops.OpsTestSupport.set;
import static de.mcaseserver.core.ops.WriteOpsSupport.apply;
import static de.mcaseserver.core.ops.WriteOpsSupport.idx;
import static de.mcaseserver.core.ops.WriteOpsSupport.regionFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.WritableChunks;
import de.mcaseserver.core.nbt.Tag.ByteArrayTag;
import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.ops.WriteOpsSupport.Chunk;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkSet;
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

class DefragmentOperationTest {
	private static final int DV = WritableChunks.DV_26_3;
	private static final RegionCoord R = new RegionCoord(0, 0);

	@TempDir
	Path tmp;
	World world;

	@BeforeEach
	void setUp() throws IOException {
		world = World.create(tmp);
	}

	private DefragmentOperation op() {
		return new DefragmentOperation(world.folders(), LIMITS);
	}

	private Path region() {
		return regionFile(world.folders().region(), 0, 0);
	}

	private void writeChunks() throws IOException {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0).compressed(CompressionType.GZIP));
		chunks.put(idx(1, 0), Chunk.of(DV, 1, 0).compressed(CompressionType.LZ4));
		chunks.put(idx(20, 7), Chunk.of(DV, 20, 7));
		chunks.put(idx(31, 31), Chunk.of(DV, 31, 31).compressed(CompressionType.NONE));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
	}

	@Test
	void compactsAFragmentedFile() throws Exception {
		writeChunks();
		WriteOpsSupport.fragment(region(), 3);
		var before = readAllRaw(region());
		long sizeBefore = Files.size(region());

		RegionChanges plan = op().changesFor(R, ChunkSet.FULL);
		assertEquals(List.of(), plan.problems());
		assertEquals(1, plan.effects().size(), "only the fragmented file");
		assertEquals(4, plan.chunksAffected());
		apply(world, plan);

		assertTrue(Files.size(region()) < sizeBefore);
		var after = readAllRaw(region());
		for (int i = 0; i < 1024; i++) {
			assertSameSlot(before[i], after[i], "slot " + i);
		}
		// no gaps: the sectors follow each other
		try (RegionFileReader reader = RegionFileReader.open(region(), LIMITS)) {
			int expected = 2;
			for (int i = 0; i < 1024; i++) {
				if (reader.header().isAllocated(i)) {
					assertEquals(expected, reader.header().sectorOffset(i), "slot " + i);
					expected += reader.header().sectorCount(i);
				}
			}
			assertEquals(expected * RegionFormat.SECTOR_BYTES, Files.size(region()));
		}
	}

	@Test
	void aCompactFileIsLeftAlone() throws Exception {
		writeChunks();
		RegionChanges plan = op().changesFor(R, ChunkSet.FULL);
		assertEquals(List.of(), plan.changes());
		assertEquals(List.of(), plan.effects());
		assertEquals(List.of(), plan.problems());
		assertEquals(0, plan.chunksAffected());
	}

	@Test
	void everythingWithoutASelectionOrFilesIsNothing() throws Exception {
		writeChunks();
		WriteOpsSupport.fragment(region(), 2);
		assertEquals(List.of(), op().changesFor(R, new ChunkSet()).changes());
		assertEquals(List.of(), op().changesFor(new RegionCoord(4, 4), ChunkSet.FULL).changes());
		assertEquals(1, OpsTestSupport.writes(op().changesFor(R, set(5))).size(), "one selected chunk is enough");
	}

	@Test
	void defragmentsAllThreeFiles() throws Exception {
		writeChunks();
		WriteOpsSupport.fragment(region(), 2);
		WriteOpsSupport.fragment(regionFile(world.folders().entities(), 0, 0), 1);
		WriteOpsSupport.fragment(regionFile(world.folders().poi(), 0, 0), 4);
		RegionChanges plan = op().changesFor(R, ChunkSet.FULL);
		assertEquals(3, plan.effects().size());
		assertEquals(3, OpsTestSupport.writes(plan).size());
		apply(world, plan);
		for (Path file : List.of(region(), regionFile(world.folders().entities(), 0, 0),
				regionFile(world.folders().poi(), 0, 0))) {
			try (RegionFileReader reader = RegionFileReader.open(file, LIMITS)) {
				assertTrue(reader.headerProblems().isEmpty());
				assertEquals(2, reader.header().sectorOffset(0), "the first chunk starts right after the header");
			}
		}
	}

	@Test
	void externalFilesStayWhereTheyAre() throws Exception {
		Chunk big = Chunk.of(DV, 0, 0).compressed(CompressionType.NONE).regionOnly();
		byte[] padding = new byte[1_200_000];
		new Random(9).nextBytes(padding);
		big.region().put("padding", new ByteArrayTag(padding));
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(0, big);
		chunks.put(5, Chunk.of(DV, 5, 0).regionOnly());
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		WriteOpsSupport.fragment(region(), 3);
		Path mcc = world.folders().region().resolve("c.0.0.mcc");
		byte[] mccBefore = Files.readAllBytes(mcc);

		RegionChanges plan = op().changesFor(R, ChunkSet.FULL);
		assertEquals(List.of(), plan.problems());
		assertEquals(1, OpsTestSupport.writes(plan).size(), "the external file is not rewritten");
		assertEquals(List.of(), OpsTestSupport.deletes(plan));
		apply(world, plan);
		assertEquals(0, java.util.Arrays.compare(mccBefore, Files.readAllBytes(mcc)));
		assertEquals(1_200_000, WriteOpsSupport.read(region(), 0).getByteArray("padding").length);
	}

	@Test
	void unreadableSlotsMakeTheRegionAProblem() throws Exception {
		writeChunks();
		WriteOpsSupport.fragment(region(), 3);
		byte[] bytes = Files.readAllBytes(region());
		int location = (5000 << 8) | 1;
		int slot = idx(20, 7) * 4;
		bytes[slot] = (byte) (location >>> 24);
		bytes[slot + 1] = (byte) (location >>> 16);
		bytes[slot + 2] = (byte) (location >>> 8);
		bytes[slot + 3] = (byte) location;
		Files.write(region(), bytes);
		RegionChanges plan = op().changesFor(R, ChunkSet.FULL);
		assertEquals(1, plan.problems().size(), plan.problems().toString());
		assertEquals(List.of(), plan.changes());
	}

	@Test
	void customCompressionCannotBeCarriedOver() throws Exception {
		writeChunks();
		WriteOpsSupport.fragment(region(), 3);
		byte[] bytes = Files.readAllBytes(region());
		int slot = idx(1, 0) * 4;
		int location = ((bytes[slot] & 0xFF) << 24) | ((bytes[slot + 1] & 0xFF) << 16) | ((bytes[slot + 2] & 0xFF) << 8)
				| (bytes[slot + 3] & 0xFF);
		bytes[(location >>> 8) * RegionFormat.SECTOR_BYTES + 4] = 127;
		Files.write(region(), bytes);
		RegionChanges plan = op().changesFor(R, ChunkSet.FULL);
		assertEquals(1, plan.problems().size(), plan.problems().toString());
		assertTrue(plan.problems().getFirst().contains("custom compression"), plan.problems().toString());
	}

	@Test
	void truncatedFilesAreReported() throws Exception {
		writeChunks();
		Files.write(region(), new byte[10]);
		RegionChanges plan = op().changesFor(R, ChunkSet.FULL);
		assertEquals(1, plan.problems().size());
		assertEquals(List.of(), plan.changes());
	}
}
