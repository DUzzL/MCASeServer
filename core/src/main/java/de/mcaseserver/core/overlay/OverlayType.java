package de.mcaseserver.core.overlay;

import java.util.Locale;

/**
 * The overlay types of MCA Selector. The constant names are the ones the original writes to {@code overlays.json}
 * ({@code Enum.name()}), so files can be exchanged with the original.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.overlay.OverlayType), MIT License. {@link #SCRIPT} runs Groovy and
 * is only usable with an enabled {@link de.mcaseserver.core.script.ScriptEngine}; without one it is refused with the
 * message {@link #SCRIPTS_DISABLED}.
 */
public enum OverlayType {
	INHABITED_TIME("InhabitedTime"),
	TIMESTAMP("Timestamp"),
	LAST_UPDATE("LastUpdate"),
	ENTITY_AMOUNT("#Entities"),
	TILE_ENTITY_AMOUNT("#TileEntities"),
	DATA_VERSION("DataVersion"),
	AVERAGE_HEIGHT("AverageHeight"),
	BLOCK_AMOUNT("#Blocks"),
	PATH("Path"),
	SCRIPT("Script");

	/** Message used wherever a script overlay is refused. */
	public static final String SCRIPTS_DISABLED = "scripts disabled";

	private final String displayName;

	OverlayType(String displayName) {
		this.displayName = displayName;
	}

	/** The name shown to users and used in text (for example {@code #Entities}). */
	public String displayName() {
		return displayName;
	}

	/** False for {@link #SCRIPT}: it needs a script engine and is refused by the overloads that take none. */
	public boolean supported() {
		return this != SCRIPT;
	}

	/** True if the bounds of this type must not be negative (the original's amount overlays with a lower limit). */
	boolean nonNegativeBounds() {
		return this == ENTITY_AMOUNT || this == TILE_ENTITY_AMOUNT || this == DATA_VERSION || this == BLOCK_AMOUNT;
	}

	/** The type with the given display name (case sensitive, like the original), or {@code null}. */
	public static OverlayType byDisplayName(String name) {
		for (OverlayType type : values()) {
			if (type.displayName.equals(name)) {
				return type;
			}
		}
		return null;
	}

	/** The type for a constant name as written in {@code overlays.json}, or {@code null}. */
	public static OverlayType byConstantName(String name) {
		if (name == null) {
			return null;
		}
		for (OverlayType type : values()) {
			if (type.name().equals(name)) {
				return type;
			}
		}
		return null;
	}

	/** Lenient lookup for text input: display name or constant name, ignoring case. */
	public static OverlayType lookup(String name) {
		if (name == null) {
			return null;
		}
		for (OverlayType type : values()) {
			if (type.displayName.equalsIgnoreCase(name) || type.name().equalsIgnoreCase(name)
					|| type.name().toLowerCase(Locale.ROOT).replace("_", "").equals(name.toLowerCase(Locale.ROOT))) {
				return type;
			}
		}
		return null;
	}

	@Override
	public String toString() {
		return displayName;
	}
}
