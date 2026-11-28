package de.mcaseserver.core.region;

import static de.mcaseserver.core.region.RegionTestSupport.SECTOR;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NamedTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.nbt.NbtWriter;
import de.mcaseserver.core.region.ChunkProblem.Kind;
import de.mcaseserver.core.region.ChunkReadResult.Decoded;
import de.mcaseserver.core.region.ChunkReadResult.Failed;
import de.mcaseserver.core.region.ChunkReadResult.Raw;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Corrupts one chunk of an otherwise valid region and checks the reported problem and the unaffected slots. */
class RegionCorruptionTest {
	private static final int VICTIM = 1;
	private static final int LAST = 3;
	private static final RegionReadLimits LIMITS = RegionReadLimits.DEFAULT;

	private static Slot[] baseSlots(Slot victim) {
		Slot[] slots = RegionTestSupport.emptySlots();
		for (int i = 0; i <= LAST; i++) {
			slots[i] = RegionTestSupport.tinySlot(i, 0, CompressionType.ZLIB, 100 + i);
		}
		if (victim != null) {
			slots[VICTIM] = victim;
		}
		return slots;
	}

	private static byte[] baseFile() {
		return RegionTestSupport.regionBytes(baseSlots(null), null);
	}

	private static byte[] fileWithVictim(Slot victim) {
		return RegionTestSupport.regionBytes(baseSlots(victim), null);
	}

	private static void assertOthersReadable(RegionFileReader reader, int victim) {
		for (int i = 0; i <= LAST; i++) {
			if (i == victim) {
				continue;
			}
			Decoded decoded = assertInstanceOf(Decoded.class, reader.read(i), "slot " + i);
			assertEquals(RegionTestSupport.tinyChunk(i, 0), decoded.root());
			assertEquals(100 + i, decoded.timestamp());
			assertInstanceOf(Raw.class, reader.readRaw(i), "raw slot " + i);
		}
	}

	private static Failed victimFailure(Path dir, byte[] file, int victim, RegionReadLimits limits) throws IOException {
		Path path = RegionTestSupport.writeBytes(dir, 0, 0, file);
		try (RegionFileReader reader = RegionFileReader.open(path, limits)) {
			Failed failed = assertInstanceOf(Failed.class, reader.read(victim));
			assertEquals(victim, failed.problem().index());
			assertOthersReadable(reader, victim);
			return failed;
		}
	}

	private static Failed victimFailure(Path dir, byte[] file) throws IOException {
		return victimFailure(dir, file, VICTIM, LIMITS);
	}

	private static void assertKind(Kind expected, Failed actual) {
		assertEquals(expected, actual.problem().kind(), actual.problem().detail());
	}

	private static byte[] garbage(long seed, int length, byte... prefix) {
		byte[] data = new byte[Math.max(length, prefix.length)];
		new Random(seed).nextBytes(data);
		System.arraycopy(prefix, 0, data, 0, prefix.length);
		return data;
	}

	// ---- length field ------------------------------------------------------------------------------------------

	@ParameterizedTest
	@ValueSource(ints = {0, -1, -5, Integer.MIN_VALUE, Integer.MAX_VALUE, 0x7FFFFFF0, 1_000_000})
	void invalidLengthFieldIsBadLength(int length, @TempDir Path dir) throws IOException {
		byte[] file = baseFile();
		RegionTestSupport.patchChunkHeader(file, VICTIM, length, CompressionType.ZLIB.id());
		assertKind(Kind.BAD_LENGTH, victimFailure(dir, file));
		Path path = RegionTestSupport.writeBytes(dir, 0, 0, file);
		try (RegionFileReader reader = RegionFileReader.open(path, LIMITS)) {
			assertKind(Kind.BAD_LENGTH, assertInstanceOf(Failed.class, reader.readRaw(VICTIM)));
		}
	}

	@Test
	void lengthFieldBoundaryIsTheEndOfTheChunkSectors(@TempDir Path dir) throws IOException {
		int sectors = RegionTestSupport.sectorCount(baseFile(), VICTIM);
		int maxLength = sectors * SECTOR - 4;
		byte[] ok = baseFile();
		RegionTestSupport.patchChunkHeader(ok, VICTIM, maxLength, CompressionType.ZLIB.id());
		Path path = RegionTestSupport.writeBytes(dir, 0, 0, ok);
		try (RegionFileReader reader = RegionFileReader.open(path, LIMITS)) {
			// The zlib stream ends before the padding, so trailing zero bytes are not an error.
			assertInstanceOf(Decoded.class, reader.read(VICTIM));
			Raw raw = assertInstanceOf(Raw.class, reader.readRaw(VICTIM));
			assertEquals(maxLength - 1, raw.data().length);
		}
		byte[] tooLong = baseFile();
		RegionTestSupport.patchChunkHeader(tooLong, VICTIM, maxLength + 1, CompressionType.ZLIB.id());
		assertKind(Kind.BAD_LENGTH, victimFailure(dir, tooLong));
	}

