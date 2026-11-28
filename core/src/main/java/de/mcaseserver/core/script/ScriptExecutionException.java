package de.mcaseserver.core.script;

/**
 * A script failed while it was running: it threw an exception, returned a value of the wrong type, ran into its time
 * limit ({@link ScriptTimeoutException}) or was interrupted. The message names the script line if it is known.
 */
public class ScriptExecutionException extends RuntimeException {
	private static final long serialVersionUID = 1L;

	public ScriptExecutionException(String message) {
		super(message);
	}

	public ScriptExecutionException(String message, Throwable cause) {
		super(message, cause);
	}
}
