package de.mcaseserver.web.http;

import de.mcaseserver.web.config.Cidr;
import java.util.List;

/**
 * Network and transport settings of the panel's HTTP server (derived from the panel configuration).
 *
 * @param bindAddress         literal IP address to bind
 * @param port                TCP port
 * @param publicBaseUrl       public URL of the panel or empty
 * @param allowedHosts        additional allowed {@code Host} values ({@code host} or {@code host:port}), lower case
 * @param trustedProxies      peers whose {@code X-Forwarded-*} headers are honoured
 * @param ipAllowlist         if non-empty, only these client IPs may connect
 * @param allowInsecureHttp   allow authentication over plain HTTP from non-loopback clients (strongly discouraged)
 * @param tlsEnabled          whether the server terminates TLS itself
 * @param hsts                send {@code Strict-Transport-Security} on secure responses
 * @param maxConnections      global connection limit
 * @param maxConnectionsPerIp per-peer connection limit
 * @param maxJsonBodyBytes    limit for request bodies
 * @param workerThreads       Netty worker threads
 * @param maxConcurrentRequests concurrently executing request handlers
 * @param largeBodyPaths      POST paths that accept bodies up to {@code maxLargeBodyBytes} (e.g. selection uploads)
 * @param maxLargeBodyBytes   body limit for {@code largeBodyPaths}; at most two such bodies are received at a time
 */
public record HttpSettings(String bindAddress, int port, String publicBaseUrl, List<String> allowedHosts,
		List<Cidr> trustedProxies, List<Cidr> ipAllowlist, boolean allowInsecureHttp, boolean tlsEnabled, boolean hsts,
		int maxConnections, int maxConnectionsPerIp, int maxJsonBodyBytes, int workerThreads, int maxConcurrentRequests,
		java.util.Set<String> largeBodyPaths, int maxLargeBodyBytes) {

	public HttpSettings(String bindAddress, int port, String publicBaseUrl, List<String> allowedHosts,
			List<Cidr> trustedProxies, List<Cidr> ipAllowlist, boolean allowInsecureHttp, boolean tlsEnabled, boolean hsts,
			int maxConnections, int maxConnectionsPerIp, int maxJsonBodyBytes, int workerThreads,
			int maxConcurrentRequests) {
		this(bindAddress, port, publicBaseUrl, allowedHosts, trustedProxies, ipAllowlist, allowInsecureHttp, tlsEnabled,
				hsts, maxConnections, maxConnectionsPerIp, maxJsonBodyBytes, workerThreads, maxConcurrentRequests,
				java.util.Set.of(), maxJsonBodyBytes);
	}

	public HttpSettings {
		allowedHosts = List.copyOf(allowedHosts);
		trustedProxies = List.copyOf(trustedProxies);
		ipAllowlist = List.copyOf(ipAllowlist);
		largeBodyPaths = java.util.Set.copyOf(largeBodyPaths);
		maxLargeBodyBytes = Math.max(maxLargeBodyBytes, maxJsonBodyBytes);
	}
}
