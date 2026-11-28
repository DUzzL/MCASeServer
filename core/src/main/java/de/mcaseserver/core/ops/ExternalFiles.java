package de.mcaseserver.core.ops;

import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The external chunk files ({@code c.<x>.<z>.mcc}) of region folders, listed once per folder and then served from
 * memory. An instance belongs to one operation object, which is meant to be short-lived (one job).
 */
final class ExternalFiles {
	private static final Pattern MCC_NAME = Pattern.compile("^c\\.(-?\\d{1,8})\\.(-?\\d{1,8})\\.mcc$");

	private final Map<Path, Map<Long, Path>> cache = new HashMap<>();

	/** Existing external files of the chunks of one region in a folder. */
	List<Path> inRegion(Path folder, RegionCoord region) throws IOException {
		Map<Long, Path> map = list(folder);
		List<Path> result = new ArrayList<>();
		if (map.isEmpty()) {
			return result;
		}
		for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
			Path path = map.get(key(region.x() * 32 + (i & 31), region.z() * 32 + (i >> 5)));
			if (path != null) {
				result.add(path);
			}
		}
		return result;
	}

	private Map<Long, Path> list(Path folder) throws IOException {
		Map<Long, Path> cached = cache.get(folder);
		if (cached != null) {
			return cached;
		}
		Map<Long, Path> map = new HashMap<>();
		if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
			try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder, "c.*.mcc")) {
				for (Path file : stream) {
					Matcher m = MCC_NAME.matcher(file.getFileName().toString());
					if (m.matches() && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
						map.put(key(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))), file);
					}
				}
			}
		}
		cache.put(folder, map);
		return map;
	}

	private static long key(int chunkX, int chunkZ) {
		return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
	}
}
