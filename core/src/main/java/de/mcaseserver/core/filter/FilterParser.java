package de.mcaseserver.core.filter;

import de.mcaseserver.core.filter.CircleFilter.Circle;
import de.mcaseserver.core.filter.GroupFilter.Term;
import de.mcaseserver.core.script.CompiledScript;
import de.mcaseserver.core.script.ScriptCompileException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Parser of the filter text syntax of MCA Selector.
 *
 * <pre>
 * expr  := item (OP item)*          OP := AND | OR
 * item  := ['!'] '(' expr ')' | Type Comparator Value
 * </pre>
 *
 * <p>{@code AND} binds tighter than {@code OR}; only groups can be negated. Type, comparator and operator are separated
 * by whitespace (they are read up to the next whitespace, so {@code xPos>=5} is an error) and are case sensitive.
 * A value is either quoted with {@code "} (escapes {@code \"} and {@code \\}) or unquoted, consisting of
 * {@code A-Z a-z 0-9 , + - :}; anything else, including a space, needs quotes. Examples:
 *
 * <pre>
 * DataVersion &gt;= 4000 AND (Status = full OR Palette contains "minecraft:grass_block")
 * InhabitedTime &gt; "5 minutes" AND !(Circle contains "0;0;10")
 * </pre>
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.FilterParser), MIT License. Deviations: a stray
 * {@code )} at the top level is an error (the original silently ignores the rest of the text); input past the end
 * is an error instead of a {@code StringIndexOutOfBoundsException}; the {@code Custom} and {@code Script} filters
 * (Groovy) are rejected with "scripts disabled" unless {@link ParseOptions#scripts()} is an enabled engine, in which case their
 * code is compiled (never run) and compile errors are reported with line and column of the script; the length of the
 * text and the nesting depth are limited.
 * Parse errors report the position of the offending token (value errors: the start of the value).
 */
public final class FilterParser {
	/** Longest accepted filter text in characters. */
	public static final int MAX_LENGTH = 16 * 1024;

	/** Longest accepted filter text in characters if scripts are enabled (the text then contains script code). */
	public static final int MAX_LENGTH_WITH_SCRIPTS = 256 * 1024;

	/** Deepest accepted group nesting. */
	public static final int MAX_DEPTH = 32;

	/** Largest number of names in one list value, or circles in one {@code Circle} value. */
	public static final int MAX_LIST_SIZE = 256;

	private static final Pattern NAMESPACED_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
	private static final Pattern BARE_ID = Pattern.compile("[a-z0-9_./-]+");
	private static final Pattern LEGACY_NAME = Pattern.compile("[A-Za-z0-9_:./-]{1,128}");
	private static final Pattern STRUCTURE_NAME = Pattern.compile("[A-Za-z0-9_:./-]{1,128}");
	private static final Pattern DIGITS = Pattern.compile("[0-9]{1,9}");

	private FilterParser() {
	}

	/**
	 * Parses a filter with the default {@link ParseOptions}, ignoring warnings.
	 *
	 * @return the top-level group (empty for empty text, which matches every chunk)
	 * @throws FilterParseException if the text is not a valid filter
	 */
	public static GroupFilter parse(String text) throws FilterParseException {
		return parseWithWarnings(text, ParseOptions.defaults()).filter();
	}

	/**
	 * Parses a filter.
	 *
	 * @throws FilterParseException if the text is not a valid filter
	 */
	public static ParsedFilter parseWithWarnings(String text, ParseOptions options) throws FilterParseException {
		Objects.requireNonNull(text, "text");
		Objects.requireNonNull(options, "options");
		int maxLength = options.scriptsEnabled() ? MAX_LENGTH_WITH_SCRIPTS : MAX_LENGTH;
		if (text.length() > maxLength) {
			throw new FilterParseException(maxLength, "filter text too long (maximum " + maxLength + " characters)");
		}
		Parser parser = new Parser(text, options);
		GroupFilter root = parser.parseGroup(0);
		if (parser.hasNext()) {
			throw parser.error(parser.pos, "unexpected ')'");
		}
		return new ParsedFilter(root, parser.warnings);
	}

	private static final class Parser {
		private final String text;
		private final ParseOptions options;
		private final List<FilterWarning> warnings = new ArrayList<>();
		private int pos;

		Parser(String text, ParseOptions options) {
			this.text = text;
			this.options = options;
		}

		FilterParseException error(int at, String detail) {
			return new FilterParseException(at, detail);
		}

		boolean hasNext() {
			return pos < text.length();
		}

		char current() {
			return text.charAt(pos);
		}

		void skipWhitespace() {
			while (hasNext() && Character.isWhitespace(current())) {
				pos++;
			}
		}

		/** Reads up to the next whitespace. */
		String simpleToken() {
			int start = pos;
			while (hasNext() && !Character.isWhitespace(current())) {
				pos++;
			}
			return text.substring(start, pos);
		}

		GroupFilter parseGroup(int depth) throws FilterParseException {
			if (depth > MAX_DEPTH) {
				throw error(pos, "groups nested too deeply (maximum " + MAX_DEPTH + ")");
			}
			List<Term> terms = new ArrayList<>();
			skipWhitespace();
			boolean first = true;
			while (hasNext() && current() != ')') {
				Operator operator;
				if (first) {
					operator = Operator.AND;
					first = false;
				} else {
					int start = pos;
					String token = simpleToken();
					operator = Operator.fromText(token);
					if (operator == null) {
						throw error(start, "invalid operator \"" + token + "\", expected AND or OR");
					}
				}
				skipWhitespace();
				if (!hasNext()) {
					throw error(pos, "unexpected end of input, expected a filter or a group");
				}
				boolean negated = false;
				int negationPos = pos;
				if (current() == '!') {
					negated = true;
					pos++;
					skipWhitespace();
					if (!hasNext()) {
						throw error(pos, "unexpected end of input, expected a group");
					}
				}
				if (current() == '(') {
					pos++;
					GroupFilter inner = parseGroup(depth + 1);
					expectClosingParenthesis();
					terms.add(new Term(operator, new GroupFilter(negated, inner.terms())));
					skipWhitespace();
					continue;
				} else if (negated) {
					throw error(negationPos, "only groups can be negated");
				}
				terms.add(new Term(operator, parseCondition()));
				skipWhitespace();
			}
			return new GroupFilter(false, terms);
		}

		void expectClosingParenthesis() throws FilterParseException {
			skipWhitespace();
			if (hasNext() && current() == ')') {
				pos++;
				return;
			}
			throw error(pos, "expected ')' but got " + (hasNext() ? "'" + current() + "'" : "end of input"));
		}

		Filter parseCondition() throws FilterParseException {
			int typeStart = pos;
			String typeName = simpleToken();
			FilterType type = FilterType.fromQueryName(typeName);
			if (type == null) {
				throw error(typeStart, "invalid filter type \"" + typeName + "\"");
			}
			if (type.isScript() && !options.scriptsEnabled()) {
				throw error(typeStart, "filter type \"" + typeName + "\" is not available: scripts disabled");
			}
			skipWhitespace();
			int comparatorStart = pos;
			String comparatorText = simpleToken();
			Comparator comparator = Comparator.fromQuery(comparatorText);
			if (comparator == null) {
				throw error(comparatorStart, "invalid comparator \"" + comparatorText + "\"");
			}
			if (!type.comparators().contains(comparator)) {
				throw error(comparatorStart,
						"comparator " + comparator.query() + " not allowed for filter type " + typeName);
			}
			skipWhitespace();
			int valueStart = pos;
			String raw;
			if (hasNext() && current() == '"') {
				raw = parseQuoted();
			} else {
				int start = pos;
				while (hasNext() && FilterText.isUnquotedChar(current())) {
					pos++;
				}
				raw = text.substring(start, pos);
			}
			return createFilter(type, comparator, raw, valueStart);
		}

		String parseQuoted() throws FilterParseException {
			int open = pos;
			pos++;
			StringBuilder sb = new StringBuilder();
			boolean escape = false;
			while (hasNext()) {
				char c = text.charAt(pos++);
				if (escape) {
					if (c != '\\' && c != '"') {
						throw error(pos - 1, "invalid escape of '" + c + "'");
					}
					sb.append(c);
					escape = false;
				} else if (c == '\\') {
					escape = true;
				} else if (c == '"') {
					return sb.toString();
				} else {
					sb.append(c);
				}
			}
			throw error(open, "missing end quote");
		}

		// ---- values ----

		Filter createFilter(FilterType type, Comparator comparator, String raw, int at) throws FilterParseException {
			if (raw.isEmpty()) {
				throw error(at, "invalid value: empty");
			}
			if (type.isScript()) {
				return scriptFilter(type, comparator, raw, at);
			}
			try {
				return switch (type.format()) {
					case NUMBER -> new NumberFilter(type, comparator, numberValue(type, raw, at));
					default -> textFilter(type, comparator, raw, at);
				};
			} catch (IllegalArgumentException e) {
				// constructors validate again; reaching this means a bug in the value checks above
				throw error(at, "invalid value: " + e.getMessage());
			}
		}

		Filter scriptFilter(FilterType type, Comparator comparator, String code, int at) throws FilterParseException {
			try {
				CompiledScript compiled = options.scripts().compile(code);
				if (type == FilterType.SCRIPT) {
					compiled.requireFunction("filter", 1, "filter(chunk)");
					return new ScriptFilter(comparator, compiled);
				}
				return new CustomFilter(comparator, compiled);
			} catch (ScriptCompileException e) {
				throw error(at, "invalid " + type.queryName() + " script: " + e.getMessage());
			}
		}

		long numberValue(FilterType type, String raw, int at) throws FilterParseException {
			String compact = raw.replace(" ", "");
			return switch (type) {
				case DATA_VERSION, ENTITY_AMOUNT, PROTO_ENTITY_AMOUNT, TILE_ENTITY_AMOUNT ->
					integer(compact, 0, Integer.MAX_VALUE, "a non-negative integer", raw, at);
				case X_POS, Y_POS, Z_POS ->
					integer(compact, Integer.MIN_VALUE, Integer.MAX_VALUE, "an integer", raw, at);
				case LIGHT_POPULATED -> integer(compact, 0, 1, "0 or 1", raw, at);
				case BORDER -> integer(compact, 0, 8, "a number from 0 to 8", raw, at);
				case INHABITED_TIME, LAST_UPDATE -> ticks(compact, raw, at);
				case TIMESTAMP -> timestamp(compact, raw, at);
				default -> throw new IllegalStateException("not a number filter: " + type);
			};
		}

		long integer(String compact, long min, long max, String expected, String raw, int at)
				throws FilterParseException {
			long value;
			try {
				value = Long.parseLong(compact);
			} catch (NumberFormatException e) {
				throw error(at, "invalid value \"" + raw + "\": expected " + expected);
			}
			if (value < min || value > max) {
				throw error(at, "invalid value \"" + raw + "\": expected " + expected);
			}
			return value;
		}

		long ticks(String compact, String raw, int at) throws FilterParseException {
			try {
				return Long.parseLong(compact);
			} catch (NumberFormatException e) {
				// not a plain number: a duration, converted from seconds to ticks
			}
			try {
				return FilterText.secondsToTicks(FilterText.parseDuration(raw));
			} catch (IllegalArgumentException e) {
				throw error(at, "invalid value \"" + raw + "\": expected a number of ticks or a duration such as "
						+ "\"5 minutes\" (" + e.getMessage() + ")");
			}
		}

		long timestamp(String compact, String raw, int at) throws FilterParseException {
			try {
				return Integer.parseInt(compact);
			} catch (NumberFormatException e) {
				// not epoch seconds: a date
			}
			try {
				return FilterText.parseTimestamp(raw, options.zone());
			} catch (IllegalArgumentException e) {
				throw error(at, "invalid value \"" + raw + "\": expected epoch seconds or yyyy-MM-dd[ HH[:mm][:ss]] ("
						+ e.getMessage() + ")");
			}
		}

		Filter textFilter(FilterType type, Comparator comparator, String raw, int at) throws FilterParseException {
			return switch (type) {
				case COMPRESSION -> {
					CompressionFilter.Kind kind = CompressionFilter.Kind.parse(raw.trim());
					if (kind == null) {
						throw error(at, "invalid value \"" + raw + "\": expected GZIP, ZLIB, UNCOMPRESSED, LZ4 or the "
								+ "same with _EXT");
					}
					yield new CompressionFilter(comparator, kind);
				}
				case STATUS -> new StatusFilter(comparator, statusValue(raw.trim(), at));
				case PALETTE, BIOME, ENTITIES, STRUCTURES -> new NameListFilter(type, comparator, names(type, raw, at));
				case CIRCLE -> new CircleFilter(comparator, circles(raw, at));
				case PLAYER_LOCATION, PLAYER_SPAWN -> {
					String dimension = FilterContext.normalizeDimension(raw.trim());
					if (dimension == null) {
						throw error(at, "invalid dimension id \"" + raw + "\" (paths are not accepted)");
					}
					yield new PlayerFilter(type, comparator, dimension);
				}
				case SELECTION -> {
					String name = raw.trim();
					if (!SelectionFilter.isValidName(name)) {
						throw error(at, "invalid selection name \"" + raw + "\": use 1 to 64 characters from "
								+ "A-Z a-z 0-9 _ . - (paths are not accepted)");
					}
					if (options.knownSelections() != null && !options.knownSelections().contains(name)) {
						throw error(at, "unknown selection \"" + name + "\"");
					}
					yield new SelectionFilter(comparator, name);
				}
				default -> throw new IllegalStateException("not a text filter: " + type);
			};
		}

		String statusValue(String value, int at) throws FilterParseException {
			if (isQuoted(value)) {
				return unquote(value);
			}
			String bare = value.startsWith("minecraft:") ? value.substring("minecraft:".length()) : value;
			if (!options.registries().isStatus(bare)) {
				throw error(at, "unknown status \"" + value + "\" (use 'name' for custom statuses)");
			}
			return bare;
		}

		// ---- name lists ----

		List<String> names(FilterType type, String raw, int at) throws FilterParseException {
			List<String> tokens = splitOn(raw, ',');
			if (tokens.size() > MAX_LIST_SIZE) {
				throw error(at, "too many names (maximum " + MAX_LIST_SIZE + ")");
			}
			List<String> result = new ArrayList<>(tokens.size());
			for (String rawToken : tokens) {
				String token = rawToken.trim();
				if (token.isEmpty()) {
					throw error(at, "invalid value \"" + raw + "\": empty name in list");
				}
				result.add(name(type, token, at));
			}
			return result;
		}

		String name(FilterType type, String token, int at) throws FilterParseException {
			boolean quoted = isQuoted(token);
			String inner = quoted ? unquote(token) : token;
			NameRegistries registries = options.registries();
			return switch (type) {
				case PALETTE -> {
					String id = namespaced(inner, "block", at);
					if (!quoted && !registries.isBlock(id)) {
						warnings.add(new FilterWarning(at, "unknown block \"" + id + "\""));
					}
					yield id;
				}
				case BIOME -> {
					if (!quoted && DIGITS.matcher(token).matches()) {
						Optional<String> biome = registries.biomeOfLegacyId(Integer.parseInt(token));
						if (biome.isEmpty()) {
							throw error(at, "unknown biome id " + token);
						}
						yield biome.get();
					}
					String id = namespaced(inner, "biome", at);
					if (!quoted && !registries.isBiome(id)) {
						throw error(at, "unknown biome \"" + id + "\" (use 'name' for custom biomes)");
					}
					yield id;
				}
				case ENTITIES -> {
					if (quoted && !isLowerCaseId(inner)) {
						// custom or pre-1.11 ids such as 'Zombie' are taken verbatim, like the original does
						if (!LEGACY_NAME.matcher(inner).matches()) {
							throw error(at, "invalid entity name \"" + inner + "\"");
						}
						yield inner;
					}
					String id = namespaced(inner, "entity", at);
					if (!quoted && !registries.isEntity(id)) {
						throw error(at, "unknown entity \"" + id + "\" (use 'name' for custom entities)");
					}
					yield id;
				}
				default -> {
					if (quoted) {
						if (!STRUCTURE_NAME.matcher(inner).matches()) {
							throw error(at, "invalid structure name \"" + inner + "\"");
						}
					} else if (!registries.isStructure(token)) {
						throw error(at, "unknown structure \"" + token + "\" (use 'name' for custom structures)");
					}
					yield NameListFilter.canonicalStructure(inner);
				}
			};
		}

		static boolean isLowerCaseId(String name) {
			return name.indexOf(':') < 0 ? BARE_ID.matcher(name).matches() : NAMESPACED_ID.matcher(name).matches();
		}

		String namespaced(String name, String what, int at) throws FilterParseException {
			if (name.indexOf(':') < 0) {
				if (!BARE_ID.matcher(name).matches()) {
					throw error(at, "invalid " + what + " name \"" + name + "\"");
				}
				return "minecraft:" + name;
			}
			if (!NAMESPACED_ID.matcher(name).matches()) {
				throw error(at, "invalid " + what + " name \"" + name + "\"");
			}
			return name;
		}

		static boolean isQuoted(String token) {
			return token.length() >= 3 && token.charAt(0) == '\'' && token.charAt(token.length() - 1) == '\'';
		}

		static String unquote(String token) {
			return token.substring(1, token.length() - 1);
		}

		static List<String> splitOn(String value, char separator) {
			List<String> parts = new ArrayList<>();
			int start = 0;
			for (int i = value.indexOf(separator); i >= 0; i = value.indexOf(separator, start)) {
				parts.add(value.substring(start, i));
				start = i + 1;
			}
			parts.add(value.substring(start));
			return parts;
		}

		// ---- circles ----

		List<Circle> circles(String raw, int at) throws FilterParseException {
			List<String> tokens = splitOn(raw, ',');
			if (tokens.size() > MAX_LIST_SIZE) {
				throw error(at, "too many circles (maximum " + MAX_LIST_SIZE + ")");
			}
			List<Circle> result = new ArrayList<>(tokens.size());
			for (String token : tokens) {
				List<String> parts = splitOn(token.trim(), ';');
				if (parts.size() != 3) {
					throw error(at, "invalid value \"" + raw + "\": expected x;z;r[,x;z;r...]");
				}
				try {
					int x = Integer.parseInt(parts.get(0).trim());
					int z = Integer.parseInt(parts.get(1).trim());
					int r = Integer.parseInt(parts.get(2).trim());
					if (r < 0) {
						throw error(at, "invalid value \"" + raw + "\": radius must not be negative");
					}
					result.add(new Circle(x, z, r));
				} catch (NumberFormatException e) {
					throw error(at, "invalid value \"" + raw + "\": expected integers in x;z;r");
				}
			}
			return result;
		}
	}
}
