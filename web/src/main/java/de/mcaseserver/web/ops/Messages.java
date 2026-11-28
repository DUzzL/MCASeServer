package de.mcaseserver.web.ops;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Helpers for messages that reach the panel. */
public final class Messages {
	/** Absolute Windows or POSIX paths (up to the next whitespace, quote or colon followed by a space). */
	private static final Pattern ABSOLUTE_PATH = Pattern.compile("(?<![\\w.])(?:[A-Za-z]:[\\\\/]|/)[^\\s\"']*");

	private Messages() {
	}

	/** Replaces absolute file system paths by their last element, so server paths are not shown to operators. */
	public static String redactPaths(String message) {
		if (message == null) {
			return "";
		}
		Matcher m = ABSOLUTE_PATH.matcher(message);
		StringBuilder out = new StringBuilder();
		while (m.find()) {
			String path = m.group();
			String trimmed = path.replaceAll("[\\\\/]+$", "");
			int cut = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
			m.appendReplacement(out, Matcher.quoteReplacement(cut < 0 ? trimmed : trimmed.substring(cut + 1)));
		}
		m.appendTail(out);
		return out.toString();
	}
}
