package de.mcaseserver.core.nbt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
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
import de.mcaseserver.core.nbt.NbtJson.Limits;
import java.util.Random;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class NbtJsonTest {
	private static final Limits DEFAULT = Limits.DEFAULT;

	/** A number whose text is exactly what the test wants (Gson would normalize BigDecimal and friends). */
	private static final class RawNumber extends Number {
		private static final long serialVersionUID = 1L;
		private final String text;

		RawNumber(String text) {
			this.text = text;
		}

		@Override
		public int intValue() {
			return 0;
		}

		@Override
		public long longValue() {
			return 0;
		}

		@Override
		public float floatValue() {
			return 0;
		}

		@Override
		public double doubleValue() {
			return 0;
		}

		@Override
		public String toString() {
			return text;
		}
	}

	private static byte[] bytes(CompoundTag root) {
		return NbtWriter.toBytes(new NamedTag("", root), NbtLimits.DEFAULT);
	}

	/** Round trip through the text form, like the web panel does. */
	private static CompoundTag roundTrip(CompoundTag root) throws NbtJsonException {
		String text = NbtJson.toJson(root).toString();
		return NbtJson.compoundFromJson(JsonParser.parseString(text), DEFAULT);
	}

	private static void assertLossless(CompoundTag root) throws NbtJsonException {
		CompoundTag back = roundTrip(root);
		assertEquals(root, back);
		// equals() treats all NaNs alike; the serialized bytes expose every raw bit
		assertArrayEquals(bytes(root), bytes(back));
	}

	private static JsonElement json(String text) {
		return JsonParser.parseString(text);
	}

	private static NbtJsonException rejects(JsonElement json) {
		return assertThrows(NbtJsonException.class, () -> NbtJson.compoundFromJson(json, DEFAULT));
	}

	private static NbtJsonException rejects(String text) {
		return rejects(json(text));
	}

	private static NbtJsonException rejects(String text, Limits limits) {
		return assertThrows(NbtJsonException.class, () -> NbtJson.compoundFromJson(json(text), limits));
	}

	/** {@code {"t":10,"v":[["a", <tag>]]}} */
	private static String wrap(String tagJson) {
		return "{\"t\":10,\"v\":[[\"a\"," + tagJson + "]]}";
	}

	// ---- round trip ------------------------------------------------------------------------------------------

	@Provide
	Arbitrary<CompoundTag> trees() {
		return Arbitraries.longs().map(seed -> NbtTestSupport.randomCompound(new Random(seed), 1, 6));
	}

	@Property(tries = 400, seed = "20261026")
	void randomTreeRoundTrips(@ForAll("trees") CompoundTag root) throws NbtJsonException {
		assertLossless(root);
	}

	@Test
	void edgeValuesRoundTrip() throws NbtJsonException {
		CompoundTag root = new CompoundTag();
		root.putByte("bmin", Byte.MIN_VALUE);
		root.putByte("bmax", Byte.MAX_VALUE);
		root.putShort("smin", Short.MIN_VALUE);
		root.putShort("smax", Short.MAX_VALUE);
		root.putInt("imin", Integer.MIN_VALUE);
		root.putInt("imax", Integer.MAX_VALUE);
		root.putLong("lmin", Long.MIN_VALUE);
		root.putLong("lmax", Long.MAX_VALUE);
		root.putLong("lzero", 0);
		root.putLong("lbig", 9007199254740993L);
		root.putFloat("nan", Float.NaN);
		root.putFloat("pinf", Float.POSITIVE_INFINITY);
		root.putFloat("ninf", Float.NEGATIVE_INFINITY);
		root.putFloat("negzero", -0.0f);
		root.putFloat("posZero", 0.0f);
		root.putFloat("minNormal", Float.MIN_NORMAL);
		root.putFloat("minValue", Float.MIN_VALUE);
		root.putFloat("maxValue", Float.MAX_VALUE);
		root.putFloat("tenth", 0.1f);
		root.put("nanPayload", new FloatTag(Float.intBitsToFloat(0x7fc00001)));
		root.put("nanNegative", new FloatTag(Float.intBitsToFloat(0xffc00000)));
		root.put("nanSignalling", new FloatTag(Float.intBitsToFloat(0x7f800001)));
		root.putDouble("dnan", Double.NaN);
		root.putDouble("dpinf", Double.POSITIVE_INFINITY);
		root.putDouble("dninf", Double.NEGATIVE_INFINITY);
		root.putDouble("dnegzero", -0.0);
		root.putDouble("dmin", Double.MIN_VALUE);
		root.putDouble("dmax", Double.MAX_VALUE);
		root.putDouble("dthird", 1.0 / 3);
		root.put("dnanPayload", new DoubleTag(Double.longBitsToDouble(0x7ff8000000000001L)));
		root.put("dnanNegative", new DoubleTag(Double.longBitsToDouble(0xfff8000000000000L)));
		root.put("dnanAllOnes", new DoubleTag(Double.longBitsToDouble(-1L)));
		root.put("dnanSignalling", new DoubleTag(Double.longBitsToDouble(0x7ff0000000000001L)));
		root.putString("empty", "");
		root.putString("unicode", "äöüß€日本語 😀🚀 \0 end");
		root.putString("", "empty key");
		root.putString("key \0 with \"quotes\" and . dots", "x");
		root.putByteArray("ba", new byte[] {Byte.MIN_VALUE, -1, 0, 1, Byte.MAX_VALUE});
		root.putByteArray("baEmpty", new byte[0]);
		root.putIntArray("ia", new int[] {Integer.MIN_VALUE, 0, Integer.MAX_VALUE});
		root.putIntArray("iaEmpty", new int[0]);
		root.putLongArray("la", new long[] {Long.MIN_VALUE, 0, Long.MAX_VALUE, 9007199254740993L});
		root.putLongArray("laEmpty", new long[0]);
		assertLossless(root);
	}

	@Test
	void emptyListsKeepTheirTypeAndNestedListsRoundTrip() throws NbtJsonException {
		CompoundTag root = new CompoundTag();
		root.put("untyped", new ListTag());
		for (TagType type : TagType.values()) {
			if (type != TagType.END) {
				root.put("empty_" + type, new ListTag(type, 0));
			}
		}
		ListTag lists = new ListTag();
		ListTag inner = new ListTag();
		inner.add(new IntTag(1));
		inner.add(new IntTag(2));
		lists.add(inner);
		lists.add(new ListTag());
		lists.add(new ListTag(TagType.COMPOUND, 0));
		ListTag deeper = new ListTag();
		ListTag deepest = new ListTag();
		deepest.add(new StringTag("deep"));
		deeper.add(deepest);
		lists.add(deeper);
		root.put("lists", lists);
		ListTag compounds = new ListTag();
		CompoundTag one = new CompoundTag();
		one.putInt("x", 1);
		compounds.add(one);
		compounds.add(new CompoundTag());
		root.put("compounds", compounds);
		assertLossless(root);

		JsonObject asJson = NbtJson.toJson(root);
		JsonObject emptyInt = findEntry(asJson, "empty_INT").getAsJsonObject();
		assertEquals(9, emptyInt.get("t").getAsInt());
		assertEquals(3, emptyInt.get("et").getAsInt());
		assertEquals(0, findEntry(asJson, "untyped").getAsJsonObject().get("et").getAsInt());
	}

	private static JsonElement findEntry(JsonObject compound, String name) {
		for (JsonElement pair : compound.getAsJsonArray("v")) {
			if (pair.getAsJsonArray().get(0).getAsString().equals(name)) {
				return pair.getAsJsonArray().get(1);
			}
		}
		throw new AssertionError("no entry " + name);
	}

	@Test
	void jsonShapeIsAsDocumented() {
		CompoundTag root = new CompoundTag();
		root.putByte("b", (byte) -5);
		root.putLong("l", Long.MIN_VALUE);
		root.putFloat("f", 1.5f);
		root.put("n", new FloatTag(Float.intBitsToFloat(0x7fc00001)));
		root.putLongArray("la", new long[] {7});
		root.put("z", new ListTag());
		assertEquals("{\"t\":10,\"v\":[[\"b\",{\"t\":1,\"v\":-5}],[\"l\",{\"t\":4,\"v\":\"-9223372036854775808\"}],"
				+ "[\"f\",{\"t\":5,\"v\":\"1.5\"}],[\"n\",{\"t\":5,\"v\":\"NaN:0x7fc00001\"}],"
				+ "[\"la\",{\"t\":12,\"v\":[\"7\"]}],[\"z\",{\"t\":9,\"et\":0,\"v\":[]}]]}", NbtJson.toJson(root).toString());
		assertEquals(NbtJson.toJson(root), NbtJson.toJson((Tag) root));
	}

	@Test
	void everyScalarTypeDecodesToItsTag() throws NbtJsonException {
		assertEquals(new ByteTag((byte) 7), NbtJson.fromJson(json("{\"t\":1,\"v\":7}"), DEFAULT));
		assertEquals(new ShortTag((short) -300), NbtJson.fromJson(json("{\"t\":2,\"v\":-300}"), DEFAULT));
		assertEquals(new IntTag(70000), NbtJson.fromJson(json("{\"t\":3,\"v\":70000}"), DEFAULT));
		assertEquals(new LongTag(-5L), NbtJson.fromJson(json("{\"t\":4,\"v\":\"-5\"}"), DEFAULT));
		assertEquals(new FloatTag(2.5f), NbtJson.fromJson(json("{\"t\":5,\"v\":\"2.5\"}"), DEFAULT));
		assertEquals(new DoubleTag(1.0E10), NbtJson.fromJson(json("{\"t\":6,\"v\":\"1.0E10\"}"), DEFAULT));
		assertEquals(new StringTag("x"), NbtJson.fromJson(json("{\"t\":8,\"v\":\"x\"}"), DEFAULT));
		assertEquals(new ByteArrayTag(new byte[] {1, -2}), NbtJson.fromJson(json("{\"t\":7,\"v\":[1,-2]}"), DEFAULT));
		assertEquals(new IntArrayTag(new int[] {1, -2}), NbtJson.fromJson(json("{\"t\":11,\"v\":[1,-2]}"), DEFAULT));
		assertEquals(new LongArrayTag(new long[] {1, -2}), NbtJson.fromJson(json("{\"t\":12,\"v\":[\"1\",\"-2\"]}"),
				DEFAULT));
	}

	// ---- strict rejection ------------------------------------------------------------------------------------

	@Test
	void rootMustBeACompound() {
		NbtJsonException e = assertThrows(NbtJsonException.class,
				() -> NbtJson.compoundFromJson(json("{\"t\":3,\"v\":1}"), DEFAULT));
		assertEquals("", e.path());
		assertTrue(e.detail().contains("compound"), e.detail());
		assertTrue(e.getMessage().contains("(root)"));
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', textBlock = """
			{"t":1,"v":128}                      | a | out of range
			{"t":1,"v":-129}                     | a | out of range
			{"t":2,"v":32768}                    | a | out of range
			{"t":3,"v":2147483648}               | a | out of range
			{"t":3,"v":-2147483649}              | a | out of range
			{"t":3,"v":99999999999999999999999}  | a | canonical
			{"t":3,"v":"5"}                      | a | JSON number
			{"t":3,"v":1.0}                      | a | canonical
			{"t":3,"v":1e2}                      | a | canonical
			{"t":3,"v":null}                     | a | JSON number
			{"t":3,"v":true}                     | a | JSON number
			{"t":3}                              | a | exactly the keys
			{"t":3,"v":1,"x":2}                  | a | exactly the keys
			{"v":1}                              | a | missing "t"
			{"t":0,"v":1}                        | a | unknown tag type
			{"t":13,"v":1}                       | a | unknown tag type
			{"t":"3","v":1}                      | a | "t" must be
			{"t":3.5,"v":1}                      | a | "t" is not
			{"t":4,"v":5}                        | a | decimal string
			{"t":4,"v":"05"}                     | a | canonical
			{"t":4,"v":"-0"}                     | a | canonical
			{"t":4,"v":"+5"}                     | a | canonical
			{"t":4,"v":" 5"}                     | a | canonical
			{"t":4,"v":"9223372036854775808"}    | a | out of range
			{"t":4,"v":"-9223372036854775809"}   | a | out of range
			{"t":4,"v":"1.5"}                    | a | canonical
			{"t":5,"v":1.5}                      | a | JSON string
			{"t":5,"v":"1"}                      | a | canonical form
			{"t":5,"v":"1.50"}                   | a | canonical form
			{"t":5,"v":"1.5f"}                   | a | canonical form
			{"t":5,"v":" 1.5"}                   | a | canonical form
			{"t":5,"v":"+1.5"}                   | a | canonical form
			{"t":5,"v":"0x1.8p0"}                | a | canonical form
			{"t":5,"v":"1.0e3"}                  | a | canonical form
			{"t":5,"v":"1.0E+3"}                 | a | canonical form
			{"t":5,"v":"nan"}                    | a | canonical form
			{"t":5,"v":"Infinity "}              | a | canonical form
			{"t":5,"v":"1.0E999"}                | a | canonical form
			{"t":5,"v":"NaN:0x7fc00000"}         | a | non-canonical NaN
			{"t":5,"v":"NaN:0x7fc0000"}          | a | exactly 8
			{"t":5,"v":"NaN:0x7FC00001"}         | a | lower-case
			{"t":5,"v":"NaN:0x3f800000"}         | a | non-canonical NaN
			{"t":6,"v":"NaN:0x7ff8000000000000"} | a | non-canonical NaN
			{"t":6,"v":"NaN:0x7fc00001"}         | a | exactly 16
			{"t":6,"v":"1e5"}                    | a | canonical form
			{"t":6,"v":"1"}                      | a | canonical form
			{"t":7,"v":[128]}                    | a[0] | out of range
			{"t":7,"v":[1,2,-129]}               | a[2] | out of range
			{"t":7,"v":["1"]}                    | a[0] | JSON number
			{"t":7,"v":5}                        | a | JSON array
			{"t":11,"v":[0,2147483648]}          | a[1] | out of range
			{"t":11,"v":[1.5]}                   | a[0] | canonical
			{"t":12,"v":[1]}                     | a[0] | decimal string
			{"t":12,"v":["1","x"]}               | a[1] | canonical
			{"t":8,"v":5}                        | a | JSON string
			{"t":8,"v":null}                     | a | JSON string
			{"t":9,"v":[]}                       | a | exactly the keys
			{"t":9,"et":0,"v":[{"t":3,"v":1}]}   | a | must be empty
			{"t":9,"et":13,"v":[]}               | a | unknown list element type
			{"t":9,"et":3,"v":[{"t":3,"v":1},{"t":1,"v":1}]} | a[1] | list type is 3
			{"t":9,"et":3,"v":[{"t":3,"v":1},{"t":3,"v":"1"}]} | a[1] | JSON number
			{"t":9,"et":3,"v":{}}                | a | JSON array
			{"t":9,"et":"3","v":[]}              | a | "et" must be
			{"t":3,"et":3,"v":1}                 | a | exactly the keys
			{"t":10,"v":{}}                      | a | array of [name, tag]
			{"t":10,"v":[["x"]]}                 | a | not a [name, tag] pair
			{"t":10,"v":[["x",{"t":3,"v":1},1]]} | a | not a [name, tag] pair
			{"t":10,"v":[[1,{"t":3,"v":1}]]}     | a | not a [name, tag] pair
			{"t":10,"v":["x"]}                   | a | not a [name, tag] pair
			{"t":10,"v":[["x",{"t":3,"v":1}],["y",{"t":3,"v":1}],["x",{"t":3,"v":2}]]} | a.x | duplicate key
			{"t":10,"v":[["x",{"t":3,"v":300000000000}]]} | a.x | out of range
			[]                                   | a | tag object
			5                                    | a | tag object
			""")
	void rejectsMalformedTagsWithPath(String tag, String path, String detailPart) {
		NbtJsonException e = rejects(wrap(tag));
		assertEquals(path, e.path(), e.getMessage());
		assertTrue(e.detail().contains(detailPart), "detail '" + e.detail() + "' should contain '" + detailPart + "'");
	}

	@Test
	void rejectsRootProblemsAtTheRootPath() {
		assertEquals("", rejects("{\"t\":10}").path());
		assertEquals("", rejects("[]").path());
		assertEquals("", rejects("null").path());
		assertEquals("", rejects("{\"t\":10,\"v\":[],\"x\":1}").path());
	}

	@Test
	void duplicateKeyAtRootIsRejected() {
		NbtJsonException e = rejects("{\"t\":10,\"v\":[[\"k\",{\"t\":1,\"v\":1}],[\"k\",{\"t\":1,\"v\":2}]]}");
		assertEquals("k", e.path());
		assertEquals("duplicate key", e.detail());
	}

	@Test
	void numbersWithNonCanonicalTextAreRejected() {
		for (String text : new String[] {"01", "-0", "+1", "1.0", "1e0", "0x10", "1_0", ""}) {
			JsonObject tag = new JsonObject();
			tag.addProperty("t", 3);
			tag.add("v", new JsonPrimitive(new RawNumber(text)));
			JsonObject root = compoundOf("a", tag);
			NbtJsonException e = rejects(root);
			assertEquals("a", e.path(), "number text '" + text + "'");
		}
		JsonObject ok = new JsonObject();
		ok.addProperty("t", 3);
		ok.add("v", new JsonPrimitive(new RawNumber("-12")));
		assertTrue(assertDoesNotThrowNbt(compoundOf("a", ok)).contains("a"));
	}

	private static JsonObject compoundOf(String name, JsonObject tag) {
		JsonArray pair = new JsonArray();
		pair.add(name);
		pair.add(tag);
		JsonArray entries = new JsonArray();
		entries.add(pair);
		JsonObject root = new JsonObject();
		root.addProperty("t", 10);
		root.add("v", entries);
		return root;
	}

	@Test
	void pathPointsIntoNestedStructure() {
		// sections[3].block_states.palette[0].Name is a number instead of a string
		CompoundTag chunk = new CompoundTag();
		ListTag sections = new ListTag();
		for (int i = 0; i < 5; i++) {
			CompoundTag section = new CompoundTag();
			section.putByte("Y", (byte) i);
			CompoundTag blockStates = new CompoundTag();
			ListTag palette = new ListTag();
			CompoundTag entry = new CompoundTag();
			entry.putString("Name", "minecraft:stone");
			palette.add(entry);
			blockStates.put("palette", palette);
			section.put("block_states", blockStates);
			sections.add(section);
		}
		chunk.put("sections", sections);
		JsonObject asJson = NbtJson.toJson(chunk);
		JsonObject name = findName(asJson);
		name.addProperty("v", 5);
		NbtJsonException e = rejects(asJson);
		assertEquals("sections[3].block_states.palette[0].Name", e.path());
		assertEquals("string must be a JSON string", e.detail());
		assertEquals("sections[3].block_states.palette[0].Name: string must be a JSON string", e.getMessage());
	}

	private static JsonObject findName(JsonObject root) {
		JsonObject sections = findEntry(root, "sections").getAsJsonObject();
		JsonObject section = sections.getAsJsonArray("v").get(3).getAsJsonObject();
		JsonObject blockStates = findEntry(section, "block_states").getAsJsonObject();
		JsonObject palette = findEntry(blockStates, "palette").getAsJsonObject();
		return findEntry(palette.getAsJsonArray("v").get(0).getAsJsonObject(), "Name").getAsJsonObject();
	}

	@Test
	void unusualKeysAreQuotedInPaths() {
		NbtJsonException e = rejects("{\"t\":10,\"v\":[[\"a.b\",{\"t\":1,\"v\":999}]]}");
		assertEquals("[\"a.b\"]", e.path());
		e = rejects("{\"t\":10,\"v\":[[\"\",{\"t\":1,\"v\":999}]]}");
		assertEquals("[\"\"]", e.path());
		e = rejects("{\"t\":10,\"v\":[[\"minecraft:village\",{\"t\":10,\"v\":[[\"q\",{\"t\":1,\"v\":999}]]}]]}");
		assertEquals("minecraft:village.q", e.path());
		e = rejects("{\"t\":10,\"v\":[[\"l\",{\"t\":9,\"et\":9,\"v\":[{\"t\":9,\"et\":1,\"v\":[{\"t\":1,\"v\":999}]}]}]]}");
		assertEquals("l[0][0]", e.path());
	}

	// ---- limits ----------------------------------------------------------------------------------------------

	private static CompoundTag nested(int depth) {
		CompoundTag root = new CompoundTag();
		CompoundTag current = root;
		for (int i = 1; i < depth; i++) {
			CompoundTag next = new CompoundTag();
			current.put("c", next);
			current = next;
		}
		return root;
	}

	@Test
	void depthLimitIsInclusiveAndMatchesTheBinaryFormat() throws NbtJsonException {
		// not through text: Gson's parser caps the JSON nesting at 255 levels and 512 NBT levels need more
		CompoundTag atLimit = nested(512);
		assertEquals(atLimit, NbtJson.compoundFromJson(NbtJson.toJson(atLimit), DEFAULT));
		// the documented default must never accept something the writer would refuse
		assertEquals(NbtLimits.DEFAULT.maxDepth(), Limits.DEFAULT.maxDepth());

		JsonObject tooDeep = NbtJson.toJson(nested(513));
		NbtJsonException e = rejects(tooDeep);
		assertTrue(e.detail().contains("nesting deeper than 512"), e.detail());

		Limits three = new Limits(3, 1000, 1000, 1000, 1 << 20);
		assertEquals(nested(3), NbtJson.compoundFromJson(NbtJson.toJson(nested(3)), three));
		NbtJsonException shallow = assertThrows(NbtJsonException.class,
				() -> NbtJson.compoundFromJson(NbtJson.toJson(nested(4)), three));
		assertEquals("c.c.c", shallow.path());
	}

	@Test
	void listsCountTowardsDepth() {
		CompoundTag root = new CompoundTag();
		ListTag outer = new ListTag();
		ListTag inner = new ListTag();
		inner.add(new IntTag(1));
		outer.add(inner);
		root.put("l", outer);
		Limits two = new Limits(2, 1000, 1000, 1000, 1 << 20);
		NbtJsonException e = assertThrows(NbtJsonException.class,
				() -> NbtJson.compoundFromJson(NbtJson.toJson(root), two));
		assertEquals("l[0]", e.path());
	}

	@Test
	void tagCountLimit() throws NbtJsonException {
		CompoundTag root = new CompoundTag();
		ListTag list = new ListTag();
		for (int i = 0; i < 10; i++) {
			list.add(new IntTag(i));
		}
		root.put("l", list);
		// root + list + 10 elements = 12 tags
		assertEquals(root, NbtJson.compoundFromJson(NbtJson.toJson(root), new Limits(10, 12, 100, 100, 1 << 20)));
		NbtJsonException e = assertThrows(NbtJsonException.class,
				() -> NbtJson.compoundFromJson(NbtJson.toJson(root), new Limits(10, 11, 100, 100, 1 << 20)));
		assertEquals("l[9]", e.path());
		assertTrue(e.detail().contains("more than 11 tags"), e.detail());
	}

	@Test
	void stringLengthLimits() throws NbtJsonException {
		Limits limits = new Limits(10, 1000, 5, 1000, 1 << 20);
		CompoundTag ok = new CompoundTag();
		ok.putString("abcde", "12345");
		assertEquals(ok, NbtJson.compoundFromJson(NbtJson.toJson(ok), limits));

		CompoundTag longValue = new CompoundTag();
		longValue.putString("k", "123456");
		NbtJsonException e = assertThrows(NbtJsonException.class,
				() -> NbtJson.compoundFromJson(NbtJson.toJson(longValue), limits));
		assertEquals("k", e.path());
		CompoundTag longKey = new CompoundTag();
		longKey.putString("abcdef", "x");
		e = assertThrows(NbtJsonException.class, () -> NbtJson.compoundFromJson(NbtJson.toJson(longKey), limits));
		assertEquals("abcdef", e.path());
	}

	@Test
	void stringsThatNbtCannotStoreAreRejectedEarly() {
		// 65535 bytes is the NBT limit; 3-byte characters hit it long before maxStringChars
		CompoundTag root = new CompoundTag();
		root.putString("fits", "€".repeat(21845));
		assertDoesNotThrowNbt(NbtJson.toJson(root));
		NbtJsonException e = rejects(NbtJson.toJson(stringRoot("€".repeat(21846))));
		assertEquals("s", e.path());
		assertTrue(e.detail().contains("65535"), e.detail());
		// the zero char takes two bytes in modified UTF-8
		e = rejects(NbtJson.toJson(stringRoot("\0".repeat(32768))));
		assertEquals("s", e.path());
		assertDoesNotThrowNbt(NbtJson.toJson(stringRoot("\0".repeat(32767))));
	}

	private static CompoundTag stringRoot(String value) {
		CompoundTag root = new CompoundTag();
		root.putString("s", value);
		return root;
	}

	private static String assertDoesNotThrowNbt(JsonElement root) {
		try {
			return NbtJson.compoundFromJson(root, DEFAULT).keySet().toString();
		} catch (NbtJsonException e) {
			throw new AssertionError(e);
		}
	}

	@Test
	void arrayLengthLimitAppliesToAllArraysAndLists() {
		Limits limits = new Limits(10, 1000, 100, 3, 1 << 20);
		assertEquals("a", rejects("{\"t\":10,\"v\":[[\"a\",{\"t\":7,\"v\":[1,2,3,4]}]]}", limits).path());
		assertEquals("a", rejects("{\"t\":10,\"v\":[[\"a\",{\"t\":11,\"v\":[1,2,3,4]}]]}", limits).path());
		assertEquals("a", rejects("{\"t\":10,\"v\":[[\"a\",{\"t\":12,\"v\":[\"1\",\"2\",\"3\",\"4\"]}]]}", limits).path());
		assertEquals("a", rejects("{\"t\":10,\"v\":[[\"a\",{\"t\":9,\"et\":1,\"v\":[{\"t\":1,\"v\":1},{\"t\":1,\"v\":1},"
				+ "{\"t\":1,\"v\":1},{\"t\":1,\"v\":1}]}]]}", limits).path());
		assertDoesNotThrowOk("{\"t\":10,\"v\":[[\"a\",{\"t\":7,\"v\":[1,2,3]}]]}", limits);
	}

	private static void assertDoesNotThrowOk(String text, Limits limits) {
		try {
			NbtJson.compoundFromJson(json(text), limits);
		} catch (NbtJsonException e) {
			throw new AssertionError(e);
		}
	}

	@Test
	void totalByteLimit() throws NbtJsonException {
		CompoundTag root = new CompoundTag();
		root.putByteArray("data", new byte[1000]);
		long size = bytes(root).length;
		assertEquals(root, NbtJson.compoundFromJson(NbtJson.toJson(root), new Limits(10, 1000, 100, 100_000, size)));
		NbtJsonException e = assertThrows(NbtJsonException.class,
				() -> NbtJson.compoundFromJson(NbtJson.toJson(root), new Limits(10, 1000, 100, 100_000, size - 1)));
		assertTrue(e.detail().contains("size limit"), e.detail());
	}

	@Test
	void limitsRejectNonsense() {
		assertThrows(IllegalArgumentException.class, () -> new Limits(0, 1, 1, 1, 1));
		assertThrows(IllegalArgumentException.class, () -> new Limits(513, 1, 1, 1, 1));
		assertThrows(IllegalArgumentException.class, () -> new Limits(1, 0, 1, 1, 1));
		assertThrows(IllegalArgumentException.class, () -> new Limits(1, 1, -1, 1, 1));
		assertThrows(IllegalArgumentException.class, () -> new Limits(1, 1, 1, -1, 1));
		assertThrows(IllegalArgumentException.class, () -> new Limits(1, 1, 1, 1, 0));
	}

	@Test
	void endTagHasNoJsonForm() {
		assertThrows(IllegalArgumentException.class, () -> NbtJson.toJson(Tag.EndTag.INSTANCE));
	}
}
