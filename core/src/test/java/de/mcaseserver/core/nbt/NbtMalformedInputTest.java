package de.mcaseserver.core.nbt;

import static de.mcaseserver.core.nbt.NbtTestSupport.DEFAULT;
import static de.mcaseserver.core.nbt.NbtTestSupport.assertMalformed;
import static de.mcaseserver.core.nbt.NbtTestSupport.bytes;
import static de.mcaseserver.core.nbt.NbtTestSupport.read;
import static de.mcaseserver.core.nbt.NbtTestSupport.rootDoc;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NbtMalformedInputTest {
	private static final int[] LENGTH_KINDS = {7, 11, 12, 9};

	private static byte[] validDocument() {
		return NbtTestSupport.bytes(out -> {
			out.writeByte(10);
			out.writeUTF("root");
			out.writeByte(1);
			out.writeUTF("b");
			out.writeByte(7);
			out.writeByte(8);
			out.writeUTF("s");
			out.writeUTF("hällo 日");
			out.writeByte(7);
			out.writeUTF("ba");
			out.writeInt(3);
			out.write(new byte[] {1, 2, 3});
			out.writeByte(11);
			out.writeUTF("ia");
			out.writeInt(2);
			out.writeInt(5);
			out.writeInt(6);
			out.writeByte(12);
			out.writeUTF("la");
			out.writeInt(1);
			out.writeLong(9);
			out.writeByte(9);
			out.writeUTF("l");
			out.writeByte(10);
			out.writeInt(2);
			out.writeByte(3);
			out.writeUTF("i");
			out.writeInt(1);
			out.writeByte(0);
			out.writeByte(0);
			out.writeByte(10);
			out.writeUTF("c");
			out.writeByte(6);
			out.writeUTF("d");
			out.writeDouble(1.5);
			out.writeByte(0);
			out.writeByte(0);
		});
	}

	// ---- basic structure ---------------------------------------------------------------------------------------

	@Test
	void emptyInput() {
		assertMalformed(new byte[0], "empty input");
	}

	@ParameterizedTest
	@ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 11, 12, 13, 99, 255})
	void rootThatIsNotACompound(int typeId) {
		byte[] data = bytes(out -> {
			out.writeByte(typeId);
			out.writeUTF("");
			out.writeInt(0);
			out.writeLong(0);
		});
		assertMalformed(data, "root type " + typeId);
	}

	@Test
	void onlyTheRootTypeByte() {
		assertMalformed(new byte[] {10}, "type byte only");
		assertMalformed(new byte[] {10, 0}, "half a name length");
	}

	@Test
	void everyProperPrefixOfAValidDocumentIsRejected() throws NbtException {
		byte[] doc = validDocument();
		read(doc);
		for (int n = 0; n < doc.length; n++) {
			// Copy of the prefix: the end of the array is the end of the data.
			assertMalformed(Arrays.copyOf(doc, n), "prefix copy of length " + n);
			// Range over the full array: the reader must stop at offset + length, not at the array end.
			int length = n;
			assertThrows(NbtException.class, () -> NbtReader.readCompoundRoot(doc, 0, length, DEFAULT),
					"prefix range of length " + length);
		}
	}

	@Test
	void everyProperPrefixOfRandomDocumentsIsRejected() {
		for (long seed = 1; seed <= 25; seed++) {
			byte[] doc = NbtTestSupport.encode(NbtTestSupport.randomRoot(new Random(seed), 6));
			for (int n = 0; n < doc.length; n++) {
				assertMalformed(Arrays.copyOf(doc, n), "seed " + seed + " prefix length " + n);
			}
		}
	}

	@Test
	void invalidRangeArgumentsAreRejectedAsIllegalArguments() {
		byte[] data = validDocument();
		assertThrows(IllegalArgumentException.class, () -> NbtReader.readCompoundRoot(data, -1, 1, DEFAULT));
		assertThrows(IllegalArgumentException.class, () -> NbtReader.readCompoundRoot(data, 0, -1, DEFAULT));
		assertThrows(IllegalArgumentException.class, () -> NbtReader.readCompoundRoot(data, data.length, 1, DEFAULT));
		assertThrows(IllegalArgumentException.class,
				() -> NbtReader.readCompoundRoot(data, Integer.MAX_VALUE, Integer.MAX_VALUE, DEFAULT));
	}

	// ---- type ids ----------------------------------------------------------------------------------------------

	@ParameterizedTest
	@ValueSource(ints = {13, 14, 100, 127, 128, 255})
	void unknownTypeIdAsCompoundChild(int typeId) {
		byte[] data = rootDoc(out -> {
			out.writeByte(typeId);
			out.writeUTF("x");
			out.writeInt(0);
			out.writeByte(0);
		});
		assertMalformed(data, "child type " + typeId);
	}

	@ParameterizedTest
	@ValueSource(ints = {13, 14, 100, 127, 128, 255})
	void unknownElementTypeInList(int typeId) {
		byte[] data = rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("l");
			out.writeByte(typeId);
			out.writeInt(0);
			out.writeByte(0);
		});
		assertMalformed(data, "list element type " + typeId);
		byte[] nonEmpty = rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("l");
			out.writeByte(typeId);
			out.writeInt(2);
			out.write(new byte[16]);
			out.writeByte(0);
		});
		assertMalformed(nonEmpty, "non-empty list element type " + typeId);
	}

	// ---- lengths -----------------------------------------------------------------------------------------------

	@Test
	void negativeArrayAndListLengths() {
		for (int type : LENGTH_KINDS) {
			for (int length : new int[] {-1, -2, Integer.MIN_VALUE, Integer.MIN_VALUE + 1}) {
				byte[] data = rootDoc(out -> {
					out.writeByte(type);
					out.writeUTF("a");
					if (type == 9) {
						out.writeByte(1);
					}
					out.writeInt(length);
					out.write(new byte[64]);
					out.writeByte(0);
				});
				assertMalformed(data, "type " + type + " length " + length);
			}
		}
	}

	@Test
	void hugeDeclaredArrayLengthsWithTinyInput() {
		int[] lengths = {Integer.MAX_VALUE, Integer.MAX_VALUE - 1, 0x40000000, 0x20000000, 0x10000000, 1_000_000, 100};
		for (int type : new int[] {7, 11, 12}) {
			for (int length : lengths) {
				byte[] data = rootDoc(out -> {
					out.writeByte(type);
					out.writeUTF("a");
					out.writeInt(length);
					out.write(new byte[16]);
					out.writeByte(0);
				});
				assertMalformed(data, "array type " + type + " length " + length);
			}
		}
	}

	@Test
	void hugeDeclaredListLengthsWithTinyInputForEveryElementType() {
		int[] lengths = {Integer.MAX_VALUE, 0x40000000, 0x20000000, 1_000_000, 100};
		for (TagType elementType : TagType.values()) {
			for (int length : lengths) {
				byte[] data = rootDoc(out -> {
					out.writeByte(9);
					out.writeUTF("l");
					out.writeByte(elementType.id());
					out.writeInt(length);
					out.write(new byte[16]);
					out.writeByte(0);
				});
				assertMalformed(data, "list of " + elementType + " length " + length);
			}
		}
	}

	@Test
	void listOfEndWithPositiveLength() {
		for (int length : new int[] {1, 2, 1000, Integer.MAX_VALUE}) {
			byte[] data = rootDoc(out -> {
				out.writeByte(9);
				out.writeUTF("l");
				out.writeByte(0);
				out.writeInt(length);
				out.write(new byte[2048]);
				out.writeByte(0);
			});
			assertMalformed(data, "list of END length " + length);
		}
	}

	@Test
	void listOfEndWithZeroLengthIsValid() throws NbtException {
		byte[] data = rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("l");
			out.writeByte(0);
			out.writeInt(0);
			out.writeByte(0);
		});
		assertEquals(TagType.END, ((CompoundTag) read(data).tag()).getList("l").elementType());
	}

	@Test
	void arrayDeclaringMoreElementsThanRemain() {
		byte[] data = rootDoc(out -> {
			out.writeByte(11);
			out.writeUTF("ia");
			out.writeInt(3);
			out.writeInt(1);
			out.writeInt(2);
			// third int missing, root END missing too
		});
		assertMalformed(data, "int array too short");
	}

	@Test
	void listWhoseElementsAreTruncated() {
		byte[] data = rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("l");
			out.writeByte(10);
			out.writeInt(3);
			out.writeByte(0);
			out.writeByte(0);
			// third compound and the root END are missing
		});
		assertMalformed(data, "compound list too short");
	}

	// ---- strings -----------------------------------------------------------------------------------------------

	@Test
	void stringLengthBeyondInput() {
		byte[] value = {10, 0, 0, 8, 0, 1, 's', 0, 100, 'a', 'b', 'c'};
		assertMalformed(value, "string value");
		byte[] maxValue = {10, 0, 0, 8, 0, 1, 's', (byte) 0xFF, (byte) 0xFF, 'a', 'b', 'c', 0};
		assertMalformed(maxValue, "string value 65535");
		byte[] rootName = {10, (byte) 0xFF, (byte) 0xFF, 'a'};
		assertMalformed(rootName, "root name");
		byte[] key = {10, 0, 0, 1, 0x7f, (byte) 0xFF, 'a', 'b', 0};
		assertMalformed(key, "compound key");
		byte[] listElement = {10, 0, 0, 9, 0, 1, 'l', 8, 0, 0, 0, 1, 0, 50, 'a', 0};
		assertMalformed(listElement, "list string element");
		byte[] lengthOnly = {10, 0, 0, 8, 0, 1, 's', 0};
		assertMalformed(lengthOnly, "half a string length");
	}

	private enum Placement {
		ROOT_NAME, KEY, VALUE, LIST_ELEMENT
	}

	private static byte[] docWithString(Placement placement, byte[] encodedString) {
		return bytes(out -> {
			out.writeByte(10);
			if (placement == Placement.ROOT_NAME) {
				out.writeShort(encodedString.length);
				out.write(encodedString);
			} else {
				out.writeUTF("");
			}
			switch (placement) {
				case ROOT_NAME -> out.writeByte(0);
				case KEY -> {
					out.writeByte(1);
					out.writeShort(encodedString.length);
					out.write(encodedString);
					out.writeByte(1);
					out.writeByte(0);
				}
				case VALUE -> {
					out.writeByte(8);
					out.writeUTF("s");
					out.writeShort(encodedString.length);
					out.write(encodedString);
					out.writeByte(0);
				}
				case LIST_ELEMENT -> {
					out.writeByte(9);
					out.writeUTF("l");
					out.writeByte(8);
					out.writeInt(1);
					out.writeShort(encodedString.length);
					out.write(encodedString);
					out.writeByte(0);
				}
			}
		});
	}

	private static byte[][] malformedUtf8() {
		return new byte[][] {
			{(byte) 0x80}, // lone continuation byte
			{(byte) 0xBF}, // lone continuation byte
			{'a', (byte) 0x80, 'b'}, // continuation byte after ASCII
			{(byte) 0xC3}, // truncated 2-byte sequence
			{(byte) 0xC3, 0x28}, // 2-byte lead with non-continuation
			{(byte) 0xE6}, // truncated 3-byte sequence (1 of 3)
			{(byte) 0xE6, (byte) 0x97}, // truncated 3-byte sequence (2 of 3)
			{(byte) 0xE6, (byte) 0x97, 0x28}, // 3-byte with bad last byte
			{(byte) 0xE6, 0x28, (byte) 0xA5}, // 3-byte with bad middle byte
			{(byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x80}, // 4-byte standard UTF-8 (not modified UTF-8)
			{(byte) 0xF0}, // 4-byte lead only
			{(byte) 0xF8, (byte) 0x88, (byte) 0x80, (byte) 0x80, (byte) 0x80}, // 5-byte lead
			{(byte) 0xFC}, // 6-byte lead
			{(byte) 0xFE},
			{(byte) 0xFF},
		};
	}

	@Test
	void malformedModifiedUtf8InEveryStringPosition() {
		for (Placement placement : Placement.values()) {
			for (byte[] bad : malformedUtf8()) {
				assertMalformed(docWithString(placement, bad),
						placement + " " + Arrays.toString(bad));
			}
		}
	}

	/** A multi-byte sequence must not be completed with bytes that lie beyond the declared string length. */
	@Test
	void sequenceSpillingPastDeclaredStringLengthIsRejected() {
		// Declared length 1 covers only the lead byte 0xC3; the following 0xA4 would complete it if the length were
		// ignored, and the trailing 0x00 would then close the root compound.
		byte[] twoByte = {10, 0, 0, 8, 0, 1, 's', 0, 1, (byte) 0xC3, (byte) 0xA4, 0};
		assertMalformed(twoByte, "2-byte spill");
		byte[] threeByte = {10, 0, 0, 8, 0, 1, 's', 0, 2, (byte) 0xE6, (byte) 0x97, (byte) 0xA5, 0};
		assertMalformed(threeByte, "3-byte spill");
	}

	// ---- depth -------------------------------------------------------------------------------------------------

	@Test
	void nestedCompoundsAtAndBeyondDefaultDepth() throws NbtException {
		read(NbtTestSupport.nestedCompoundDoc(512));
		assertMalformed(NbtTestSupport.nestedCompoundDoc(513), "513 nested compounds");
		assertMalformed(NbtTestSupport.nestedCompoundDoc(600), "600 nested compounds");
		assertMalformed(NbtTestSupport.nestedCompoundDoc(100_000), "100000 nested compounds");
	}

	@Test
	void nestedListsAtAndBeyondDefaultDepth() throws NbtException {
		// The innermost list sits at depth lists + 1 because the root compound is depth 1.
		read(NbtTestSupport.nestedListDoc(511));
		assertMalformed(NbtTestSupport.nestedListDoc(512), "512 nested lists");
		assertMalformed(NbtTestSupport.nestedListDoc(513), "513 nested lists");
		assertMalformed(NbtTestSupport.nestedListDoc(20_000), "20000 nested lists");
	}

	@Test
	void mixedNestingAtAndBeyondDefaultDepth() throws NbtException {
		read(NbtTestSupport.mixedNestedDoc(255));
		assertMalformed(NbtTestSupport.mixedNestedDoc(256), "512 alternating levels");
		assertMalformed(NbtTestSupport.mixedNestedDoc(5_000), "10000 alternating levels");
	}

	@Test
	void customDepthLimits() throws NbtException {
		for (int max : new int[] {1, 2, 3, 10, 64}) {
			NbtLimits limits = new NbtLimits(max, 1_000_000);
			NbtReader.readCompoundRoot(NbtTestSupport.nestedCompoundDoc(max), limits);
			assertMalformed(NbtTestSupport.nestedCompoundDoc(max + 1), limits, "compounds, max " + max);
			if (max >= 2) {
				NbtReader.readCompoundRoot(NbtTestSupport.nestedListDoc(max - 1), limits);
			}
			assertMalformed(NbtTestSupport.nestedListDoc(max), limits, "lists, max " + max);
			assertMalformed(NbtTestSupport.nestedListDoc(max + 5), limits, "more lists, max " + max);
		}
	}

	@Test
	void depthLimitOfOneAllowsOnlyAFlatRoot() throws NbtException {
		NbtLimits one = new NbtLimits(1, 1000);
		byte[] flat = rootDoc(out -> {
			out.writeByte(3);
			out.writeUTF("i");
			out.writeInt(1);
			out.writeByte(0);
		});
		NbtReader.readCompoundRoot(flat, one);

		byte[] withCompound = rootDoc(out -> {
			out.writeByte(10);
			out.writeUTF("c");
			out.writeByte(0);
			out.writeByte(0);
		});
		assertMalformed(withCompound, one, "nested compound at max depth 1");

		byte[] withList = rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("l");
			out.writeByte(0);
			out.writeInt(0);
			out.writeByte(0);
		});
		assertMalformed(withList, one, "empty list at max depth 1");
	}

	@Test
	void depthIsCheckedBeforeTruncationCanHideIt() {
		// Deeply nested headers without any closing bytes: must fail with NbtException either way.
		byte[] data = bytes(out -> {
			out.writeByte(10);
			out.writeUTF("");
			for (int i = 0; i < 1000; i++) {
				out.writeByte(10);
				out.writeUTF("c");
			}
		});
		assertMalformed(data, "unterminated deep nesting");
	}

	// ---- tag budget --------------------------------------------------------------------------------------------

	private static byte[] flatDoc(int entries) {
		return rootDoc(out -> {
			for (int i = 0; i < entries; i++) {
				out.writeByte(3);
				out.writeUTF("k" + i);
				out.writeInt(i);
			}
			out.writeByte(0);
		});
	}

	@Test
	void tagCountLimitIsExactForCompoundEntries() throws NbtException {
		byte[] doc = flatDoc(50);
		// 50 ints plus the root.
		NbtReader.readCompoundRoot(doc, new NbtLimits(512, 51));
		assertMalformed(doc, new NbtLimits(512, 50), "tag budget 50 for 51 tags");
		assertMalformed(doc, new NbtLimits(512, 1), "tag budget 1");
	}

	@Test
	void tagCountLimitIsExactForListElements() throws NbtException {
		byte[] doc = rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("l");
			out.writeByte(3);
			out.writeInt(10);
			for (int i = 0; i < 10; i++) {
				out.writeInt(i);
			}
			out.writeByte(0);
		});
		// root + list + 10 elements
		NbtReader.readCompoundRoot(doc, new NbtLimits(512, 12));
		assertMalformed(doc, new NbtLimits(512, 11), "tag budget 11 for 12 tags");
	}

	@Test
	void emptyRootNeedsABudgetOfOne() throws NbtException {
		byte[] empty = rootDoc(out -> out.writeByte(0));
		NbtReader.readCompoundRoot(empty, new NbtLimits(1, 1));
		assertMalformed(flatDoc(1), new NbtLimits(1, 1), "root plus one entry with budget 1");
	}

	@Test
	void manyEmptyCompoundsInAListExceedTheTagBudget() {
		int count = 100_000;
		byte[] doc = rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("l");
			out.writeByte(10);
			out.writeInt(count);
			out.write(new byte[count]);
			out.writeByte(0);
		});
		assertMalformed(doc, new NbtLimits(512, 1000), "100000 compounds, budget 1000");
	}

	@Test
	void limitsRejectOutOfRangeValues() {
		assertThrows(IllegalArgumentException.class, () -> new NbtLimits(0, 10));
		assertThrows(IllegalArgumentException.class, () -> new NbtLimits(513, 10));
		assertThrows(IllegalArgumentException.class, () -> new NbtLimits(512, 0));
		assertEquals(512, NbtLimits.DEFAULT.maxDepth());
	}
}
