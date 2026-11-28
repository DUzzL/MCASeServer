package de.mcaseserver.core.nbt;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

/**
 * Lossless typed JSON form of NBT, used by the chunk editor.
 *
 * <p>Every tag is an object {@code {"t": <type id 1..12>, "v": <value>}}:
 * <ul>
 *   <li>byte, short, int: JSON number (canonical integer text, range checked)</li>
 *   <li>long: decimal string (JSON numbers cannot hold 64 bits in JavaScript)</li>
 *   <li>float, double: string in the form of {@link Float#toString(float)} / {@link Double#toString(double)}, which
 *       includes {@code "NaN"}, {@code "Infinity"}, {@code "-Infinity"} and {@code "-0.0"}. The canonical NaN is
 *       {@code "NaN"}; every other NaN bit pattern (payload or sign bit) is written as {@code "NaN:0x" + hex bits} (8
 *       digits for float, 16 for double, lower case), so NBT to JSON to NBT keeps the exact bits.</li>
 *   <li>string: JSON string</li>
 *   <li>byte array: array of numbers; int array: array of numbers; long array: array of decimal strings</li>
 *   <li>compound: array of {@code [name, tag]} pairs in stored order (JSON objects do not guarantee order)</li>
 *   <li>list: {@code {"t": 9, "et": <element type id>, "v": [tag, ...]}}; every element is a full tag object with
 *       {@code t == et}. {@code et} is {@code 0} only for a list without a type; an empty list that has a type keeps it
 *       (the list type is part of the data and of {@code equals}).</li>
 * </ul>
 *
 * <p>{@link #fromJson} is strict: exact structure (no extra keys), exact types, integer ranges, canonical number text
 * (no leading zeros, no {@code "+"}, no fraction or exponent for integers), float and double strings exactly as the
 * JDK prints them, no duplicate compound keys, homogeneous lists, and the limits of {@link Limits}. Note that this makes
 * {@code "1"} an invalid float; the canonical form is {@code "1.0"}.
 *
 * <p>Gson's {@code JsonParser} limits the JSON nesting to 255 by default and one NBT level takes up to four JSON
 * levels; callers that parse untrusted text must raise the nesting limit of their reader accordingly.
 */
public final class NbtJson {
	/** Highest string size NBT can store (modified UTF-8 bytes, see {@link NbtWriter}). */
	private static final int MAX_NBT_STRING_BYTES = 65535;
	private static final int CANONICAL_NAN_FLOAT_BITS = 0x7fc00000;
	private static final long CANONICAL_NAN_DOUBLE_BITS = 0x7ff8000000000000L;

	/**
	 * Resource limits for {@link #fromJson}.
	 *
	 * @param maxDepth       maximum nesting of compounds and lists (the root compound is depth 1)
	 * @param maxTags        maximum number of tags including the root and all list elements
	 * @param maxStringChars maximum length of one string or compound key in UTF-16 chars
	 * @param maxArrayLength maximum entries of one array tag or list
	 * @param maxTotalBytes  maximum size of the document when written as binary NBT (estimated)
	 */
	public record Limits(int maxDepth, int maxTags, int maxStringChars, int maxArrayLength, long maxTotalBytes) {
		/** Sized for real chunks and the limits of {@link NbtLimits#DEFAULT}. */
		public static final Limits DEFAULT = new Limits(512, 2_000_000, 1_000_000, 1_000_000, 64L << 20);

		public Limits {
			if (maxDepth < 1 || maxDepth > 512) {
				throw new IllegalArgumentException("maxDepth out of range: " + maxDepth);
			}
			if (maxTags < 1 || maxStringChars < 0 || maxArrayLength < 0 || maxTotalBytes < 1) {
				throw new IllegalArgumentException("limits must be positive");
			}
		}
	}

	private NbtJson() {
	}

	// ---- NBT to JSON ---------------------------------------------------------------------------------------------