	@Test
	void lengthFieldMayNotReachIntoTheNextChunksSectors(@TempDir Path dir) throws IOException {
		byte[] file = baseFile();
		int sectors = RegionTestSupport.sectorCount(file, VICTIM);
		RegionTestSupport.patchChunkHeader(file, VICTIM, sectors * SECTOR + 100, CompressionType.ZLIB.id());
		assertKind(Kind.BAD_LENGTH, victimFailure(dir, file));
	}

	@Test
	void chunkHeaderCutOffByEndOfFileIsBadLength(@TempDir Path dir) throws IOException {
		for (int keep : new int[] {1, 3, 4}) {
			byte[] file = baseFile();
			RegionTestSupport.setLocation(file, LAST, RegionTestSupport.getInt(file, LAST * 4) >>> 8, 1);
			int cut = RegionTestSupport.chunkPosition(file, LAST) + keep;
			byte[] truncated = Arrays.copyOf(file, cut);
			assertKind(Kind.BAD_LENGTH, victimFailure(dir, truncated, LAST, LIMITS));
		}
	}

	@Test
	void chunkBodyCutOffByEndOfFileIsBadLength(@TempDir Path dir) throws IOException {
		byte[] file = baseFile();
		RegionTestSupport.setLocation(file, LAST, RegionTestSupport.getInt(file, LAST * 4) >>> 8, 1);
		int cut = RegionTestSupport.chunkPosition(file, LAST) + RegionFormat.CHUNK_HEADER_BYTES + 3;
		assertKind(Kind.BAD_LENGTH, victimFailure(dir, Arrays.copyOf(file, cut), LAST, LIMITS));
	}

	@Test
	void fileCutBeforeTheChunkSectorIsOutOfBounds(@TempDir Path dir) throws IOException {
		byte[] file = baseFile();
		byte[] truncated = Arrays.copyOf(file, RegionTestSupport.chunkPosition(file, LAST));
		assertKind(Kind.OUT_OF_BOUNDS, victimFailure(dir, truncated, LAST, LIMITS));
	}

	@Test
	void shortenedLengthTruncatesTheStream(@TempDir Path dir) throws IOException {
		byte[] file = baseFile();
		int pos = RegionTestSupport.chunkPosition(file, VICTIM);
		int length = RegionTestSupport.getInt(file, pos);
		RegionTestSupport.patchChunkHeader(file, VICTIM, length / 2, CompressionType.ZLIB.id());
		assertKind(Kind.DECOMPRESSION_FAILED, victimFailure(dir, file));
	}

	// ---- compression id ----------------------------------------------------------------------------------------

	@ParameterizedTest
	@ValueSource(ints = {0, 5, 9, 100, 126, 128, 133, 137, 254})
	void unknownCompressionIdIsReported(int id, @TempDir Path dir) throws IOException {
		byte[] file = baseFile();
		RegionTestSupport.patchChunkHeader(file, VICTIM, RegionTestSupport.getInt(file,
				RegionTestSupport.chunkPosition(file, VICTIM)), id);
		assertKind(Kind.UNKNOWN_COMPRESSION, victimFailure(dir, file));
		Path path = RegionTestSupport.writeBytes(dir, 0, 0, file);
		try (RegionFileReader reader = RegionFileReader.open(path, LIMITS)) {
			assertKind(Kind.UNKNOWN_COMPRESSION, assertInstanceOf(Failed.class, reader.readRaw(VICTIM)));
		}
	}

	@Test
	void unknownCompressionIdWithExternalFlagIsReported(@TempDir Path dir) throws IOException {
		byte[] file = baseFile();
		RegionTestSupport.patchChunkHeader(file, VICTIM, 1, 9 | RegionFormat.EXTERNAL_FLAG);
		assertKind(Kind.UNKNOWN_COMPRESSION, victimFailure(dir, file));
	}

