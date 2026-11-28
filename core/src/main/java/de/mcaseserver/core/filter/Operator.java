package de.mcaseserver.core.filter;

/**
 * Connective between two filters of a group. {@code AND} binds tighter than {@code OR}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.Operator), MIT License.
 */
public enum Operator {
	AND("AND"),
	OR("OR");

	private final String text;

	Operator(String text) {
		this.text = text;
	}

	/** The text used in filter queries. */
	public String text() {
		return text;
	}

	/** Returns the operator for the exact query text, or {@code null}. */
	public static Operator fromText(String text) {
		for (Operator o : values()) {
			if (o.text.equals(text)) {
				return o;
			}
		}
		return null;
	}

	@Override
	public String toString() {
		return text;
	}
}
