package de.mcaseserver.core.region;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RegionFormatTest {

	@ParameterizedTest
	@CsvSource({
		"0, 0, 0", "31, 0, 31", "0, 31, 992", "31, 31, 1023",
		"-1, -1, 1023", "-1, 0, 31", "0, -1, 992", "-32, -32, 0", "-33, 0, 31", "32, 32, 0", "33, 1, 33",
		"-2, -3, 958"
	})
	void chunkIndexHandlesNegativeCoordinates(int x, int z, int expected) {
		assertEquals(expected, RegionFormat.chunkIndex(x, z));
	}

	@Property(tries = 300, seed = "501")
	void chunkIndexMatchesRegionRelativePosition(@ForAll @IntRange(min = -60_000, max = 60_000) int rx,
			@ForAll @IntRange(min = -60_000, max = 60_000) int rz, @ForAll @IntRange(min = 0, max = 31) int x,
			@ForAll @IntRange(min = 0, max = 31) int z) {
		assertEquals(x + z * 32, RegionFormat.chunkIndex(rx * 32 + x, rz * 32 + z));
	}

	@Property(tries = 300, seed = "502")
	boolean chunkIndexAlwaysInRange(@ForAll int x, @ForAll int z) {
		int index = RegionFormat.chunkIndex(x, z);
		return index >= 0 && index < RegionFormat.CHUNKS_PER_REGION;
	}

	@Test
	void constantsMatchVanillaLayout() {
		assertEquals(4096, RegionFormat.SECTOR_BYTES);
		assertEquals(8192, RegionFormat.HEADER_BYTES);
		assertEquals(1024, RegionFormat.CHUNKS_PER_REGION);
		assertEquals(255, RegionFormat.MAX_INTERNAL_SECTORS);
		assertEquals(58_594, RegionFormat.MAX_REGION_COORD);
	}

	@Test
	void namesAreFormattedAndExternalNamesUseAbsoluteChunkCoordinates() {
		assertEquals("r.0.0.mca", RegionFormat.regionFileName(0, 0));
		assertEquals("r.-1.12.mca", RegionFormat.regionFileName(-1, 12));
		assertEquals("c.-33.5.mcc", RegionFormat.externalFileName(-33, 5));
	}

	@Test
	void parsesValidNames() {
		assertArrayEquals(new int[] {0, 0}, RegionFormat.parseRegionFileName("r.0.0.mca"));
		assertArrayEquals(new int[] {-1, 12}, RegionFormat.parseRegionFileName("r.-1.12.mca"));
		assertArrayEquals(new int[] {5, -7}, RegionFormat.parseRegionFileName("r.5.-7.mca"));
		int max = RegionFormat.MAX_REGION_COORD;
		assertArrayEquals(new int[] {max, -max},
				RegionFormat.parseRegionFileName("r." + max + ".-" + max + ".mca"));
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"r.1.mca", "r.a.b.mca", "r.1.1.mca.tmp", "R.1.1.mca", "r.01x.1.mca", "../r.0.0.mca", "r.0.0.mca/",
		"sub/r.0.0.mca", "sub\\r.0.0.mca", "r.0.0.MCA", "r.0.0.mcr", "r.0.0.mcc", "r..0.mca", "r.0..mca", "r.0.0.mca ",
		" r.0.0.mca", "r.0.0.mca\n", "r.0.0.mca\u0000", "", "r", "r.", "r.0.0", "r.+1.0.mca", "r.--1.0.mca",
		"r.1.-.mca", "r.0x1.0.mca", "r.1_0.0.mca", "r.١.0.mca", "r.1e3.0.mca", "xr.0.0.mca", "r.0.0.mcaa",
		"r.0.0.mca.mca", "r.1.2.3.mca",
		// out of range: just beyond MAX_REGION_COORD
		"r.58595.0.mca", "r.0.58595.mca", "r.-58595.0.mca", "r.0.-58595.mca", "r.999999.0.mca", "r.-999999.0.mca",
		// more than 6 digits
		"r.1234567.0.mca", "r.0.1234567.mca", "r.-1234567.0.mca", "r.0000001.0.mca", "r.2147483647.0.mca",
		"r.99999999999999999999.0.mca"
	})
	void rejectsInvalidNames(String name) {
		assertNull(RegionFormat.parseRegionFileName(name), () -> "accepted: " + name);
	}

	@Test
	void validCoordinateBoundary() {
		int max = RegionFormat.MAX_REGION_COORD;
		assertTrue(RegionFormat.isValidRegionCoord(max, -max));
		assertFalse(RegionFormat.isValidRegionCoord(max + 1, 0));
		assertFalse(RegionFormat.isValidRegionCoord(0, -max - 1));
		assertFalse(RegionFormat.isValidRegionCoord(0, Integer.MAX_VALUE));
		assertThrows(IllegalArgumentException.class, () -> RegionFormat.regionFileName(max + 1, 0));
	}

	// Regression: an abs-based range check let Integer.MIN_VALUE through (Math.abs(Integer.MIN_VALUE) is negative).
	@Test
	void nonCanonicalNamesAreRejected() {
		// Each region must have exactly one file name; aliases would let listings and computed names diverge.
		for (String name : new String[] {"r.-0.0.mca", "r.0.-0.mca", "r.00.0.mca", "r.01.0.mca", "r.0.-01.mca"}) {
			assertNull(RegionFormat.parseRegionFileName(name), name);
		}
		assertArrayEquals(new int[] {0, 0}, RegionFormat.parseRegionFileName("r.0.0.mca"));
		assertArrayEquals(new int[] {-10, 7}, RegionFormat.parseRegionFileName("r.-10.7.mca"));
	}

	@Test
	void integerMinValueIsNotAValidRegionCoordinate() {
		assertFalse(RegionFormat.isValidRegionCoord(Integer.MIN_VALUE, 0));
		assertFalse(RegionFormat.isValidRegionCoord(0, Integer.MIN_VALUE));
		assertThrows(IllegalArgumentException.class, () -> RegionFormat.regionFileName(Integer.MIN_VALUE, 0));
		assertThrows(IllegalArgumentException.class, () -> RegionFormat.regionFileName(0, Integer.MIN_VALUE));
	}

	@Property(tries = 300, seed = "503")
	void regionFileNameRoundTrips(@ForAll @IntRange(min = -RegionFormat.MAX_REGION_COORD,
			max = RegionFormat.MAX_REGION_COORD) int x,
			@ForAll @IntRange(min = -RegionFormat.MAX_REGION_COORD, max = RegionFormat.MAX_REGION_COORD) int z) {
		assertArrayEquals(new int[] {x, z}, RegionFormat.parseRegionFileName(RegionFormat.regionFileName(x, z)));
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"level.dat", "r.1.mca", "r.a.b.mca", "r.0.0.mca.tmp", "R.0.0.mca", "r.99999999.0.mca", "r.58595.0.mca",
		"c.0.0.mcc", "r.0.0.mcc"
	})
	void readerRejectsNonRegionNames(String name, @TempDir Path dir) {
		assertThrows(IllegalArgumentException.class, () -> RegionFileReader.open(dir.resolve(name), RegionReadLimits.DEFAULT),
				name);
	}

	@Test
	void readerRejectsPathWithoutFileName(@TempDir Path dir) {
		Path root = dir.getRoot();
		assertThrows(IllegalArgumentException.class, () -> RegionFileReader.open(root, RegionReadLimits.DEFAULT));
	}

	@Test
	void readerRejectsNullLimits(@TempDir Path dir) {
		assertThrows(NullPointerException.class, () -> RegionFileReader.open(dir.resolve("r.0.0.mca"), null));
	}

	@Test
	void readerReportsMissingValidNamedFileAsIoError(@TempDir Path dir) {
		assertThrows(java.io.IOException.class,
				() -> RegionFileReader.open(dir.resolve("r.0.0.mca"), RegionReadLimits.DEFAULT));
	}
}
