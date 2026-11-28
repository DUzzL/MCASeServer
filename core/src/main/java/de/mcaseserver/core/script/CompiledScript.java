package de.mcaseserver.core.script;

import groovy.lang.Binding;
import groovy.lang.Script;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.codehaus.groovy.runtime.InvokerHelper;

/**
 * A script that has been compiled by a {@link ScriptEngine}. Immutable and thread-safe. Two ways to run it:
 *
 * <ul>
 *   <li>{@link #evaluate}: the whole text is the body of a one-off script ({@code Custom} filter and field). Every
 *       call runs in a fresh script object with fresh variables, so calls are independent and may run in parallel;</li>
 *   <li>{@link #newSession()}: the text defines functions ({@code Script} filter, field and overlay) that share
 *       state, see {@link ScriptSession}.</li>
 * </ul>
 */
public final class CompiledScript {
	private final ScriptEngine engine;
	private final String text;
	private final String fileName;
	private final Class<? extends Script> type;
	private final Set<String> functions = new HashSet<>();

	CompiledScript(ScriptEngine engine, String text, String fileName, Class<? extends Script> type) {
		this.engine = engine;
		this.text = text;
		this.fileName = fileName;
		this.type = type;
		for (Method method : type.getDeclaredMethods()) {
			if (!method.isSynthetic()) {
				functions.add(method.getName() + "/" + method.getParameterCount());
			}
		}
	}

	/** The script text. */
	public String text() {
		return text;
	}

	ScriptEngine engine() {
		return engine;
	}

	String fileName() {
		return fileName;
	}

	Class<? extends Script> type() {
		return type;
	}

	/** True if the script declares a method (a {@code def name(...)} at the top level) with this many parameters. */
	public boolean defines(String function, int arity) {
		return functions.contains(function + "/" + arity);
	}

	/**
	 * Checks that the script defines a function.
	 *
	 * @param signature how the function is written in messages, for example {@code filter(chunk)}
	 * @throws ScriptCompileException if it does not
	 */
	public void requireFunction(String function, int arity, String signature) throws ScriptCompileException {
		if (!defines(function, arity)) {
			throw new ScriptCompileException(0, 0, "script must define the function " + signature);
		}
	}

	/**
	 * Runs the script text as a one-off script and returns the value of its last expression (or of {@code return}).
	 * Variables a script assigns without declaring them are discarded after the call.
	 *
	 * @param variables lazily computed variables the script can read, see {@link ScriptChunk#variables()}
	 * @throws ScriptExecutionException if the script fails or runs out of time
	 * @throws de.mcaseserver.core.chunk.ChunkUnavailableException if the script reads a chunk part that is unreadable
	 */
	public Object evaluate(Map<String, Supplier<Object>> variables) {
		Objects.requireNonNull(variables, "variables");
		return engine.guarded(fileName, () -> {
			Binding binding = new CallBinding(variables, new HashMap<>());
			return InvokerHelper.createScript(type, binding).run();
		});
	}

	/** Starts a function-style use of the script with state of its own. Nothing is run yet. */
	public ScriptSession newSession() {
		return new ScriptSession(this);
	}
}
