package de.mcaseserver.web.config;

/**
 * Immutable panel configuration (file {@code config/mcaseserver.json}); see docs/architecture.md section 12.
 *
 * @param enabled    {@code false} keeps the panel port closed
 * @param network    bind address, proxies, allowlists
 * @param tls        built-in TLS
 * @param auth       authentication
 * @param sessions   session lifetimes
 * @param rateLimits connection and login limits
 * @param limits     resource limits
 * @param write      write operation settings
 * @param features   optional features
 * @param jobs       job retention
 * @param paths      file system locations
 * @param audit      audit log
 */
public record PanelConfig(boolean enabled, NetworkConfig network, TlsConfig tls, AuthConfig auth,
		SessionConfig sessions, RateLimitConfig rateLimits, LimitsConfig limits, WriteConfig write,
		FeaturesConfig features, JobsConfig jobs, PathsConfig paths, AuditConfig audit) {

	public static PanelConfig defaults() {
		return new PanelConfig(true, NetworkConfig.defaults(), TlsConfig.defaults(), AuthConfig.defaults(),
			SessionConfig.defaults(), RateLimitConfig.defaults(), LimitsConfig.defaults(), WriteConfig.defaults(),
			FeaturesConfig.defaults(), JobsConfig.defaults(), PathsConfig.defaults(), AuditConfig.defaults());
	}

	/** Returns a copy with the given {@code enabled} flag. */
	public PanelConfig withEnabled(boolean value) {
		return new PanelConfig(value, network, tls, auth, sessions, rateLimits, limits, write, features, jobs, paths,
			audit);
	}
}
