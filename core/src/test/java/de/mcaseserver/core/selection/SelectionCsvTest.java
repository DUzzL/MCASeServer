package de.mcaseserver.core.selection;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SelectionCsvTest {
	private static SelectionFormatException fails(String csv) {
		return assertThrows(SelectionFormatException.class, () -> SelectionCsv.parse(csv), "should be rejected: " + csv);
	}

	private static SelectionFormatException fails(String csv, SelectionCsv.Limits limits) {
		return assertThrows(SelectionFormatException.class, () -> SelectionCsv.read(new StringReader(csv), limits));
	}

	private static void assertFailsAt(int line, String csv) {
		assertEquals(line, fails(csv).lineNumber(), csv);
	}

	private static Selection example() {
		Selection s = new Selection();
		s.addChunk(new ChunkCoord(33, 2));
		s.addChunk(new ChunkCoord(-1, -1));
		s.addRegion(new RegionCoord(0, 0));
		s.addChunk(new ChunkCoord(0, 32));
		s.addChunk(new ChunkCoord(1, 32));
		return s;
	}

	// ----------------------------------------------------------- writing

	@Test
	void exactTextOfKnownExample() {
		assertEquals("-1;-1;-1;-1\n0;0\n0;1;0;32\n0;1;1;32\n1;0;33;2\n", SelectionCsv.toCsv(example()));
	}

	@Test
	void exactTextOfInvertedExample() {
		Selection s = example();
		s.invert();
		assertEquals("inverted\n-1;-1;-1;-1\n0;0\n0;1;0;32\n0;1;1;32\n1;0;33;2\n", SelectionCsv.toCsv(s));
	}

	@Test
	void emptyAndInvertedEmpty() {
		assertEquals("", SelectionCsv.toCsv(new Selection()));
		Selection s = new Selection();
		s.invert();
		assertEquals("inverted\n", SelectionCsv.toCsv(s));
	}

	@Test
	void fullRegionIsWrittenAsRegionLineEvenWhenInverted() {
		Selection s = new Selection();
		s.addRegion(new RegionCoord(-3, 4));
		assertEquals("-3;4\n", SelectionCsv.toCsv(s));
		s.invert();
		// the stored set is written, a stored full region means "nothing selected there"
		assertEquals("inverted\n-3;4\n", SelectionCsv.toCsv(s));
	}

	@Test
	void chunkCoordinatesAreAbsolute() {
		Selection s = new Selection();
		s.addChunk(new ChunkCoord(-33, 64));
		assertEquals("-2;2;-33;64\n", SelectionCsv.toCsv(s));
	}

	@Test
	void outputOrderIsRegionThenChunkIndexNotPackedKey() {
		Selection s = new Selection();
		// packed keys would sort (0,-1) after (0,1); the writer must not
		s.addChunk(new ChunkCoord(0, 32));
		s.addChunk(new ChunkCoord(0, -1));
		s.addChunk(new ChunkCoord(31, 0));
		s.addChunk(new ChunkCoord(0, 1));
		s.addChunk(new ChunkCoord(-1, 0));
		assertEquals("-1;0;-1;0\n0;-1;0;-1\n0;0;31;0\n0;0;0;1\n0;1;0;32\n", SelectionCsv.toCsv(s));
	}

	@Test
	void writesUtf8StreamWithoutClosing() throws IOException {
		boolean[] closed = {false};
		ByteArrayOutputStream out = new ByteArrayOutputStream() {
			@Override
			public void close() throws IOException {
				closed[0] = true;
				super.close();
			}
		};
		SelectionCsv.write(example(), out);
		assertEquals("-1;-1;-1;-1\n0;0\n0;1;0;32\n0;1;1;32\n1;0;33;2\n", out.toString(StandardCharsets.UTF_8));
		assertFalse(closed[0]);
	}

	// ----------------------------------------------------------- reading

	@Test
	void readsWhatTheOriginalWrites() throws Exception {
		// an export of the original: unordered, absolute chunk coordinates
		String csv = "1;0;33;2\n-1;-1;-1;-1\n0;1;1;32\n0;0\n0;1;0;32\n";
		assertEquals(example(), SelectionCsv.parse(csv));
	}

	@Test
	void readsInvertedFlag() throws Exception {
		Selection s = SelectionCsv.parse("inverted\n0;0\n1;1;32;32\n");
		assertTrue(s.isInverted());
		assertEquals(Selection.RegionState.NONE, s.regionState(new RegionCoord(0, 0)));
		assertFalse(s.isChunkSelected(32, 32));
		assertTrue(s.isChunkSelected(33, 32));
		assertTrue(s.isChunkSelected(500, 500));
		assertEquals(2, s.storedRegionCount());
	}

	@Test
	void invertedAloneIsEmptyInvertedSelection() throws Exception {
		Selection s = SelectionCsv.parse("inverted");
		assertTrue(s.isInverted());
		assertEquals(0, s.storedRegionCount());
		assertTrue(SelectionCsv.parse("").isEmpty());
		assertTrue(SelectionCsv.parse("\n\n  \n").isEmpty());
	}

	@Test
	void trimsWhitespaceAndSkipsEmptyLines() throws Exception {
		Selection s = SelectionCsv.parse("  inverted \t\n\n   \n 0;0 \n\t1;1;32;32\n\n");
		assertTrue(s.isInverted());
		assertEquals(2, s.storedRegionCount());
	}

	@Test
	void acceptsAllLineTerminators() throws Exception {
		String lf = "0;0\n1;1\n2;2\n";
		assertEquals(SelectionCsv.parse(lf), SelectionCsv.parse("0;0\r\n1;1\r\n2;2\r\n"));
		assertEquals(SelectionCsv.parse(lf), SelectionCsv.parse("0;0\r1;1\r2;2"));
		assertEquals(SelectionCsv.parse(lf), SelectionCsv.parse("0;0\n1;1\r\n2;2"));
	}

	@Test
	void lineNumbersCountEmptyLinesAndAllTerminators() {
		assertFailsAt(4, "0;0\n\n\nbad\n");
		assertFailsAt(3, "0;0\r\n\r\nbad");
		assertFailsAt(3, "0;0\r\r1;2;3");
	}

	@Test
	void duplicatesAndRegionAfterChunksAreMerged() throws Exception {
		Selection s = SelectionCsv.parse("0;0;1;1\n0;0;1;1\n0;0\n0;0;5;5\n");
		assertEquals(1, s.storedRegionCount());
		assertTrue(s.isRegionSelected(new RegionCoord(0, 0)));
		assertEquals("0;0\n", SelectionCsv.toCsv(s));
	}

	@Test
	void allChunksOfARegionCollapseToRegionLine() throws Exception {
		StringBuilder csv = new StringBuilder();
		for (int z = 32; z < 64; z++) {
			for (int x = 0; x < 32; x++) {
				csv.append("0;1;").append(x).append(';').append(z).append('\n');
			}
		}
		Selection s = SelectionCsv.parse(csv.toString());
		assertEquals("0;1\n", SelectionCsv.toCsv(s));
	}

	@Test
	void readsFromUtf8StreamAndDoesNotClose() throws Exception {
		boolean[] closed = {false};
		ByteArrayInputStream in = new ByteArrayInputStream("inverted\n0;0\n".getBytes(StandardCharsets.UTF_8)) {
			@Override
			public void close() throws IOException {
				closed[0] = true;
				super.close();
			}
		};
		Selection s = SelectionCsv.read(in);
		assertTrue(s.isInverted());
		assertFalse(closed[0]);
	}

	@Test
	void streamRoundTrip() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		SelectionCsv.write(example(), out);
		assertEquals(example(), SelectionCsv.read(new ByteArrayInputStream(out.toByteArray())));
	}

	@Test
	void acceptsLeadingZerosAndNegativeZero() throws Exception {
		assertEquals(SelectionCsv.parse("1;-2\n"), SelectionCsv.parse("0001;-0002\n"));
		assertEquals(SelectionCsv.parse("0;0\n"), SelectionCsv.parse("-0;00\n"));
	}

	// ---------------------------------------------------------- errors

	@Test
	void badFieldCount() {
		assertFailsAt(1, "5");
		assertFailsAt(1, "1;2;3");
		assertFailsAt(2, "0;0\n1;2;3;4;5");
		assertFailsAt(3, "0;0\n0;0\n;");
		assertFailsAt(1, "0;0;0");
		assertFailsAt(1, ";;;;");
	}

	@Test
	void emptyOrTrailingFieldsAreRejected() {
		// the original silently dropped trailing empty fields of "1;2;"
		assertFailsAt(1, "1;2;");
		assertFailsAt(1, "1;2;;");
		assertFailsAt(2, "0;0\n;2");
		assertFailsAt(1, "1;");
		assertFailsAt(1, "0;0;;1");
	}

	@Test
	void chunkMustBeInRegion() {
		assertFailsAt(2, "0;0\n0;0;32;0");
		assertFailsAt(1, "0;0;-1;0");
		assertFailsAt(1, "-1;-1;0;0");
		assertFailsAt(3, "0;0;0;0\n0;0;31;31\n0;0;31;32");
		SelectionFormatException ex = fails("0;0;32;0");
		assertTrue(ex.detail().contains("not in region"), ex.detail());
		assertEquals("line 1: " + ex.detail(), ex.getMessage());
		assertDoesNotThrow(() -> SelectionCsv.parse("-1;-1;-32;-32\n-1;-1;-1;-1"));
	}

	@Test
	void integerOverflowIsRejected() {
		assertFailsAt(1, "2147483648;0");
		assertFailsAt(1, "0;-2147483649");
		assertFailsAt(1, "0;0;2147483648;0");
		assertFailsAt(1, "99999999999999999999;0");
		assertFailsAt(2, "0;0\n0;0;0;4294967296");
		assertFailsAt(1, "00000000000000000001;0");
	}

	@Test
	void nonDecimalIntegersAreRejected() {
		assertFailsAt(1, "+1;2");
		assertFailsAt(1, "1;+2");
		assertFailsAt(1, "0x10;2");
		assertFailsAt(1, "1e3;0");
		assertFailsAt(1, "1.0;0");
		assertFailsAt(1, "a;b");
		assertFailsAt(1, "-;0");
		assertFailsAt(1, "--1;0");
		assertFailsAt(1, "1-;0");
		assertFailsAt(1, "1 2;3");
		assertFailsAt(1, "1; 2");
		assertFailsAt(1, "1,5;0");
		// non-ASCII digits (Arabic-Indic, fullwidth) are accepted by Integer.parseInt but not by this reader
		assertFailsAt(1, "١;٢");
		assertFailsAt(1, "１;2");
		assertFailsAt(1, "1\u0000;2");
	}

	@Test
	void invertedOnlyAllowedAsExactFirstLine() {
		assertFailsAt(2, "0;0\ninverted");
		assertFailsAt(2, "\ninverted");
		assertFailsAt(1, "Inverted");
		assertFailsAt(1, "inverted;0;0");
		assertFailsAt(2, "inverted\ninverted");
	}

	@Test
	void byteOrderMarkIsRejected() {
		assertFailsAt(1, "﻿0;0\n");
	}

	@Test
	void outOfWorldCoordinates() throws Exception {
		assertDoesNotThrow(() -> SelectionCsv.parse("58594;-58594\n-58594;58594"));
		assertFailsAt(1, "58595;0");
		assertFailsAt(2, "0;0\n-58595;0");
		assertFailsAt(1, "0;58595");
		assertFailsAt(1, "0;-58595");
		assertFailsAt(1, "2147483647;0");
		assertFailsAt(1, "-2147483648;0");

		// chunk limits follow the region limits: every chunk of region 58 594 / -58 594 is valid
		assertDoesNotThrow(() -> SelectionCsv.parse("58594;-58594;1875039;-1875008"));
		Selection s = SelectionCsv.parse("58594;0;1875039;0\n-58594;0;-1875008;0\n");
		assertTrue(s.isChunkSelected(1_875_039, 0));
		assertTrue(s.isChunkSelected(-1_875_008, 0));
		// chunks of out-of-world regions are rejected (the region check fires first)
		assertFailsAt(2, "0;0\n58595;0;1875040;0");
		assertFailsAt(1, "-58595;0;-1875009;0");
		// an outermost region written after a region-level inversion can be read back
		Selection edge = SelectionCsv.parse("58594;0;1875039;0");
		edge.invertRegionsWithSelection();
		assertEquals(edge.selectedChunkCount(), SelectionCsv.parse(SelectionCsv.toCsv(edge)).selectedChunkCount());
	}

	@Test
	void tooManyLines() throws Exception {
		SelectionCsv.Limits limits = new SelectionCsv.Limits(3, 128);
		assertEquals(3, SelectionCsv.read(new StringReader("0;0\n1;1\n2;2\n"), limits).storedRegionCount());
		assertEquals(3, SelectionCsv.read(new StringReader("0;0\n1;1\n2;2"), limits).storedRegionCount());
		assertEquals(4, fails("0;0\n1;1\n2;2\n3;3\n", limits).lineNumber());
		assertEquals(4, fails("0;0\n1;1\n2;2\n3;3", limits).lineNumber());
		// empty lines count too
		assertEquals(4, fails("\n\n\n\n", limits).lineNumber());
		assertEquals(4, fails("0;0\r\n\r\n\r\n\r\n", limits).lineNumber());
		// a trailing line terminator does not start a new line
		assertTrue(SelectionCsv.read(new StringReader("\n\n\n"), limits).isEmpty());
		// the default limit is one million lines
		assertEquals(1_000_000, SelectionCsv.Limits.DEFAULT.maxLines());
		assertEquals(128, SelectionCsv.Limits.DEFAULT.maxLineLength());
	}

	@Test
	void defaultLineLimitAppliesToStrings() {
		String line = "0;0\n".repeat(1_000_000);
		assertDoesNotThrow(() -> SelectionCsv.parse(line));
		SelectionFormatException ex = fails(line + "0;0\n");
		assertEquals(1_000_001, ex.lineNumber());
	}

	@Test
	void tooLongLine() throws Exception {
		SelectionCsv.Limits limits = SelectionCsv.Limits.DEFAULT;
		// exactly 128 chars including padding is fine, 129 is not
		String padded128 = " ".repeat(125) + "0;0\n";
		assertEquals(128, padded128.indexOf('\n'));
		assertTrue(SelectionCsv.read(new StringReader(padded128), limits).isRegionSelected(new RegionCoord(0, 0)));
		String padded129 = " ".repeat(126) + "0;0\n";
		assertEquals(2, fails("0;0\n" + padded129, limits).lineNumber());
		assertEquals(1, fails(padded129, limits).lineNumber());
		// without terminator, and with CR
		assertEquals(2, fails("0;0\r" + "1".repeat(129), limits).lineNumber());
		// the reader gives up without consuming the whole input
		String huge = "1".repeat(10_000_000);
		assertEquals(1, fails(huge, limits).lineNumber());
		// custom limit
		assertEquals(1, fails("0;0;0;0", new SelectionCsv.Limits(10, 6)).lineNumber());
	}

	@Test
	void outermostRegionChunksRoundTrip() throws Exception {
		// chunk limits are derived from region limits, so every chunk of the outermost region can be written and read
		Selection s = new Selection();
		s.addRegion(new RegionCoord(58_594, 0));
		s.removeChunk(new ChunkCoord(58_594 * 32, 0));
		String csv = SelectionCsv.toCsv(s);
		assertTrue(csv.contains("58594;0;1875039;0"));
		assertEquals(s.selectedChunkCount(), SelectionCsv.parse(csv).selectedChunkCount());
	}

	@Test
	void limitsMustBePositive() {
		assertThrows(IllegalArgumentException.class, () -> new SelectionCsv.Limits(0, 128));
		assertThrows(IllegalArgumentException.class, () -> new SelectionCsv.Limits(10, 0));
	}

	@Test
	void malformedUtf8IsReportedWithLineNumber() {
		byte[] bytes = {'0', ';', '0', '\n', '1', ';', (byte) 0xC3, (byte) 0x28, '\n'};
		SelectionFormatException ex = assertThrows(SelectionFormatException.class, () -> SelectionCsv.read(new ByteArrayInputStream(bytes)));
		assertEquals(2, ex.lineNumber());
		byte[] lone = {'0', ';', (byte) 0xFF};
		assertEquals(1, assertThrows(SelectionFormatException.class, () -> SelectionCsv.read(new ByteArrayInputStream(lone))).lineNumber());
	}

	@Test
	void utf8BomBytesAreRejected() {
		byte[] bytes = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '0', ';', '0', '\n'};
		assertEquals(1, assertThrows(SelectionFormatException.class, () -> SelectionCsv.read(new ByteArrayInputStream(bytes))).lineNumber());
	}

	@Test
	void nulCharactersAreRejected() {
		assertFailsAt(1, "0;0\u0000");
	}

	@Test
	void nothingIsReadAfterTheFirstError() {
		// the second line is also bad, the first error wins
		assertFailsAt(1, "x\ny");
	}
}
