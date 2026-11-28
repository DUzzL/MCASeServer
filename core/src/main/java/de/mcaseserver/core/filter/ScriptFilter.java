package de.mcaseserver.core.filter;

import de.mcaseserver.core.script.CompiledScript;
import de.mcaseserver.core.script.ScriptChunk;
import de.mcaseserver.core.script.ScriptExecutionException;
import de.mcaseserver.core.script.ScriptSession;
import de.mcaseserver.core.selection.RegionCoord;
import java.util.Objects;

/**
 * {@code Script}: a Groovy script that defines the functions
 * <ul>
 *   <li>{@code filter(chunk)} (required): returns {@code true} if the chunk matches, see
 *       {@link ScriptChunk} for what {@code chunk} offers;</li>
 *   <li>{@code before()} and {@code after()} (optional): called by {@link #before()} and {@link #after()} at the
 *       start and end of a job; the caller has to call them;</li>
 *   <li>{@code matchesRegion(regionX, regionZ)} (optional): returns {@code false} if no chunk of the region can
 *       match, so that the region is not opened.</li>
 * </ul>
 * State shared between the calls lives in variables assigned without {@code def}, see {@link ScriptSession}.
 *
 * <p>Only exists if scripts are enabled (see {@link ParseOptions#withScripts}); runs arbitrary code, see
 * {@link de.mcaseserver.core.script.ScriptEngine}. Equality is by script text; every filter has its own session
 * (its own shared variables).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.filters.ScriptFilter), MIT License. Differences: the text
 * is the script itself, not a file path; {@code matchesRegion} returning true does not skip the per-chunk check (the
 * original reports a full match) and a script without it does not exclude every region (the original reports no
 * match); the query type {@code Script} creates this filter, not a {@code Custom} filter as in the original.
 */
public final class ScriptFilter implements Filter {
	private final CompiledScript script;
	private final ScriptSession session;

	public ScriptFilter(Comparator comparator, CompiledScript script) {
		Objects.requireNonNull(comparator, "comparator");
		this.script = Objects.requireNonNull(script, "script");
		if (!FilterType.SCRIPT.comparators().contains(comparator)) {
			throw new IllegalArgumentException("comparator " + comparator + " not allowed for filter type Script");
		}
		if (!script.defines("filter", 1)) {
			throw new IllegalArgumentException("script must define the function filter(chunk)");
		}
		this.session = script.newSession();
	}

	/** The Groovy code. */
	public String code() {
		return script.text();
	}

	@Override
	public FilterType type() {
		return FilterType.SCRIPT;
	}

	@Override
	public boolean usesScripts() {
		return true;
	}

	@Override
	public boolean matches(Evaluation evaluation) {
		try {
			return session.call("filter", ScriptChunk.of(evaluation.data())) instanceof Boolean b && b;
		} catch (ScriptExecutionException e) {
			throw ScriptSupport.perChunk(e);
		}
	}

	@Override
	public RegionMatch matchRegion(RegionCoord region, FilterContext context) {
		if (!session.defines("matchesRegion", 2)) {
			return RegionMatch.PARTIAL;
		}
		try {
			return session.call("matchesRegion", region.x(), region.z()) instanceof Boolean b && !b
					? RegionMatch.NONE : RegionMatch.PARTIAL;
		} catch (ScriptExecutionException e) {
			// the chunks will report the error; a broken prefilter only means that nothing is skipped
			return RegionMatch.PARTIAL;
		}
	}

	@Override
	public void before() {
		session.callIfDefined("before");
	}

	@Override
	public void after() {
		session.callIfDefined("after");
	}

	@Override
	public boolean equals(Object o) {
		return o instanceof ScriptFilter other && code().equals(other.code());
	}

	@Override
	public int hashCode() {
		return code().hashCode();
	}

	@Override
	public String toString() {
		return "Script = " + FilterText.value(code());
	}
}
