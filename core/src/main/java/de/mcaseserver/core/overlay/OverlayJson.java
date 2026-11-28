package de.mcaseserver.core.overlay;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import de.mcaseserver.core.script.ScriptEngine;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Reads and writes the {@code overlays.json} format of MCA Selector: a JSON array with one object per overlay with the
 * members {@code type} (the constant name, for example {@code INHABITED_TIME}), {@code active}, {@code min},
 * {@code max}, {@code rawMin}, {@code rawMax}, {@code multiValues}, {@code rawMultiValues}, {@code minHue},
 * {@code maxHue} and, for {@code Path} overlays, {@code path}, {@code root} and {@code size}. Files written by the
 * original can be read and files written here can be read by the original.
 *
 * <p>Parsing is strict about syntax (no comments, no unquoted names, no trailing data), about member types (a
 * number is not accepted as a string and the other way round) and about limits. Like the original, an overlay with a
 * missing or inconsistent {@code min}/{@code max} is accepted ({@link Overlay#isValid()} is false), unknown members
 * are ignored, a missing {@code active} is false and a missing hue is 0. {@code Script} overlays are refused with "scripts
 * disabled" unless an enabled {@link ScriptEngine} is given. The original stores the path of a {@code .groovy} file for them;
 * files are never read here, so a {@code Script} overlay carries its code in the extra member {@code script} (ignored by
 * the original, which therefore cannot use such a file).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.config.adapter.OverlayAdapter, config.OverlayConfig), MIT License.
 */
public final class OverlayJson {
	/** Longest accepted document, in characters. */
	public static final int MAX_JSON_CHARS = 1 << 20;
	/** Most overlays in one document. */
	public static final int MAX_OVERLAYS = 256;

	private static final Gson WRITER = new GsonBuilder().setPrettyPrinting().create();
	private static final Gson READER = new Gson();

	private OverlayJson() {
	}

	/**
	 * Parses an {@code overlays.json} document. The text {@code null} (what the original writes for "no overlays") gives
	 * an empty list.
	 *
	 * @throws OverlayFormatException with a message naming the overlay (1-based) and the member that is wrong
	 */
	public static List<Overlay> parse(String json) {
		return parse(json, null);
	}

	/**
	 * Like {@link #parse(String)}; {@code Script} overlays are accepted if the engine is enabled, and their scripts are
	 * compiled (not run).
	 *
	 * @param scripts engine that compiles {@code Script} overlays, or {@code null} to refuse them
	 */
	public static List<Overlay> parse(String json, ScriptEngine scripts) {
		Objects.requireNonNull(json, "json");
		if (json.length() > MAX_JSON_CHARS) {
			throw new OverlayFormatException("overlays.json is longer than " + MAX_JSON_CHARS + " characters");
		}
		JsonElement root = readStrict(json);
		if (root.isJsonNull()) {
			return List.of();
		}
		if (!root.isJsonArray()) {
			throw new OverlayFormatException("overlays.json must be an array");
		}
		JsonArray array = root.getAsJsonArray();
		if (array.size() > MAX_OVERLAYS) {
			throw new OverlayFormatException("more than " + MAX_OVERLAYS + " overlays");
		}
		List<Overlay> result = new ArrayList<>(array.size());
		for (int i = 0; i < array.size(); i++) {
			try {
				result.add(overlay(array.get(i), scripts));
			} catch (OverlayFormatException e) {
				throw new OverlayFormatException("overlay " + (i + 1) + ": " + e.getMessage());
			}
		}
		return List.copyOf(result);
	}

	private static JsonElement readStrict(String json) {
		try (JsonReader reader = new JsonReader(new StringReader(json))) {
			reader.setStrictness(Strictness.STRICT);
			JsonElement element = READER.getAdapter(JsonElement.class).read(reader);
			if (element == null) {
				throw new OverlayFormatException("overlays.json is empty");
			}
			if (reader.peek() != JsonToken.END_DOCUMENT) {
				throw new OverlayFormatException("unexpected data after the end of overlays.json");
			}
			return element;
		} catch (IOException | JsonParseException | IllegalStateException | IllegalArgumentException e) {
			if (e instanceof OverlayFormatException f) {
				throw f;
			}
			throw new OverlayFormatException("invalid JSON: " + e.getMessage());
		}
	}

	private static Overlay overlay(JsonElement element, ScriptEngine scripts) {
		if (!element.isJsonObject()) {
			throw new OverlayFormatException("must be an object");
		}
		JsonObject obj = element.getAsJsonObject();
		String typeName = string(obj, "type");
		if (typeName == null) {
			throw new OverlayFormatException("missing \"type\"");
		}
		OverlayType type = OverlayType.byConstantName(typeName);
		if (type == null) {
			throw new OverlayFormatException("invalid overlay type \"" + abbreviate(typeName) + "\"");
		}
		if (type == OverlayType.SCRIPT && (scripts == null || !scripts.enabled())) {
			throw new OverlayFormatException("overlay type " + type.displayName() + ": " + OverlayType.SCRIPTS_DISABLED);
		}
		boolean active = bool(obj, "active", false);
		Integer min = integer(obj, "min");
		Integer max = integer(obj, "max");
		String rawMin = string(obj, "rawMin");
		String rawMax = string(obj, "rawMax");
		List<String> multiValues = stringArray(obj, "multiValues");
		String rawMultiValues = string(obj, "rawMultiValues");
		float minHue = hue(obj, "minHue");
		float maxHue = hue(obj, "maxHue");

		PathSpec path = null;
		if (type == OverlayType.PATH) {
			path = pathOf(obj, rawMultiValues);
		}
		String script = null;
		if (type == OverlayType.SCRIPT) {
			script = string(obj, "script");
			if (script == null) {
				throw new OverlayFormatException("missing \"script\" (the code itself; script files are not read)");
			}
			Overlay.validateScript(scripts, script);
		}
		List<String> data = multiValues;
		if (type == OverlayType.BLOCK_AMOUNT && multiValues == null) {
			data = rawMultiValues == null ? List.of() : Overlay.parseBlockNames(rawMultiValues);
		}
		return new Overlay(type, active, min, max, rawMin, rawMax, minHue, maxHue, data, rawMultiValues, path, script);
	}

	private static PathSpec pathOf(JsonObject obj, String rawMultiValues) {
		List<String> nodes = stringArray(obj, "path");
		String root = string(obj, "root");
		boolean size = bool(obj, "size", false);
		if (nodes != null && !nodes.isEmpty() && root != null) {
			return PathSpec.of(root, nodes, size);
		}
		if (rawMultiValues != null) {
			return PathSpec.parse(rawMultiValues);
		}
		throw new OverlayFormatException("Path overlay without \"path\" and \"root\"");
	}

	private static String abbreviate(String text) {
		return text.length() > 40 ? text.substring(0, 40) + "..." : text;
	}

	private static String string(JsonObject obj, String name) {
		JsonElement e = obj.get(name);
		if (e == null || e.isJsonNull()) {
			return null;
		}
		if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
			throw new OverlayFormatException("\"" + name + "\" must be a string");
		}
		return e.getAsString();
	}

	private static boolean bool(JsonObject obj, String name, boolean def) {
		JsonElement e = obj.get(name);
		if (e == null || e.isJsonNull()) {
			return def;
		}
		if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean()) {
			throw new OverlayFormatException("\"" + name + "\" must be true or false");
		}
		return e.getAsBoolean();
	}

	private static Integer integer(JsonObject obj, String name) {
		JsonElement e = obj.get(name);
		if (e == null || e.isJsonNull()) {
			return null;
		}
		if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
			throw new OverlayFormatException("\"" + name + "\" must be an integer");
		}
		try {
			return e.getAsBigDecimal().intValueExact();
		} catch (ArithmeticException ex) {
			throw new OverlayFormatException("\"" + name + "\" must be an integer in the range of 32 bits");
		}
	}

	private static float hue(JsonObject obj, String name) {
		JsonElement e = obj.get(name);
		if (e == null || e.isJsonNull()) {
			return 0f;
		}
		if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
			throw new OverlayFormatException("\"" + name + "\" must be a number");
		}
		BigDecimal value = e.getAsBigDecimal();
		float result = value.floatValue();
		if (!Float.isFinite(result)) {
			throw new OverlayFormatException("\"" + name + "\" is out of range");
		}
		return result;
	}

	private static List<String> stringArray(JsonObject obj, String name) {
		JsonElement e = obj.get(name);
		if (e == null || e.isJsonNull()) {
			return null;
		}
		if (!e.isJsonArray()) {
			throw new OverlayFormatException("\"" + name + "\" must be an array");
		}
		JsonArray array = e.getAsJsonArray();
		if (array.size() > Overlay.MAX_DATA_ENTRIES) {
			throw new OverlayFormatException("\"" + name + "\" has more than " + Overlay.MAX_DATA_ENTRIES + " entries");
		}
		List<String> result = new ArrayList<>(array.size());
		for (JsonElement item : array) {
			if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
				throw new OverlayFormatException("\"" + name + "\" must contain only strings");
			}
			result.add(item.getAsString());
		}
		return result;
	}

	/**
	 * Writes overlays in the format of the original: pretty printed, members in the order of the original, members
	 * without a value left out.
	 */
	public static String write(List<Overlay> overlays) {
		Objects.requireNonNull(overlays, "overlays");
		if (overlays.size() > MAX_OVERLAYS) {
			throw new OverlayFormatException("more than " + MAX_OVERLAYS + " overlays");
		}
		JsonArray array = new JsonArray();
		for (Overlay overlay : overlays) {
			array.add(toJson(overlay));
		}
		return WRITER.toJson(array);
	}

	private static JsonObject toJson(Overlay o) {
		JsonObject obj = new JsonObject();
		obj.addProperty("type", o.type().name());
		obj.addProperty("active", o.active());
		if (o.min() != null) {
			obj.addProperty("min", o.min());
		}
		if (o.max() != null) {
			obj.addProperty("max", o.max());
		}
		if (o.rawMin() != null) {
			obj.addProperty("rawMin", o.rawMin());
		}
		if (o.rawMax() != null) {
			obj.addProperty("rawMax", o.rawMax());
		}
		if (o.type() == OverlayType.BLOCK_AMOUNT || o.type() == OverlayType.PATH) {
			JsonArray values = new JsonArray();
			o.data().forEach(values::add);
			obj.add("multiValues", values);
		}
		if (o.rawData() != null) {
			obj.addProperty("rawMultiValues", o.rawData());
		}
		if (o.script() != null) {
			obj.addProperty("script", o.script());
		}
		obj.add("minHue", new JsonPrimitive(o.minHue()));
		obj.add("maxHue", new JsonPrimitive(o.maxHue()));
		if (o.path() != null) {
			JsonArray nodes = new JsonArray();
			o.path().nodes().forEach(node -> nodes.add(node.text()));
			obj.add("path", nodes);
			obj.addProperty("root", o.path().root());
			obj.addProperty("size", o.path().size());
		}
		return obj;
	}
}
