package de.mcaseserver.core.nbt;

import static de.mcaseserver.core.nbt.NbtTestSupport.DEFAULT;
import static de.mcaseserver.core.nbt.NbtTestSupport.bytes;
import static de.mcaseserver.core.nbt.NbtTestSupport.encode;
import static de.mcaseserver.core.nbt.NbtTestSupport.read;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.Tag.ByteTag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import de.mcaseserver.core.nbt.Tag.FloatTag;
import de.mcaseserver.core.nbt.Tag.IntTag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Compares the reader and writer against bytes produced by {@link java.io.DataOutputStream} / literals. */
class NbtInteropTest {
	private static final String FANCY = "ä日\0😀x";

	private static byte[] handBuiltDocument() {
		return bytes(out -> {
			out.writeByte(10);
			out.writeUTF("hello world");

			out.writeByte(1);
			out.writeUTF("byte");
			out.writeByte(-5);

			out.writeByte(2);
			out.writeUTF("short");
			out.writeShort(-12345);

			out.writeByte(3);
			out.writeUTF("int");
			out.writeInt(0x12345678);

			out.writeByte(4);
			out.writeUTF("long");
			out.writeLong(Long.MIN_VALUE + 1234);

			out.writeByte(5);
			out.writeUTF("float");
			out.writeFloat(3.5f);

			out.writeByte(6);
			out.writeUTF("double");
			out.writeDouble(-2.25e100);

			out.writeByte(7);
			out.writeUTF("bytes");
			out.writeInt(3);
			out.write(new byte[] {1, -2, 3});

			out.writeByte(8);
			out.writeUTF("str");
			out.writeUTF(FANCY);

			out.writeByte(9);
			out.writeUTF("listInt");
			out.writeByte(3);
			out.writeInt(2);
			out.writeInt(7);
			out.writeInt(-8);

			out.writeByte(9);
			out.writeUTF("listCompound");
			out.writeByte(10);
			out.writeInt(2);
			out.writeByte(1);
			out.writeUTF("a");
			out.writeByte(1);
			out.writeByte(0);
			out.writeByte(0);

			out.writeByte(9);
			out.writeUTF("emptyEnd");
			out.writeByte(0);
			out.writeInt(0);

			out.writeByte(9);
			out.writeUTF("emptyString");
			out.writeByte(8);
			out.writeInt(0);

			out.writeByte(10);
			out.writeUTF("nested");
			out.writeByte(8);
			out.writeUTF("x");
			out.writeUTF("y");
			out.writeByte(0);

			out.writeByte(11);
			out.writeUTF("ints");
			out.writeInt(2);
			out.writeInt(1);
			out.writeInt(2);

			out.writeByte(12);
			out.writeUTF("longs");
			out.writeInt(1);
			out.writeLong(-1L);

			out.writeByte(1);
			out.writeUTF("kä日");
			out.writeByte(1);

			out.writeByte(0);
		});
	}

	private static NamedTag expectedDocument() {
		CompoundTag root = new CompoundTag();
		root.putByte("byte", (byte) -5);
		root.putShort("short", (short) -12345);
		root.putInt("int", 0x12345678);
		root.putLong("long", Long.MIN_VALUE + 1234);
		root.putFloat("float", 3.5f);
		root.putDouble("double", -2.25e100);
		root.putByteArray("bytes", new byte[] {1, -2, 3});
		root.putString("str", FANCY);

		ListTag listInt = new ListTag();
		listInt.add(new IntTag(7));
		listInt.add(new IntTag(-8));
		root.put("listInt", listInt);

		ListTag listCompound = new ListTag();
		CompoundTag first = new CompoundTag();
		first.putByte("a", (byte) 1);
		listCompound.add(first);
		listCompound.add(new CompoundTag());
		root.put("listCompound", listCompound);

		root.put("emptyEnd", new ListTag());
		root.put("emptyString", new ListTag(TagType.STRING, 0));

		CompoundTag nested = new CompoundTag();
		nested.putString("x", "y");
		root.put("nested", nested);

		root.putIntArray("ints", new int[] {1, 2});
		root.putLongArray("longs", new long[] {-1L});
		root.putByte("kä日", (byte) 1);
		return new NamedTag("hello world", root);
	}

	@Test
	void readerDecodesHandBuiltDocument() throws NbtException {
		NamedTag decoded = read(handBuiltDocument());

		assertEquals("hello world", decoded.name());
		assertEquals(expectedDocument().tag(), decoded.tag());
		CompoundTag root = (CompoundTag) decoded.tag();
		assertEquals(FANCY, root.getString("str"));
		assertEquals(TagType.STRING, root.getList("emptyString").elementType());
		assertEquals(TagType.END, root.getList("emptyEnd").elementType());
	}