	/** The typed JSON form of a tag. Never fails for tags that are part of a valid tree. */
	public static JsonObject toJson(Tag tag) {
		Objects.requireNonNull(tag, "tag");
		JsonObject object = new JsonObject();
		object.addProperty("t", (int) tag.type().id());
		switch (tag) {
			case Tag.EndTag end -> throw new IllegalArgumentException("end tag has no JSON form");
			case ByteTag t -> object.addProperty("v", t.value());
			case ShortTag t -> object.addProperty("v", t.value());
			case IntTag t -> object.addProperty("v", t.value());
			case LongTag t -> object.addProperty("v", Long.toString(t.value()));
			case FloatTag t -> object.addProperty("v", floatText(t.value()));
			case DoubleTag t -> object.addProperty("v", doubleText(t.value()));
			case StringTag t -> object.addProperty("v", t.value());
			case ByteArrayTag t -> {
				JsonArray array = new JsonArray(t.value().length);
				for (byte b : t.value()) {
					array.add(b);
				}
				object.add("v", array);
			}
			case IntArrayTag t -> {
				JsonArray array = new JsonArray(t.value().length);
				for (int i : t.value()) {
					array.add(i);
				}
				object.add("v", array);
			}
			case LongArrayTag t -> {
				JsonArray array = new JsonArray(t.value().length);
				for (long l : t.value()) {
					array.add(Long.toString(l));
				}
				object.add("v", array);
			}
			case ListTag t -> {
				object.addProperty("et", (int) t.elementType().id());
				JsonArray array = new JsonArray(t.size());
				for (Tag element : t.elements()) {
					array.add(toJson(element));
				}
				object.add("v", array);
			}
			case CompoundTag t -> {
				JsonArray array = new JsonArray(t.size());
				for (Map.Entry<String, Tag> entry : t.entrySet()) {
					JsonArray pair = new JsonArray(2);
					pair.add(entry.getKey());
					pair.add(toJson(entry.getValue()));
					array.add(pair);
				}
				object.add("v", array);
			}
		}
		return object;
	}

	/** The typed JSON form of a root compound; same as {@link #toJson(Tag)}. */
	public static JsonObject toJson(CompoundTag root) {
		return toJson((Tag) root);
	}

	private static String floatText(float value) {
		int bits = Float.floatToRawIntBits(value);
		if (Float.isNaN(value) && bits != CANONICAL_NAN_FLOAT_BITS) {
			return "NaN:0x" + HexFormat.of().toHexDigits(bits);
		}
		return Float.toString(value);
	}

	private static String doubleText(double value) {
		long bits = Double.doubleToRawLongBits(value);
		if (Double.isNaN(value) && bits != CANONICAL_NAN_DOUBLE_BITS) {
			return "NaN:0x" + HexFormat.of().toHexDigits(bits);
		}
		return Double.toString(value);
	}

	// ---- JSON to NBT ---------------------------------------------------------------------------------------------

	/**
	 * Strictly decodes the typed JSON form of a tag.
	 *
	 * @throws NbtJsonException if the JSON is malformed or exceeds {@code limits}
	 */
	public static Tag fromJson(JsonElement json, Limits limits) throws NbtJsonException {
		Objects.requireNonNull(json, "json");
		Objects.requireNonNull(limits, "limits");
		return new Decoder(limits).root(json);
	}

	/**
	 * Strictly decodes the typed JSON form of a root compound.
	 *
	 * @throws NbtJsonException if the JSON is malformed, exceeds {@code limits}, or the root is not a compound
	 */
	public static CompoundTag compoundFromJson(JsonElement json, Limits limits) throws NbtJsonException {
		Objects.requireNonNull(json, "json");
		Objects.requireNonNull(limits, "limits");
		Decoder decoder = new Decoder(limits);
		if (!(decoder.root(json) instanceof CompoundTag compound)) {
			throw new NbtJsonException("", "root must be a compound (t = 10)");
		}
		return compound;
	}

	private static final class Decoder {
		private final Limits limits;
		private final ArrayList<Object> path = new ArrayList<>();
		private long tags;
		/** Starts with the header of the root tag (type byte and empty name), so the estimate is the exact NBT size. */
		private long bytes = 3;

		Decoder(Limits limits) {
			this.limits = limits;
		}

		Tag root(JsonElement json) throws NbtJsonException {
			return tag(json, 1, null);
		}

		// ---- errors ----

		private NbtJsonException fail(String detail) {
			return new NbtJsonException(renderPath(null), detail);
		}

		/** Error at an entry of the array that belongs to the current path. */
		private NbtJsonException failAt(int index, String detail) {
			return new NbtJsonException(renderPath(index), detail);
		}

		private String renderPath(Integer extraIndex) {
			StringBuilder sb = new StringBuilder();
			for (Object segment : path) {
				append(sb, segment);
			}
			if (extraIndex != null) {
				append(sb, extraIndex);
			}
			return sb.toString();
		}

