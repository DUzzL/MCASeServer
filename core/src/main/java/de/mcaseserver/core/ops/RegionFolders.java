package de.mcaseserver.core.ops;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * The three region-format folders of one dimension. All world operations treat a region coordinate as one unit across
 * these folders (chunk data, entities, points of interest).
 */
public record RegionFolders(Path region, Path entities, Path poi) {
	public RegionFolders {
		Objects.requireNonNull(region, "region");
		Objects.requireNonNull(entities, "entities");
		Objects.requireNonNull(poi, "poi");
	}

	public List<Path> all() {
		return List.of(region, entities, poi);
	}
}