	@Test
	void customCompressionCannotBeDecodedButCanBeCopiedRaw(@TempDir Path dir) throws IOException {
		byte[] file = baseFile();
		int pos = RegionTestSupport.chunkPosition(file, VICTIM);
		int length = RegionTestSupport.getInt(file, pos);
		byte[] stream = Arrays.copyOfRange(file, pos + 5, pos + 4 + length);
		RegionTestSupport.patchChunkHeader(file, VICTIM, length, CompressionType.CUSTOM.id());
		assertKind(Kind.CUSTOM_COMPRESSION, victimFailure(dir, file));
		Path path = RegionTestSupport.writeBytes(dir, 0, 0, file);
		try (RegionFileReader reader = RegionFileReader.open(path, LIMITS)) {
			Raw raw = assertInstanceOf(Raw.class, reader.readRaw(VICTIM));
			assertEquals(CompressionType.CUSTOM, raw.compression());
			assertEquals(false, raw.external());
			assertArrayEquals(stream, raw.data());
			assertEquals(100 + VICTIM, raw.timestamp());
		}
	}

	// ---- compressed payload ------------------------------------------------------------------------------------

	@ParameterizedTest
	@EnumSource(value = CompressionType.class, names = {"GZIP", "ZLIB", "LZ4"})
	void garbageStreamFailsDecompression(CompressionType type, @TempDir Path dir) throws IOException {
		byte[][] prefixes = {
			{},
			{0x1f, (byte) 0x8b, 8},
			{0x78, (byte) 0x9c},
			"LZ4Block".getBytes(StandardCharsets.US_ASCII)
		};
		for (byte[] prefix : prefixes) {
			for (int seed = 1; seed <= 12; seed++) {
				byte[] data = garbage(seed * 31L + prefix.length, 1 + seed * 97, prefix);
				Failed failed = victimFailure(dir, fileWithVictim(new Slot(type, data, 100 + VICTIM)));
				assertKind(Kind.DECOMPRESSION_FAILED, failed);
			}
		}
	}

	@ParameterizedTest
	@EnumSource(value = CompressionType.class, names = {"GZIP", "ZLIB"})
	void emptyCompressedStreamFailsDecompression(CompressionType type, @TempDir Path dir) throws IOException {
		assertKind(Kind.DECOMPRESSION_FAILED, victimFailure(dir, fileWithVictim(new Slot(type, new byte[0], 1))));
	}

	@ParameterizedTest
	@EnumSource(value = CompressionType.class, names = "CUSTOM", mode = EnumSource.Mode.EXCLUDE)
	void emptyDecompressedStreamIsInvalidNbt(CompressionType type, @TempDir Path dir) throws IOException {
		byte[] empty = ChunkCompression.compress(type, new byte[0]);
		assertKind(Kind.NBT_INVALID, victimFailure(dir, fileWithVictim(new Slot(type, empty, 1))));
	}

	@Test
	void everySingleBitFlipInAZlibStreamIsDetectedOrHarmless(@TempDir Path dir) throws IOException {
		Slot good = RegionTestSupport.tinySlot(VICTIM, 0, CompressionType.ZLIB, 100 + VICTIM);
		int harmless = 0;
		for (int byteIndex = 0; byteIndex < good.data().length; byteIndex++) {
			for (int bit = 0; bit < 8; bit++) {
				byte[] data = good.data().clone();
				data[byteIndex] ^= (byte) (1 << bit);
				Path path = RegionTestSupport.writeBytes(dir, 0, 0,
						fileWithVictim(new Slot(CompressionType.ZLIB, data, 100 + VICTIM)));
				try (RegionFileReader reader = RegionFileReader.open(path, LIMITS)) {
					ChunkReadResult result = reader.read(VICTIM);
					if (result instanceof Decoded decoded) {
						// Only unused padding bits after the final deflate block can change without effect.
						assertEquals(RegionTestSupport.tinyChunk(VICTIM, 0), decoded.root(),
								"byte " + byteIndex + " bit " + bit);
						harmless++;
					} else {
						Failed failed = assertInstanceOf(Failed.class, result);
						assertTrue(Set.of(Kind.DECOMPRESSION_FAILED, Kind.NBT_INVALID).contains(failed.problem().kind()),
								() -> "byte " + failed.problem());
					}
					assertOthersReadable(reader, VICTIM);
				}
			}
		}
		assertTrue(harmless <= 7, "at most the padding bits of the last deflate byte are harmless: " + harmless);
	}

	@ParameterizedTest
	@EnumSource(value = CompressionType.class, names = "CUSTOM", mode = EnumSource.Mode.EXCLUDE)
	void validCompressionWithInvalidNbtIsReported(CompressionType type, @TempDir Path dir) throws IOException {
		byte[] valid = NbtWriter.toBytes(new NamedTag("", RegionTestSupport.tinyChunk(VICTIM, 0)), NbtLimits.DEFAULT);
		byte[][] documents = {
			{1, 2, 3, 4, 5},
			{9, 0, 0, 0, 0, 0, 1}, // root is a list, not a compound
			{10}, // compound root cut off
			{10, 0, 0, 5}, // unterminated compound with unknown tag type
			Arrays.copyOf(valid, valid.length / 2),
			Arrays.copyOf(valid, valid.length - 1),
			garbage(5, 300)
		};
		for (byte[] document : documents) {
			byte[] stream = ChunkCompression.compress(type, document);
			Failed failed = victimFailure(dir, fileWithVictim(new Slot(type, stream, 100 + VICTIM)));
			assertKind(Kind.NBT_INVALID, failed);
		}
	}

