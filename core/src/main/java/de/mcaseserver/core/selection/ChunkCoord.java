package de.mcaseserver.core.selection;

/**
 * Absolute chunk coordinate.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.util.point.Point2i chunk helpers), MIT License.
 */
public record ChunkCoord(int x, int z) {
	/**
	 * Chunk limits are derived from the region limits so that every chunk of a valid region is valid; otherwise a
	 * region-level selection could contain chunks that the CSV reader rejects.
	 */
	public static final int MIN = -RegionCoord.MAX_ABS * 32;
	public static final int MAX = RegionCoord.MAX_ABS * 32 + 31;

	/** Packs a chunk coordinate into one long: x in the high 32 bits, z in the low 32 bits. */
	public static long pack(int x, int z) {
		return ((long) x << 32) | (z & 0xFFFFFFFFL);
	}

	public static ChunkCoord fromKey(long key) {
		return new ChunkCoord((int) (key >> 32), (int) key);
	}

	public long key() {
		return pack(x, z);
	}

	/** The region that contains this chunk (also correct for negative coordinates). */
	public RegionCoord region() {
		return new RegionCoord(x >> 5, z >> 5);
	}

	/** Index of this chunk inside its region, 0..1023: {@code (x & 31) + (z & 31) * 32}. */
	public int index() {
		return indexOf(x, z);
	}

	static int indexOf(int x, int z) {
		return (x & 31) + (z & 31) * 32;
	}

	/** True if the coordinate lies within the world border limits. */
	public boolean isInWorld() {
		return inWorld(x, z);
	}

	static boolean inWorld(int x, int z) {
		return x >= MIN && x <= MAX && z >= MIN && z <= MAX;
	}
}
