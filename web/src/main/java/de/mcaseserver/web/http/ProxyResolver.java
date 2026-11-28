package de.mcaseserver.web.http;

import de.mcaseserver.web.auth.ClientInfo;
import de.mcaseserver.web.config.Cidr;
import java.net.InetAddress;
import java.util.List;
import java.util.Locale;

/**
 * Resolves the real client of a request. Forwarding headers are honoured only when the direct peer is a configured
 * trusted proxy; otherwise they are ignored (and only reported as present).
 */
final class ProxyResolver {
	private static final int MAX_CHAIN = 16;

	private final List<Cidr> trusted;

	ProxyResolver(List<Cidr> trusted) {
		this.trusted = trusted;
	}

	boolean isTrusted(InetAddress address) {
		for (Cidr cidr : trusted) {
			if (cidr.contains(address)) {
				return true;
			}
		}
		return false;
	}

	/** Fills client, secure and forwarded on the request. */
	void resolve(Request request) {
		boolean forwarded = request.hasHeader("x-forwarded-for") || request.hasHeader("x-forwarded-proto")
				|| request.hasHeader("x-forwarded-host") || request.hasHeader("forwarded");
		InetAddress peer = request.peer();
		String userAgent = request.header("user-agent");
		userAgent = userAgent == null ? "" : userAgent;
		if (!isTrusted(peer)) {
			request.resolved(new ClientInfo(peer.getHostAddress(), "", userAgent), request.tls(), forwarded);
			return;
		}
		// Trusted proxy: the client is the right-most address in X-Forwarded-For that is not itself a trusted proxy.
		// Keep only the right-most entries: everything left of them was written by the (untrusted) client side.
		java.util.ArrayDeque<String> chain = new java.util.ArrayDeque<>();
		for (String header : request.headers("x-forwarded-for")) {
			for (String part : header.split(",", -1)) {
				String trimmed = part.trim();
				if (!trimmed.isEmpty()) {
					chain.addLast(trimmed);
					if (chain.size() > MAX_CHAIN) {
						chain.removeFirst();
					}
				}
			}
		}
		String clientIp = peer.getHostAddress();
		for (java.util.Iterator<String> it = chain.descendingIterator(); it.hasNext();) {
			InetAddress candidate = IpLiterals.parse(it.next());
			if (candidate == null) {
				// Unparseable entry: stop here and attribute the request to the last trustworthy hop.
				break;
			}
			clientIp = candidate.getHostAddress();
			if (!isTrusted(candidate)) {
				break;
			}
		}
		boolean secure = request.tls();
		List<String> protos = request.headers("x-forwarded-proto");
		if (!protos.isEmpty()) {
			String last = protos.get(protos.size() - 1);
			String[] parts = last.split(",", -1);
			secure = parts[parts.length - 1].trim().toLowerCase(Locale.ROOT).equals("https");
		}
		request.resolved(new ClientInfo(clientIp, String.join(", ", chain), userAgent), secure, forwarded);
	}
}
