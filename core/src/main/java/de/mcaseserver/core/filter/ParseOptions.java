package de.mcaseserver.core.filter;

import de.mcaseserver.core.script.ScriptEngine;
import java.time.ZoneId;
import java.util.Objects;
import java.util.Set;

/**
 * Settings of {@link FilterParser}.
 *
 * @param registries      known names that values are checked against
 * @param zone            time zone for {@code Timestamp} values written as dates
 * @param knownSelections names of the selections the caller can supply for {@code Selection} filters; {@code null}
 *                        to accept any valid name
 * @param scripts         engine that compiles the {@code Custom} and {@code Script} filters, or {@code null}; without
 *                        an engine, or with an engine whose policy does not enable scripts, these filter types are
 *                        refused with "scripts disabled"
 */
public record ParseOptions(NameRegistries registries, ZoneId zone, Set<String> knownSelections,
		ScriptEngine scripts) {

	public ParseOptions {
		Objects.requireNonNull(registries, "registries");
		Objects.requireNonNull(zone, "zone");
		knownSelections = knownSelections == null ? null : Set.copyOf(knownSelections);
	}

	/** Options without scripts. */
	public ParseOptions(NameRegistries registries, ZoneId zone, Set<String> knownSelections) {
		this(registries, zone, knownSelections, null);
	}

	/** Bundled name lists, the system time zone, any selection name, no scripts. */
	public static ParseOptions defaults() {
		return new ParseOptions(NameRegistries.bundled(), ZoneId.systemDefault(), null, null);
	}

	public ParseOptions withZone(ZoneId newZone) {
		return new ParseOptions(registries, newZone, knownSelections, scripts);
	}

	public ParseOptions withRegistries(NameRegistries newRegistries) {
		return new ParseOptions(newRegistries, zone, knownSelections, scripts);
	}

	public ParseOptions withKnownSelections(Set<String> names) {
		return new ParseOptions(registries, zone, names, scripts);
	}

	/** Allows the script filters if the engine is enabled; {@code null} refuses them. */
	public ParseOptions withScripts(ScriptEngine engine) {
		return new ParseOptions(registries, zone, knownSelections, engine);
	}

	/** True if the script filters can be created with these options. */
	public boolean scriptsEnabled() {
		return scripts != null && scripts.enabled();
	}
}
