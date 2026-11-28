package de.mcaseserver.core.filter;

/**
 * A filter query could not be parsed. Carries the zero-based character position in the query text where the problem
 * was found.
 */
public final class FilterParseException extends Exception {
	private static final long serialVersionUID = 1L;

	private final int position;
	private final String detail;

	public FilterParseException(int position, String detail) {
		super(detail + " (at position " + position + ")");
		this.position = position;
		this.detail = detail;
	}

	/** Zero-based index of the offending character in the query text; may equal the text length (end of input). */
	public int position() {
		return position;
	}

	/** The message without the position suffix. */
	public String detail() {
		return detail;
	}
}