	@Test
	void nbtTooDeepForTheConfiguredLimitIsInvalid(@TempDir Path dir) throws IOException {
		CompoundTag root = RegionTestSupport.tinyChunk(VICTIM, 0);
		CompoundTag current = root;
		for (int i = 0; i < 40; i++) {
			CompoundTag next = new CompoundTag();
			current.put("c", next);
			current = next;
		}
		Slot deep = RegionFileWriter.encode(root, CompressionType.ZLIB, 100 + VICTIM, NbtLimits.DEFAULT);
		RegionReadLimits shallow = new RegionReadLimits(1 << 20, 1 << 20, new NbtLimits(16, 10_000));
		assertKind(Kind.NBT_INVALID, victimFailure(dir, fileWithVictim(deep), VICTIM, shallow));
		Path path = RegionTestSupport.writeBytes(dir, 0, 0, fileWithVictim(deep));
		try (RegionFileReader reader = RegionFileReader.open(path, LIMITS)) {
			assertInstanceOf(Decoded.class, reader.read(VICTIM));
		}
	}

	// ---- size limits -------------------------------------------------------------------------------------------

	@ParameterizedTest
	@EnumSource(value = CompressionType.class, names = {"GZIP", "ZLIB", "LZ4"})
	void decompressionBombIsStoppedWithoutAllocatingTheOutput(CompressionType type, @TempDir Path dir)
			throws IOException {
		byte[] bomb = ChunkCompression.compress(type, new byte[64 << 20]);
		assertTrue(bomb.length <= RegionFormat.MAX_INTERNAL_SECTORS * SECTOR - RegionFormat.CHUNK_HEADER_BYTES,
				"test bomb must fit into an internal chunk: " + bomb.length);
		byte[] file = fileWithVictim(new Slot(type, bomb, 100 + VICTIM));
		Path path = RegionTestSupport.writeBytes(dir, 0, 0, file);
		RegionReadLimits limits = new RegionReadLimits(1 << 20, 1 << 20, NbtLimits.DEFAULT);
		long[] allocated = {-1};
		Failed failed = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
			try (RegionFileReader reader = RegionFileReader.open(path, limits)) {
				com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory
						.getThreadMXBean();
				long id = Thread.currentThread().threadId();
				boolean measure = mx.isThreadAllocatedMemorySupported();
				long before = measure ? mx.getThreadAllocatedBytes(id) : 0;
				Failed result = assertInstanceOf(Failed.class, reader.read(VICTIM));
				if (measure) {
					allocated[0] = mx.getThreadAllocatedBytes(id) - before;
				}
				assertOthersReadable(reader, VICTIM);
				return result;
			}
		});
		assertKind(Kind.TOO_LARGE, failed);
		if (allocated[0] >= 0) {
			assertTrue(allocated[0] < 16L << 20, "allocated " + allocated[0] + " bytes for a 1 MiB limit");
		}
	}

	@Test
	void decompressedSizeLimitIsInclusive(@TempDir Path dir) throws IOException {
		CompoundTag root = RegionTestSupport.tinyChunk(VICTIM, 0);
		int size = NbtWriter.toBytes(new NamedTag("", root), NbtLimits.DEFAULT).length;
		Slot slot = RegionFileWriter.encode(root, CompressionType.ZLIB, 100 + VICTIM, NbtLimits.DEFAULT);
		byte[] file = fileWithVictim(slot);
		Path path = RegionTestSupport.writeBytes(dir, 0, 0, file);
		try (RegionFileReader reader = RegionFileReader.open(path,
				new RegionReadLimits(1 << 20, size, NbtLimits.DEFAULT))) {
			assertInstanceOf(Decoded.class, reader.read(VICTIM));
		}
		RegionReadLimits belowLimit = new RegionReadLimits(1 << 20, size - 1, NbtLimits.DEFAULT);
		try (RegionFileReader reader = RegionFileReader.open(path, belowLimit)) {
			assertKind(Kind.TOO_LARGE, assertInstanceOf(Failed.class, reader.read(VICTIM)));
		}
	}
}
