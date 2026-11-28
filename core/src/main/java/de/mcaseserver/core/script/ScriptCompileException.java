package de.mcaseserver.core.script;

/**
 * A script could not be compiled (syntax error, too large, empty, or a required function is missing). Checked, so that
 * parsers convert it into their own parse error.
 */
public final class ScriptCompileException extends Exception {
	private static final long serialVersionUID = 1L;

	private final int line;
	private final int column;
	private final String detail;

	/**
	 * @param line   one-based line in the script, or 0 if the problem has no position
	 * @param column one-based column in the script, or 0 if unknown
	 * @param detail the problem without the position
	 */
	public ScriptCompileException(int line, int column, String detail) {
		super(describe(line, column, detail));
		this.line = line;
		this.column = column;
		this.detail = detail;
	}

	private static String describe(int line, int column, String detail) {
		if (line <= 0) {
			return detail;
		}
		return "line " + line + (column > 0 ? ", column " + column : "") + ": " + detail;
	}

	/** One-based line of the problem in the script, 0 if it has no position. */
	public int line() {
		return line;
	}

	/** One-based column of the problem in the script, 0 if unknown. */
	public int column() {
		return column;
	}

	/** The problem without the position. */
	public String detail() {
		return detail;
	}
}
