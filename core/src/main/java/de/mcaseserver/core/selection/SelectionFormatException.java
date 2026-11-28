package de.mcaseserver.core.selection;

import java.io.Serial;

/** Thrown when a selection CSV cannot be parsed. Carries the 1-based number of the offending line. */
public final class SelectionFormatException extends Exception {
	@Serial
	private static final long serialVersionUID = 1L;

	private final int lineNumber;
	private final String detail;

	public SelectionFormatException(int lineNumber, String message) {
		super("line " + lineNumber + ": " + message);
		this.lineNumber = lineNumber;
		this.detail = message;
	}

	/** 1-based line number of the error. */
	public int lineNumber() {
		return lineNumber;
	}

	/** The error text without the line prefix. */
	public String detail() {
		return detail;
	}
}
