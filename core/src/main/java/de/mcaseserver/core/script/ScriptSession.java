package de.mcaseserver.core.script;

import groovy.lang.Binding;
import groovy.lang.Script;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.codehaus.groovy.runtime.InvokerHelper;

/**
 * One use of a function-style script: the unit that holds the state its functions share. Like the original, state
 * lives in the variables a script assigns without declaring them ({@code count = 0} at the top level, then
 * {@code count++} in a function); {@code def} variables and {@code @Field} fields do not survive from one call to the
 * next, because every call runs in a fresh script object (needed for the per-call time limit).
 *
 * <p>The top-level statements of the script run once, before the first call, under the same time limit as a call (in
 * the original: when the script is validated). Calls may come from several threads at the same time; the shared
 * variables are synchronised map accesses, but a script that updates them non-atomically ({@code count++}) loses
 * updates when it runs in parallel.
 */
public final class ScriptSession {
	private final CompiledScript compiled;
	private final Map<String, Object> shared = Collections.synchronizedMap(new HashMap<>());
	private boolean initialized;
	private RuntimeException initFailure;

	ScriptSession(CompiledScript compiled) {
		this.compiled = compiled;
	}

	public CompiledScript script() {
		return compiled;
	}

	/** True if the script declares the function, see {@link CompiledScript#defines}. */
	public boolean defines(String function, int arity) {
		return compiled.defines(function, arity);
	}

	/**
	 * Calls a function of the script. The first call of the session runs the top-level statements first.
	 *
	 * @throws ScriptExecutionException if the script fails or runs out of time
	 * @throws de.mcaseserver.core.chunk.ChunkUnavailableException if the script reads a chunk part that is unreadable
	 */
	public Object call(String function, Object... args) {
		Objects.requireNonNull(function, "function");
		initialize();
		Object[] arguments = args == null ? new Object[0] : args;
		return compiled.engine().guarded(compiled.fileName(), () -> {
			Script script = InvokerHelper.createScript(compiled.type(), new CallBinding(Map.of(), shared));
			return script.invokeMethod(function, arguments);
		});
	}

	/** Calls the function if the script declares it with this many arguments; returns {@code null} otherwise. */
	public Object callIfDefined(String function, Object... args) {
		return defines(function, args == null ? 0 : args.length) ? call(function, args) : null;
	}

	private synchronized void initialize() {
		if (!initialized) {
			initialized = true;
			try {
				compiled.engine().guarded(compiled.fileName(), () -> {
					Binding binding = new CallBinding(Map.of(), shared);
					return InvokerHelper.createScript(compiled.type(), binding).run();
				});
			} catch (RuntimeException e) {
				initFailure = e;
			}
		}
		if (initFailure != null) {
			throw initFailure;
		}
	}
}
