package de.mcaseserver.core.filter;

import java.util.List;
import java.util.Objects;

/**
 * Result of parsing a query: the filter tree and the warnings found on the way.
 *
 * @param filter   the top-level group
 * @param warnings non-fatal findings, in query order
 */
public record ParsedFilter(GroupFilter filter, List<FilterWarning> warnings) {
	public ParsedFilter {
		Objects.requireNonNull(filter, "filter");
		warnings = List.copyOf(warnings);
	}
}
