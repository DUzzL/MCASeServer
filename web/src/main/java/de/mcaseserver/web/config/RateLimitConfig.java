package de.mcaseserver.web.config;

/**
 * Connection and login rate limits (all positive, at most 1 000 000).
 *
 * @param loginPerIpPerMinute login attempts per client address and minute
 * @param maxConnections      simultaneous connections in total
 * @param maxConnectionsPerIp simultaneous connections per client address
 */
public record RateLimitConfig(int loginPerIpPerMinute, int maxConnections, int maxConnectionsPerIp) {

	public static RateLimitConfig defaults() {
		return new RateLimitConfig(5, 128, 16);
	}
}
