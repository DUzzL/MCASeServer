package de.mcaseserver.web.ops;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class SelectionCodecTest {

	/** Builds raw transport bytes by hand, independent of the encoder under test. */
	private static final class Raw {
		private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		private final DataOutputStream out = new DataOutputStream(bytes);

		Raw header(int version, int flags, int count) {
			try {
				out.writeByte(version);
				out.writeByte(flags);
				out.writeInt(count);
			} catch (IOException e) {
				throw new AssertionError(e);
			}
			return this;
		}

		Raw full(int x, int z) {
			try {
				out.writeInt(x);
				out.writeInt(z);
				out.writeByte(0);
			} catch (IOException e) {
				throw new AssertionError(e);
			}
			return this;
		}

		Raw kind(int x, int z, int kind) {
			try {
				out.writeInt(x);
				out.writeInt(z);
				out.writeByte(kind);
			} catch (IOException e) {
				throw new AssertionError(e);
			}
			return this;
		}

		Raw partial(int x, int z, byte[] bitmap) {
			kind(x, z, 1);
			try {
				out.write(bitmap);
			} catch (IOException e) {
				throw new AssertionError(e);
			}
			return this;
		}

		Raw partial(int x, int z, int... chunkIndices) {
			byte[] bitmap = new byte[128];
			for (int index : chunkIndices) {
				bitmap[index >> 3] |= (byte) (1 << (index & 7));
			}
			return partial(x, z, bitmap);
		}

		Raw trailing(int value) {
			try {
				out.writeByte(value);
			} catch (IOException e) {
				throw new AssertionError(e);
			}
			return this;
		}

		byte[] build() {
			return bytes.toByteArray();
		}
	}

	private static void assertInvalid(String code, byte[] bytes) {
		SelectionCodec.InvalidSelection e = assertThrows(SelectionCodec.InvalidSelection.class,
				() -> SelectionCodec.decode(bytes));
		assertEquals(code, e.getMessage());
	}

	// ------------------------------------------------------------------ round trip

	@Test
	void roundTripOfFullAndPartialRegions() throws Exception {
		Selection selection = new Selection();
		selection.addRegion(new RegionCoord(0, 0));
		selection.addRegion(new RegionCoord(-3, 7));
		selection.addChunk(new ChunkCoord(32, -1));
		selection.addChunk(new ChunkCoord(33, -1));
		selection.addChunk(new ChunkCoord(63, -32));
		selection.addChunk(new ChunkCoord(-1, -1));

		Selection decoded = SelectionCodec.decode(SelectionCodec.encode(selection));
		assertEquals(selection, decoded);
		assertFalse(decoded.isInverted());
		assertEquals(selection.storedChunkCount(), decoded.storedChunkCount());
		assertTrue(decoded.isRegionSelected(new RegionCoord(0, 0)));
		assertTrue(decoded.isChunkSelected(33, -1));
		assertFalse(decoded.isChunkSelected(34, -1));
	}

	@Test
	void roundTripKeepsTheInvertedFlag() throws Exception {
		Selection selection = new Selection();
		selection.addChunk(new ChunkCoord(5, 5));
		selection.addRegion(new RegionCoord(2, 2));
		selection.setInverted(true);
		Selection decoded = SelectionCodec.decode(SelectionCodec.encode(selection));
		assertTrue(decoded.isInverted());
		assertEquals(selection, decoded);
		assertFalse(decoded.isChunkSelected(5, 5));
		assertFalse(decoded.isChunkSelected(70, 70));
		assertTrue(decoded.isChunkSelected(-100, 3));
	}

	@Test
	void anEmptySelectionRoundTrips() throws Exception {
		Selection decoded = SelectionCodec.decode(SelectionCodec.encode(new Selection()));
		assertTrue(decoded.isEmpty());
		assertEquals(6, SelectionCodec.encode(new Selection()).length);
	}

	@Test
	void decodingFromBase64MatchesDecodingFromBytes() throws Exception {
		Selection selection = new Selection();
		selection.addChunk(new ChunkCoord(-33, 100));
		String base64 = Base64.getEncoder().encodeToString(SelectionCodec.encode(selection));
		assertEquals(selection, SelectionCodec.decode(base64));
	}

	@Test
	void regionsAtTheWorldLimitAreAccepted() throws Exception {
		int max = RegionCoord.MAX_ABS;
		byte[] bytes = new Raw().header(1, 0, 3).full(max, -max).partial(-max, max, 0, 1023).full(0, max).build();
		Selection selection = SelectionCodec.decode(bytes);
		assertEquals(3, selection.storedRegionCount());
		assertTrue(selection.isRegionSelected(new RegionCoord(max, -max)));
		assertEquals(2, selection.storedChunks(new RegionCoord(-max, max)).size());
	}

	// ------------------------------------------------------------------ bit layout

	@Test
	void chunkThreeOneOfRegionZeroZeroIsBitThreeOfByteFourOfTheBitmap() throws Exception {
		Selection selection = new Selection();
		selection.addChunk(new ChunkCoord(3, 1));
		byte[] encoded = SelectionCodec.encode(selection);

		// 6 header bytes + 9 bytes region record, then 128 bitmap bytes.
		assertEquals(6 + 9 + 128, encoded.length);
		assertEquals(1, encoded[0], "version");
		assertEquals(0, encoded[1], "flags");
		assertArrayEquals(new byte[] {0, 0, 0, 1}, Arrays.copyOfRange(encoded, 2, 6), "count, big endian");
		assertArrayEquals(new byte[8], Arrays.copyOfRange(encoded, 6, 14), "region 0,0");
		assertEquals(1, encoded[14], "kind partial");
		int index = 3 + 1 * 32;
		assertEquals(35, index);
		byte[] bitmap = Arrays.copyOfRange(encoded, 15, 15 + 128);
		for (int i = 0; i < bitmap.length; i++) {
			assertEquals(i == 4 ? 0x08 : 0, bitmap[i], "bitmap byte " + i);
		}

		// The same bytes, built by hand, decode to exactly that chunk.
		Selection decoded = SelectionCodec.decode(new Raw().header(1, 0, 1).partial(0, 0, 35).build());
		assertEquals(1, decoded.storedChunkCount());
		assertTrue(decoded.isChunkSelected(3, 1));
		assertFalse(decoded.isChunkSelected(1, 3));
	}

	@Test
	void theRegionHeaderUsesBigEndianSignedCoordinates() throws Exception {
		Selection selection = new Selection();
		selection.addRegion(new RegionCoord(-2, 258));
		byte[] encoded = SelectionCodec.encode(selection);
		assertArrayEquals(new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFE, 0, 0, 1, 2, 0},
				Arrays.copyOfRange(encoded, 6, 15));
		assertEquals(15, encoded.length);
	}

	@Test
	void everyChunkIndexSurvivesTheBitmap() throws Exception {
		for (int index = 0; index < 1024; index += 37) {
			Selection decoded = SelectionCodec.decode(new Raw().header(1, 0, 1).partial(4, -4, index).build());
			ChunkCoord expected = new RegionCoord(4, -4).chunk(index);
			assertEquals(1, decoded.storedChunkCount());
			assertTrue(decoded.isChunkSelected(expected), "index " + index);
		}
	}

	// ------------------------------------------------------------------ rejection

	@Test
	void rejectsAWrongVersion() {
		assertInvalid("version", new Raw().header(0, 0, 0).build());
		assertInvalid("version", new Raw().header(2, 0, 0).build());
		assertInvalid("version", new Raw().header(255, 0, 0).build());
	}

	@Test
	void rejectsUnknownFlagBits() {
		for (int flags : new int[] {2, 3, 4, 0x80, 0xFE, 0xFF}) {
			assertInvalid("flags", new Raw().header(1, flags, 0).build());
		}
	}

	@Test
	void rejectsNegativeAndExcessiveCounts() {
		assertInvalid("too_many_regions", new Raw().header(1, 0, -1).build());
		assertInvalid("too_many_regions", new Raw().header(1, 0, Integer.MIN_VALUE).build());
		assertInvalid("too_many_regions", new Raw().header(1, 0, SelectionCodec.MAX_REGIONS + 1).build());
		assertInvalid("too_many_regions", new Raw().header(1, 0, Integer.MAX_VALUE).build());
		// At the limit the count is fine; the missing data is what fails.
		assertInvalid("truncated", new Raw().header(1, 0, SelectionCodec.MAX_REGIONS).build());
	}

	@Test
	void rejectsRegionsOutsideTheWorldLimits() {
		int over = RegionCoord.MAX_ABS + 1;
		assertInvalid("region", new Raw().header(1, 0, 1).full(over, 0).build());
		assertInvalid("region", new Raw().header(1, 0, 1).full(0, over).build());
		assertInvalid("region", new Raw().header(1, 0, 1).full(-over, 0).build());
		assertInvalid("region", new Raw().header(1, 0, 1).full(0, -over).build());
		assertInvalid("region", new Raw().header(1, 0, 1).full(Integer.MIN_VALUE, 0).build());
		assertInvalid("region", new Raw().header(1, 0, 1).full(0, Integer.MAX_VALUE).build());
		assertInvalid("region", new Raw().header(1, 0, 1).partial(over, over, 3).build());
	}

	@Test
	void rejectsADuplicateRegion() {
		assertInvalid("region", new Raw().header(1, 0, 2).full(1, 1).full(1, 1).build());
		assertInvalid("region", new Raw().header(1, 0, 2).partial(1, 1, 3).full(1, 1).build());
		assertInvalid("region", new Raw().header(1, 0, 2).partial(1, 1, 3).partial(1, 1, 4).build());
	}

	@Test
	void rejectsAnUnknownRegionKind() {
		assertInvalid("region_kind", new Raw().header(1, 0, 1).kind(0, 0, 2).build());
		assertInvalid("region_kind", new Raw().header(1, 0, 1).kind(0, 0, 255).build());
	}

	@Test
	void rejectsEmptyAndFullPartialBitmaps() {
		assertInvalid("partial_region", new Raw().header(1, 0, 1).partial(0, 0, new byte[128]).build());
		byte[] full = new byte[128];
		Arrays.fill(full, (byte) 0xFF);
		assertInvalid("partial_region", new Raw().header(1, 0, 1).partial(0, 0, full).build());
		// One bit short of full is fine.
		full[127] = (byte) 0x7F;
		assertEquals(1023, countChunks(new Raw().header(1, 0, 1).partial(0, 0, full).build()));
	}

	private static long countChunks(byte[] bytes) {
		try {
			return SelectionCodec.decode(bytes).storedChunkCount();
		} catch (SelectionCodec.InvalidSelection e) {
			throw new AssertionError(e);
		}
	}

	@Test
	void rejectsTruncatedInput() throws Exception {
		assertInvalid("truncated", new byte[0]);
		assertInvalid("truncated", new byte[] {1});
		assertInvalid("truncated", new byte[] {1, 0});
		assertInvalid("truncated", new byte[] {1, 0, 0, 0, 0});

		Selection selection = new Selection();
		selection.addRegion(new RegionCoord(1, 2));
		selection.addChunk(new ChunkCoord(-5, -5));
		byte[] valid = SelectionCodec.encode(selection);
		for (int cut = 1; cut < valid.length; cut += 7) {
			byte[] shortened = Arrays.copyOf(valid, valid.length - cut);
			SelectionCodec.InvalidSelection e = assertThrows(SelectionCodec.InvalidSelection.class,
					() -> SelectionCodec.decode(shortened), "cut " + cut);
			assertEquals("truncated", e.getMessage(), "cut " + cut);
		}
		// Also one byte short.
		assertInvalid("truncated", Arrays.copyOf(valid, valid.length - 1));
	}

	@Test
	void rejectsTrailingBytes() throws Exception {
		assertInvalid("trailing_bytes", new Raw().header(1, 0, 0).trailing(0).build());
		assertInvalid("trailing_bytes", new Raw().header(1, 0, 1).full(0, 0).trailing(7).build());
		byte[] valid = SelectionCodec.encode(new Selection());
		assertInvalid("trailing_bytes", Arrays.copyOf(valid, valid.length + 1));
	}

	@Test
	void rejectsInvalidBase64AndNull() {
		for (String text : new String[] {"!!!", "AAAA AAAA", "AAA$", "AA=A", "äöü", "AQAAAAAA\n"}) {
			SelectionCodec.InvalidSelection e = assertThrows(SelectionCodec.InvalidSelection.class,
					() -> SelectionCodec.decode(text), text);
			assertEquals("base64", e.getMessage(), text);
		}
		SelectionCodec.InvalidSelection missing = assertThrows(SelectionCodec.InvalidSelection.class,
				() -> SelectionCodec.decode((String) null));
		assertEquals("missing", missing.getMessage());
	}

	@Test
	void validBase64OfGarbageIsStillRejectedAsASelection() {
		// "AAAA" decodes to three zero bytes: version 0.
		SelectionCodec.InvalidSelection e = assertThrows(SelectionCodec.InvalidSelection.class,
				() -> SelectionCodec.decode("AAAA"));
		assertEquals("version", e.getMessage());
		assertThrows(SelectionCodec.InvalidSelection.class, () -> SelectionCodec.decode(""));
	}
}
