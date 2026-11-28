package de.mcaseserver.web.world;

import de.mcaseserver.core.filter.FilterContext.PlayerPoint;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.nbt.NbtReader;
import de.mcaseserver.core.nbt.Tag;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Reads saved player positions and respawn points from the world's {@code players/data/<uuid>.dat} files (gzip NBT).
 * Unreadable or oversized files are skipped; the result is used for the PlayerLocation and PlayerSpawn filters only.
 */
public final class PlayerDataFiles {
	private static final Pattern FILE = Pattern.compile(
			"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.dat$");
	private static final int MAX_FILE_BYTES = 4 << 20;
	private static final int MAX_FILES = 100_000;
	private static final String OVERWORLD = "minecraft:overworld";

	/** Positions and respawn points per player. */
	public record Players(Map<UUID, PlayerPoint> locations, Map<UUID, PlayerPoint> spawns) {
	}

	private PlayerDataFiles() {
	}

	public static Players read(Path playerDataDir) {
		Map<UUID, PlayerPoint> locations = new HashMap<>();
		Map<UUID, PlayerPoint> spawns = new HashMap<>();
		if (!Files.isDirectory(playerDataDir, LinkOption.NOFOLLOW_LINKS)) {
			return new Players(locations, spawns);
		}
		int count = 0;
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(playerDataDir)) {
			for (Path file : stream) {
				String name = file.getFileName().toString();
				if (!FILE.matcher(name).matches() || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
						|| ++count > MAX_FILES) {
					continue;
				}
				UUID uuid = UUID.fromString(name.substring(0, name.length() - ".dat".length()));
				try {
					CompoundTag root = load(file);
					PlayerPoint location = location(root);
					if (location != null) {
						locations.put(uuid, location);
					}
					PlayerPoint spawn = spawn(root);
					if (spawn != null) {
						spawns.put(uuid, spawn);
					}
				} catch (IOException | RuntimeException e) {
					// A damaged player file only drops that player from the filter.
				}
			}
		} catch (IOException e) {
			// No player data available.
		}
		return new Players(locations, spawns);
	}

	private static CompoundTag load(Path file) throws IOException {
		if (Files.size(file) > MAX_FILE_BYTES) {
			throw new IOException("player file too large");
		}
		try (InputStream in = new GZIPInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS))) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[8192];
			int read;
			while ((read = in.read(buffer)) > 0) {
				out.write(buffer, 0, read);
				if (out.size() > MAX_FILE_BYTES * 4) {
					throw new IOException("player file expands too much");
				}
			}
			return (CompoundTag) NbtReader.readCompoundRoot(out.toByteArray(), NbtLimits.DEFAULT).tag();
		}
	}

	/** {@code Pos} (three doubles) and {@code Dimension}. */
	static PlayerPoint location(CompoundTag root) {
		ListTag pos = root.getList("Pos");
		if (pos == null || pos.size() != 3 || !(pos.get(0) instanceof Tag.NumberTag x)
				|| !(pos.get(2) instanceof Tag.NumberTag z)) {
			return null;
		}
		String dimension = root.getString("Dimension", OVERWORLD);
		return point(dimension, x.asDouble(), z.asDouble());
	}

	/** 26.x {@code respawn: {dimension, pos: [I; x, y, z]}}; older {@code SpawnX/SpawnZ/SpawnDimension}. */
	static PlayerPoint spawn(CompoundTag root) {
		CompoundTag respawn = root.getCompound("respawn");
		if (respawn != null) {
			int[] pos = respawn.getIntArray("pos");
			if (pos != null && pos.length == 3) {
				return point(respawn.getString("dimension", OVERWORLD), pos[0], pos[2]);
			}
			return null;
		}
		if (root.get("SpawnX") instanceof Tag.NumberTag x && root.get("SpawnZ") instanceof Tag.NumberTag z) {
			return point(root.getString("SpawnDimension", OVERWORLD), x.asDouble(), z.asDouble());
		}
		return null;
	}

	private static PlayerPoint point(String dimension, double x, double z) {
		if (!Double.isFinite(x) || !Double.isFinite(z) || Math.abs(x) > 3.0e7 || Math.abs(z) > 3.0e7) {
			return null;
		}
		try {
			return PlayerPoint.ofBlock(dimension, (int) Math.floor(x), (int) Math.floor(z));
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	/** Merges saved and live points; live positions win for the same player. */
	public static List<PlayerPoint> merge(Map<UUID, PlayerPoint> saved, Map<UUID, PlayerPoint> live) {
		Map<UUID, PlayerPoint> all = new HashMap<>(saved);
		all.putAll(live);
		return new ArrayList<>(all.values());
	}
}
