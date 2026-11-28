package de.mcaseserver.core.script;

/** One script call ran longer than {@link ScriptPolicy#timeoutPerCall()}. */
public final class ScriptTimeoutException extends ScriptExecutionException {
	private static final long serialVersionUID = 1L;

	public ScriptTimeoutException(String message, Throwable cause) {
		super(message, cause);
	}
}
