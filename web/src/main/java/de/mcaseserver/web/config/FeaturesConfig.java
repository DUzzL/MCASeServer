package de.mcaseserver.web.config;

/**
 * Optional features.
 *
 * @param unsafeScripts enable script filters and field changers; grants code execution on the host. Only settable
 *                      in the configuration file.
 */
public record FeaturesConfig(boolean unsafeScripts) {

	public static FeaturesConfig defaults() {
		return new FeaturesConfig(false);
	}
}