	@Test
	void writerProducesHandBuiltBytes() {
		assertArrayEquals(handBuiltDocument(), encode(expectedDocument()));
	}

	@Test
	void readerHonoursOffsetAndLengthAndIgnoresTrailingBytes() throws NbtException {
		byte[] doc = handBuiltDocument();
		byte[] padded = new byte[doc.length + 20];
		Arrays.fill(padded, (byte) 0xff);
		System.arraycopy(doc, 0, padded, 7, doc.length);

		assertEquals(expectedDocument(), NbtReader.readCompoundRoot(padded, 7, doc.length, DEFAULT));
		// Trailing bytes after the root are ignored.
		assertEquals(expectedDocument(), NbtReader.readCompoundRoot(padded, 7, padded.length - 7, DEFAULT));
	}

	/** Modified UTF-8 bytes written as literals so that the check does not depend on DataOutputStream. */
	@Test
	void modifiedUtf8LiteralBytes() throws NbtException {
		byte[] literal = {
			10, 0, 0,
			8, 0, 1, 's',
			0, 14,
			'a',
			(byte) 0xC0, (byte) 0x80, // U+0000
			(byte) 0xC3, (byte) 0xA4, // U+00E4
			(byte) 0xE6, (byte) 0x97, (byte) 0xA5, // U+65E5
			(byte) 0xED, (byte) 0xA0, (byte) 0xBD, // high surrogate U+D83D
			(byte) 0xED, (byte) 0xB8, (byte) 0x80, // low surrogate U+DE00
			0
		};
		String expected = "a\0ä日😀";

		NamedTag decoded = read(literal);

		assertEquals(expected, ((CompoundTag) decoded.tag()).getString("s"));
		CompoundTag tree = new CompoundTag();
		tree.putString("s", expected);
		assertArrayEquals(literal, encode(new NamedTag("", tree)));
	}

	/** DataInput#readUTF (and thus vanilla) accepts a raw 0x00 byte inside a string. */
	@Test
	void rawNulByteInStringIsAccepted() throws NbtException {
		byte[] literal = {10, 0, 0, 8, 0, 1, 's', 0, 3, 'a', 0, 'b', 0};

		assertEquals("a\0b", ((CompoundTag) read(literal).tag()).getString("s"));
	}

	@Test
	void bigEndianFieldsAreDecodedByByteValue() throws NbtException {
		byte[] literal = {
			10, 0, 0,
			2, 0, 1, 's', (byte) 0x80, 0x01, // short -32767
			3, 0, 1, 'i', (byte) 0xFF, 0x00, 0x00, (byte) 0x80, // int with sign bit set and low byte high bit
			4, 0, 1, 'l', (byte) 0x80, 0, 0, 0, 0, 0, 0, (byte) 0xFF, // long
			1, 0, 1, 'b', (byte) 0xFF, // byte -1
			0
		};
		CompoundTag root = (CompoundTag) read(literal).tag();

		assertEquals(-32767, root.getInt("s", 0));
		assertEquals(0xFF000080, root.getInt("i", 0));
		assertEquals(0x80000000000000FFL, root.getLong("l", 0));
		assertEquals(new ByteTag((byte) -1), root.get("b"));
		assertTrue(root.get("s") instanceof Tag.ShortTag);
	}

	/**
	 * Unmodified data must round-trip byte-identically (see CompoundTag javadoc). Floating point values with a
	 * non-canonical NaN bit pattern are legal NBT and occur in real worlds.
	 */
	@Test
	void nonCanonicalNanBitPatternsSurviveReencoding() throws NbtException {
		byte[] literal = bytes(out -> {
			out.writeByte(10);
			out.writeUTF("");
			out.writeByte(5);
			out.writeUTF("f");
			out.writeInt(0x7FC00001);
			out.writeByte(6);
			out.writeUTF("d");
			out.writeLong(0x7FF8000000000001L);
			out.writeByte(0);
		});
		NamedTag decoded = read(literal);
		CompoundTag root = (CompoundTag) decoded.tag();
		assertTrue(Float.isNaN(((FloatTag) root.get("f")).value()));
		assertTrue(Double.isNaN(((DoubleTag) root.get("d")).value()));

		// Regression (fixed in phase 2): NbtWriter uses DataOutputStream.writeFloat/writeDouble, which canonicalise NaN payloads
		// (floatToIntBits / doubleToLongBits), so re-encoding changes the bytes. writeInt(floatToRawIntBits) is needed.
		assertArrayEquals(literal, encode(decoded));
	}

	@Test
	void stringTagValueSurvivesRoundTripUnchanged() throws NbtException {
		CompoundTag root = new CompoundTag();
		root.put("s", new StringTag(FANCY));
		assertEquals(new StringTag(FANCY), ((CompoundTag) read(encode(new NamedTag("", root))).tag()).get("s"));
	}
}
