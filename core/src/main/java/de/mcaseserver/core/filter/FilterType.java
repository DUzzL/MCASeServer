package de.mcaseserver.core.filter;

import java.util.EnumSet;
import java.util.Set;

/**
 * Filter types with the names used in filter queries.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.FilterType), MIT License. {@link #CUSTOM} and
 * {@link #SCRIPT} (Groovy) are recognised always, but filters of these types are only created if scripts are enabled;
 * otherwise the parser reports that scripts are disabled.
 */
public enum FilterType {
	GROUP("Group", Format.GROUP),
	NOT_GROUP("Not Group", Format.GROUP),
	DATA_VERSION("DataVersion", Format.NUMBER),
	INHABITED_TIME("InhabitedTime", Format.NUMBER),
	X_POS("xPos", Format.NUMBER),
	Y_POS("yPos", Format.NUMBER),
	Z_POS("zPos", Format.NUMBER),
	TIMESTAMP("Timestamp", Format.NUMBER),
	COMPRESSION("Compression", Format.TEXT),
	LAST_UPDATE("LastUpdate", Format.NUMBER),
	PALETTE("Palette", Format.TEXT),
	BIOME("Biome", Format.TEXT),
	STATUS("Status", Format.TEXT),
	PLAYER_LOCATION("PlayerLocation", Format.REFERENCE),
	PLAYER_SPAWN("PlayerSpawn", Format.REFERENCE),
	SELECTION("Selection", Format.REFERENCE),
	LIGHT_POPULATED("LightPopulated", Format.NUMBER),
	ENTITIES("Entities", Format.TEXT),
	STRUCTURES("Structures", Format.TEXT),
	ENTITY_AMOUNT("#Entities", Format.NUMBER),
	PROTO_ENTITY_AMOUNT("#ProtoEntities", Format.NUMBER),
	TILE_ENTITY_AMOUNT("#TileEntities", Format.NUMBER),
	CIRCLE("Circle", Format.TEXT),
	BORDER("Border", Format.NUMBER),
	CUSTOM("Custom", Format.SCRIPT),
	SCRIPT("Script", Format.SCRIPT);

	/** How the value of a filter looks like. */
	public enum Format {
		GROUP,
		/** A number (or a duration / timestamp for tick and time fields). */
		NUMBER,
		/** Text, a name list or a coordinate list. */
		TEXT,
		/** A name that refers to data supplied by the caller (dimension, selection). */
		REFERENCE,
		/** Groovy code; only available if scripts are enabled. */
		SCRIPT
	}

	private final String queryName;
	private final Format format;

	FilterType(String queryName, Format format) {
		this.queryName = queryName;
		this.format = format;
	}

	/** The name used in filter queries. */
	public String queryName() {
		return queryName;
	}

	public Format format() {
		return format;
	}

	/** True for the script filters, which exist only if scripts are enabled. */
	public boolean isScript() {
		return format == Format.SCRIPT;
	}

	/** Returns the type for a query name (exact, case sensitive). Group types are not queryable. */
	public static FilterType fromQueryName(String name) {
		for (FilterType t : values()) {
			if (t.format != Format.GROUP && t.queryName.equals(name)) {
				return t;
			}
		}
		return null;
	}

	/** Comparators a filter of this type accepts. */
	public Set<Comparator> comparators() {
		return switch (this) {
			case DATA_VERSION, INHABITED_TIME, X_POS, Y_POS, Z_POS, TIMESTAMP, LAST_UPDATE, ENTITY_AMOUNT,
					PROTO_ENTITY_AMOUNT, TILE_ENTITY_AMOUNT, BORDER -> EnumSet.of(Comparator.EQUAL,
							Comparator.NOT_EQUAL, Comparator.LARGER, Comparator.SMALLER, Comparator.LARGER_EQUAL,
							Comparator.SMALLER_EQUAL);
			case LIGHT_POPULATED, COMPRESSION, STATUS, SELECTION -> EnumSet.of(Comparator.EQUAL,
					Comparator.NOT_EQUAL);
			case PALETTE -> EnumSet.of(Comparator.CONTAINS, Comparator.CONTAINS_NOT, Comparator.INTERSECTS,
					Comparator.EQUAL, Comparator.NOT_EQUAL);
			case BIOME, ENTITIES, STRUCTURES -> EnumSet.of(Comparator.CONTAINS, Comparator.CONTAINS_NOT,
					Comparator.INTERSECTS);
			case CIRCLE, PLAYER_LOCATION, PLAYER_SPAWN -> EnumSet.of(Comparator.CONTAINS,
					Comparator.CONTAINS_NOT);
			case CUSTOM -> EnumSet.of(Comparator.EQUAL, Comparator.NOT_EQUAL);
			case SCRIPT -> EnumSet.of(Comparator.EQUAL);
			case GROUP, NOT_GROUP -> Set.of();
		};
	}

	@Override
	public String toString() {
		return queryName;
	}
}
