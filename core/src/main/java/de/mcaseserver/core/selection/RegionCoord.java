package de.mcaseserver.core.selection;

import java.util.Comparator;
import java.util.Objects;

/**
 * Region coordinate (one region is 32 x 32 chunks).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.util.point.Point2i region helpers), MIT License.
 */
public record RegionCoord(int x, int z) implements Comparable<RegionCoord> {
	/**
	 * Regions must lie within +-MAX_ABS (Minecraft world border of 30 000 000 blocks, plus one region). Single source of
	 * truth is {@link de.mcaseserver.core.region.RegionFormat#MAX_REGION_COORD}.
	 */
	public static final int MAX_ABS = de.mcaseserver.core.region.RegionFormat.MAX_REGION_COORD;

	/** Number of regions per axis inside the world limits. */
	public static final long WORLD_AXIS_COUNT = 2L * MAX_ABS + 1;

	private static final Comparator<RegionCoord> ORDER =
			Comparator.comparingInt(RegionCoord::x).thenComparingInt(RegionCoord::z);

	/** Packs a region coordinate into one long: x in the high 32 bits, z in the low 32 bits. */
	public static long pack(int x, int z) {
		return ((long) x << 32) | (z & 0xFFFFFFFFL);
	}

	public static RegionCoord fromKey(long key) {
		return new RegionCoord((int) (key >> 32), (int) key);
	}

	public long key() {
		return pack(x, z);
	}

	/** The absolute coordinate of the chunk with the given index (0..1023) in this region. */
	public ChunkCoord chunk(int index) {
		Objects.checkIndex(index, ChunkSet.SIZE);
		return new ChunkCoord((x << 5) + (index & 31), (z << 5) + (index >> 5));
	}

	/** True if the coordinate lies within the world border limits. */
	public boolean isInWorld() {
		return inWorld(x, z);
	}

	static boolean inWorld(int x, int z) {
		return x >= -MAX_ABS && x <= MAX_ABS && z >= -MAX_ABS && z <= MAX_ABS;
	}

	/** Orders by x, then z (both signed). Do not order by {@link #key()}, which sorts negative z after positive z. */
	@Override
	public int compareTo(RegionCoord other) {
		return ORDER.compare(this, other);
	}
}