		private static void append(StringBuilder sb, Object segment) {
			if (segment instanceof Integer index) {
				sb.append('[').append(index).append(']');
				return;
			}
			String key = (String) segment;
			boolean plain = !key.isEmpty() && key.length() <= 64;
			for (int i = 0; plain && i < key.length(); i++) {
				char c = key.charAt(i);
				plain = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == ':'
						|| c == '-';
			}
			if (plain) {
				if (!sb.isEmpty()) {
					sb.append('.');
				}
				sb.append(key);
			} else {
				String shown = key.length() > 64 ? key.substring(0, 64) + "..." : key;
				sb.append("[\"").append(shown.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"]");
			}
		}

		// ---- budget ----

		private void addBytes(long count) throws NbtJsonException {
			bytes += count;
			if (bytes > limits.maxTotalBytes()) {
				throw fail("document exceeds the size limit of " + limits.maxTotalBytes() + " bytes");
			}
		}

		/** Checks length and encodability of a string or key and charges its size. */
		private void checkString(String value, String what) throws NbtJsonException {
			if (value.length() > limits.maxStringChars()) {
				throw fail(what + " is longer than " + limits.maxStringChars() + " characters");
			}
			long utf = 0;
			for (int i = 0; i < value.length(); i++) {
				char c = value.charAt(i);
				utf += c >= 1 && c <= 0x7f ? 1 : c <= 0x7ff ? 2 : 3;
			}
			if (utf > MAX_NBT_STRING_BYTES) {
				throw fail(what + " is longer than " + MAX_NBT_STRING_BYTES + " bytes in NBT");
			}
			addBytes(2 + utf);
		}

		// ---- tags ----

		private Tag tag(JsonElement json, int depth, TagType expected) throws NbtJsonException {
			if (!(json instanceof JsonObject object)) {
				throw fail("expected a tag object {\"t\", \"v\"}");
			}
			JsonElement typeElement = object.get("t");
			if (typeElement == null) {
				throw fail("missing \"t\"");
			}
			long typeId = numberInteger(typeElement, -1, 0, 255, "\"t\"");
			TagType type = typeId >= 1 && typeId <= 12 ? TagType.byId((int) typeId) : null;
			if (type == null) {
				throw fail("unknown tag type " + typeId);
			}
			if (expected != null && type != expected) {
				throw fail("list element has type " + typeId + " but the list type is " + expected.id());
			}
			int expectedKeys = type == TagType.LIST ? 3 : 2;
			if (object.size() != expectedKeys || !object.has("v") || (type == TagType.LIST && !object.has("et"))) {
				throw fail("a tag of type " + typeId + " must have exactly the keys "
						+ (type == TagType.LIST ? "\"t\", \"et\", \"v\"" : "\"t\", \"v\""));
			}
			if (++tags > limits.maxTags()) {
				throw fail("more than " + limits.maxTags() + " tags");
			}
			JsonElement value = object.get("v");
			return switch (type) {
				case END -> throw fail("unknown tag type 0");
				case BYTE -> {
					addBytes(1);
					yield new ByteTag((byte) numberInteger(value, -1, Byte.MIN_VALUE, Byte.MAX_VALUE, "byte"));
				}
				case SHORT -> {
					addBytes(2);
					yield new ShortTag((short) numberInteger(value, -1, Short.MIN_VALUE, Short.MAX_VALUE, "short"));
				}
				case INT -> {
					addBytes(4);
					yield new IntTag((int) numberInteger(value, -1, Integer.MIN_VALUE, Integer.MAX_VALUE, "int"));
				}
				case LONG -> {
					addBytes(8);
					yield new LongTag(decimalString(value, -1, "long"));
				}
				case FLOAT -> {
					addBytes(4);
					yield new FloatTag(floatValue(value));
				}
				case DOUBLE -> {
					addBytes(8);
					yield new DoubleTag(doubleValue(value));
				}
				case STRING -> {
					String text = string(value, "string");
					checkString(text, "string");
					yield new StringTag(text);
				}
				case BYTE_ARRAY -> byteArray(value);
				case INT_ARRAY -> intArray(value);
				case LONG_ARRAY -> longArray(value);
				case LIST -> list(object.get("et"), value, depth);
				case COMPOUND -> compound(value, depth);
			};
		}

		private JsonArray array(JsonElement value, String what) throws NbtJsonException {
			if (!(value instanceof JsonArray array)) {
				throw fail(what + " must be a JSON array");
			}
			if (array.size() > limits.maxArrayLength()) {
				throw fail(what + " has more than " + limits.maxArrayLength() + " entries");
			}
			return array;
		}

