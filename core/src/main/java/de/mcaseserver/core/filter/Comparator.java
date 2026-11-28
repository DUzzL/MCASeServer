package de.mcaseserver.core.filter;

/**
 * Comparison operator of a filter, with the spelling used in filter queries.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.Comparator), MIT License. The original also has a
 * display spelling with Unicode symbols for its user interface; only the query spelling is kept.
 */
public enum Comparator {
	EQUAL("="),
	NOT_EQUAL("!="),
	SMALLER("<"),
	LARGER(">"),
	LARGER_EQUAL(">="),
	SMALLER_EQUAL("<="),
	CONTAINS("contains"),
	CONTAINS_NOT("!contains"),
	INTERSECTS("intersects");

	private final String query;

	Comparator(String query) {
		this.query = query;
	}

	/** The text used in filter queries. */
	public String query() {
		return query;
	}

	/** Returns the comparator for the exact query text, or {@code null}. */
	public static Comparator fromQuery(String text) {
		for (Comparator c : values()) {
			if (c.query.equals(text)) {
				return c;
			}
		}
		return null;
	}

	/** Applies a numeric comparator ({@code actual <op> expected}); other comparators never match. */
	public boolean test(long actual, long expected) {
		return switch (this) {
			case EQUAL -> actual == expected;
			case NOT_EQUAL -> actual != expected;
			case LARGER -> actual > expected;
			case SMALLER -> actual < expected;
			case LARGER_EQUAL -> actual >= expected;
			case SMALLER_EQUAL -> actual <= expected;
			default -> false;
		};
	}

	@Override
	public String toString() {
		return query;
	}
}
