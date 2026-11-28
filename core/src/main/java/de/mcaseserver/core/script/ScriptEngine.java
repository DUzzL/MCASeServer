package de.mcaseserver.core.script;

import de.mcaseserver.core.chunk.ChunkUnavailableException;
import groovy.lang.Script;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeoutException;

/**
 * Compiles and runs Groovy scripts for the script features of MCA Selector: the {@code Custom} and {@code Script}
 * filters, the {@code Custom} and {@code Script} change fields and the {@code Script} overlay.
 *
 * <p><b>This is not a sandbox.</b> A script is arbitrary code: it can read and write every file the server process
 * can, open connections, start threads and stop the JVM. The time limit and the size limit only protect against
 * mistakes, not against an attacker. Even compiling is not harmless, because compile-time AST transformations
 * (for example {@code @ASTTest}) run code while the script is compiled. Use scripts only if every person who can reach
 * the feature is trusted with full access to the host; that is why scripts are off unless the {@link ScriptPolicy}
 * says otherwise.
 *
 * <p>An engine owns one dedicated {@code GroovyClassLoader} (child of the class loader of this class, so that scripts
 * see the classes of this project) and a cache of at most {@value #MAX_CACHED_SCRIPTS} compiled scripts; a script text
 * is compiled once. Compiling is serialised, running is not.
 *
 * <p>Limits: the text is at most {@link ScriptPolicy#MAX_SCRIPT_BYTES} bytes of UTF-8. Every call runs in a fresh
 * script object and is limited to {@link ScriptPolicy#timeoutPerCall()} by the Groovy AST transformations
 * {@code TimedInterrupt} (the clock starts when the object is created, so the limit is per call, not per script)
 * and {@code ThreadInterrupt} (honours {@link Thread#interrupt()}, so jobs can be cancelled). Both check at the
 * start of methods and closures and in loops; they cannot stop a blocking Java call (such as {@code Thread.sleep})
 * or a long-running library call early.
 *
 * <p>Scripts get {@code de.mcaseserver.core.nbt.*} and {@code de.mcaseserver.core.script.*} as default imports (the
 * original imports {@code net.querz.nbt.*}).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.GroovyScriptEngine), MIT License. Differences: the Groovy API
 * is used directly instead of JSR 223; the code of a {@code Custom} filter or field is compiled as the body of a
 * script, not wrapped in {@code def test() {...}} (the wrapper let code break out with a closing brace); nothing is
 * run while a script is compiled; every call has a time limit.
 */
public final class ScriptEngine {
	/** Most compiled scripts kept; the least recently used one is dropped beyond that. */
	public static final int MAX_CACHED_SCRIPTS = 128;

	private static final int MAX_CAUSE_DEPTH = 16;
	private static final int MAX_MESSAGE_LENGTH = 300;

	private final ScriptPolicy policy;
	/** {@code null} if the policy does not enable scripts: Groovy is then never loaded. */
	private final GroovyCompiler compiler;
	private final Map<String, CompiledScript> cache = new LinkedHashMap<>(16, 0.75f, true);
	private long counter;

	/** Creates an engine. With a disabled policy it never compiles anything and does not load Groovy. */
	public ScriptEngine(ScriptPolicy policy) {
		this.policy = Objects.requireNonNull(policy, "policy");
		this.compiler = policy.enabled() ? new GroovyCompiler(policy) : null;
	}

	public ScriptPolicy policy() {
		return policy;
	}

	/** True if scripts may be compiled and run. */
	public boolean enabled() {
		return policy.enabled();
	}

