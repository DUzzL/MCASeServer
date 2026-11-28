package de.mcaseserver.web.world;

import java.nio.file.Path;
import java.util.Objects;

/**
 * A dimension as reported by the server.
 *
 * @param id        resource id, e.g. {@code minecraft:overworld}
 * @param directory storage folder of the dimension (contains {@code region}, {@code entities}, {@code poi})
 */
public record DimensionInfo(String id, Path directory) {
	public DimensionInfo {
		Objects.requireNonNull(id, "id");
		Objects.requireNonNull(directory, "directory");
	}
}
