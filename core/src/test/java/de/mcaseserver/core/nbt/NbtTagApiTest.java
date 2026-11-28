package de.mcaseserver.core.nbt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.Tag.ByteArrayTag;
import de.mcaseserver.core.nbt.Tag.ByteTag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import de.mcaseserver.core.nbt.Tag.FloatTag;
import de.mcaseserver.core.nbt.Tag.IntArrayTag;
import de.mcaseserver.core.nbt.Tag.IntTag;
import de.mcaseserver.core.nbt.Tag.LongArrayTag;
import de.mcaseserver.core.nbt.Tag.LongTag;
import de.mcaseserver.core.nbt.Tag.ShortTag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class NbtTagApiTest {
	// ---- CompoundTag lenient getters ---------------------------------------------------------------------------

	@Test
	void missingKeysYieldNullOrDefault() {
		CompoundTag c = new CompoundTag();
		assertNull(c.get("x"));
		assertNull(c.getCompound("x"));
		assertNull(c.getList("x"));
		assertNull(c.getString("x"));
		assertEquals("dflt", c.getString("x", "dflt"));
		assertNull(c.getNumber("x"));
		assertEquals((byte) 9, c.getByte("x", (byte) 9));
		assertEquals(-7, c.getInt("x", -7));
		assertEquals(-8L, c.getLong("x", -8L));
		assertEquals(1.5, c.getDouble("x", 1.5));
		assertNull(c.getByteArray("x"));
		assertNull(c.getIntArray("x"));
		assertNull(c.getLongArray("x"));
		assertFalse(c.containsKey("x"));
		assertFalse(c.contains("x", TagType.INT));
	}

	@Test
	void wrongTypeYieldsNullOrDefault() {
		CompoundTag c = new CompoundTag();
		c.putString("str", "5");
		c.putInt("int", 5);
		c.put("list", new ListTag());
		c.put("comp", new CompoundTag());
		c.putByteArray("ba", new byte[] {1});
		c.putIntArray("ia", new int[] {1});
		c.putLongArray("la", new long[] {1});

		assertNull(c.getString("int"));
		assertEquals("dflt", c.getString("int", "dflt"));
		assertNull(c.getCompound("list"));
		assertNull(c.getCompound("str"));
		assertNull(c.getList("comp"));
		assertNull(c.getList("str"));
		assertNull(c.getNumber("str"));
		assertNull(c.getNumber("ba"));
		assertEquals(3, c.getInt("str", 3), "a numeric string is not a number");
		assertEquals(4L, c.getLong("comp", 4L));
		assertEquals(2.0, c.getDouble("list", 2.0));
		assertEquals((byte) 1, c.getByte("ia", (byte) 1));
		assertNull(c.getByteArray("ia"));
		assertNull(c.getIntArray("la"));
		assertNull(c.getLongArray("ba"));
		assertFalse(c.contains("int", TagType.LONG));
		assertTrue(c.contains("int", TagType.INT));
	}

	@Test
	void numericGettersAcceptEveryNumericType() {
		CompoundTag c = new CompoundTag();
		c.put("b", new ByteTag((byte) 5));
		c.put("s", new ShortTag((short) 5));
		c.put("i", new IntTag(5));
		c.put("l", new LongTag(5L));
		c.put("f", new FloatTag(5.0f));
		c.put("d", new DoubleTag(5.0));

		for (String key : new String[] {"b", "s", "i", "l", "f", "d"}) {
			assertEquals(5, c.getInt(key, -1), key);
			assertEquals(5L, c.getLong(key, -1), key);
			assertEquals(5.0, c.getDouble(key, -1), key);
			assertEquals((byte) 5, c.getByte(key, (byte) -1), key);
			assertTrue(c.getNumber(key) != null, key);
		}
	}

	@Test
	void numericGettersNarrowLikeJavaCasts() {
		CompoundTag c = new CompoundTag();
		c.putInt("i300", 300);
		c.putLong("big", 0x1_0000_0001L);
		c.putFloat("f", 2.9f);
		c.putDouble("neg", -2.9);
		c.putByte("bneg", (byte) -1);

		assertEquals((byte) 44, c.getByte("i300", (byte) 0));
		assertEquals(1, c.getInt("big", 0));
		assertEquals(2, c.getInt("f", 0));
		assertEquals(-2, c.getInt("neg", 0));
		assertEquals(-1L, c.getLong("bneg", 0));
	}

	@Test
	void arrayGettersReturnTheBackingArray() {
		CompoundTag c = new CompoundTag();
		byte[] bytes = {1, 2};
		int[] ints = {3};
		long[] longs = {4};
		c.putByteArray("b", bytes);
		c.putIntArray("i", ints);
		c.putLongArray("l", longs);

		assertSame(bytes, c.getByteArray("b"));
		assertSame(ints, c.getIntArray("i"));
		assertSame(longs, c.getLongArray("l"));
	}

	@Test
	void putReplacesAndReturnsPreviousValueAndKeepsInsertionOrder() {
		CompoundTag c = new CompoundTag();
		c.putInt("z", 1);
		c.putInt("a", 2);
		c.putInt("m", 3);
		Tag previous = c.put("a", new StringTag("x"));

		assertEquals(new IntTag(2), previous);
		assertEquals(List.of("z", "a", "m"), new ArrayList<>(c.keySet()));
		assertEquals(new IntTag(3), c.remove("m"));
		assertEquals(2, c.size());
		c.clear();
		assertTrue(c.isEmpty());
	}

	@Test
	void compoundRejectsNullsAndEndTags() {
		CompoundTag c = new CompoundTag();
		assertThrows(NullPointerException.class, () -> c.put(null, new IntTag(1)));
		assertThrows(NullPointerException.class, () -> c.put("k", null));
		assertThrows(IllegalArgumentException.class, () -> c.put("k", Tag.EndTag.INSTANCE));
		assertThrows(NullPointerException.class, () -> c.putString("k", null));
		assertThrows(NullPointerException.class, () -> c.putByteArray("k", null));
		assertThrows(UnsupportedOperationException.class, () -> c.keySet().add("x"));
		assertTrue(c.isEmpty());
	}

	@Test
	void typesAndIds() {
		assertEquals(TagType.COMPOUND, new CompoundTag().type());
		assertEquals(TagType.LIST, new ListTag().type());
		assertEquals(TagType.BYTE_ARRAY, new ByteArrayTag(new byte[0]).type());
		assertEquals(TagType.INT_ARRAY, new IntArrayTag(new int[0]).type());
		assertEquals(TagType.LONG_ARRAY, new LongArrayTag(new long[0]).type());
		assertEquals(TagType.END, Tag.EndTag.INSTANCE.type());
		for (TagType type : TagType.values()) {
			assertEquals(type, TagType.byId(type.id()));
		}
		assertNull(TagType.byId(-1));
		assertNull(TagType.byId(13));
		assertNull(TagType.byId(255));
		assertThrows(NullPointerException.class, () -> new NamedTag(null, new CompoundTag()));
		assertThrows(NullPointerException.class, () -> new NamedTag("", null));
	}

	// ---- ListTag type enforcement ------------------------------------------------------------------------------

	@Test
	void emptyListAdoptsTypeOfFirstElement() {
		ListTag list = new ListTag();
		assertEquals(TagType.END, list.elementType());

		list.add(new IntTag(1));

		assertEquals(TagType.INT, list.elementType());
		list.add(new IntTag(2));
		assertEquals(2, list.size());
	}

	@Test
	void addingADifferentTypeThrowsAndLeavesListUnchanged() {
		ListTag list = new ListTag();
		list.add(new IntTag(1));

		assertThrows(IllegalArgumentException.class, () -> list.add(new LongTag(2)));
		assertThrows(IllegalArgumentException.class, () -> list.add(new StringTag("s")));
		assertThrows(IllegalArgumentException.class, () -> list.add(new CompoundTag()));
		assertThrows(IllegalArgumentException.class, () -> list.set(0, new ByteTag((byte) 1)));

		assertEquals(1, list.size());
		assertEquals(TagType.INT, list.elementType());
		assertEquals(new IntTag(1), list.get(0));
	}

	@Test
	void listRejectsEndTagsAndNulls() {
		ListTag list = new ListTag();
		assertThrows(IllegalArgumentException.class, () -> list.add(Tag.EndTag.INSTANCE));
		assertThrows(NullPointerException.class, () -> list.add(null));
		assertEquals(TagType.END, list.elementType());
	}

	@Test
	void listFromDiskKeepsDeclaredTypeWhenEmptyAndEnforcesItAfterwards() throws NbtException {
		byte[] doc = NbtTestSupport.rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("l");
			out.writeByte(8);
			out.writeInt(0);
			out.writeByte(0);
		});
		ListTag list = ((CompoundTag) NbtTestSupport.read(doc).tag()).getList("l");

		assertEquals(TagType.STRING, list.elementType());
		// An empty list adopts the type of its first element, whatever it was declared as.
		list.add(new IntTag(1));
		assertEquals(TagType.INT, list.elementType());
		assertThrows(IllegalArgumentException.class, () -> list.add(new StringTag("x")));
	}

	@Test
	void clearedListMayAdoptAnotherType() {
		ListTag list = new ListTag();
		list.add(new IntTag(1));
		list.clear();

		list.add(new StringTag("s"));

		assertEquals(TagType.STRING, list.elementType());
	}

	@Test
	void failedSetOnEmptyListDoesNotChangeElementType() {
		ListTag list = new ListTag();

		assertThrows(IndexOutOfBoundsException.class, () -> list.set(0, new IntTag(1)));

		// Regression (fixed in phase 2): set() runs the type check (which adopts INT for an empty list) before the index check fails, so a
		// failed call leaves the empty list typed INT and it is then written as "list of INT" instead of "list of END".
		assertEquals(TagType.END, list.elementType());
	}

	@Test
	void listAccessorsAndViews() {
		ListTag list = new ListTag();
		CompoundTag first = new CompoundTag();
		list.add(first);
		list.add(new CompoundTag());

		assertSame(first, list.getCompound(0));
		assertNull(list.getString(0));
		assertEquals(2, list.iterateType(CompoundTag.class).size());
		assertTrue(list.iterateType(StringTag.class).isEmpty());
		assertThrows(UnsupportedOperationException.class, () -> list.elements().add(new CompoundTag()));
		assertThrows(IndexOutOfBoundsException.class, () -> list.get(2));
		assertEquals(first, list.remove(0));
		assertEquals(1, list.size());

		ListTag strings = new ListTag();
		strings.add(new StringTag("a"));
		assertEquals("a", strings.getString(0));
		assertNull(strings.getCompound(0));
	}

	// ---- copy --------------------------------------------------------------------------------------------------

	private static CompoundTag sample() {
		CompoundTag root = new CompoundTag();
		root.putInt("i", 1);
		root.putString("s", "text");
		root.putByteArray("ba", new byte[] {1, 2, 3});
		root.putIntArray("ia", new int[] {4, 5});
		root.putLongArray("la", new long[] {6, 7});
		CompoundTag nested = new CompoundTag();
		nested.putInt("n", 10);
		nested.putByteArray("nba", new byte[] {9});
		root.put("nested", nested);
		ListTag list = new ListTag();
		CompoundTag element = new CompoundTag();
		element.putInt("e", 20);
		list.add(element);
		root.put("list", list);
		ListTag arrays = new ListTag();
		arrays.add(new IntArrayTag(new int[] {30}));
		root.put("arrays", arrays);
		root.put("typedEmpty", new ListTag(TagType.DOUBLE, 0));
		return root;
	}

	@Test
	void copyIsEqualButIndependent() {
		CompoundTag original = sample();
		CompoundTag copy = original.copy();

		assertEquals(original, copy);
		assertEquals(original.hashCode(), copy.hashCode());
		assertNotSame(original, copy);
		assertNotSame(original.get("nested"), copy.get("nested"));
		assertNotSame(original.get("list"), copy.get("list"));
		assertEquals(TagType.DOUBLE, copy.getList("typedEmpty").elementType());
	}

	@Test
	void mutatingTheCopyDoesNotChangeTheOriginal() {
		CompoundTag original = sample();
		CompoundTag snapshot = sample();
		CompoundTag copy = original.copy();

		copy.putInt("i", 99);
		copy.put("added", new IntTag(1));
		copy.remove("s");
		copy.getCompound("nested").putInt("n", 11);
		copy.getCompound("nested").getByteArray("nba")[0] = 123;
		copy.getList("list").getCompound(0).putInt("e", 21);
		copy.getList("list").add(new CompoundTag());
		((IntArrayTag) copy.getList("arrays").get(0)).value()[0] = 31;
		copy.getByteArray("ba")[1] = 100;
		copy.getIntArray("ia")[0] = 101;
		copy.getLongArray("la")[1] = 102;

		assertEquals(snapshot, original);
		assertNotEquals(original, copy);
	}

	@Test
	void arraysAreClonedByCopy() {
		byte[] bytes = {1, 2, 3};
		ByteArrayTag byteTag = new ByteArrayTag(bytes);
		IntArrayTag intTag = new IntArrayTag(new int[] {1});
		LongArrayTag longTag = new LongArrayTag(new long[] {1});

		assertNotSame(bytes, byteTag.copy().value());
		assertNotSame(intTag.value(), intTag.copy().value());
		assertNotSame(longTag.value(), longTag.copy().value());
		assertArrayEquals(bytes, byteTag.copy().value());

		byteTag.copy().value()[0] = 9;
		assertEquals(1, bytes[0]);
	}

	@Test
	void immutableTagsCopyToThemselves() {
		Tag[] tags = {new ByteTag((byte) 1), new ShortTag((short) 1), new IntTag(1), new LongTag(1), new FloatTag(1),
			new DoubleTag(1), new StringTag("s"), Tag.EndTag.INSTANCE};
		for (Tag tag : tags) {
			assertSame(tag, tag.copy());
		}
	}

	// ---- equals / hashCode -------------------------------------------------------------------------------------

	@Test
	void arrayTagsCompareByContent() {
		assertEquals(new ByteArrayTag(new byte[] {1, 2}), new ByteArrayTag(new byte[] {1, 2}));
		assertEquals(new ByteArrayTag(new byte[] {1, 2}).hashCode(), new ByteArrayTag(new byte[] {1, 2}).hashCode());
		assertNotEquals(new ByteArrayTag(new byte[] {1, 2}), new ByteArrayTag(new byte[] {1, 3}));
		assertNotEquals(new ByteArrayTag(new byte[] {1, 2}), new ByteArrayTag(new byte[] {1}));

		assertEquals(new IntArrayTag(new int[] {1, 2}), new IntArrayTag(new int[] {1, 2}));
		assertEquals(new IntArrayTag(new int[] {1, 2}).hashCode(), new IntArrayTag(new int[] {1, 2}).hashCode());
		assertNotEquals(new IntArrayTag(new int[] {1, 2}), new IntArrayTag(new int[] {2, 1}));

		assertEquals(new LongArrayTag(new long[] {1, 2}), new LongArrayTag(new long[] {1, 2}));
		assertEquals(new LongArrayTag(new long[] {1, 2}).hashCode(), new LongArrayTag(new long[] {1, 2}).hashCode());
		assertNotEquals(new LongArrayTag(new long[] {1, 2}), new LongArrayTag(new long[] {1, 2, 3}));

		assertNotEquals(new IntArrayTag(new int[0]), new LongArrayTag(new long[0]));
		assertNotEquals(new ByteArrayTag(new byte[0]), new IntArrayTag(new int[0]));
	}

	@Test
	void containersWithArraysCompareByContent() {
		CompoundTag a = new CompoundTag();
		a.putIntArray("x", new int[] {1, 2, 3});
		CompoundTag b = new CompoundTag();
		b.putIntArray("x", new int[] {1, 2, 3});
		CompoundTag c = new CompoundTag();
		c.putIntArray("x", new int[] {1, 2, 4});

		assertEquals(a, b);
		assertEquals(a.hashCode(), b.hashCode());
		assertNotEquals(a, c);

		ListTag la = new ListTag();
		la.add(new LongArrayTag(new long[] {1}));
		ListTag lb = new ListTag();
		lb.add(new LongArrayTag(new long[] {1}));
		assertEquals(la, lb);
		assertEquals(la.hashCode(), lb.hashCode());
	}

	@Test
	void scalarEqualityDistinguishesTypes() {
		assertNotEquals(new IntTag(1), new LongTag(1));
		assertNotEquals(new ByteTag((byte) 1), new ShortTag((short) 1));
		assertEquals(new StringTag("a"), new StringTag("a"));
		assertThrows(NullPointerException.class, () -> new StringTag(null));
	}

	@Test
	void compoundEqualityIgnoresInsertionOrderButWriterKeepsIt() {
		CompoundTag a = new CompoundTag();
		a.putInt("x", 1);
		a.putInt("y", 2);
		CompoundTag b = new CompoundTag();
		b.putInt("y", 2);
		b.putInt("x", 1);

		assertEquals(a, b);
		assertFalse(java.util.Arrays.equals(NbtTestSupport.encode(new NamedTag("", a)),
				NbtTestSupport.encode(new NamedTag("", b))));
	}
}
