package de.mcaseserver.web.http;

import java.net.InetAddress;

/** Parsing of literal IP addresses without any DNS lookup. */
final class IpLiterals {
	private IpLiterals() {
	}

	/** Parses an IPv4 or IPv6 literal (optionally in brackets); returns null for anything else, never resolves names. */
	static InetAddress parse(String text) {
		if (text == null || text.isEmpty() || text.length() > 64) {
			return null;
		}
		String value = text.startsWith("[") && text.endsWith("]") ? text.substring(1, text.length() - 1) : text;
		try {
			return InetAddress.ofLiteral(value);
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	static boolean isLoopback(InetAddress address) {
		return address != null && address.isLoopbackAddress();
	}
}