		private ByteArrayTag byteArray(JsonElement value) throws NbtJsonException {
			JsonArray array = array(value, "byte array");
			addBytes(4L + array.size());
			byte[] result = new byte[array.size()];
			for (int i = 0; i < result.length; i++) {
				result[i] = (byte) numberInteger(array.get(i), i, Byte.MIN_VALUE, Byte.MAX_VALUE, "byte array entry");
			}
			return new ByteArrayTag(result);
		}

		private IntArrayTag intArray(JsonElement value) throws NbtJsonException {
			JsonArray array = array(value, "int array");
			addBytes(4L + 4L * array.size());
			int[] result = new int[array.size()];
			for (int i = 0; i < result.length; i++) {
				result[i] = (int) numberInteger(array.get(i), i, Integer.MIN_VALUE, Integer.MAX_VALUE, "int array entry");
			}
			return new IntArrayTag(result);
		}

		private LongArrayTag longArray(JsonElement value) throws NbtJsonException {
			JsonArray array = array(value, "long array");
			addBytes(4L + 8L * array.size());
			long[] result = new long[array.size()];
			for (int i = 0; i < result.length; i++) {
				result[i] = decimalString(array.get(i), i, "long array entry");
			}
			return new LongArrayTag(result);
		}

		private ListTag list(JsonElement etElement, JsonElement value, int depth) throws NbtJsonException {
			if (depth > limits.maxDepth()) {
				throw fail("nesting deeper than " + limits.maxDepth());
			}
			long etId = numberInteger(etElement, -1, 0, 255, "\"et\"");
			TagType elementType = etId <= 12 ? TagType.byId((int) etId) : null;
			if (elementType == null) {
				throw fail("unknown list element type " + etId);
			}
			JsonArray array = array(value, "list");
			if (elementType == TagType.END && array.size() > 0) {
				throw fail("a list with \"et\": 0 must be empty");
			}
			addBytes(5);
			ListTag list = new ListTag(elementType, Math.min(array.size(), 1024));
			for (int i = 0; i < array.size(); i++) {
				path.add(i);
				list.add(tag(array.get(i), depth + 1, elementType));
				path.removeLast();
			}
			return list;
		}

		private CompoundTag compound(JsonElement value, int depth) throws NbtJsonException {
			if (depth > limits.maxDepth()) {
				throw fail("nesting deeper than " + limits.maxDepth());
			}
			if (!(value instanceof JsonArray array)) {
				throw fail("compound must be a JSON array of [name, tag] pairs");
			}
			addBytes(1);
			CompoundTag compound = new CompoundTag();
			for (int i = 0; i < array.size(); i++) {
				if (!(array.get(i) instanceof JsonArray pair) || pair.size() != 2
						|| !(pair.get(0) instanceof JsonPrimitive key) || !key.isString()) {
					throw fail("compound entry " + i + " is not a [name, tag] pair");
				}
				String name = key.getAsString();
				path.add(name);
				checkString(name, "key");
				if (compound.containsKey(name)) {
					throw fail("duplicate key");
				}
				addBytes(1);
				compound.put(name, tag(pair.get(1), depth + 1, null));
				path.removeLast();
			}
			return compound;
		}

		// ---- scalars ----

		private NbtJsonException err(int index, String detail) {
			return index < 0 ? fail(detail) : failAt(index, detail);
		}

		/** A JSON number holding a canonical integer in {@code min..max}; {@code index < 0} if not an array entry. */
		private long numberInteger(JsonElement element, int index, long min, long max, String what)
				throws NbtJsonException {
			if (!(element instanceof JsonPrimitive primitive) || !primitive.isNumber()) {
				throw err(index, what + " must be a JSON number");
			}
			return parseInteger(primitive.getAsString(), index, min, max, what);
		}

		/** A JSON string holding a canonical 64-bit decimal. */
		private long decimalString(JsonElement element, int index, String what) throws NbtJsonException {
			if (!(element instanceof JsonPrimitive primitive) || !primitive.isString()) {
				throw err(index, what + " must be a decimal string");
			}
			return parseInteger(primitive.getAsString(), index, Long.MIN_VALUE, Long.MAX_VALUE, what);
		}

		private long parseInteger(String text, int index, long min, long max, String what) throws NbtJsonException {
			if (!isCanonicalInteger(text)) {
				throw err(index, what + " is not a canonical integer");
			}
			long parsed;
			try {
				parsed = Long.parseLong(text);
			} catch (NumberFormatException e) {
				throw err(index, what + " out of range " + min + ".." + max);
			}
			if (parsed < min || parsed > max) {
				throw err(index, what + " out of range " + min + ".." + max);
			}
			return parsed;
		}

