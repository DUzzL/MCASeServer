package de.mcaseserver.core.filter;

import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * External data that some filters need: player positions and spawn points, selections the caller refers to by name,
 * and the dimension that is scanned. Contains no file paths; the caller loads the data (for example from
 * {@code players/data}) and passes it in.
 *
 * <p>Immutable after construction; selections are copied.
 *
 * <p>Replaces the file based inputs of the PlayerLocation, PlayerSpawn and Selection filters of MCA Selector (MIT
 * License), which read arbitrary paths.
 */
public final class FilterContext {
	private static final Pattern NUMBER = Pattern.compile("-?[0-9]+");
	private static final Pattern DIMENSION_ID = Pattern.compile("[a-z0-9_.-]+(:[a-z0-9_./-]+)?");

	/** A context without players and selections. */
	public static final FilterContext EMPTY = new FilterContext("minecraft:overworld", Set.of(), Set.of(), Map.of());

	/** A point of interest of a player, in chunk coordinates of a dimension. */
	public record PlayerPoint(String dimension, int chunkX, int chunkZ) {
		public PlayerPoint {
			String normalized = normalizeDimension(Objects.requireNonNull(dimension, "dimension"));
			if (normalized == null) {
				throw new IllegalArgumentException("invalid dimension id: " + dimension);
			}
			dimension = normalized;
		}

		/** Creates a point from block coordinates. */
		public static PlayerPoint ofBlock(String dimension, int blockX, int blockZ) {
			return new PlayerPoint(dimension, blockX >> 4, blockZ >> 4);
		}
	}

	private final String dimension;
	private final Map<String, Set<Long>> locations;
	private final Map<String, Set<Long>> spawns;
	private final Map<String, Selection> selections;

	/**
	 * @param dimension       the dimension that is being scanned (see {@link #normalizeDimension})
	 * @param playerLocations current positions of players
	 * @param playerSpawns    spawn points of players
	 * @param selections      selections by name, as referenced by {@code Selection} filters
	 */
	public FilterContext(String dimension, Collection<PlayerPoint> playerLocations,
			Collection<PlayerPoint> playerSpawns, Map<String, Selection> selections) {
		String normalized = normalizeDimension(Objects.requireNonNull(dimension, "dimension"));
		if (normalized == null) {
			throw new IllegalArgumentException("invalid dimension id: " + dimension);
		}
		this.dimension = normalized;
		this.locations = index(playerLocations);
		this.spawns = index(playerSpawns);
		Map<String, Selection> copy = new HashMap<>();
		for (Map.Entry<String, Selection> e : selections.entrySet()) {
			copy.put(e.getKey(), e.getValue().copy());
		}
		this.selections = Map.copyOf(copy);
	}

	private static Map<String, Set<Long>> index(Collection<PlayerPoint> points) {
		Map<String, Set<Long>> result = new HashMap<>();
		for (PlayerPoint p : points) {
			result.computeIfAbsent(p.dimension(), k -> new HashSet<>()).add(key(p.chunkX(), p.chunkZ()));
		}
		return result;
	}

	private static long key(int chunkX, int chunkZ) {
		return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
	}

	/**
	 * Normalises a dimension id: the legacy numbers {@code 0}, {@code -1} and {@code 1} become the vanilla ids, ids
	 * without namespace get {@code minecraft:}. Returns {@code null} if the text is not a dimension id (paths are
	 * rejected).
	 */
	public static String normalizeDimension(String raw) {
		String legacy = switch (raw) {
			case "0" -> "minecraft:overworld";
			case "-1" -> "minecraft:the_nether";
			case "1" -> "minecraft:the_end";
			default -> null;
		};
		if (legacy != null) {
			return legacy;
		}
		if (!DIMENSION_ID.matcher(raw).matches() || NUMBER.matcher(raw).matches()) {
			return null;
		}
		return raw.indexOf(':') < 0 ? "minecraft:" + raw : raw;
	}

	/** The dimension being scanned. */
	public String dimension() {
		return dimension;
	}

	/** True if a player is in the chunk. */
	public boolean hasPlayerLocation(String dimensionId, int chunkX, int chunkZ) {
		Set<Long> set = locations.get(dimensionId);
		return set != null && set.contains(key(chunkX, chunkZ));
	}

	/** True if the spawn point of a player is in the chunk. */
	public boolean hasPlayerSpawn(String dimensionId, int chunkX, int chunkZ) {
		Set<Long> set = spawns.get(dimensionId);
		return set != null && set.contains(key(chunkX, chunkZ));
	}

	/** Number of chunks of the region that contain a player (or a spawn point). */
	int pointChunksInRegion(boolean spawn, String dimensionId, RegionCoord region) {
		Set<Long> set = (spawn ? spawns : locations).get(dimensionId);
		if (set == null) {
			return 0;
		}
		int count = 0;
		for (long k : set) {
			if (((int) (k >> 32)) >> 5 == region.x() && ((int) k) >> 5 == region.z()) {
				count++;
			}
		}
		return count;
	}

	/** The selection registered under the name, or {@code null}. The returned selection must not be modified. */
	public Selection selection(String name) {
		return selections.get(name);
	}

	/** True if a selection is registered under the name. */
	public boolean hasSelection(String name) {
		return selections.containsKey(name);
	}
}
