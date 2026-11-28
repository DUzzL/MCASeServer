package de.mcaseserver.core.filter;

import java.util.Objects;

/**
 * Compares the generation status of a chunk with a status name. The namespace is ignored on both sides, so
 * {@code full} matches a chunk with status {@code minecraft:full} and the other way round. A chunk without a status
 * (before 18w06a) equals nothing.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.filters.StatusFilter), MIT License.
 *
 * @param comparator {@code =} or {@code !=}
 * @param status     the status without {@code minecraft:}
 */
public record StatusFilter(Comparator comparator, String status) implements Filter {

	public StatusFilter {
		Objects.requireNonNull(comparator, "comparator");
		Objects.requireNonNull(status, "status");
		if (!FilterType.STATUS.comparators().contains(comparator)) {
			throw new IllegalArgumentException("comparator " + comparator + " not allowed for filter type Status");
		}
		if (status.startsWith("minecraft:")) {
			status = status.substring("minecraft:".length());
		}
		if (status.isEmpty()) {
			throw new IllegalArgumentException("status must not be empty");
		}
	}

	@Override
	public FilterType type() {
		return FilterType.STATUS;
	}

	@Override
	public boolean matches(Evaluation evaluation) {
		String actual = evaluation.accessor().status(evaluation.data());
		if (actual != null && actual.startsWith("minecraft:")) {
			actual = actual.substring("minecraft:".length());
		}
		boolean equal = status.equals(actual);
		return comparator == Comparator.EQUAL ? equal : !equal;
	}

	@Override
	public String toString() {
		boolean known = NameRegistries.bundled().isStatus(status);
		return "Status " + comparator.query() + " " + FilterText.value(known ? status : "'" + status + "'");
	}
}
