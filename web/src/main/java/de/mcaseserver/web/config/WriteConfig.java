package de.mcaseserver.web.config;

/**
 * Settings for write operations.
 *
 * @param unloadTimeoutSeconds seconds to wait for chunks to unload, 5..600
 * @param kickMessage          message shown to kicked players, at most 256 characters; empty = built-in text
 */
public record WriteConfig(int unloadTimeoutSeconds, String kickMessage) {

	public static WriteConfig defaults() {
		return new WriteConfig(60, "");
	}
}
