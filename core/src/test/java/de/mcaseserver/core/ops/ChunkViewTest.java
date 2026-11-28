package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.WriteOpsSupport.idx;
import static de.mcaseserver.core.ops.WriteOpsSupport.regionFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.WritableChunks;
import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.ops.WriteOpsSupport.Chunk;
import de.mcaseserver.core.region.ChunkCompression;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkCoord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChunkViewTest {
	private static final int DV = WritableChunks.DV_26_3;

	@TempDir
	Path tmp;
	World world;

	@BeforeEach
	void setUp() throws IOException {
		world = World.create(tmp);
	}

	private ChunkView view(int x, int z) throws IOException {
		return ChunkView.load(world.folders(), new ChunkCoord(x, z), LIMITS);
	}

	private Path regionPath() {
		return regionFile(world.folders().region(), 0, 0);
	}

	@Test
	void missingFilesAndSlotsAreAbsent() throws Exception {
		ChunkView none = view(3, 4);
		for (ChunkView.Part part : new ChunkView.Part[] {none.region(), none.entities(), none.poi()}) {
			assertFalse(part.exists());
			assertEquals(ChunkEditOperation.ABSENT, part.hash());
			assertNull(part.compression());
			assertNull(part.root());
			assertNull(part.problem());
			assertEquals(0, part.timestamp());
			assertFalse(part.external());
		}
		assertEquals(new ChunkCoord(3, 4), none.chunk());

		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		ChunkView other = view(1, 0);
		assertFalse(other.region().exists());
		assertFalse(other.entities().exists());
	}

	@Test
	void healthyPartsAreDecoded() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(2, 3), Chunk.of(DV, 2, 3).compressed(CompressionType.LZ4).stamped(1234));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		ChunkView view = view(2, 3);
		assertTrue(view.region().exists());
		assertEquals(WritableChunks.region(DV, 2, 3), view.region().root());
		assertEquals(WritableChunks.entities(DV, 2, 3), view.entities().root());
		assertEquals(WritableChunks.poi(DV, 2, 3), view.poi().root());
		assertEquals(CompressionType.LZ4, view.region().compression());
		assertEquals(1234, view.region().timestamp());
		assertFalse(view.region().external());
		assertNull(view.region().problem());
		assertNotNull(view.region().hash());
		assertEquals(64, view.region().hash().length());
		assertFalse(view.region().hash().equals(view.entities().hash()));
	}

	@Test
	void validStreamWithGarbageNbtIsReportedNotThrown() throws Exception {
		Slot[] slots = OpsTestSupport.emptySlots();
		byte[] garbage = {10, 0, 0, 99, 99, 99, 1, 2, 3};
		slots[idx(1, 1)] = new Slot(CompressionType.ZLIB, ChunkCompression.compress(CompressionType.ZLIB, garbage), 77);
		OpsTestSupport.writeRegion(world.folders().region(), 0, 0, slots);
		ChunkView view = view(1, 1);
		assertTrue(view.region().exists());
		assertNull(view.region().root());
		assertNotNull(view.region().problem());
		assertTrue(view.region().problem().contains("NBT_INVALID"), view.region().problem());
		assertEquals(CompressionType.ZLIB, view.region().compression());
		assertEquals(77, view.region().timestamp());
		assertFalse(view.region().hash().startsWith("unreadable:"));
	}

	@Test
	void brokenCompressionStreamIsReported() throws Exception {
		Slot[] slots = OpsTestSupport.emptySlots();
		slots[idx(1, 1)] = new Slot(CompressionType.ZLIB, new byte[] {1, 2, 3, 4, 5, 6, 7}, 5);
		OpsTestSupport.writeRegion(world.folders().region(), 0, 0, slots);
		ChunkView view = view(1, 1);
		assertTrue(view.region().exists());
		assertNull(view.region().root());
		assertTrue(view.region().problem().contains("DECOMPRESSION_FAILED"), view.region().problem());
	}

	@Test
	void unusableSlotHeaderIsReportedWithAnUnreadableHash() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(1, 1), Chunk.of(DV, 1, 1).regionOnly().stamped(55));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		byte[] bytes = Files.readAllBytes(regionPath());
		int index = idx(1, 1);
		int location = ((bytes[index * 4] & 0xFF) << 24) | ((bytes[index * 4 + 1] & 0xFF) << 16)
				| ((bytes[index * 4 + 2] & 0xFF) << 8) | (bytes[index * 4 + 3] & 0xFF);
		int offset = (location >>> 8) * RegionFormat.SECTOR_BYTES;
		bytes[offset] = 0x7f;
		bytes[offset + 1] = (byte) 0xff;
		bytes[offset + 2] = (byte) 0xff;
		bytes[offset + 3] = (byte) 0xff;
		Files.write(regionPath(), bytes);

		ChunkView view = view(1, 1);
		assertTrue(view.region().exists());
		assertNull(view.region().root());
		assertNull(view.region().compression());
		assertTrue(view.region().problem().contains("BAD_LENGTH"), view.region().problem());
		assertTrue(view.region().hash().startsWith("unreadable:BAD_LENGTH"), view.region().hash());
		assertEquals(55, view.region().timestamp());
		assertEquals(view.region().hash(), view(1, 1).region().hash(), "hash is stable");
	}

	@Test
	void customCompressionIsReported() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(1, 1), Chunk.of(DV, 1, 1).regionOnly());
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		byte[] bytes = Files.readAllBytes(regionPath());
		int index = idx(1, 1);
		int location = ((bytes[index * 4] & 0xFF) << 24) | ((bytes[index * 4 + 1] & 0xFF) << 16)
				| ((bytes[index * 4 + 2] & 0xFF) << 8) | (bytes[index * 4 + 3] & 0xFF);
		bytes[(location >>> 8) * RegionFormat.SECTOR_BYTES + 4] = 127;
		Files.write(regionPath(), bytes);

		ChunkView view = view(1, 1);
		assertTrue(view.region().exists());
		assertNull(view.region().root());
		assertEquals(CompressionType.CUSTOM, view.region().compression());
		assertNotNull(view.region().problem());
	}

	@Test
	void missingExternalFileIsReported() throws Exception {
		BigChunk.writeBig(world);
		Files.delete(world.folders().region().resolve(RegionFormat.externalFileName(1, 1)));
		ChunkView view = view(1, 1);
		assertTrue(view.region().exists());
		assertNull(view.region().root());
		assertTrue(view.region().problem().contains("EXTERNAL_UNAVAILABLE"), view.region().problem());
		assertTrue(view.region().hash().startsWith("unreadable:EXTERNAL_UNAVAILABLE"), view.region().hash());
	}

	@Test
	void externalChunkIsMarkedExternal() throws Exception {
		BigChunk.writeBig(world);
		ChunkView view = view(1, 1);
		assertTrue(view.region().external());
		assertNull(view.region().problem());
		assertNotNull(view.region().root());
	}

	@Test
	void truncatedRegionFileIsReportedAsAbsentWithAProblem() throws Exception {
		Files.write(regionPath(), new byte[100]);
		ChunkView view = view(0, 0);
		assertFalse(view.region().exists());
		assertEquals(ChunkEditOperation.ABSENT, view.region().hash());
		assertNotNull(view.region().problem());
	}

	@Test
	void emptyRegionFileHasNoChunks() throws Exception {
		Files.write(regionPath(), new byte[0]);
		ChunkView view = view(0, 0);
		assertFalse(view.region().exists());
		assertNull(view.region().problem());
	}

	/** Writes one chunk at (1,1) that is stored in an .mcc file. */
	private static final class BigChunk {
		static void writeBig(World world) throws IOException {
			var region = WritableChunks.region(DV, 1, 1);
			byte[] blob = new byte[1_100_000];
			new java.util.Random(3).nextBytes(blob);
			region.putByteArray("blob", blob);
			Map<Integer, Chunk> chunks = new HashMap<>();
			chunks.put(idx(1, 1), new Chunk(region, null, null, CompressionType.NONE, 9));
			WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		}
	}
}