		/** {@code 0} or an optionally negative integer without leading zeros; at most 20 characters. */
		private static boolean isCanonicalInteger(String text) {
			int length = text.length();
			int start = text.startsWith("-") ? 1 : 0;
			if (length == start || length > 20) {
				return false;
			}
			if (text.charAt(start) == '0') {
				return length == 1;
			}
			for (int i = start; i < length; i++) {
				char c = text.charAt(i);
				if (c < '0' || c > '9') {
					return false;
				}
			}
			return true;
		}

		private String string(JsonElement element, String what) throws NbtJsonException {
			if (!(element instanceof JsonPrimitive primitive) || !primitive.isString()) {
				throw fail(what + " must be a JSON string");
			}
			return primitive.getAsString();
		}

		private float floatValue(JsonElement element) throws NbtJsonException {
			String text = string(element, "float");
			if (text.equals("NaN")) {
				return Float.intBitsToFloat(CANONICAL_NAN_FLOAT_BITS);
			}
			if (text.startsWith("NaN:0x")) {
				int raw = (int) nanBits(text, 8);
				if (!Float.isNaN(Float.intBitsToFloat(raw)) || raw == CANONICAL_NAN_FLOAT_BITS) {
					throw fail("float \"" + text + "\" is not a non-canonical NaN");
				}
				return Float.intBitsToFloat(raw);
			}
			if (!isDecimalText(text)) {
				throw fail("float is not in canonical form (as printed by Java's Float.toString)");
			}
			float parsed;
			try {
				parsed = Float.parseFloat(text);
			} catch (NumberFormatException e) {
				throw fail("float is not a number");
			}
			if (!Float.toString(parsed).equals(text)) {
				throw fail("float is not in canonical form (as printed by Java's Float.toString)");
			}
			return parsed;
		}

		private double doubleValue(JsonElement element) throws NbtJsonException {
			String text = string(element, "double");
			if (text.equals("NaN")) {
				return Double.longBitsToDouble(CANONICAL_NAN_DOUBLE_BITS);
			}
			if (text.startsWith("NaN:0x")) {
				long bits = nanBits(text, 16);
				if (!Double.isNaN(Double.longBitsToDouble(bits)) || bits == CANONICAL_NAN_DOUBLE_BITS) {
					throw fail("double \"" + text + "\" is not a non-canonical NaN");
				}
				return Double.longBitsToDouble(bits);
			}
			if (!isDecimalText(text)) {
				throw fail("double is not in canonical form (as printed by Java's Double.toString)");
			}
			double parsed;
			try {
				parsed = Double.parseDouble(text);
			} catch (NumberFormatException e) {
				throw fail("double is not a number");
			}
			if (!Double.toString(parsed).equals(text)) {
				throw fail("double is not in canonical form (as printed by Java's Double.toString)");
			}
			return parsed;
		}

		/** The bits of {@code NaN:0x<hex>} with exactly {@code digits} lower-case hex digits. */
		private long nanBits(String text, int digits) throws NbtJsonException {
			String hex = text.substring("NaN:0x".length());
			boolean valid = hex.length() == digits;
			for (int i = 0; valid && i < hex.length(); i++) {
				char c = hex.charAt(i);
				valid = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
			}
			if (!valid) {
				throw fail("NaN bits must be \"NaN:0x\" followed by exactly " + digits + " lower-case hex digits");
			}
			return Long.parseUnsignedLong(hex, 16);
		}

		/**
		 * Shape of what {@code Float.toString}/{@code Double.toString} print for finite numbers, plus the infinities.
		 * Rejects everything {@code parseFloat} accepts leniently (spaces, hex floats, type suffixes, "+").
		 */
		private static boolean isDecimalText(String text) {
			if (text.equals("Infinity") || text.equals("-Infinity")) {
				return true;
			}
			int length = text.length();
			if (length == 0 || length > 40) {
				return false;
			}
			int i = text.charAt(0) == '-' ? 1 : 0;
			int digits = 0;
			while (i < length && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
				i++;
				digits++;
			}
			if (digits == 0 || i >= length || text.charAt(i) != '.') {
				return false;
			}
			i++;
			digits = 0;
			while (i < length && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
				i++;
				digits++;
			}
			if (digits == 0) {
				return false;
			}
			if (i == length) {
				return true;
			}
			if (text.charAt(i) != 'E') {
				return false;
			}
			i++;
			if (i < length && text.charAt(i) == '-') {
				i++;
			}
			digits = 0;
			while (i < length && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
				i++;
				digits++;
			}
			return digits > 0 && i == length;
		}
	}
}
