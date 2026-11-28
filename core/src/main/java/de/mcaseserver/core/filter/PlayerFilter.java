package de.mcaseserver.core.filter;

import de.mcaseserver.core.selection.RegionCoord;
import java.util.Objects;

/**
 * Matches chunks that contain the position ({@code PlayerLocation}) or the spawn point ({@code PlayerSpawn}) of a
 * player, in the dimension named by the value. The positions come from the {@link FilterContext}; this filter reads
 * no files and no chunk data. Value: a dimension id such as {@code minecraft:the_nether} (or a bare name, or the
 * legacy numbers 0, -1, 1).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.filters.PlayerLocationFilter, PlayerSpawnFilter), MIT
 * License. The original takes a directory with player files in its value; here the caller supplies the points.
 *
 * @param type       PLAYER_LOCATION or PLAYER_SPAWN
 * @param comparator {@code contains} or {@code !contains}
 * @param dimension  normalised dimension id (see {@link FilterContext#normalizeDimension})
 */
public record PlayerFilter(FilterType type, Comparator comparator, String dimension) implements Filter {

	public PlayerFilter {
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(comparator, "comparator");
		if (type != FilterType.PLAYER_LOCATION && type != FilterType.PLAYER_SPAWN) {
			throw new IllegalArgumentException("not a player filter: " + type);
		}
		if (!type.comparators().contains(comparator)) {
			throw new IllegalArgumentException("comparator " + comparator + " not allowed for filter type " + type);
		}
		String normalized = FilterContext.normalizeDimension(Objects.requireNonNull(dimension, "dimension"));
		if (normalized == null) {
			throw new IllegalArgumentException("invalid dimension id: " + dimension);
		}
		dimension = normalized;
	}

	private boolean spawn() {
		return type == FilterType.PLAYER_SPAWN;
	}

	@Override
	public boolean matches(Evaluation evaluation) {
		int x = evaluation.data().coord().x();
		int z = evaluation.data().coord().z();
		FilterContext context = evaluation.context();
		boolean present = spawn() ? context.hasPlayerSpawn(dimension, x, z) : context.hasPlayerLocation(dimension, x, z);
		return comparator == Comparator.CONTAINS ? present : !present;
	}

	@Override
	public RegionMatch matchRegion(RegionCoord region, FilterContext context) {
		int count = context.pointChunksInRegion(spawn(), dimension, region);
		RegionMatch contains = count == 0 ? RegionMatch.NONE : count == 1024 ? RegionMatch.FULL : RegionMatch.PARTIAL;
		return comparator == Comparator.CONTAINS ? contains : contains.negate();
	}

	@Override
	public String toString() {
		return type.queryName() + " " + comparator.query() + " " + FilterText.value(dimension);
	}
}
