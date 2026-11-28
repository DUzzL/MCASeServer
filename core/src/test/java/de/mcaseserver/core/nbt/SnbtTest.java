package de.mcaseserver.core.nbt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import de.mcaseserver.core.nbt.Snbt.Limits;
import de.mcaseserver.core.nbt.Snbt.SnbtException;
import de.mcaseserver.core.nbt.Tag.ByteTag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import de.mcaseserver.core.nbt.Tag.FloatTag;
import de.mcaseserver.core.nbt.Tag.IntTag;
import de.mcaseserver.core.nbt.Tag.LongTag;
import de.mcaseserver.core.nbt.Tag.ShortTag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import org.junit.jupiter.api.Test;

class SnbtTest {
	private static final Limits LIMITS = Limits.DEFAULT;

	private static Tag parse(String text) throws SnbtException {
		return Snbt.parse(text, LIMITS);
	}

	@Test
	void parsesScalarTypes() throws SnbtException {
		CompoundTag c = Snbt.parseCompound("{a:1b,b:2s,c:3,d:4L,e:1.5f,f:2.5d,g:2.5,h:true,i:false,j:\"x\",k:bare_1}",
				LIMITS);
		assertEquals(new ByteTag((byte) 1), c.get("a"));
		assertEquals(new ShortTag((short) 2), c.get("b"));
		assertEquals(new IntTag(3), c.get("c"));
		assertEquals(new LongTag(4), c.get("d"));
		assertEquals(new FloatTag(1.5f), c.get("e"));
		assertEquals(new DoubleTag(2.5), c.get("f"));
		assertEquals(new DoubleTag(2.5), c.get("g"));
		assertEquals(new ByteTag((byte) 1), c.get("h"));
		assertEquals(new ByteTag((byte) 0), c.get("i"));
		assertEquals(new StringTag("x"), c.get("j"));
		assertEquals(new StringTag("bare_1"), c.get("k"));
	}

	@Test
	void suffixesAreCaseInsensitive() throws SnbtException {
		assertEquals(new LongTag(7), parse("7l"));
		assertEquals(new ByteTag((byte) 7), parse("7B"));
		assertEquals(new FloatTag(7f), parse("7F"));
		assertEquals(new DoubleTag(7), parse("7D"));
	}

	@Test
	void numbersOutOfRangeAreStrings() throws SnbtException {
		assertEquals(new StringTag("300b"), parse("300b"));
		assertEquals(new StringTag("99999999999"), parse("99999999999"));
	}

	@Test
	void parsesQuotedStringsWithEscapes() throws SnbtException {
		assertEquals(new StringTag("a\"b\\c'd"), parse("\"a\\\"b\\\\c'd\""));
		assertEquals(new StringTag("it's"), parse("'it\\'s'"));
		assertEquals(new StringTag("123"), parse("\"123\""));
	}

	@Test
	void rejectsUnknownEscape() {
		assertThrows(SnbtException.class, () -> parse("\"a\\nb\""));
	}

	@Test
	void parsesListsAndArrays() throws SnbtException {
		ListTag list = assertInstanceOf(ListTag.class, parse("[1,2,3]"));
		assertEquals(3, list.size());
		assertEquals(TagType.INT, list.elementType());
		assertEquals(0, assertInstanceOf(ListTag.class, parse("[]")).size());
		assertArrayEquals(new byte[] {1, 2}, assertInstanceOf(Tag.ByteArrayTag.class, parse("[B;1b,2b]")).value());
		assertArrayEquals(new int[] {1, -2}, assertInstanceOf(Tag.IntArrayTag.class, parse("[I;1,-2]")).value());
		assertArrayEquals(new long[] {5L}, assertInstanceOf(Tag.LongArrayTag.class, parse("[L;5L]")).value());
		assertEquals(0, assertInstanceOf(Tag.IntArrayTag.class, parse("[I;]")).value().length);
	}

	@Test
	void rejectsMixedLists() {
		assertThrows(SnbtException.class, () -> parse("[1,2L]"));
		assertThrows(SnbtException.class, () -> parse("[I;1,2L]"));
	}

