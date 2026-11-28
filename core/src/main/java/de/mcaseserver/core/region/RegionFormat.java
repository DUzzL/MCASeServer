package de.mcaseserver.core.region;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Constants and file naming of the Anvil region format (vanilla {@code RegionFile}). */
public final class RegionFormat {
	public static final int SECTOR_BYTES = 4096;
	public static final int HEADER_BYTES = 2 * SECTOR_BYTES;
	public static final int CHUNKS_PER_REGION = 1024;
	/** Chunk header: 4-byte length (counting the compression byte) followed by the compression byte. */
	public static final int CHUNK_HEADER_BYTES = 5;
	public static final int EXTERNAL_FLAG = 128;
	/** Vanilla moves a chunk to an external .mcc file once it needs 256 or more sectors. */
	public static final int MAX_INTERNAL_SECTORS = 255;

	/** Region coordinates are bounded by the world border (±30,000,000 blocks) with one region of slack. */
	public static final int MAX_REGION_COORD = 30_000_000 / 512 + 1;

	// Canonical decimal only (no leading zeros, no "-0"), so every region has exactly one file name.
	private static final Pattern REGION_NAME_CANONICAL =
			Pattern.compile("^r\\.(0|-?[1-9]\\d{0,5})\\.(0|-?[1-9]\\d{0,5})\\.mca$");

	private RegionFormat() {
	}

	/** Chunk index inside a region for absolute or relative chunk coordinates. */
	public static int chunkIndex(int chunkX, int chunkZ) {
		return (chunkX & 31) + (chunkZ & 31) * 32;
	}

	public static String regionFileName(int regionX, int regionZ) {
		checkRegionCoord(regionX, regionZ);
		return "r." + regionX + "." + regionZ + ".mca";
	}

	/** External chunk file name for absolute chunk coordinates. */
	public static String externalFileName(int chunkX, int chunkZ) {
		return "c." + chunkX + "." + chunkZ + ".mcc";
	}

	/**
	 * Parses a region file name strictly. Returns {@code null} for anything that is not exactly {@code r.<x>.<z>.mca}
	 * with in-range coordinates.
	 */
	public static int[] parseRegionFileName(String fileName) {
		Matcher m = REGION_NAME_CANONICAL.matcher(fileName);
		if (!m.matches()) {
			return null;
		}
		int x = Integer.parseInt(m.group(1));
		int z = Integer.parseInt(m.group(2));
		if (!isValidRegionCoord(x, z)) {
			return null;
		}
		return new int[] {x, z};
	}

	public static boolean isValidRegionCoord(int regionX, int regionZ) {
		// Explicit bounds: Math.abs(Integer.MIN_VALUE) is negative and would pass an abs-based check.
		return regionX >= -MAX_REGION_COORD && regionX <= MAX_REGION_COORD
				&& regionZ >= -MAX_REGION_COORD && regionZ <= MAX_REGION_COORD;
	}

	static void checkRegionCoord(int regionX, int regionZ) {
		if (!isValidRegionCoord(regionX, regionZ)) {
			throw new IllegalArgumentException("region coordinates out of range: " + regionX + ", " + regionZ);
		}
	}
}
