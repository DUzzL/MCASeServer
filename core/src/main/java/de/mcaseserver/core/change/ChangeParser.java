package de.mcaseserver.core.change;

import de.mcaseserver.core.chunk.BlockReplacement;
import de.mcaseserver.core.chunk.ChunkFormat;
import de.mcaseserver.core.chunk.SectionRange;
import de.mcaseserver.core.filter.NameRegistries;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.Snbt;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.script.CompiledScript;
import de.mcaseserver.core.script.ScriptCompileException;
import de.mcaseserver.core.script.ScriptEngine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Parser of change texts: {@code Name = Value[, Name = Value ...]}.
 *
 * <p>A value is either a double-quoted string (escapes {@code \"} and {@code \\}) or a run of the characters
 * {@code A-Z a-z 0-9 + - _ : . /}. The original accepts only {@code A-Z a-z 0-9 + -} without quotes; everything it
 * accepts is accepted here, and {@link Changes#toString()} writes only text the original accepts as well. Names are
 * checked against the given {@link NameRegistries}; a name in single quotes ({@code 'mod:thing'}) is taken verbatim
 * (custom content of mods or data packs). The fields {@code Custom} and {@code Script} of the original run code and
 * are refused with the error "scripts disabled" unless an enabled {@link ScriptEngine} is given; then their code is
 * compiled (never run) and compile errors are reported with line and column of the script.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.changer.ChangeParser and the {@code parseNewValue} methods of the
 * fields), MIT License.
 */
public final class ChangeParser {
	/** Longest accepted change text. */
	public static final int MAX_LENGTH = 64 * 1024;
	/** Longest accepted change text if scripts are enabled (the text then contains script code). */
	public static final int MAX_LENGTH_WITH_SCRIPTS = 256 * 1024;
	/** Most fields accepted in one text. */
	public static final int MAX_FIELDS = 64;

	private static final Pattern DIGITS = Pattern.compile("^[0-9]+$");
	private static final Pattern CUSTOM_ID = Pattern.compile("^[a-z0-9_.-]+:[a-z0-9_./-]+$");
	private static final Pattern CUSTOM_STATUS = Pattern.compile("^[A-Za-z0-9_.:/-]{1,64}$");
	private static final Pattern CUSTOM_STRUCTURE = Pattern.compile("^[A-Za-z0-9_.:/-]{1,128}$");
	private static final int MAX_STRUCTURES = 64;
	private static final int MAX_REPLACEMENTS = 64;

	private final String text;
	private final NameRegistries registries;
	private final ScriptEngine scripts;
	private int pos;

	private ChangeParser(String text, NameRegistries registries, ScriptEngine scripts) {
		this.text = text;
		this.registries = registries;
		this.scripts = scripts;
	}

	/**
	 * Parses a change text. An empty text gives an empty {@link Changes}.
	 *
	 * @throws ChangeParseException with the position of the problem
	 */
	public static Changes parse(String text, NameRegistries registries) throws ChangeParseException {
		return parse(text, registries, null);
	}

	/**
	 * Parses a change text, allowing the script fields {@code Custom} and {@code Script} if the engine is enabled.
	 *
	 * @param scripts engine that compiles the script fields, or {@code null}; without an engine, or with an engine
	 *                whose policy does not enable scripts, these fields are refused with "scripts disabled"
	 * @throws ChangeParseException with the position of the problem
	 */
	public static Changes parse(String text, NameRegistries registries, ScriptEngine scripts)
			throws ChangeParseException {
		boolean scriptsEnabled = scripts != null && scripts.enabled();
		int maxLength = scriptsEnabled ? MAX_LENGTH_WITH_SCRIPTS : MAX_LENGTH;
		if (text.length() > maxLength) {
			throw new ChangeParseException(maxLength, "text is longer than " + maxLength + " characters");
		}
		return new ChangeParser(text, registries, scriptsEnabled ? scripts : null).parseFields();
	}

	private Changes parseFields() throws ChangeParseException {
		List<Field> fields = new ArrayList<>();
		while (true) {
			skipWhitespace();
			if (pos >= text.length()) {
				break;
			}
			if (fields.size() >= MAX_FIELDS) {
				throw new ChangeParseException(pos, "more than " + MAX_FIELDS + " fields");
			}
			int keyStart = pos;
			String key = simple();
			if (key.isEmpty()) {
				throw new ChangeParseException(keyStart, "expected a field name");
			}
			if (scripts == null && FieldType.isScriptField(key)) {
				throw new ChangeParseException(keyStart, "scripts disabled");
			}
			FieldType type = FieldType.byName(key);
			if (type == null) {
				throw new ChangeParseException(keyStart, "invalid field \"" + key + "\"");
			}
			skipWhitespace();
			expect('=');
			skipWhitespace();
			int valueStart = pos;
			String value;
			int valueAt;
			if (pos < text.length() && text.charAt(pos) == '"') {
				value = quoted();
				valueAt = valueStart + 1;
			} else {
				value = simple();
				valueAt = valueStart;
				if (value.isEmpty()) {
					throw new ChangeParseException(valueStart, "missing value for " + key);
				}
			}
			fields.add(parseValue(type, value, valueAt));
			skipWhitespace();
			if (pos < text.length()) {
				expect(',');
			}
		}
		return new Changes(fields);
	}

	private void skipWhitespace() {
		while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
			pos++;
		}
	}

	private String simple() {
		int start = pos;
		while (pos < text.length() && ChangeText.isLenientChar(text.charAt(pos))) {
			pos++;
		}
		return text.substring(start, pos);
	}

	private void expect(char c) throws ChangeParseException {
		if (pos >= text.length() || text.charAt(pos) != c) {
			throw new ChangeParseException(pos, "expected '" + c + "' but got "
					+ (pos >= text.length() ? "end of text" : "'" + text.charAt(pos) + "'"));
		}
		pos++;
	}

	private String quoted() throws ChangeParseException {
		pos++; // opening quote
		StringBuilder sb = new StringBuilder();
		while (pos < text.length()) {
			char c = text.charAt(pos++);
			if (c == '\\') {
				if (pos >= text.length()) {
					break;
				}
				char escaped = text.charAt(pos++);
				if (escaped != '\\' && escaped != '"') {
					throw new ChangeParseException(pos - 1, "invalid escape of '" + escaped + "'");
				}
				sb.append(escaped);
			} else if (c == '"') {
				return sb.toString();
			} else {
				sb.append(c);
			}
		}
		throw new ChangeParseException(text.length(), "missing end quote");
	}

	// ---- values ----

	private Field parseValue(FieldType type, String value, int at) throws ChangeParseException {
		return switch (type) {
			case DATA_VERSION -> dataVersion(value, at);
			case INHABITED_TIME -> new Field.InhabitedTime(longValue(value, at));
			case TIMESTAMP -> new Field.Timestamp(intValue(value, at));
			case COMPRESSION -> compression(value, at);
			case LAST_UPDATE -> new Field.LastUpdate(longValue(value, at));
			case STATUS -> status(value, at);
			case BIOME -> biome(value, at);
			case REPLACE_BLOCKS -> replaceBlocks(value, at);
			case DELETE_ENTITIES -> flag(value, at, new Field.DeleteEntities());
			case DELETE_SECTIONS -> deleteSections(value, at);
			case FIX_STATUS -> flag(value, at, new Field.FixStatus());
			case FIX_HEIGHTMAPS -> flag(value, at, new Field.FixHeightmaps());
			case DELETE_STRUCTURE_REFERENCE -> deleteStructures(value, at);
			case PREVENT_RETROGEN -> flag(value, at, new Field.PreventRetrogen());
			case FORCE_BLEND -> flag(value, at, new Field.ForceBlend());
			case REMOVE_LIGHTING_INFO -> flag(value, at, new Field.RemoveLightingInfo());
			case LIGHT_POPULATED -> lightPopulated(value, at);
			case FIX_STRUCTURE_REFERENCES -> flag(value, at, new Field.FixStructureReferences());
			case CUSTOM, SCRIPT -> scriptField(type, value, at);
		};
	}

	private Field scriptField(FieldType type, String code, int at) throws ChangeParseException {
		try {
			CompiledScript compiled = scripts.compile(code);
			if (type == FieldType.SCRIPT) {
				compiled.requireFunction("apply", 1, "apply(chunk)");
				return new Field.Script(compiled);
			}
			return new Field.Custom(compiled);
		} catch (ScriptCompileException e) {
			throw new ChangeParseException(at, "invalid " + type.fieldName() + " script: " + e.getMessage());
		}
	}

	/** Boolean fields accept only {@code 1} and {@code true}, like the original. */
	private static <T extends Field> T flag(String value, int at, T field) throws ChangeParseException {
		if ("1".equals(value) || "true".equals(value)) {
			return field;
		}
		throw new ChangeParseException(at, "invalid value \"" + value + "\": expected true");
	}

	private static Field dataVersion(String value, int at) throws ChangeParseException {
		if (!DIGITS.matcher(value).matches()) {
			throw new ChangeParseException(at, "invalid value \"" + value + "\": expected a number");
		}
		try {
			int version = Integer.parseInt(value);
			if (!ChunkFormat.isWritable(version)) {
				throw new ChangeParseException(at, "DataVersion must be between " + ChunkFormat.MIN_WRITE_VERSION
						+ " and " + ChunkFormat.MAX_WRITE_VERSION);
			}
			return new Field.DataVersion(version);
		} catch (NumberFormatException e) {
			throw new ChangeParseException(at, "invalid value \"" + value + "\": number too large");
		}
	}

	private static long longValue(String value, int at) throws ChangeParseException {
		try {
			return Long.parseLong(value);
		} catch (NumberFormatException e) {
			throw new ChangeParseException(at, "invalid value \"" + value + "\": expected a whole number");
		}
	}

	private static int intValue(String value, int at) throws ChangeParseException {
		try {
			return Integer.parseInt(value);
		} catch (NumberFormatException e) {
			throw new ChangeParseException(at, "invalid value \"" + value + "\": expected a whole number");
		}
	}

	private static Field compression(String value, int at) throws ChangeParseException {
		String low = value.toLowerCase(Locale.ROOT);
		CompressionType type = switch (low) {
			case "gzip", "1" -> CompressionType.GZIP;
			case "zlib", "deflate", "2" -> CompressionType.ZLIB;
			case "none", "uncompressed", "3" -> CompressionType.NONE;
			case "lz4", "4" -> CompressionType.LZ4;
			default -> null;
		};
		if (type == null) {
			throw new ChangeParseException(at, "invalid compression \"" + value + "\": use gzip, zlib, none or lz4");
		}
		return new Field.Compression(type);
	}

	private static Field lightPopulated(String value, int at) throws ChangeParseException {
		if ("1".equals(value)) {
			return new Field.LightPopulated((byte) 1);
		}
		if ("0".equals(value)) {
			return new Field.LightPopulated((byte) 0);
		}
		throw new ChangeParseException(at, "invalid value \"" + value + "\": expected 0 or 1");
	}

	private Field status(String value, int at) throws ChangeParseException {
		if (isQuoted(value)) {
			String custom = value.substring(1, value.length() - 1);
			if (!CUSTOM_STATUS.matcher(custom).matches()) {
				throw new ChangeParseException(at, "invalid status \"" + custom + "\"");
			}
			return new Field.Status(custom, true);
		}
		String bare = value.startsWith("minecraft:") ? value.substring("minecraft:".length()) : value;
		if (!registries.isStatus(bare)) {
			throw new ChangeParseException(at, "unknown status \"" + value + "\" (use 'name' for custom statuses)");
		}
		return new Field.Status(bare, false);
	}

	private Field biome(String value, int at) throws ChangeParseException {
		String low = value.toLowerCase(Locale.ROOT);
		if (isQuoted(low)) {
			String custom = low.substring(1, low.length() - 1);
			if (!CUSTOM_ID.matcher(custom).matches()) {
				throw new ChangeParseException(at, "invalid biome \"" + custom + "\": expected namespace:name");
			}
			return new Field.Biome(custom, true);
		}
		if (DIGITS.matcher(low).matches()) {
			Optional<String> name;
			try {
				name = registries.biomeOfLegacyId(Integer.parseInt(low));
			} catch (NumberFormatException e) {
				name = Optional.empty();
			}
			if (name.isEmpty()) {
				throw new ChangeParseException(at, "unknown biome id " + value);
			}
			return new Field.Biome(name.get(), false);
		}
		String id = low.startsWith("minecraft:") ? low : "minecraft:" + low;
		if (!registries.isBiome(id)) {
			throw new ChangeParseException(at, "unknown biome \"" + id + "\" (use 'name' for custom biomes)");
		}
		return new Field.Biome(id, false);
	}

	private static Field deleteSections(String value, int at) throws ChangeParseException {
		try {
			return new Field.DeleteSections(SectionRange.parseList(value));
		} catch (IllegalArgumentException e) {
			throw new ChangeParseException(at, "invalid section ranges \"" + value + "\": " + e.getMessage());
		}
	}

	private Field deleteStructures(String value, int at) throws ChangeParseException {
		List<String> names = new ArrayList<>();
		int start = 0;
		while (true) {
			int comma = value.indexOf(',', start);
			String token = (comma < 0 ? value.substring(start) : value.substring(start, comma)).trim();
			if (names.size() >= MAX_STRUCTURES) {
				throw new ChangeParseException(at, "more than " + MAX_STRUCTURES + " structures");
			}
			if (isQuoted(token)) {
				String custom = token.substring(1, token.length() - 1);
				if (!CUSTOM_STRUCTURE.matcher(custom).matches()) {
					throw new ChangeParseException(at, "invalid structure name \"" + custom + "\"");
				}
				names.add(token);
			} else if (registries.isStructure(token)) {
				names.add(token);
			} else {
				throw new ChangeParseException(at, "unknown structure \"" + token + "\" (use 'name' for custom structures)");
			}
			if (comma < 0) {
				break;
			}
			start = comma + 1;
		}
		return new Field.DeleteStructureReference(names);
	}

	private static boolean isQuoted(String token) {
		return token.length() > 2 && token.charAt(0) == '\'' && token.charAt(token.length() - 1) == '\'';
	}

	// ---- ReplaceBlocks ----

	/**
	 * Format: {@code from=to[,from=to...]}. {@code from}: {@code minecraft:name}, {@code name} or
	 * {@code 'custom:name'}. {@code to}: the same, or a block state in SNBT ({@code {Name:"minecraft:stone"}}), each
	 * optionally followed by {@code ;} and block entity data in SNBT.
	 */
	private Field replaceBlocks(String value, int at) throws ChangeParseException {
		Map<String, BlockReplacement> result = new LinkedHashMap<>();
		int pos = 0;
		int length = value.length();
		while (true) {
			pos = skip(value, pos);
			if (pos >= length) {
				throw new ChangeParseException(at + pos, "expected a block name");
			}
			int eq = value.indexOf('=', pos);
			if (eq < 0) {
				throw new ChangeParseException(at + pos, "expected '=' after the block to replace");
			}
			String from = fromBlock(value.substring(pos, eq).trim(), at + pos);
			if (result.size() >= MAX_REPLACEMENTS) {
				throw new ChangeParseException(at + pos, "more than " + MAX_REPLACEMENTS + " replacements");
			}
			pos = skip(value, eq + 1);
			if (pos >= length) {
				throw new ChangeParseException(at + pos, "expected the replacement block");
			}

			String toName = null;
			CompoundTag toState = null;
			char first = value.charAt(pos);
			if (first == '{') {
				Snbt.Parsed parsed = snbt(value, pos, at);
				if (!(parsed.tag() instanceof CompoundTag state)) {
					throw new ChangeParseException(at + pos, "block state must be a compound");
				}
				toState = state;
				pos = parsed.end();
			} else if (first == '\'') {
				int close = value.indexOf('\'', pos + 1);
				if (close < 0 || close == pos + 1) {
					throw new ChangeParseException(at + pos, "invalid quoted block name");
				}
				toName = customBlock(value.substring(pos + 1, close), at + pos);
				pos = close + 1;
			} else {
				int end = pos;
				while (end < length && value.charAt(end) != ',' && value.charAt(end) != ';') {
					end++;
				}
				String name = value.substring(pos, end).trim();
				toName = name.startsWith("minecraft:") ? name : "minecraft:" + name;
				if (!registries.isBlock(toName)) {
					throw new ChangeParseException(at + pos, "unknown block \"" + toName
							+ "\" (use 'name' for custom blocks)");
				}
				pos = end;
			}

			pos = skip(value, pos);
			CompoundTag tile = null;
			if (pos < length && value.charAt(pos) == ';') {
				pos = skip(value, pos + 1);
				if (pos >= length) {
					throw new ChangeParseException(at + pos, "expected block entity data after ';'");
				}
				Snbt.Parsed parsed = snbt(value, pos, at);
				if (!(parsed.tag() instanceof CompoundTag compound)) {
					throw new ChangeParseException(at + pos, "block entity data must be a compound");
				}
				tile = compound;
				pos = skip(value, parsed.end());
			}

			BlockReplacement replacement;
			try {
				replacement = toName != null ? BlockReplacement.ofName(toName, tile)
						: BlockReplacement.ofState(toState, tile);
			} catch (IllegalArgumentException e) {
				throw new ChangeParseException(at + pos, "invalid replacement: " + e.getMessage());
			}
			if (result.put(from, replacement) != null) {
				throw new ChangeParseException(at, "block \"" + from + "\" is replaced twice");
			}

			if (pos >= length) {
				break;
			}
			if (value.charAt(pos) != ',') {
				throw new ChangeParseException(at + pos, "expected ',' but got '" + value.charAt(pos) + "'");
			}
			pos++;
		}
		return new Field.ReplaceBlocks(result);
	}

	private static int skip(String value, int from) {
		int pos = from;
		while (pos < value.length() && Character.isWhitespace(value.charAt(pos))) {
			pos++;
		}
		return pos;
	}

	private Snbt.Parsed snbt(String value, int start, int at) throws ChangeParseException {
		try {
			return Snbt.parsePrefix(value, start, Snbt.Limits.DEFAULT);
		} catch (Snbt.SnbtException e) {
			throw new ChangeParseException(at + e.position(), "invalid SNBT: " + e.detail());
		}
	}

	private String fromBlock(String token, int at) throws ChangeParseException {
		if (isQuoted(token)) {
			return customBlock(token.substring(1, token.length() - 1), at);
		}
		String id = token.startsWith("minecraft:") ? token : "minecraft:" + token;
		if (!registries.isBlock(id)) {
			throw new ChangeParseException(at, "unknown block \"" + id + "\" (use 'name' for custom blocks)");
		}
		return id;
	}

	private static String customBlock(String name, int at) throws ChangeParseException {
		if (!CUSTOM_ID.matcher(name).matches()) {
			throw new ChangeParseException(at, "invalid block name \"" + name + "\": expected namespace:name");
		}
		return name;
	}
}