	/**
	 * Compiles a script, or returns the one compiled before from the same text. The script is not run.
	 *
	 * @throws ScriptsDisabledException if the policy does not enable scripts
	 * @throws ScriptCompileException   if the text is empty, too large or not valid Groovy; line and column refer to
	 *                                  the script text
	 */
	public CompiledScript compile(String text) throws ScriptCompileException {
		Objects.requireNonNull(text, "text");
		if (!policy.enabled()) {
			throw new ScriptsDisabledException();
		}
		if (text.isBlank()) {
			throw new ScriptCompileException(0, 0, "script is empty");
		}
		// UTF-8 needs at least one byte per char, so a longer text is certainly too large
		if (text.length() > ScriptPolicy.MAX_SCRIPT_BYTES
				|| text.getBytes(StandardCharsets.UTF_8).length > ScriptPolicy.MAX_SCRIPT_BYTES) {
			throw new ScriptCompileException(0, 0,
					"script is larger than " + ScriptPolicy.MAX_SCRIPT_BYTES + " bytes");
		}
		synchronized (cache) {
			CompiledScript cached = cache.get(text);
			if (cached != null) {
				return cached;
			}
			counter++;
			String fileName = "McaScript" + counter + ".groovy";
			Class<?> type = compiler.parse(text, fileName);
			if (!Script.class.isAssignableFrom(type)) {
				throw new ScriptCompileException(0, 0, "script must not declare a class as its main content");
			}
			CompiledScript compiled = new CompiledScript(this, text, fileName, type.asSubclass(Script.class));
			cache.put(text, compiled);
			if (cache.size() > MAX_CACHED_SCRIPTS) {
				Iterator<String> oldest = cache.keySet().iterator();
				oldest.next();
				oldest.remove();
			}
			return compiled;
		}
	}

	/**
	 * Runs a script action. Translates everything a script can throw (Groovy rethrows checked exceptions without
	 * declaring them) into {@link ScriptExecutionException}; {@link ChunkUnavailableException} from the chunk the
	 * script reads is passed on unchanged.
	 */
	Object guarded(String fileName, Callable<Object> body) {
		if (!policy.enabled()) {
			throw new ScriptsDisabledException();
		}
		try {
			return body.call();
		} catch (Exception | AssertionError | StackOverflowError | LinkageError e) {
			throw translate(e, fileName);
		}
	}

	private RuntimeException translate(Throwable thrown, String fileName) {
		Throwable cause = thrown;
		for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++, cause = cause.getCause()) {
			if (cause instanceof ChunkUnavailableException unavailable) {
				return unavailable;
			}
			if (cause instanceof ScriptExecutionException nested) {
				return nested;
			}
			if (cause instanceof TimeoutException) {
				return new ScriptTimeoutException("script timed out after " + policy.timeoutPerCall().toMillis()
						+ " ms" + where(thrown, fileName), thrown);
			}
			if (cause instanceof InterruptedException) {
				Thread.currentThread().interrupt();
				return new ScriptExecutionException("script interrupted" + where(thrown, fileName), thrown);
			}
		}
		if (thrown instanceof StackOverflowError) {
			return new ScriptExecutionException("script overflowed the stack" + where(thrown, fileName), thrown);
		}
		Throwable root = thrown;
		if (root.getCause() != null && "InvokerInvocationException".equals(root.getClass().getSimpleName())) {
			root = root.getCause();
		}
		String message = root.getMessage() == null ? "" : ": " + abbreviate(root.getMessage());
		return new ScriptExecutionException("script failed: " + root.getClass().getName() + message
				+ where(thrown, fileName), thrown);
	}

	private static String abbreviate(String message) {
		String oneLine = message.strip().replaceAll("\\s+", " ");
		return oneLine.length() > MAX_MESSAGE_LENGTH ? oneLine.substring(0, MAX_MESSAGE_LENGTH) + "..." : oneLine;
	}

	/** " (script line N)" for the innermost stack frame that belongs to the script, else empty. */
	private static String where(Throwable thrown, String fileName) {
		Throwable cause = thrown;
		for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++, cause = cause.getCause()) {
			for (StackTraceElement frame : cause.getStackTrace()) {
				if (fileName.equals(frame.getFileName()) && frame.getLineNumber() > 0) {
					return " (script line " + frame.getLineNumber() + ")";
				}
			}
		}
		return "";
	}
}
