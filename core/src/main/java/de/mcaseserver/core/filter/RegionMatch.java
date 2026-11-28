package de.mcaseserver.core.filter;

/**
 * What a filter can say about a whole region without looking at its chunks.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.RegionMatcher.MatchType), MIT License.
 */
public enum RegionMatch {
	/** No chunk of the region can match. */
	NONE,
	/** Some chunks may match; the chunks must be evaluated. */
	PARTIAL,
	/** Every chunk of the region matches. */
	FULL;

	/** Three-valued negation. */
	public RegionMatch negate() {
		return switch (this) {
			case NONE -> FULL;
			case FULL -> NONE;
			case PARTIAL -> PARTIAL;
		};
	}

	/** Three-valued conjunction. */
	public RegionMatch and(RegionMatch other) {
		if (this == NONE || other == NONE) {
			return NONE;
		}
		return this == FULL && other == FULL ? FULL : PARTIAL;
	}

	/** Three-valued disjunction. */
	public RegionMatch or(RegionMatch other) {
		if (this == FULL || other == FULL) {
			return FULL;
		}
		return this == NONE && other == NONE ? NONE : PARTIAL;
	}
}
