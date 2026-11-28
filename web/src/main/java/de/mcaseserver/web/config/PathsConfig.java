package de.mcaseserver.web.config;

import java.util.List;

/**
 * File system locations.
 *
 * @param importRoots directories (relative to the server directory, no {@code ..} segments) that imports may read
 */
public record PathsConfig(List<String> importRoots) {

	public PathsConfig {
		importRoots = List.copyOf(importRoots);
	}

	public static PathsConfig defaults() {
		return new PathsConfig(List.of("mcaseserver/import"));
	}
}
