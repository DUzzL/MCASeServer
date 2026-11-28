package de.mcaseserver.core.script;

/** Scripts were used although the {@link ScriptPolicy} of the engine does not enable them. */
public final class ScriptsDisabledException extends IllegalStateException {
	private static final long serialVersionUID = 1L;

	/** The message parsers and APIs use when they refuse a script. */
	public static final String MESSAGE = "scripts disabled";

	public ScriptsDisabledException() {
		super(MESSAGE);
	}
}
