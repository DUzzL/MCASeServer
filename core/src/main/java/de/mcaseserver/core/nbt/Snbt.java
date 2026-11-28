package de.mcaseserver.core.nbt;

import de.mcaseserver.core.nbt.Tag.ByteArrayTag;
import de.mcaseserver.core.nbt.Tag.ByteTag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import de.mcaseserver.core.nbt.Tag.FloatTag;
import de.mcaseserver.core.nbt.Tag.IntArrayTag;
import de.mcaseserver.core.nbt.Tag.IntTag;
import de.mcaseserver.core.nbt.Tag.LongArrayTag;
import de.mcaseserver.core.nbt.Tag.LongTag;
import de.mcaseserver.core.nbt.Tag.NumberTag;
import de.mcaseserver.core.nbt.Tag.ShortTag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Strict, bounded parser and canonical writer for stringified NBT (SNBT) as used in Minecraft commands.
 *
 * <p>Supported: compounds, lists, typed arrays ({@code [B;..]}, {@code [I;..]}, {@code [L;..]}), quoted strings with
 * the escapes {@code \\}, {@code \"} and {@code \'}, unquoted strings of {@code [A-Za-z0-9_.+-]}, the number suffixes
 * {@code b s l f d} (any case), {@code true}/{@code false} (as bytes 1/0). Not supported: duplicate keys, trailing
 * commas, other escapes, {@code NaN}/infinity. Input length, nesting depth, tag count and array length are limited by
 * {@link Limits}, so untrusted text cannot exhaust memory or stack.
 */
public final class Snbt {

	/** Bounds for parsing. */
	public record Limits(int maxLength, int maxDepth, int maxTags, int maxArrayLength) {
		public static final Limits DEFAULT = new Limits(64 * 1024, 16, 20_000, 4096);

		public Limits {
			if (maxLength < 1 || maxDepth < 1 || maxTags < 1 || maxArrayLength < 0) {
				throw new IllegalArgumentException("invalid SNBT limits");
			}
		}
	}

	/** A parse failure with the zero-based character position. */
	public static final class SnbtException extends Exception {
		private static final long serialVersionUID = 1L;
		private final int position;
		private final String detail;

		public SnbtException(int position, String detail) {
			super(detail + " (at position " + position + ")");
			this.position = position;
			this.detail = detail;
		}

		public int position() {
			return position;
		}

		public String detail() {
			return detail;
		}
	}

	/** A parsed value together with the index of the first character after it. */
	public record Parsed(Tag tag, int end) {
	}

	private static final Pattern BYTE = Pattern.compile("[-+]?\\d+[bB]");
	private static final Pattern SHORT = Pattern.compile("[-+]?\\d+[sS]");
	private static final Pattern LONG = Pattern.compile("[-+]?\\d+[lL]");
	private static final Pattern INT = Pattern.compile("[-+]?\\d+");
	private static final Pattern FLOAT = Pattern.compile("[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?[fF]");
	private static final Pattern DOUBLE_SUFFIX = Pattern.compile("[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?[dD]");
	private static final Pattern DOUBLE_PLAIN = Pattern.compile("[-+]?(?:\\d+\\.\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?");
	private static final Pattern BARE_KEY = Pattern.compile("[A-Za-z0-9_.+-]+");

	private final String text;
	private final Limits limits;
	private int pos;
	private int tags;

	private Snbt(String text, int start, Limits limits) {
		this.text = text;
		this.pos = start;
		this.limits = limits;
	}

	/** Parses a complete text; trailing characters other than whitespace are an error. */
	public static Tag parse(String text, Limits limits) throws SnbtException {
		Parsed parsed = parsePrefix(text, 0, limits);
		Snbt p = new Snbt(text, parsed.end(), limits);
		p.skipWhitespace();
		if (p.pos != text.length()) {
			throw new SnbtException(p.pos, "unexpected trailing characters");
		}
		return parsed.tag();
	}

	/** Parses one value starting at {@code start} (leading whitespace is skipped). */
	public static Parsed parsePrefix(String text, int start, Limits limits) throws SnbtException {
		Objects.requireNonNull(text, "text");
		Objects.requireNonNull(limits, "limits");
		if (text.length() > limits.maxLength()) {
			throw new SnbtException(0, "text is longer than " + limits.maxLength() + " characters");
		}
		Snbt p = new Snbt(text, start, limits);
		p.skipWhitespace();
		Tag tag = p.value(0);
		return new Parsed(tag, p.pos);
	}

	/** Parses a compound; any other value type is an error. */
	public static CompoundTag parseCompound(String text, Limits limits) throws SnbtException {
		Tag tag = parse(text, limits);
		if (!(tag instanceof CompoundTag compound)) {
			throw new SnbtException(0, "expected a compound {...}");
		}
		return compound;
	}

	// ---- parser ----

	private void skipWhitespace() {
		while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
			pos++;
		}
	}

	private SnbtException error(String detail) {
		return new SnbtException(pos, detail);
	}

	private void countTag() throws SnbtException {
		if (++tags > limits.maxTags()) {
			throw error("more than " + limits.maxTags() + " tags");
		}
	}

	private Tag value(int depth) throws SnbtException {
		if (pos >= text.length()) {
			throw error("unexpected end of text");
		}
		countTag();
		char c = text.charAt(pos);
		return switch (c) {
			case '{' -> compound(depth + 1);
			case '[' -> listOrArray(depth + 1);
			case '"', '\'' -> new StringTag(quoted());
			default -> scalar();
		};
	}

	private void checkDepth(int depth) throws SnbtException {
		if (depth > limits.maxDepth()) {
			throw error("nesting deeper than " + limits.maxDepth());
		}
	}

	private CompoundTag compound(int depth) throws SnbtException {
		checkDepth(depth);
		pos++; // {
		CompoundTag result = new CompoundTag();
		skipWhitespace();
		if (peek() == '}') {
			pos++;
			return result;
		}
		while (true) {
			skipWhitespace();
			String key = key();
			skipWhitespace();
			expect(':');
			skipWhitespace();
			Tag value = value(depth);
			if (result.containsKey(key)) {
				throw error("duplicate key \"" + key + "\"");
			}
			result.put(key, value);
			skipWhitespace();
			char next = peek();
			pos++;
			if (next == '}') {
				return result;
			}
			if (next != ',') {
				pos--;
				throw error("expected ',' or '}'");
			}
		}
	}

	private String key() throws SnbtException {
		char c = peek();
		if (c == '"' || c == '\'') {
			return quoted();
		}
		int start = pos;
		while (pos < text.length() && isBare(text.charAt(pos))) {
			pos++;
		}
		if (pos == start) {
			throw error("expected a key");
		}
		return text.substring(start, pos);
	}

	private Tag listOrArray(int depth) throws SnbtException {
		checkDepth(depth);
		pos++; // [
		skipWhitespace();
		// typed array: [B; [I; [L;
		if (pos + 1 < text.length() && text.charAt(pos + 1) == ';' && "BIL".indexOf(text.charAt(pos)) >= 0) {
			char kind = text.charAt(pos);
			pos += 2;
			return array(kind);
		}
		ListTag list = new ListTag();
		if (peek() == ']') {
			pos++;
			return list;
		}
		while (true) {
			skipWhitespace();
			Tag element = value(depth);
			if (!list.isEmpty() && element.type() != list.elementType()) {
				throw error("list elements must all have the same type");
			}
			list.add(element);
			skipWhitespace();
			char next = peek();
			pos++;
			if (next == ']') {
				return list;
			}
			if (next != ',') {
				pos--;
				throw error("expected ',' or ']'");
			}
		}
	}

	private Tag array(char kind) throws SnbtException {
		long[] values = new long[Math.min(limits.maxArrayLength(), 64)];
		int count = 0;
		skipWhitespace();
		if (peek() == ']') {
			pos++;
			return makeArray(kind, values, 0);
		}
		while (true) {
			skipWhitespace();
			if (count >= limits.maxArrayLength()) {
				throw error("array longer than " + limits.maxArrayLength());
			}
			if (count == values.length) {
				values = Arrays.copyOf(values, (int) Math.min((long) limits.maxArrayLength(), Math.max(4L, values.length * 2L)));
			}
			countTag();
			values[count++] = arrayElement(kind);
			skipWhitespace();
			char next = peek();
			pos++;
			if (next == ']') {
				return makeArray(kind, values, count);
			}
			if (next != ',') {
				pos--;
				throw error("expected ',' or ']'");
			}
		}
	}

	private long arrayElement(char kind) throws SnbtException {
		int start = pos;
		Tag scalar = scalar();
		boolean ok = switch (kind) {
			case 'B' -> scalar instanceof ByteTag;
			case 'I' -> scalar instanceof IntTag;
			default -> scalar instanceof LongTag;
		};
		if (!ok) {
			pos = start;
			throw error("wrong element type for array [" + kind + ";...]");
		}
		return ((NumberTag) scalar).asLong();
	}

	private static Tag makeArray(char kind, long[] values, int count) {
		return switch (kind) {
			case 'B' -> {
				byte[] result = new byte[count];
				for (int i = 0; i < count; i++) {
					result[i] = (byte) values[i];
				}
				yield new ByteArrayTag(result);
			}
			case 'I' -> {
				int[] result = new int[count];
				for (int i = 0; i < count; i++) {
					result[i] = (int) values[i];
				}
				yield new IntArrayTag(result);
			}
			default -> new LongArrayTag(Arrays.copyOf(values, count));
		};
	}

	private char peek() throws SnbtException {
		if (pos >= text.length()) {
			throw error("unexpected end of text");
		}
		return text.charAt(pos);
	}

	private void expect(char c) throws SnbtException {
		if (peek() != c) {
			throw error("expected '" + c + "'");
		}
		pos++;
	}

	private static boolean isBare(char c) {
		return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '.'
				|| c == '+' || c == '-';
	}

	private String quoted() throws SnbtException {
		char quote = text.charAt(pos++);
		StringBuilder sb = new StringBuilder();
		while (pos < text.length()) {
			char c = text.charAt(pos++);
			if (c == '\\') {
				if (pos >= text.length()) {
					break;
				}
				char escaped = text.charAt(pos++);
				if (escaped != '\\' && escaped != '"' && escaped != '\'') {
					pos--;
					throw error("invalid escape '\\" + escaped + "'");
				}
				sb.append(escaped);
			} else if (c == quote) {
				return sb.toString();
			} else {
				sb.append(c);
			}
		}
		throw error("missing end quote");
	}

	private Tag scalar() throws SnbtException {
		int start = pos;
		char first = peek();
		if (first == '"' || first == '\'') {
			return new StringTag(quoted());
		}
		while (pos < text.length() && isBare(text.charAt(pos))) {
			pos++;
		}
		if (pos == start) {
			throw error("unexpected character '" + first + "'");
		}
		String token = text.substring(start, pos);
		Tag number = number(token);
		return number != null ? number : new StringTag(token);
	}

	private static Tag number(String token) {
		try {
			if (BYTE.matcher(token).matches()) {
				return new ByteTag(Byte.parseByte(stripSuffix(token)));
			}
			if (SHORT.matcher(token).matches()) {
				return new ShortTag(Short.parseShort(stripSuffix(token)));
			}
			if (LONG.matcher(token).matches()) {
				return new LongTag(Long.parseLong(stripSuffix(token)));
			}
			if (INT.matcher(token).matches()) {
				return new IntTag(Integer.parseInt(token));
			}
			if (FLOAT.matcher(token).matches()) {
				float value = Float.parseFloat(stripSuffix(token));
				return Float.isFinite(value) ? new FloatTag(value) : null;
			}
			if (DOUBLE_SUFFIX.matcher(token).matches()) {
				double value = Double.parseDouble(stripSuffix(token));
				return Double.isFinite(value) ? new DoubleTag(value) : null;
			}
			if (DOUBLE_PLAIN.matcher(token).matches()) {
				double value = Double.parseDouble(token);
				return Double.isFinite(value) ? new DoubleTag(value) : null;
			}
		} catch (NumberFormatException e) {
			return null;
		}
		if ("true".equalsIgnoreCase(token)) {
			return new ByteTag((byte) 1);
		}
		if ("false".equalsIgnoreCase(token)) {
			return new ByteTag((byte) 0);
		}
		return null;
	}

	private static String stripSuffix(String token) {
		return token.substring(0, token.length() - 1);
	}

	// ---- writer ----

	/**
	 * Canonical SNBT: every number carries its type suffix except ints, keys are bare when possible, strings use double
	 * quotes. Floats and doubles must be finite.
	 */
	public static String write(Tag tag) {
		StringBuilder sb = new StringBuilder();
		write(tag, sb, 0);
		return sb.toString();
	}

	private static void write(Tag tag, StringBuilder sb, int depth) {
		if (depth > 512) {
			throw new IllegalArgumentException("nesting too deep");
		}
		switch (tag) {
			case ByteTag b -> sb.append(b.value()).append('b');
			case ShortTag s -> sb.append(s.value()).append('s');
			case IntTag i -> sb.append(i.value());
			case LongTag l -> sb.append(l.value()).append('L');
			case FloatTag f -> sb.append(finite(f.value())).append('f');
			case DoubleTag d -> sb.append(finite(d.value())).append('d');
			case StringTag s -> writeQuoted(s.value(), sb);
			case ByteArrayTag a -> {
				sb.append("[B;");
				byte[] v = a.value();
				for (int i = 0; i < v.length; i++) {
					sb.append(i == 0 ? "" : ",").append(v[i]).append('b');
				}
				sb.append(']');
			}
			case IntArrayTag a -> {
				sb.append("[I;");
				int[] v = a.value();
				for (int i = 0; i < v.length; i++) {
					sb.append(i == 0 ? "" : ",").append(v[i]);
				}
				sb.append(']');
			}
			case LongArrayTag a -> {
				sb.append("[L;");
				long[] v = a.value();
				for (int i = 0; i < v.length; i++) {
					sb.append(i == 0 ? "" : ",").append(v[i]).append('L');
				}
				sb.append(']');
			}
			case ListTag list -> {
				sb.append('[');
				for (int i = 0; i < list.size(); i++) {
					if (i > 0) {
						sb.append(',');
					}
					write(list.get(i), sb, depth + 1);
				}
				sb.append(']');
			}
			case CompoundTag compound -> {
				sb.append('{');
				boolean first = true;
				for (Map.Entry<String, Tag> entry : compound.entrySet()) {
					if (!first) {
						sb.append(',');
					}
					first = false;
					String key = entry.getKey();
					if (BARE_KEY.matcher(key).matches()) {
						sb.append(key);
					} else {
						writeQuoted(key, sb);
					}
					sb.append(':');
					write(entry.getValue(), sb, depth + 1);
				}
				sb.append('}');
			}
			case Tag.EndTag _ -> throw new IllegalArgumentException("end tag cannot be written");
		}
	}

	private static String finite(double value) {
		if (!Double.isFinite(value)) {
			throw new IllegalArgumentException("non-finite number cannot be written as SNBT");
		}
		return Double.toString(value);
	}

	private static String finite(float value) {
		if (!Float.isFinite(value)) {
			throw new IllegalArgumentException("non-finite number cannot be written as SNBT");
		}
		return Float.toString(value);
	}

	private static void writeQuoted(String value, StringBuilder sb) {
		sb.append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '"' || c == '\\') {
				sb.append('\\');
			}
			sb.append(c);
		}
		sb.append('"');
	}
}
