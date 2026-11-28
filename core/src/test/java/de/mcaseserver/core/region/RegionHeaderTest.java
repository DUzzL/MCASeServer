package de.mcaseserver.core.region;

import static de.mcaseserver.core.region.RegionTestSupport.SECTOR;
import static de.mcaseserver.core.region.RegionTestSupport.setLocation;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.region.ChunkProblem.Kind;
import de.mcaseserver.core.region.ChunkReadResult.Absent;
import de.mcaseserver.core.region.ChunkReadResult.Decoded;
import de.mcaseserver.core.region.ChunkReadResult.Failed;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RegionHeaderTest {

	private static byte[] header() {
		return new byte[RegionFormat.HEADER_BYTES];
	}

	private static Kind onlyKind(RegionHeader header, int index) {
		List<ChunkProblem> found = header.problems().stream().filter(p -> p.index() == index).toList();
		assertEquals(1, found.size(), () -> "problems of " + index + ": " + found);
		return found.get(0).kind();
	}

	// ---- RegionHeader.parse ------------------------------------------------------------------------------------

	@Test
	void emptyHeaderHasNoProblems() {
		RegionHeader parsed = RegionHeader.parse(header(), RegionFormat.HEADER_BYTES);
		assertTrue(parsed.problems().isEmpty());
		assertEquals(0, parsed.allocatedCount());
		for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
			assertFalse(parsed.isAllocated(i));
			assertFalse(parsed.isUsable(i));
		}
	}

	@Test
	void parseRejectsShortHeader() {
		assertThrows(IllegalArgumentException.class, () -> RegionHeader.parse(new byte[8191], 100_000));
		assertThrows(IllegalArgumentException.class, () -> RegionHeader.parse(new byte[0], 0));
	}

	@Test
	void validSlotsExposeOffsetCountAndTimestamp() {
		byte[] h = header();
		setLocation(h, 7, 2, 3);
		setLocation(h, 8, 5, 255);
		setLocation(h, 1023, 260, 1);
		RegionTestSupport.setTimestamp(h, 7, 1_700_000_000);
		RegionTestSupport.setTimestamp(h, 9, -5);
		RegionHeader parsed = RegionHeader.parse(h, 262L * SECTOR);
		assertTrue(parsed.problems().isEmpty());
		assertEquals(3, parsed.allocatedCount());
		assertTrue(parsed.isUsable(7) && parsed.isUsable(8) && parsed.isUsable(1023));
		assertEquals(2, parsed.sectorOffset(7));
		assertEquals(3, parsed.sectorCount(7));
		assertEquals(255, parsed.sectorCount(8));
		assertEquals(260, parsed.sectorOffset(1023));
		assertEquals(1_700_000_000, parsed.timestamp(7));
		assertEquals(-5, parsed.timestamp(9));
		assertFalse(parsed.isAllocated(9));
	}

	@ParameterizedTest
	@ValueSource(ints = {0, 1})
	void sectorOffsetInsideHeaderIsReported(int sector) {
		byte[] h = header();
		setLocation(h, 10, sector, 3);
		RegionHeader parsed = RegionHeader.parse(h, 20L * SECTOR);
		assertEquals(Kind.SECTOR_IN_HEADER, onlyKind(parsed, 10));
		assertTrue(parsed.isAllocated(10));
		assertFalse(parsed.isUsable(10));
	}

	@Test
	void sectorOffsetInsideHeaderWinsOverZeroCount() {
		byte[] h = header();
		setLocation(h, 3, 1, 0);
		assertEquals(Kind.SECTOR_IN_HEADER, onlyKind(RegionHeader.parse(h, 20L * SECTOR), 3));
	}

	@Test
	void zeroSectorCountIsReported() {
		byte[] h = header();
		setLocation(h, 4, 5, 0);
		RegionHeader parsed = RegionHeader.parse(h, 20L * SECTOR);
		assertEquals(Kind.ZERO_SECTORS, onlyKind(parsed, 4));
		assertTrue(parsed.isAllocated(4));
		assertFalse(parsed.isUsable(4));
	}

	@Test
	void rangeBeyondFileIsReportedAtTheBoundary() {
		byte[] last = header();
		setLocation(last, 0, 3, 1); // last sector of a 4-sector file: fine
		assertTrue(RegionHeader.parse(last, 4L * SECTOR).problems().isEmpty());
		byte[] exactEnd = header();
		setLocation(exactEnd, 1, 2, 2); // ends exactly at the end of the file: fine
		assertTrue(RegionHeader.parse(exactEnd, 4L * SECTOR).problems().isEmpty());

		byte[] h = header();
		setLocation(h, 2, 3, 2); // one sector too far
		setLocation(h, 3, 4, 1); // starts at the end
		setLocation(h, 4, 0xFFFFFF, 255); // would overflow an int sum
		RegionHeader parsed = RegionHeader.parse(h, 4L * SECTOR);
		assertEquals(Kind.OUT_OF_BOUNDS, onlyKind(parsed, 2));
		assertEquals(Kind.OUT_OF_BOUNDS, onlyKind(parsed, 3));
		assertEquals(Kind.OUT_OF_BOUNDS, onlyKind(parsed, 4));
		assertEquals(3, parsed.problems().size());
	}

	@Test
	void partialLastSectorCountsAsInBounds() {
		byte[] h = header();
		setLocation(h, 0, 3, 1);
		RegionHeader parsed = RegionHeader.parse(h, 3L * SECTOR + 1);
		assertTrue(parsed.problems().isEmpty());
		assertTrue(parsed.isUsable(0));
		RegionHeader exact = RegionHeader.parse(h, 3L * SECTOR);
		assertEquals(Kind.OUT_OF_BOUNDS, onlyKind(exact, 0));
	}

	@Test
	void identicalRangesOverlapAndBothBecomeUnusable() {
		byte[] h = header();
		setLocation(h, 3, 5, 2);
		setLocation(h, 7, 5, 2);
		setLocation(h, 9, 7, 1);
		RegionHeader parsed = RegionHeader.parse(h, 20L * SECTOR);
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 3));
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 7));
		assertFalse(parsed.isUsable(3));
		assertFalse(parsed.isUsable(7));
		assertTrue(parsed.isUsable(9));
		assertEquals(2, parsed.problems().size());
	}

	@Test
	void adjacentRangesDoNotOverlap() {
		byte[] h = header();
		setLocation(h, 0, 2, 3);
		setLocation(h, 1, 5, 1);
		setLocation(h, 2, 6, 4);
		RegionHeader parsed = RegionHeader.parse(h, 10L * SECTOR);
		assertTrue(parsed.problems().isEmpty());
		assertTrue(parsed.isUsable(0) && parsed.isUsable(1) && parsed.isUsable(2));
	}

	@Test
	void partialAndNestedOverlapsAreAllDetected() {
		byte[] h = header();
		setLocation(h, 100, 2, 3); // 2..5
		setLocation(h, 101, 4, 2); // 4..6 overlaps 100
		setLocation(h, 102, 6, 5); // 6..11 overlaps 101 only through its end sector? 101 ends at 6 exclusive: no
		setLocation(h, 50, 20, 10); // 20..30 contains the next two
		setLocation(h, 51, 22, 1);
		setLocation(h, 52, 28, 1);
		setLocation(h, 53, 30, 1); // starts where 50 ends: free
		RegionHeader parsed = RegionHeader.parse(h, 40L * SECTOR);
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 100));
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 101));
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 50));
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 51));
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 52));
		assertTrue(parsed.isUsable(102));
		assertTrue(parsed.isUsable(53));
		assertEquals(5, parsed.problems().size());
	}

	@Test
	void chainOfOverlapsMarksEveryMember() {
		byte[] h = header();
		setLocation(h, 0, 2, 2); // 2..4
		setLocation(h, 1, 3, 3); // 3..6
		setLocation(h, 2, 5, 3); // 5..8 overlaps only slot 1
		setLocation(h, 3, 8, 1); // free
		RegionHeader parsed = RegionHeader.parse(h, 20L * SECTOR);
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 0));
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 1));
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 2));
		assertTrue(parsed.isUsable(3));
	}

	@Test
	void problemsAreSortedByIndexAcrossKinds() {
		byte[] h = header();
		setLocation(h, 900, 1, 1); // SECTOR_IN_HEADER
		setLocation(h, 5, 2, 0); // ZERO_SECTORS
		setLocation(h, 300, 500, 1); // OUT_OF_BOUNDS
		setLocation(h, 700, 4, 2); // overlap with 12
		setLocation(h, 12, 5, 2);
		setLocation(h, 1023, 9, 1); // fine
		RegionHeader parsed = RegionHeader.parse(h, 20L * SECTOR);
		List<Integer> indexes = parsed.problems().stream().map(ChunkProblem::index).toList();
		assertEquals(List.of(5, 12, 300, 700, 900), indexes);
		assertEquals(Kind.ZERO_SECTORS, onlyKind(parsed, 5));
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 12));
		assertEquals(Kind.OUT_OF_BOUNDS, onlyKind(parsed, 300));
		assertEquals(Kind.OVERLAP, onlyKind(parsed, 700));
		assertEquals(Kind.SECTOR_IN_HEADER, onlyKind(parsed, 900));
		assertThrows(UnsupportedOperationException.class, () -> parsed.problems().add(null));
	}

	@Test
	void equalityDependsOnLocationsAndTimestamps() {
		byte[] a = header();
		byte[] b = header();
		setLocation(a, 1, 2, 1);
		setLocation(b, 1, 2, 1);
		assertEquals(RegionHeader.parse(a, 5L * SECTOR), RegionHeader.parse(b, 5L * SECTOR));
		assertEquals(RegionHeader.parse(a, 5L * SECTOR).hashCode(), RegionHeader.parse(b, 5L * SECTOR).hashCode());
		RegionTestSupport.setTimestamp(b, 1, 3);
		assertNotEquals(RegionHeader.parse(a, 5L * SECTOR), RegionHeader.parse(b, 5L * SECTOR));
	}

	// ---- through the reader ------------------------------------------------------------------------------------

	@Test
	void readerReportsHeaderProblemsAndKeepsOtherSlotsReadable(@TempDir Path dir) throws IOException {
		byte[] stream = RegionTestSupport.tinySlot(10, 0, CompressionType.ZLIB, 5).data();
		assertTrue(stream.length < SECTOR - 5);
		byte[] file = new byte[12 * SECTOR];
		setLocation(file, 0, 0, 2); // SECTOR_IN_HEADER
		setLocation(file, 1, 1, 1); // SECTOR_IN_HEADER
		setLocation(file, 2, 6, 0); // ZERO_SECTORS
		setLocation(file, 3, 100, 1); // OUT_OF_BOUNDS
		setLocation(file, 4, 2, 2); // OVERLAP with 5
		setLocation(file, 5, 3, 1);
		setLocation(file, 10, 8, 1);
		setLocation(file, 11, 9, 1);
		RegionTestSupport.setTimestamp(file, 10, 4242);
		RegionTestSupport.putChunk(file, 2, 2, stream);
		RegionTestSupport.putChunk(file, 3, 2, stream);
		RegionTestSupport.putChunk(file, 8, 2, stream);
		RegionTestSupport.putChunk(file, 9, 2, stream);
		Path path = RegionTestSupport.writeBytes(dir, 0, 0, file);
		try (RegionFileReader reader = RegionFileReader.open(path, RegionReadLimits.DEFAULT)) {
			assertNull(reader.fileProblem());
			assertEquals(List.of(0, 1, 2, 3, 4, 5),
					reader.headerProblems().stream().map(ChunkProblem::index).toList());
			Kind[] expected = {Kind.SECTOR_IN_HEADER, Kind.SECTOR_IN_HEADER, Kind.ZERO_SECTORS, Kind.OUT_OF_BOUNDS,
				Kind.OVERLAP, Kind.OVERLAP};
			for (int i = 0; i < expected.length; i++) {
				Failed read = assertInstanceOf(Failed.class, reader.read(i), "slot " + i);
				assertEquals(expected[i], read.problem().kind());
				assertEquals(i, read.problem().index());
				assertEquals(read.problem(), reader.headerProblems().get(i));
				Failed raw = assertInstanceOf(Failed.class, reader.readRaw(i), "raw slot " + i);
				assertEquals(expected[i], raw.problem().kind());
			}
			Decoded ok = assertInstanceOf(Decoded.class, reader.read(10));
			assertEquals(4242, ok.timestamp());
			assertInstanceOf(Decoded.class, reader.read(11));
			assertInstanceOf(Absent.class, reader.read(6));
		}
	}

	@Test
	void zeroByteFileIsEmptyWithoutProblem(@TempDir Path dir) throws IOException {
		Path file = RegionTestSupport.writeBytes(dir, 0, 0, new byte[0]);
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertNull(reader.fileProblem());
			assertTrue(reader.headerProblems().isEmpty());
			assertEquals(0, reader.fileSize());
			assertEquals(0, reader.header().allocatedCount());
			assertAllAbsent(reader);
		}
	}

	@ParameterizedTest
	@ValueSource(ints = {1, 4, 100, 4096, 8191})
	void truncatedHeaderIsReportedAndAllSlotsAreAbsent(int size, @TempDir Path dir) throws IOException {
		byte[] bytes = new byte[size];
		// Non-zero content must not be interpreted as locations.
		Arrays.fill(bytes, (byte) 0xFF);
		Path file = RegionTestSupport.writeBytes(dir, 0, 0, bytes);
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			ChunkProblem problem = reader.fileProblem();
			assertEquals(Kind.HEADER_TRUNCATED, problem.kind());
			assertEquals(-1, problem.index());
			assertTrue(reader.headerProblems().isEmpty());
			assertEquals(size, reader.fileSize());
			assertAllAbsent(reader);
		}
	}

	@Test
	void headerOnlyFileHasNoProblem(@TempDir Path dir) throws IOException {
		Path file = RegionTestSupport.writeBytes(dir, 0, 0, new byte[RegionFormat.HEADER_BYTES]);
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			assertNull(reader.fileProblem());
			assertAllAbsent(reader);
		}
	}

	@Test
	void slotPointingPastTruncatedFileIsOutOfBounds(@TempDir Path dir) throws IOException {
		byte[] file = new byte[RegionFormat.HEADER_BYTES];
		setLocation(file, 0, 2, 1);
		Path path = RegionTestSupport.writeBytes(dir, 0, 0, file);
		try (RegionFileReader reader = RegionFileReader.open(path, RegionReadLimits.DEFAULT)) {
			Failed failed = assertInstanceOf(Failed.class, reader.read(0));
			assertEquals(Kind.OUT_OF_BOUNDS, failed.problem().kind());
			assertEquals(1, reader.header().allocatedCount());
		}
		assertEquals(RegionFormat.HEADER_BYTES, Files.size(path));
	}

	private static void assertAllAbsent(RegionFileReader reader) {
		for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
			assertInstanceOf(Absent.class, reader.read(i), "slot " + i);
			assertInstanceOf(Absent.class, reader.readRaw(i), "raw slot " + i);
		}
	}
}