	@Test
	void parsesEmptyKeyAndQuotedKeys() throws SnbtException {
		CompoundTag c = Snbt.parseCompound("{\"\":\"minecraft:stone\",\"a b\":1}", LIMITS);
		assertEquals("minecraft:stone", c.getString(""));
		assertEquals(1, c.getInt("a b", 0));
	}

	@Test
	void rejectsDuplicateKeysTrailingCommasAndGarbage() {
		assertThrows(SnbtException.class, () -> parse("{a:1,a:2}"));
		assertThrows(SnbtException.class, () -> parse("{a:1,}"));
		assertThrows(SnbtException.class, () -> parse("[1,]"));
		assertThrows(SnbtException.class, () -> parse("{a:1} x"));
		assertThrows(SnbtException.class, () -> parse("{a:1"));
		assertThrows(SnbtException.class, () -> parse("{a 1}"));
		assertThrows(SnbtException.class, () -> parse(""));
		assertThrows(SnbtException.class, () -> parse("{a:}"));
	}

	@Test
	void reportsPosition() {
		SnbtException e = assertThrows(SnbtException.class, () -> parse("{a:1,b:}"));
		assertEquals(7, e.position());
	}

	@Test
	void parsePrefixReturnsEndIndex() throws SnbtException {
		Snbt.Parsed parsed = Snbt.parsePrefix("  {a:1} ; rest", 0, LIMITS);
		assertEquals(7, parsed.end());
		assertEquals(1, ((CompoundTag) parsed.tag()).getInt("a", 0));
	}

	@Test
	void enforcesLimits() {
		assertThrows(SnbtException.class, () -> Snbt.parse("[".repeat(40) + "]".repeat(40), LIMITS));
		assertThrows(SnbtException.class, () -> Snbt.parse("x".repeat(70_000), LIMITS));
		StringBuilder big = new StringBuilder("[I;");
		for (int i = 0; i < 5000; i++) {
			big.append(i == 0 ? "" : ",").append(i);
		}
		assertThrows(SnbtException.class, () -> Snbt.parse(big + "]", LIMITS));
		assertThrows(SnbtException.class, () -> Snbt.parse("[1,2,3,4]", new Limits(100, 4, 3, 10)));
	}

	@Test
	void writesCanonicalText() throws SnbtException {
		CompoundTag c = new CompoundTag();
		c.putString("", "minecraft:stone");
		c.putInt("level", 15);
		c.putByte("b", (byte) 1);
		c.putLong("l", 9L);
		c.putString("a b", "x\"y");
		c.putLongArray("arr", new long[] {1, 2});
		String text = Snbt.write(c);
		assertEquals("{\"\":\"minecraft:stone\",level:15,b:1b,l:9L,\"a b\":\"x\\\"y\",arr:[L;1L,2L]}", text);
		assertEquals(c, Snbt.parseCompound(text, LIMITS));
	}

	@Test
	void roundTripsAllTypes() throws SnbtException {
		CompoundTag c = new CompoundTag();
		c.putByte("b", (byte) -3);
		c.putShort("s", (short) 300);
		c.putInt("i", -70000);
		c.putLong("l", Long.MIN_VALUE);
		c.putFloat("f", 0.1f);
		c.putDouble("d", 1.0E-7);
		c.putDouble("big", 1.0E20);
		c.putString("str", "back\\slash and \"quote\" and 'apostrophe'");
		c.putByteArray("ba", new byte[] {-1, 0, 1});
		c.putIntArray("ia", new int[] {Integer.MAX_VALUE});
		ListTag list = new ListTag();
		list.add(new StringTag("a"));
		list.add(new StringTag("b c"));
		c.put("list", list);
		CompoundTag inner = new CompoundTag();
		inner.put("empty", new CompoundTag());
		inner.put("emptyList", new ListTag());
		c.put("inner", inner);
		assertEquals(c, Snbt.parseCompound(Snbt.write(c), LIMITS));
	}

	@Test
	void refusesToWriteNonFiniteNumbers() {
		CompoundTag c = new CompoundTag();
		c.putDouble("d", Double.NaN);
		assertThrows(IllegalArgumentException.class, () -> Snbt.write(c));
	}
}
