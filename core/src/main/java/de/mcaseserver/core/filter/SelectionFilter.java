package de.mcaseserver.core.filter;

import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Matches chunks that are (with {@code =}) or are not (with {@code !=}) part of a selection that the caller supplies
 * by name in the {@link FilterContext}. Uses the slot coordinate of the chunk; reads no chunk data.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.filters.SelectionFilter), MIT License. The original takes
 * the path of a CSV file; here the value is a name of up to 64 characters from {@code A-Z a-z 0-9 _ . -}.
 *
 * @param comparator {@code =} or {@code !=}
 * @param name       selection name
 */
public record SelectionFilter(Comparator comparator, String name) implements Filter {
	private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
	private static final Selection NO_SELECTION = new Selection();

	public SelectionFilter {
		Objects.requireNonNull(comparator, "comparator");
		Objects.requireNonNull(name, "name");
		if (!FilterType.SELECTION.comparators().contains(comparator)) {
			throw new IllegalArgumentException("comparator " + comparator + " not allowed for filter type Selection");
		}
		if (!isValidName(name)) {
			throw new IllegalArgumentException("invalid selection name");
		}
	}

	/** True if the text can be used as a selection name. */
	public static boolean isValidName(String name) {
		return NAME.matcher(name).matches();
	}

	@Override
	public FilterType type() {
		return FilterType.SELECTION;
	}

	private Selection selection(FilterContext context) {
		Selection selection = context.selection(name);
		return selection != null ? selection : NO_SELECTION;
	}

	@Override
	public boolean matches(Evaluation evaluation) {
		boolean selected = selection(evaluation.context()).isChunkSelected(evaluation.data().coord());
		return comparator == Comparator.EQUAL ? selected : !selected;
	}

	@Override
	public RegionMatch matchRegion(RegionCoord region, FilterContext context) {
		int selected = selection(context).selectedChunks(region).size();
		RegionMatch equal = selected == 0 ? RegionMatch.NONE : selected == 1024 ? RegionMatch.FULL : RegionMatch.PARTIAL;
		return comparator == Comparator.EQUAL ? equal : equal.negate();
	}

	@Override
	public Set<String> referencedSelections() {
		return Set.of(name);
	}

	@Override
	public String toString() {
		return "Selection " + comparator.query() + " " + FilterText.value(name);
	}
}
