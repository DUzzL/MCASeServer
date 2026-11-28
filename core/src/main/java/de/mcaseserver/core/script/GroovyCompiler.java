package de.mcaseserver.core.script;

import groovy.lang.GroovyClassLoader;
import groovy.lang.GroovyCodeSource;
import groovy.transform.ThreadInterrupt;
import groovy.transform.TimedInterrupt;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.codehaus.groovy.control.CompilationFailedException;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.MultipleCompilationErrorsException;
import org.codehaus.groovy.control.customizers.ASTTransformationCustomizer;
import org.codehaus.groovy.control.customizers.ImportCustomizer;
import org.codehaus.groovy.control.messages.ExceptionMessage;
import org.codehaus.groovy.control.messages.Message;
import org.codehaus.groovy.control.messages.SimpleMessage;
import org.codehaus.groovy.control.messages.SyntaxErrorMessage;
import org.codehaus.groovy.syntax.SyntaxException;

/**
 * The part of {@link ScriptEngine} that touches the Groovy compiler. Kept apart so that Groovy is only loaded once an
 * engine with enabled scripts is created.
 */
final class GroovyCompiler {
	private final GroovyClassLoader loader;

	GroovyCompiler(ScriptPolicy policy) {
		this.loader = new GroovyClassLoader(ScriptEngine.class.getClassLoader(), configuration(policy));
	}

	private static CompilerConfiguration configuration(ScriptPolicy policy) {
		CompilerConfiguration config = new CompilerConfiguration();
		config.setSourceEncoding("UTF-8");
		ImportCustomizer imports = new ImportCustomizer();
		imports.addStarImports("de.mcaseserver.core.nbt", "de.mcaseserver.core.script");
		config.addCompilationCustomizers(imports);
		Map<String, Object> timed = new HashMap<>();
		timed.put("value", policy.timeoutPerCall().toMillis());
		timed.put("unit", TimeUnit.MILLISECONDS);
		config.addCompilationCustomizers(new ASTTransformationCustomizer(timed, TimedInterrupt.class));
		config.addCompilationCustomizers(new ASTTransformationCustomizer(ThreadInterrupt.class));
		return config;
	}

	/** Compiles the text to a class; the class is not cached and the script is not run. */
	Class<?> parse(String text, String fileName) throws ScriptCompileException {
		try {
			return loader.parseClass(new GroovyCodeSource(text, fileName, "/groovy/script"), false);
		} catch (CompilationFailedException e) {
			throw compileError(e);
		} catch (RuntimeException | StackOverflowError | LinkageError e) {
			// for example a deeply nested expression that overflows the parser stack
			throw new ScriptCompileException(0, 0, "script cannot be compiled: " + e.getClass().getSimpleName());
		}
	}

	private static ScriptCompileException compileError(CompilationFailedException failure) {
		if (failure instanceof MultipleCompilationErrorsException multiple) {
			for (Object o : multiple.getErrorCollector().getErrors()) {
				Message message = (Message) o;
				if (message instanceof SyntaxErrorMessage syntax) {
					SyntaxException cause = syntax.getCause();
					return new ScriptCompileException(cause.getStartLine(), cause.getStartColumn(),
							cause.getOriginalMessage());
				}
				if (message instanceof ExceptionMessage exception) {
					return new ScriptCompileException(0, 0, String.valueOf(exception.getCause().getMessage()));
				}
				if (message instanceof SimpleMessage simple) {
					return new ScriptCompileException(0, 0, simple.getMessage());
				}
			}
		}
		return new ScriptCompileException(0, 0, String.valueOf(failure.getMessage()));
	}
}
