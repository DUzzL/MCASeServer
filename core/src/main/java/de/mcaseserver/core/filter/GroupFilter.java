package de.mcaseserver.core.filter;

import de.mcaseserver.core.selection.RegionCoord;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A list of filters joined by {@code AND} and {@code OR}, optionally negated. {@code AND} binds tighter than
 * {@code OR}; evaluation goes from left to right and stops as soon as the result is known. An empty group matches
 * every chunk (an empty negated group matches none).
 *
 * <p>The operator of the first term has no meaning and is always {@link Operator#AND}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.filters.GroupFilter), MIT License. The original's
 * region test combines the child results in a way that depends on the evaluation order and on negation; here the
 * children are combined with three-valued logic, which is exact for negation.
 *
 * <p>{@link #toString()} prints the root form: no parentheses unless negated. A group inside another group is always
 * printed in parentheses. Parsing the text of a parsed filter gives an equal filter.
 *
 * @param negated whether the result of the group is inverted
 * @param terms   the filters with the operator that joins each to the previous one
 */
public record GroupFilter(boolean negated, List<Term> terms) implements Filter {

	/** One filter of a group with the operator that joins it to the previous term. */
	public record Term(Operator operator, Filter filter) {
		public Term {
			Objects.requireNonNull(operator, "operator");
			Objects.requireNonNull(filter, "filter");
		}
	}

	public GroupFilter {
		List<Term> copy = new ArrayList<>(terms.size());
		for (int i = 0; i < terms.size(); i++) {
			Term t = terms.get(i);
			copy.add(i == 0 && t.operator() != Operator.AND ? new Term(Operator.AND, t.filter()) : t);
		}
		terms = List.copyOf(copy);
	}

	/** A group of the filters joined by {@code AND}. */
	public static GroupFilter all(Filter... filters) {
		List<Term> terms = new ArrayList<>();
		for (Filter f : filters) {
			terms.add(new Term(Operator.AND, f));
		}
		return new GroupFilter(false, terms);
	}

	/** A group of the filters joined by {@code OR}. */
	public static GroupFilter any(Filter... filters) {
		List<Term> terms = new ArrayList<>();
		for (Filter f : filters) {
			terms.add(new Term(Operator.OR, f));
		}
		return new GroupFilter(false, terms);
	}

	public boolean isEmpty() {
		return terms.isEmpty();
	}

	@Override
	public FilterType type() {
		return negated ? FilterType.NOT_GROUP : FilterType.GROUP;
	}

	@Override
	public boolean matches(Evaluation evaluation) {
		boolean current = true;
		for (int i = 0; i < terms.size(); i++) {
			Term term = terms.get(i);
			if (i == 0 || term.operator() == Operator.AND) {
				// skip all terms of this AND run once it is already false
				if (current) {
					current = term.filter().matches(evaluation);
				}
			} else {
				// everything before the OR is true: the rest does not matter
				if (current) {
					return !negated;
				}
				current = term.filter().matches(evaluation);
			}
		}
		return negated != current;
	}

	@Override
	public RegionMatch matchRegion(RegionCoord region, FilterContext context) {
		RegionMatch result = RegionMatch.NONE;
		RegionMatch run = RegionMatch.FULL;
		for (int i = 0; i < terms.size(); i++) {
			Term term = terms.get(i);
			RegionMatch child = term.filter().matchRegion(region, context);
			if (i == 0 || term.operator() == Operator.AND) {
				run = run.and(child);
			} else {
				result = result.or(run);
				run = child;
			}
		}
		result = result.or(run);
		return negated ? result.negate() : result;
	}

	@Override
	public boolean selectionOnly() {
		for (Term term : terms) {
			if (term.filter().selectionOnly()) {
				return true;
			}
		}
		return false;
	}

	@Override
	public boolean usesScripts() {
		for (Term term : terms) {
			if (term.filter().usesScripts()) {
				return true;
			}
		}
		return false;
	}

	@Override
	public void before() {
		for (Term term : terms) {
			term.filter().before();
		}
	}

	@Override
	public void after() {
		for (Term term : terms) {
			term.filter().after();
		}
	}

	@Override
	public Set<String> referencedSelections() {
		Set<String> names = new LinkedHashSet<>();
		for (Term term : terms) {
			names.addAll(term.filter().referencedSelections());
		}
		return names;
	}

	@Override
	public String toString() {
		StringBuilder sb = new StringBuilder();
		format(sb, true);
		return sb.toString();
	}

	private void format(StringBuilder sb, boolean root) {
		boolean parentheses = negated || !root;
		if (parentheses) {
			sb.append(negated ? "!(" : "(");
		}
		for (int i = 0; i < terms.size(); i++) {
			Term term = terms.get(i);
			if (i > 0) {
				sb.append(' ').append(term.operator().text()).append(' ');
			}
			if (term.filter() instanceof GroupFilter child) {
				child.format(sb, false);
			} else {
				sb.append(term.filter());
			}
		}
		if (parentheses) {
			sb.append(')');
		}
	}
}
