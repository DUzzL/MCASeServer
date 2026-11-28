package de.mcaseserver.core.region;

import static de.mcaseserver.core.region.RegionTestSupport.SECTOR;
import static de.mcaseserver.core.region.RegionTestSupport.chunkAt;
import static de.mcaseserver.core.region.RegionTestSupport.emptySlots;
import static de.mcaseserver.core.region.RegionTestSupport.slotAt;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.region.ChunkProblem.Kind;
import de.mcaseserver.core.region.ChunkReadResult.Absent;
import de.mcaseserver.core.region.ChunkReadResult.Decoded;
import de.mcaseserver.core.region.ChunkReadResult.Failed;
import de.mcaseserver.core.region.ChunkReadResult.Raw;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class RegionRoundTripTest {
	private static final int RX = -3;
	private static final int RZ = 5;

	private static int timestampOf(int index) {
		return 1_700_000_000 + index * 7;
	}

	/** Reads every slot and compares with the slots that were written. */
	private static void assertRegionMatches(Path file, int rx, int rz, Slot[] slots) throws IOException {
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertNull(reader.fileProblem());
			assertTrue(reader.headerProblems().isEmpty(), () -> reader.headerProblems().toString());
			assertEquals(rx, reader.regionX());
			assertEquals(rz, reader.regionZ());
			int allocated = 0;
			for (int i = 0; i < slots.length; i++) {
				Slot slot = slots[i];
				if (slot == null) {
					assertInstanceOf(Absent.class, reader.read(i), "slot " + i);
					assertInstanceOf(Absent.class, reader.readRaw(i), "raw slot " + i);
					continue;
				}
				allocated++;
				Decoded decoded = assertInstanceOf(Decoded.class, reader.read(i), "slot " + i);
				assertEquals(chunkAt(rx, rz, i, 7L), decoded.root(), "root of slot " + i);
				assertEquals(slot.compression(), decoded.compression());
				assertFalse(decoded.external());
				assertEquals(slot.timestamp(), decoded.timestamp());
				assertEquals(slot.timestamp(), reader.header().timestamp(i));
				Raw raw = assertInstanceOf(Raw.class, reader.readRaw(i), "raw slot " + i);
				assertEquals(slot.compression(), raw.compression());
				assertFalse(raw.external());
				assertEquals(slot.timestamp(), raw.timestamp());
				assertArrayEquals(slot.data(), raw.data(), "compressed bytes of slot " + i);
			}
			assertEquals(allocated, reader.header().allocatedCount());
		}
	}

	@ParameterizedTest
	@EnumSource(value = CompressionType.class, names = "CUSTOM", mode = EnumSource.Mode.EXCLUDE)
	void everyWritableCompressionRoundTrips(CompressionType type, @TempDir Path dir) throws IOException {
		Slot[] slots = emptySlots();
		for (int i = 0; i < slots.length; i += 13) {
			slots[i] = slotAt(RX, RZ, i, type, timestampOf(i));
		}
		slots[1023] = slotAt(RX, RZ, 1023, type, timestampOf(1023));
		Path file = RegionTestSupport.writeRegion(dir, RX, RZ, slots);
		assertRegionMatches(file, RX, RZ, slots);
	}

	@Test
	void mixedCompressionsInOneRegion(@TempDir Path dir) throws IOException {
		Slot[] slots = emptySlots();
		for (int i = 0; i < 64; i++) {
			slots[i * 16] = slotAt(0, 0, i * 16, RegionTestSupport.WRITABLE[i % 4], timestampOf(i));
		}
		Path file = RegionTestSupport.writeRegion(dir, 0, 0, slots);
		assertRegionMatches(file, 0, 0, slots);
	}

	@Test
	void timestampExtremesArePreserved(@TempDir Path dir) throws IOException {
		int[] timestamps = {0, 1, -1, Integer.MAX_VALUE, Integer.MIN_VALUE, 0x7F000000, 0x80000000};
		Slot[] slots = emptySlots();
		for (int i = 0; i < timestamps.length; i++) {
			slots[i] = slotAt(1, -1, i, CompressionType.ZLIB, timestamps[i]);
		}
		Path file = RegionTestSupport.writeRegion(dir, 1, -1, slots);
		assertRegionMatches(file, 1, -1, slots);
	}

	@Test
	void emptyRegionHasOnlyAHeader(@TempDir Path dir) throws IOException {
		byte[] bytes = RegionTestSupport.regionBytes(emptySlots(), null);
		assertEquals(RegionFormat.HEADER_BYTES, bytes.length);
		for (byte b : bytes) {
			assertEquals(0, b);
		}
		Path file = RegionTestSupport.writeBytes(dir, 0, 0, bytes);
		assertRegionMatches(file, 0, 0, emptySlots());
	}

	@Test
	void sparseRegionWithOnlyFirstSlot(@TempDir Path dir) throws IOException {
		Slot[] slots = emptySlots();
		slots[0] = slotAt(0, 0, 0, CompressionType.ZLIB, 11);
		assertRegionMatches(RegionTestSupport.writeRegion(dir, 0, 0, slots), 0, 0, slots);
	}

	@Test
	void sparseRegionWithOnlyLastSlot(@TempDir Path dir) throws IOException {
		Slot[] slots = emptySlots();
		slots[1023] = slotAt(-1, -1, 1023, CompressionType.LZ4, 22);
		assertRegionMatches(RegionTestSupport.writeRegion(dir, -1, -1, slots), -1, -1, slots);
	}

	@Test
	void sparseRegionWithEveryOtherSlot(@TempDir Path dir) throws IOException {
		for (int parity = 0; parity < 2; parity++) {
			Slot[] slots = emptySlots();
			for (int i = parity; i < slots.length; i += 2) {
				slots[i] = slotAt(2, 2, i, RegionTestSupport.WRITABLE[i % 4], timestampOf(i));
			}
			Path sub = Files.createDirectory(dir.resolve("p" + parity));
			assertRegionMatches(RegionTestSupport.writeRegion(sub, 2, 2, slots), 2, 2, slots);
		}
	}

	@Test
	void fullyPopulatedRegion(@TempDir Path dir) throws IOException {
		Slot[] slots = emptySlots();
		for (int i = 0; i < slots.length; i++) {
			slots[i] = slotAt(-58_594, 58_594, i, CompressionType.ZLIB, timestampOf(i));
		}
		assertRegionMatches(RegionTestSupport.writeRegion(dir, -58_594, 58_594, slots), -58_594, 58_594, slots);
	}

	@Test
	void layoutIsDenseSectorAlignedAndInIndexOrder(@TempDir Path dir) throws IOException {
		Slot[] slots = emptySlots();
		for (int i = 3; i < 1024; i += 97) {
			slots[i] = slotAt(0, 0, i, CompressionType.NONE, 5);
		}
		byte[] bytes = RegionTestSupport.regionBytes(slots, null);
		assertEquals(0, bytes.length % SECTOR);
		int expectedSector = 2;
		for (int i = 0; i < 1024; i++) {
			if (slots[i] == null) {
				assertEquals(0, RegionTestSupport.getInt(bytes, i * 4));
				continue;
			}
			int location = RegionTestSupport.getInt(bytes, i * 4);
			assertEquals(expectedSector, location >>> 8, "offset of " + i);
			int expectedCount = (slots[i].data().length + RegionFormat.CHUNK_HEADER_BYTES + SECTOR - 1) / SECTOR;
			assertEquals(expectedCount, location & 0xFF, "count of " + i);
			expectedSector += expectedCount;
		}
		assertEquals((long) expectedSector * SECTOR, bytes.length);
	}

	@Test
	void readByAbsoluteChunkCoordinatesUsesNegativeModulo(@TempDir Path dir) throws IOException {
		Slot[] slots = emptySlots();
		slots[1023] = slotAt(-1, -1, 1023, CompressionType.ZLIB, 1);
		slots[0] = slotAt(-1, -1, 0, CompressionType.ZLIB, 2);
		Path file = RegionTestSupport.writeRegion(dir, -1, -1, slots);
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			Decoded last = assertInstanceOf(Decoded.class, reader.read(-1, -1));
			assertEquals(-1, last.root().getInt("xPos", 0));
			assertEquals(-1, last.root().getInt("zPos", 0));
			Decoded first = assertInstanceOf(Decoded.class, reader.read(-32, -32));
			assertEquals(-32, first.root().getInt("xPos", 0));
			assertEquals(-32, first.root().getInt("zPos", 0));
			assertInstanceOf(Absent.class, reader.read(-2, -1));
		}
	}

	@Test
	void readerRejectsOutOfRangeSlotIndex(@TempDir Path dir) throws IOException {
		Path file = RegionTestSupport.writeBytes(dir, 0, 0, RegionTestSupport.regionBytes(emptySlots(), null));
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertThrows(IndexOutOfBoundsException.class, () -> reader.read(-1));
			assertThrows(IndexOutOfBoundsException.class, () -> reader.read(1024));
			assertThrows(IndexOutOfBoundsException.class, () -> reader.readRaw(-1));
			assertThrows(IndexOutOfBoundsException.class, () -> reader.readRaw(1024));
		}
	}

	@Test
	void writerRejectsInvalidInput() {
		assertThrows(IllegalArgumentException.class,
				() -> RegionFileWriter.write(new Slot[1023], new ByteArrayOutputStream(), null));
		Slot[] custom = emptySlots();
		custom[4] = new Slot(CompressionType.CUSTOM, new byte[3], 0);
		assertThrows(IllegalArgumentException.class,
				() -> RegionFileWriter.write(custom, new ByteArrayOutputStream(), null));
		assertThrows(NullPointerException.class, () -> new Slot(null, new byte[0], 0));
		assertThrows(NullPointerException.class, () -> new Slot(CompressionType.NONE, null, 0));
		Slot[] oversized = emptySlots();
		oversized[0] = new Slot(CompressionType.NONE, new byte[RegionFormat.MAX_INTERNAL_SECTORS * SECTOR], 0);
		assertThrows(IOException.class, () -> RegionFileWriter.write(oversized, new ByteArrayOutputStream(), null));
	}

	@Test
	void internalExternalBoundaryIs255Sectors(@TempDir Path dir) throws IOException {
		int maxStream = RegionFormat.MAX_INTERNAL_SECTORS * SECTOR - RegionFormat.CHUNK_HEADER_BYTES;
		byte[] fits = new byte[maxStream];
		new Random(1).nextBytes(fits);
		byte[] spills = new byte[maxStream + 1];
		new Random(2).nextBytes(spills);

		Slot[] internal = emptySlots();
		internal[0] = new Slot(CompressionType.NONE, fits, 9);
		AtomicInteger sinkCalls = new AtomicInteger();
		byte[] internalBytes = RegionTestSupport.regionBytes(internal, (i, d) -> sinkCalls.incrementAndGet());
		assertEquals(0, sinkCalls.get());
		assertEquals(255, RegionTestSupport.sectorCount(internalBytes, 0));
		Path internalFile = RegionTestSupport.writeBytes(dir, 0, 0, internalBytes);
		try (RegionFileReader reader = RegionFileReader.open(internalFile, RegionReadLimits.DEFAULT)) {
			Raw raw = assertInstanceOf(Raw.class, reader.readRaw(0));
			assertFalse(raw.external());
			assertArrayEquals(fits, raw.data());
		}

		Slot[] external = emptySlots();
		external[0] = new Slot(CompressionType.NONE, spills, 9);
		Path sub = Files.createDirectory(dir.resolve("ext"));
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		int count = RegionFileWriter.write(external, out, RegionTestSupport.externalSink(sub, 0, 0));
		assertEquals(1, count);
		assertEquals(1, RegionTestSupport.sectorCount(out.toByteArray(), 0));
		assertEquals(3 * SECTOR, out.size());
		assertArrayEquals(spills, Files.readAllBytes(sub.resolve("c.0.0.mcc")));
	}

	// ---- external chunks ---------------------------------------------------------------------------------------

	private static final int EXT_RX = -2;
	private static final int EXT_RZ = 3;
	private static final int EXT_INDEX = 37;
	/** Region (-2, 3), index 37 (x=5, z=1) is chunk (-59, 97). */
	private static final String EXT_NAME = "c.-59.97.mcc";

	private static CompoundTag bigChunk() {
		CompoundTag root = chunkAt(EXT_RX, EXT_RZ, EXT_INDEX, 7L);
		byte[] payload = new byte[1_200_000];
		new Random(99).nextBytes(payload);
		root.putByteArray("payload", payload);
		return root;
	}

	/** Region with one small chunk at slot 0 and one oversized (external) chunk at slot 37. */
	private static Path writeExternalRegion(Path dir) throws IOException {
		Slot[] slots = emptySlots();
		slots[0] = slotAt(EXT_RX, EXT_RZ, 0, CompressionType.ZLIB, 1);
		slots[EXT_INDEX] = RegionFileWriter.encode(bigChunk(), CompressionType.NONE, 1234, NbtLimits.DEFAULT);
		assertTrue(slots[EXT_INDEX].data().length > RegionFormat.MAX_INTERNAL_SECTORS * SECTOR);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		// The sink names the file with absolute chunk coordinates derived from region coordinates and index.
		int count = RegionFileWriter.write(slots, out, (index, data) -> {
			int chunkX = EXT_RX * 32 + (index & 31);
			int chunkZ = EXT_RZ * 32 + (index >> 5);
			Files.write(dir.resolve("c." + chunkX + "." + chunkZ + ".mcc"), data);
		});
		assertEquals(1, count);
		return RegionTestSupport.writeBytes(dir, EXT_RX, EXT_RZ, out.toByteArray());
	}

	private static void assertSmallChunkStillReadable(RegionFileReader reader) {
		Decoded small = assertInstanceOf(Decoded.class, reader.read(0));
		assertEquals(chunkAt(EXT_RX, EXT_RZ, 0, 7L), small.root());
	}

	@Test
	void externalChunkRoundTrips(@TempDir Path dir) throws IOException {
		Path file = writeExternalRegion(dir);
		Path mcc = dir.resolve(EXT_NAME);
		assertTrue(Files.isRegularFile(mcc));
		// Region file: header, the small chunk and one stub sector for the external chunk.
		try (RegionFileReader sizes = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertEquals((2L + sizes.header().sectorCount(0) + 1) * SECTOR, Files.size(file));
		}
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertTrue(reader.headerProblems().isEmpty());
			assertEquals(1, reader.header().sectorCount(EXT_INDEX));
			Decoded decoded = assertInstanceOf(Decoded.class, reader.read(EXT_INDEX));
			assertTrue(decoded.external());
			assertEquals(CompressionType.NONE, decoded.compression());
			assertEquals(1234, decoded.timestamp());
			assertEquals(bigChunk(), decoded.root());
			Raw raw = assertInstanceOf(Raw.class, reader.readRaw(EXT_INDEX));
			assertTrue(raw.external());
			assertArrayEquals(Files.readAllBytes(mcc), raw.data());
			assertSmallChunkStillReadable(reader);
		}
	}

	@Test
	void missingExternalFileIsReported(@TempDir Path dir) throws IOException {
		Path file = writeExternalRegion(dir);
		Files.delete(dir.resolve(EXT_NAME));
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertExternalUnavailable(reader.read(EXT_INDEX));
			assertExternalUnavailable(reader.readRaw(EXT_INDEX));
			assertSmallChunkStillReadable(reader);
		}
	}

	@Test
	void externalFileNamedWithRegionRelativeCoordinatesIsNotUsed(@TempDir Path dir) throws IOException {
		Path file = writeExternalRegion(dir);
		Files.move(dir.resolve(EXT_NAME), dir.resolve("c.5.1.mcc"));
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertExternalUnavailable(reader.read(EXT_INDEX));
		}
	}

	@Test
	void externalFileLargerThanLimitIsRejected(@TempDir Path dir) throws IOException {
		Path file = writeExternalRegion(dir);
		long size = Files.size(dir.resolve(EXT_NAME));
		RegionReadLimits small = new RegionReadLimits(1000, 32 << 20, NbtLimits.DEFAULT);
		RegionReadLimits justBelow = new RegionReadLimits(size - 1, 32 << 20, NbtLimits.DEFAULT);
		RegionReadLimits exact = new RegionReadLimits(size, 32 << 20, NbtLimits.DEFAULT);
		try (RegionFileReader reader = RegionFileReader.open(file, small)) {
			assertExternalUnavailable(reader.read(EXT_INDEX));
			assertSmallChunkStillReadable(reader);
		}
		try (RegionFileReader reader = RegionFileReader.open(file, justBelow)) {
			assertExternalUnavailable(reader.readRaw(EXT_INDEX));
		}
		try (RegionFileReader reader = RegionFileReader.open(file, exact)) {
			assertInstanceOf(Decoded.class, reader.read(EXT_INDEX));
		}
	}

	@Test
	void externalFileThatIsADirectoryIsRejected(@TempDir Path dir) throws IOException {
		Path file = writeExternalRegion(dir);
		Files.delete(dir.resolve(EXT_NAME));
		Files.createDirectory(dir.resolve(EXT_NAME));
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertExternalUnavailable(reader.read(EXT_INDEX));
			assertExternalUnavailable(reader.readRaw(EXT_INDEX));
			assertSmallChunkStillReadable(reader);
		}
	}

	@Test
	void externalFileThatIsASymlinkIsRejected(@TempDir Path dir) throws IOException {
		Path file = writeExternalRegion(dir);
		Path target = dir.resolve("target.bin");
		Files.move(dir.resolve(EXT_NAME), target);
		try {
			Files.createSymbolicLink(dir.resolve(EXT_NAME), target.getFileName());
		} catch (UnsupportedOperationException | IOException | SecurityException e) {
			assumeTrue(false, "symbolic links not available: " + e);
		}
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertExternalUnavailable(reader.read(EXT_INDEX));
			assertExternalUnavailable(reader.readRaw(EXT_INDEX));
			assertSmallChunkStillReadable(reader);
		}
	}

	@Test
	void emptyExternalFileFailsWithoutThrowing(@TempDir Path dir) throws IOException {
		Path file = writeExternalRegion(dir);
		Files.write(dir.resolve(EXT_NAME), new byte[0]);
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertInstanceOf(Failed.class, reader.read(EXT_INDEX));
			assertSmallChunkStillReadable(reader);
		}
	}

	@Test
	void externalFlagOnSmallChunkLooksUpMccFile(@TempDir Path dir) throws IOException {
		// A hand-flagged external chunk pointing to a valid compressed stream stored in the .mcc file.
		Slot[] slots = emptySlots();
		slots[5] = slotAt(0, 0, 5, CompressionType.ZLIB, 77);
		byte[] bytes = RegionTestSupport.regionBytes(slots, null);
		int pos = RegionTestSupport.chunkPosition(bytes, 5);
		bytes[pos + 4] = (byte) (bytes[pos + 4] | RegionFormat.EXTERNAL_FLAG);
		Path file = RegionTestSupport.writeBytes(dir, 0, 0, bytes);
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertExternalUnavailable(reader.read(5));
			Files.write(dir.resolve("c.5.0.mcc"), slots[5].data());
			Decoded decoded = assertInstanceOf(Decoded.class, reader.read(5));
			assertTrue(decoded.external());
			assertEquals(chunkAt(0, 0, 5, 7L), decoded.root());
		}
	}

	private static void assertExternalUnavailable(ChunkReadResult result) {
		Failed failed = assertInstanceOf(Failed.class, result);
		assertEquals(Kind.EXTERNAL_UNAVAILABLE, failed.problem().kind(), failed.problem().detail());
	}
}
