package de.mcaseserver.core.change;

/** Quoting rules of the change text. */
final class ChangeText {
	private ChangeText() {
	}

	/** Characters of a value that the original parser accepts without quotes. */
	private static boolean isPlainChar(char c) {
		return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '+';
	}

	/**
	 * Characters this parser accepts without quotes: the original set plus those that occur in ids and numbers
	 * ({@code _ : . /}). Text written by {@link #render} only uses the original set unquoted, so that it is also valid
	 * for the original.
	 */
	static boolean isLenientChar(char c) {
		return isPlainChar(c) || c == '_' || c == ':' || c == '.' || c == '/';
	}

	/** The value bare if it consists only of plain characters, else in double quotes with escaped quotes. */
	static String render(String value) {
		boolean plain = !value.isEmpty();
		for (int i = 0; plain && i < value.length(); i++) {
			plain = isPlainChar(value.charAt(i));
		}
		if (plain) {
			return value;
		}
		StringBuilder sb = new StringBuilder(value.length() + 2).append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '"' || c == '\\') {
				sb.append('\\');
			}
			sb.append(c);
		}
		return sb.append('"').toString();
	}
}
