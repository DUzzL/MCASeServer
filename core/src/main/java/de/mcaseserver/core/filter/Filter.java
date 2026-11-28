package de.mcaseserver.core.filter;

import de.mcaseserver.core.chunk.ChunkData;
import de.mcaseserver.core.selection.RegionCoord;
import java.util.Set;

/**
 * A chunk filter: a group of filters or one condition. Filters are immutable; equal filters have equal canonical
 * text ({@link #toString()}), and parsing that text gives an equal filter.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.Filter and subclasses), MIT License. Not ported: the
 * mutable user interface state (raw value, validity, parent, comparator setters) and {@code clone}. The Groovy
 * filters ({@link CustomFilter}, {@link ScriptFilter}) are only created if scripts are enabled.
 */
public sealed interface Filter permits GroupFilter, NumberFilter, NameListFilter, StatusFilter, CompressionFilter,
		CircleFilter, PlayerFilter, SelectionFilter, CustomFilter, ScriptFilter {

	/**
	 * Outcome of evaluating a filter on a chunk.
	 *
	 * @param matched     the chunk matches
	 * @param unsupported an evaluated filter could not handle the DataVersion of the chunk; then {@code matched} is
	 *                    always false
	 */
	record Outcome(boolean matched, boolean unsupported) {
	}

	FilterType type();

	/**
	 * Evaluates the filter. May throw {@link de.mcaseserver.core.chunk.ChunkUnavailableException} if a part of the
	 * chunk cannot be read.
	 */
	boolean matches(Evaluation evaluation);

	/**
	 * Evaluates the filter on a chunk. A chunk for which an evaluated filter is {@linkplain Evaluation#unsupported()
	 * unsupported} is never matched.
	 */
	default Outcome evaluate(ChunkData data, FilterContext context) {
		Evaluation evaluation = new Evaluation(data, context);
		boolean matched = matches(evaluation);
		return new Outcome(matched && !evaluation.unsupported(), evaluation.unsupported());
	}

	/**
	 * What the filter can say about a whole region without looking at chunk data. {@link RegionMatch#NONE} is only
	 * returned if no chunk of the region can match; {@link RegionMatch#FULL} only if every chunk matches. Filters that
	 * depend on chunk contents return {@link RegionMatch#PARTIAL}.
	 */
	default RegionMatch matchRegion(RegionCoord region, FilterContext context) {
		return RegionMatch.PARTIAL;
	}

	/** True if the region may contain a matching chunk; false means the region does not need to be opened. */
	default boolean mayMatchRegion(RegionCoord region, FilterContext context) {
		return matchRegion(region, context) != RegionMatch.NONE;
	}

	/**
	 * True if the result depends on which neighbours exist, so the filter may only be used to select chunks and not to
	 * drive an operation that changes the world (the {@code Border} filter).
	 */
	default boolean selectionOnly() {
		return false;
	}

	/** True if the filter (or a part of it) runs a script, that is arbitrary code. */
	default boolean usesScripts() {
		return false;
	}

	/**
	 * Start-of-job hook: runs the {@code before()} function of script filters. The caller has to call it once before
	 * the first chunk of a job and {@link #after()} once at the end ({@link FilterRunner#run} does); the single-region
	 * entry point {@link FilterRunner#scanRegion} does not.
	 *
	 * @throws de.mcaseserver.core.script.ScriptExecutionException if the script fails
	 */
	default void before() {
	}

	/** End-of-job hook, see {@link #before()}. */
	default void after() {
	}

	/** Names of the selections the filter refers to; the caller must supply all of them in the context. */
	default Set<String> referencedSelections() {
		return Set.of();
	}

	/** Canonical filter text. */
	@Override
	String toString();
}
