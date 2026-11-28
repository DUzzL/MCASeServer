package de.mcaseserver.core.filter;

import de.mcaseserver.core.script.CompiledScript;
import de.mcaseserver.core.script.ScriptChunk;
import de.mcaseserver.core.script.ScriptExecutionException;
import java.util.Objects;

/**
 * {@code Custom}: a Groovy one-liner that is run for every chunk and decides whether it matches. The text is the body
 * of a script; its last expression (or {@code return}) must be a {@code boolean}, anything else counts as false.
 * Variables: {@code chunk}, {@code region}, {@code entities}, {@code poi}, {@code chunkX}, {@code chunkZ},
 * {@code dataVersion}, {@code timestamp}, see {@link ScriptChunk}. {@code !=} negates the result.
 *
 * <p>Only exists if scripts are enabled (see {@link ParseOptions#withScripts}); runs arbitrary code, see
 * {@link de.mcaseserver.core.script.ScriptEngine}. Equality is by comparator and script text.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.filters.CustomFilter), MIT License. Not ported: the
 * {@code def test() {...}} wrapper (code could leave it with a closing brace) and running the code when the filter is
 * validated.
 */
public final class CustomFilter implements Filter {
	private final Comparator comparator;
	private final CompiledScript script;

	public CustomFilter(Comparator comparator, CompiledScript script) {
		this.comparator = Objects.requireNonNull(comparator, "comparator");
		this.script = Objects.requireNonNull(script, "script");
		if (!FilterType.CUSTOM.comparators().contains(comparator)) {
			throw new IllegalArgumentException("comparator " + comparator + " not allowed for filter type Custom");
		}
	}

	public Comparator comparator() {
		return comparator;
	}

	/** The Groovy code. */
	public String code() {
		return script.text();
	}

	@Override
	public FilterType type() {
		return FilterType.CUSTOM;
	}

	@Override
	public boolean usesScripts() {
		return true;
	}

	@Override
	public boolean matches(Evaluation evaluation) {
		Object result;
		try {
			result = script.evaluate(ScriptChunk.of(evaluation.data()).variables());
		} catch (ScriptExecutionException e) {
			throw ScriptSupport.perChunk(e);
		}
		boolean value = result instanceof Boolean b && b;
		return comparator == Comparator.EQUAL ? value : !value;
	}

	@Override
	public boolean equals(Object o) {
		return o instanceof CustomFilter other && comparator == other.comparator && code().equals(other.code());
	}

	@Override
	public int hashCode() {
		return Objects.hash(comparator, code());
	}

	@Override
	public String toString() {
		return "Custom " + comparator.query() + " " + FilterText.value(code());
	}
}
