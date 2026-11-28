package de.mcaseserver.web.config;

import java.util.List;

/**
 * Network section of the panel configuration.
 *
 * @param bindAddress       literal IPv4/IPv6 address to bind (never a host name)
 * @param port              TCP port, 1..65535
 * @param publicBaseUrl     public origin of the panel (scheme, host, optional port) or empty
 * @param allowedHosts      additional accepted {@code Host} values ({@code host} or {@code host:port}, lower case)
 * @param trustedProxies    peers whose forwarding headers are honoured
 * @param ipAllowlist       if non-empty, only these client networks may connect
 * @param allowInsecureHttp allow authentication over plain HTTP from non-loopback clients (strongly discouraged)
 */
public record NetworkConfig(String bindAddress, int port, String publicBaseUrl, List<String> allowedHosts,
		List<Cidr> trustedProxies, List<Cidr> ipAllowlist, boolean allowInsecureHttp) {

	public NetworkConfig {
		allowedHosts = List.copyOf(allowedHosts);
		trustedProxies = List.copyOf(trustedProxies);
		ipAllowlist = List.copyOf(ipAllowlist);
	}

	public static NetworkConfig defaults() {
		return new NetworkConfig("127.0.0.1", 8124, "", List.of(), List.of(), List.of(), false);
	}
}
