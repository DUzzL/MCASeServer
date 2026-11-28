package de.mcaseserver.web.auth;

/**
 * Resolved client of a request.
 *
 * @param ip         client IP after trusted-proxy resolution
 * @param proxyChain forwarding chain as received (for audit only), may be empty
 * @param userAgent  raw User-Agent header, may be empty
 */
public record ClientInfo(String ip, String proxyChain, String userAgent) {
	public static ClientInfo of(String ip) {
		return new ClientInfo(ip, "", "");
	}
}
