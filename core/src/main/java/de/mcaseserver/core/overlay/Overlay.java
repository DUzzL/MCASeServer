package de.mcaseserver.core.overlay;

import de.mcaseserver.core.script.CompiledScript;
import de.mcaseserver.core.script.ScriptCompileException;
import de.mcaseserver.core.script.ScriptEngine;
import de.mcaseserver.core.script.ScriptPolicy;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One overlay definition: what is computed per chunk and how the value is coloured. Matches the model of MCA Selector
 * and its {@code overlays.json}.
 *
 * <p>The meaning of {@code data}:
 * <ul>
 *   <li>{@link OverlayType#BLOCK_AMOUNT}: the block ids to count, for example {@code minecraft:stone};</li>
 *   <li>{@link OverlayType#PATH}: the elements of the path (see {@link PathSpec#elements()}), derived from
 *       {@code path};</li>
 *   <li>{@link OverlayType#SCRIPT}: empty; the Groovy code is {@code script}, a script that defines {@code get(chunk)} and
 *       returns the number to show (any number; {@code null} is 0). Needs an enabled {@link ScriptEngine} to be
 *       created from text ({@link #parse(OverlayType, boolean, String, String, float, float, String, ZoneId, ScriptEngine)})
 *       and to be evaluated;</li>
 *   <li>all other types: empty.</li>
 * </ul>
 *
 * <p>Like in the original, a definition may be incomplete ({@code min} or {@code max} missing, {@code min >= max});
 * {@link #isValid()} tells whether it can be used for colouring.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.overlay.Overlay, OverlayParser), MIT License. Differences: the
 * model is immutable; limits apply to texts and lists; block names are checked for syntax, not silently dropped when
 * unknown.
 *
 * @param type    the type; {@link OverlayType#SCRIPT} only with a script
 * @param active  whether the overlay is switched on
 * @param min     value at and below which the colour for {@code minHue} is used, or {@code null}
 * @param max     value at and above which the colour for {@code maxHue} is used, or {@code null}
 * @param rawMin  the text the lower bound was entered as (for display), or {@code null}
 * @param rawMax  the text the upper bound was entered as (for display), or {@code null}
 * @param minHue  hue (0 to 1, wraps) for low values; blue by default
 * @param maxHue  hue for high values; red by default
 * @param data    additional values, see above
 * @param rawData the text {@code data} was entered as, or {@code null}
 * @param path    the path of a {@code Path} overlay, {@code null} for other types
 * @param script  the Groovy code of a {@code Script} overlay, {@code null} for other types; a record with type
 *                {@code Script} and no script is refused with "scripts disabled"
 */
public record Overlay(OverlayType type, boolean active, Integer min, Integer max, String rawMin, String rawMax,
		float minHue, float maxHue, List<String> data, String rawData, PathSpec path, String script) {
	/** Default hue of the lowest value: blue. */
	public static final float DEFAULT_MIN_HUE = 0.6666667f;
	/** Default hue of the highest value: red. */
	public static final float DEFAULT_MAX_HUE = 0f;

	/** Most entries of {@link #data()}. */
	public static final int MAX_DATA_ENTRIES = 256;
	/** Longest entry of {@link #data()}. */
	public static final int MAX_DATA_ENTRY_LENGTH = 256;
	/** Longest {@link #rawData()}. */
	public static final int MAX_RAW_DATA_LENGTH = 4096;

	private static final Pattern BLOCK_NAME = Pattern.compile("[a-z0-9_.-]+(?::[a-z0-9_./-]+)?");

	/** An overlay without a script (the form before script overlays existed). */
	public Overlay(OverlayType type, boolean active, Integer min, Integer max, String rawMin, String rawMax,
			float minHue, float maxHue, List<String> data, String rawData, PathSpec path) {
		this(type, active, min, max, rawMin, rawMax, minHue, maxHue, data, rawData, path, null);
	}

	public Overlay {
		Objects.requireNonNull(type, "type");
		if (type == OverlayType.SCRIPT && script == null) {
			throw new OverlayFormatException("overlay type " + type.displayName() + ": " + OverlayType.SCRIPTS_DISABLED);
		}
		if (!Float.isFinite(minHue) || !Float.isFinite(maxHue)) {
			throw new OverlayFormatException("hue must be a finite number");
		}
		checkLength("rawMin", rawMin, OverlayBounds.MAX_TEXT_LENGTH);
		checkLength("rawMax", rawMax, OverlayBounds.MAX_TEXT_LENGTH);
		checkLength("rawData", rawData, MAX_RAW_DATA_LENGTH);
		if (type == OverlayType.PATH) {
			if (path == null) {
				throw new OverlayFormatException("Path overlay without a path");
			}
			data = path.elements();
			rawData = rawData != null ? rawData : path.format();
		} else {
			if (path != null) {
				throw new OverlayFormatException("only Path overlays have a path");
			}
			if (type == OverlayType.BLOCK_AMOUNT) {
				data = checkedNames(data);
			} else {
				data = List.of();
				rawData = null;
			}
		}
		if (type == OverlayType.SCRIPT) {
			if (script.isBlank() || script.length() > ScriptPolicy.MAX_SCRIPT_BYTES) {
				throw new OverlayFormatException("script is empty or larger than " + ScriptPolicy.MAX_SCRIPT_BYTES
						+ " bytes");
			}
		} else if (script != null) {
			throw new OverlayFormatException("only Script overlays have a script");
		}
	}

	private static void checkLength(String field, String value, int max) {
		if (value != null && value.length() > max) {
			throw new OverlayFormatException(field + " is longer than " + max + " characters");
		}
	}

	private static List<String> checkedNames(List<String> names) {
		if (names == null) {
			return List.of();
		}
		if (names.size() > MAX_DATA_ENTRIES) {
			throw new OverlayFormatException("more than " + MAX_DATA_ENTRIES + " block names");
		}
		for (String name : names) {
			if (name == null || name.isEmpty() || name.length() > MAX_DATA_ENTRY_LENGTH) {
				throw new OverlayFormatException("block name is empty or longer than " + MAX_DATA_ENTRY_LENGTH);
			}
			for (int i = 0; i < name.length(); i++) {
				if (Character.isISOControl(name.charAt(i))) {
					throw new OverlayFormatException("block name contains a control character");
				}
			}
		}
		return List.copyOf(names);
	}

	/**
	 * Builds an overlay from the texts a user entered, like the original {@code OverlayParser}.
	 *
	 * @param min  text of the lower bound, see {@link OverlayBounds}
	 * @param max  text of the upper bound
	 * @param data block names (comma separated, optionally {@code 'quoted'}) for {@code #Blocks}, the path for
	 *             {@code Path}, ignored otherwise
	 * @param zone zone in which dates of a {@code Timestamp} are read
	 * @throws OverlayFormatException if the type is unsupported (a {@code Script} overlay is refused with "scripts
	 *                                 disabled"), a text is invalid or {@code min >= max}
	 */
	public static Overlay parse(OverlayType type, boolean active, String min, String max, float minHue, float maxHue,
			String data, ZoneId zone) {
		return parse(type, active, min, max, minHue, maxHue, data, zone, null);
	}

	/**
	 * Like {@link #parse(OverlayType, boolean, String, String, float, float, String, ZoneId)}, and for a {@code Script}
	 * overlay compiles the script in {@code data} (it is not run).
	 *
	 * @param scripts engine that compiles {@code Script} overlays, or {@code null}; without an engine, or with an engine
	 *                whose policy does not enable scripts, {@code Script} overlays are refused with "scripts disabled"
	 * @throws OverlayFormatException as above, and if the script does not compile or does not define {@code get(chunk)}
	 */
	public static Overlay parse(OverlayType type, boolean active, String min, String max, float minHue, float maxHue,
			String data, ZoneId zone, ScriptEngine scripts) {
		Objects.requireNonNull(type, "type");
		if (type == OverlayType.SCRIPT) {
			if (scripts == null || !scripts.enabled()) {
				throw new OverlayFormatException("overlay type " + type.displayName() + ": "
						+ OverlayType.SCRIPTS_DISABLED);
			}
			if (data == null) {
				throw new OverlayFormatException("missing script");
			}
			validateScript(scripts, data);
		}
		if (min == null) {
			throw new OverlayFormatException("missing mandatory minimum value for \"" + type.displayName() + "\" overlay");
		}
		if (max == null) {
			throw new OverlayFormatException("missing mandatory maximum value for \"" + type.displayName() + "\" overlay");
		}
		int lower;
		int upper;
		try {
			lower = OverlayBounds.parse(type, min, zone);
		} catch (OverlayFormatException e) {
			throw new OverlayFormatException("minimum: " + e.getMessage());
		}
		try {
			upper = OverlayBounds.parse(type, max, zone);
		} catch (OverlayFormatException e) {
			throw new OverlayFormatException("maximum: " + e.getMessage());
		}
		if (lower >= upper) {
			throw new OverlayFormatException("minimum must be smaller than maximum");
		}
		String script = type == OverlayType.SCRIPT ? data : null;
		List<String> names = List.of();
		PathSpec spec = null;
		if (type == OverlayType.BLOCK_AMOUNT) {
			names = parseBlockNames(data);
		} else if (type == OverlayType.PATH) {
			spec = PathSpec.parse(data);
		}
		return new Overlay(type, active, lower, upper, min, max, minHue, maxHue, names, data, spec, script);
	}

	/**
	 * Compiles the script of a {@code Script} overlay to check it.
	 *
	 * @throws OverlayFormatException if it does not compile or does not define {@code get(chunk)}
	 */
	static CompiledScript validateScript(ScriptEngine scripts, String text) {
		try {
			CompiledScript compiled = scripts.compile(text);
			compiled.requireFunction("get", 1, "get(chunk)");
			return compiled;
		} catch (ScriptCompileException e) {
			throw new OverlayFormatException("invalid script: " + e.getMessage());
		}
	}

	/**
	 * Parses a comma separated list of block ids. A name without namespace gets {@code minecraft:}; a name in single
	 * quotes is taken as it is (for ids of mods or data packs).
	 *
	 * @throws OverlayFormatException if there is no name, too many, or a name has an invalid form
	 */
	public static List<String> parseBlockNames(String raw) {
		if (raw == null || raw.length() > MAX_RAW_DATA_LENGTH) {
			throw new OverlayFormatException("missing block names or longer than " + MAX_RAW_DATA_LENGTH + " characters");
		}
		List<String> names = new ArrayList<>();
		for (String part : raw.split(",", -1)) {
			String token = part.trim();
			if (token.isEmpty()) {
				if (raw.isBlank()) {
					break;
				}
				throw new OverlayFormatException("empty block name in list");
			}
			if (token.length() >= 2 && token.charAt(0) == '\'' && token.charAt(token.length() - 1) == '\'') {
				names.add(token.substring(1, token.length() - 1));
			} else if (BLOCK_NAME.matcher(token).matches()) {
				names.add(token.indexOf(':') < 0 ? "minecraft:" + token : token);
			} else {
				throw new OverlayFormatException("invalid block name \"" + token + "\"");
			}
			if (names.size() > MAX_DATA_ENTRIES) {
				throw new OverlayFormatException("more than " + MAX_DATA_ENTRIES + " block names");
			}
		}
		if (names.isEmpty()) {
			throw new OverlayFormatException("no block names");
		}
		return checkedNames(names);
	}

	/** True if both bounds are set and {@code min < max}, and the type has the data it needs. */
	public boolean isValid() {
		return min != null && max != null && min < max && (type != OverlayType.BLOCK_AMOUNT || !data.isEmpty());
	}

	/** A copy with another {@code active} flag. */
	public Overlay withActive(boolean newActive) {
		return new Overlay(type, newActive, min, max, rawMin, rawMax, minHue, maxHue, data, rawData, path, script);
	}
}
