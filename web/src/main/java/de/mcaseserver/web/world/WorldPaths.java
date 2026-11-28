package de.mcaseserver.web.world;

import de.mcaseserver.core.region.RegionFormat;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The only way the panel reaches world files. The allowlist is built once from the dimensions the server reports; API
 * input is a dimension id plus integer coordinates, and file names are always computed, never taken from input.
 * Every resolved path is checked against the canonical folder again before use.
 */
public final class WorldPaths {
	/** Sub-folders of a dimension holding region-format files. */
	public enum Kind {
		REGION("region"), ENTITIES("entities"), POI("poi");

		private final String folder;

		Kind(String folder) {
			this.folder = folder;
		}

		public String folder() {
			return folder;
		}
	}

	/** One region file found on disk. */
	public record RegionEntry(int x, int z, long size, long lastModifiedMillis) {
	}

	private record Dimension(String id, Map<Kind, Path> folders) {
	}

	private static final int MAX_LISTED_REGIONS = 500_000;

	private final Map<String, Dimension> dimensions;

	public WorldPaths(Collection<DimensionInfo> infos) {
		Map<String, Dimension> map = new LinkedHashMap<>();
		for (DimensionInfo info : infos) {
			// Canonicalize the dimension folder first: sub-folders may not exist yet, and a lexical fallback for them would
			// keep following an operator symlink on every access.
			Path base = canonical(info.directory());
			Map<Kind, Path> folders = new LinkedHashMap<>();
			for (Kind kind : Kind.values()) {
				folders.put(kind, canonical(base.resolve(kind.folder())));
			}
			map.put(info.id(), new Dimension(info.id(), Map.copyOf(folders)));
		}
		// Keep the server's order (Map.copyOf would not).
		this.dimensions = java.util.Collections.unmodifiableMap(map);
	}

	/** Canonical path if it exists (symlinks of the operator resolved once), else the normalized absolute path. */
	private static Path canonical(Path path) {
		try {
			return path.toRealPath();
		} catch (IOException e) {
			return path.toAbsolutePath().normalize();
		}
	}

	/** Canonical region-format folders of a dimension, or {@code null} if unknown. */
	public de.mcaseserver.core.ops.RegionFolders folders(String dimension) {
		Dimension dim = dimension == null ? null : dimensions.get(dimension);
		if (dim == null) {
			return null;
		}
		return new de.mcaseserver.core.ops.RegionFolders(dim.folders().get(Kind.REGION), dim.folders().get(Kind.ENTITIES),
				dim.folders().get(Kind.POI));
	}

	public boolean hasDimension(String id) {
		return id != null && dimensions.containsKey(id);
	}

	public List<String> dimensionIds() {
		return List.copyOf(dimensions.keySet());
	}

	/**
	 * Path of a region-format file, or {@code null} if the dimension is unknown, the coordinates are outside the world
	 * or the resolved path would leave the allowed folder.
	 */
	public Path regionFile(String dimension, Kind kind, int regionX, int regionZ) {
		Dimension dim = dimension == null ? null : dimensions.get(dimension);
		if (dim == null || !RegionFormat.isValidRegionCoord(regionX, regionZ)) {
			return null;
		}
		Path folder = dim.folders().get(kind);
		Path file = folder.resolve(RegionFormat.regionFileName(regionX, regionZ)).normalize();
		if (!folder.equals(file.getParent())) {
			return null;
		}
		return file;
	}

	/** Lists region files of a dimension folder (regular files with canonical names only, no symlinks). */
	public List<RegionEntry> listRegions(String dimension, Kind kind) throws IOException {
		Dimension dim = dimension == null ? null : dimensions.get(dimension);
		if (dim == null) {
			return List.of();
		}
		Path folder = dim.folders().get(kind);
		if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
			return List.of();
		}
		List<RegionEntry> entries = new ArrayList<>();
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder, "r.*.mca")) {
			for (Path file : stream) {
				int[] coords = RegionFormat.parseRegionFileName(file.getFileName().toString());
				if (coords == null) {
					continue;
				}
				BasicFileAttributes attributes;
				try {
					attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
				} catch (IOException e) {
					continue;
				}
				// Files of only a header contain no chunks (MCA Selector treats them as absent as well).
				if (!attributes.isRegularFile() || attributes.size() <= RegionFormat.HEADER_BYTES) {
					continue;
				}
				entries.add(new RegionEntry(coords[0], coords[1], attributes.size(),
						attributes.lastModifiedTime().toMillis()));
				if (entries.size() >= MAX_LISTED_REGIONS) {
					break;
				}
			}
		}
		return entries;
	}
}
