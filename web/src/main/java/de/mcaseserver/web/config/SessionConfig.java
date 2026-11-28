package de.mcaseserver.web.config;

/**
 * Session lifetime limits.
 *
 * @param idleTimeoutMinutes 1..1440
 * @param maxLifetimeMinutes at least the idle timeout, at most 10080
 * @param maxPerAccount      concurrent sessions per account, 1..20
 */
public record SessionConfig(int idleTimeoutMinutes, int maxLifetimeMinutes, int maxPerAccount) {

	public static SessionConfig defaults() {
		return new SessionConfig(30, 480, 3);
	}
}
