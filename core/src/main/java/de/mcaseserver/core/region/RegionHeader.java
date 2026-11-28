package de.mcaseserver.core.region;

import de.mcaseserver.core.region.ChunkProblem.Kind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Parsed and validated 8 KiB region header: 1024 location entries (3-byte sector offset, 1-byte sector count) followed
 * by 1024 big-endian timestamps.
 */
public final class RegionHeader {
	private final int[] locations;
	private final int[] timestamps;
	private final boolean[] usable;
	private final List<ChunkProblem> problems;

	private RegionHeader(int[] locations, int[] timestamps, boolean[] usable, List<ChunkProblem> problems) {
		this.locations = locations;
		this.timestamps = timestamps;
		this.usable = usable;
		this.problems = problems;
	}

	/**
	 * Parses a header and validates every slot against the file size. Slots whose sectors point into the header, have
	 * zero length, lie outside the file or overlap with another slot are marked unusable and reported.
	 *
	 * @param header   the first {@link RegionFormat#HEADER_BYTES} bytes of the file
	 * @param fileSize total file size in bytes
	 */
	public static RegionHeader parse(byte[] header, long fileSize) {
		if (header.length < RegionFormat.HEADER_BYTES) {
			throw new IllegalArgumentException("header must be " + RegionFormat.HEADER_BYTES + " bytes");
		}
		int n = RegionFormat.CHUNKS_PER_REGION;
		int[] locations = new int[n];
		int[] timestamps = new int[n];
		for (int i = 0; i < n; i++) {
			locations[i] = readInt(header, i * 4);
			timestamps[i] = readInt(header, RegionFormat.SECTOR_BYTES + i * 4);
		}
		boolean[] usable = new boolean[n];
		List<ChunkProblem> problems = new ArrayList<>();
		long fileSectors = (fileSize + RegionFormat.SECTOR_BYTES - 1) / RegionFormat.SECTOR_BYTES;

		List<int[]> ranges = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			int location = locations[i];
			if (location == 0) {
				continue;
			}
			int sector = location >>> 8;
			int count = location & 0xFF;
			if (sector < 2) {
				problems.add(new ChunkProblem(i, Kind.SECTOR_IN_HEADER, "sector " + sector + " overlaps the header"));
			} else if (count == 0) {
				problems.add(new ChunkProblem(i, Kind.ZERO_SECTORS, "sector count is zero"));
			} else if ((long) sector + count > fileSectors) {
				problems.add(new ChunkProblem(i, Kind.OUT_OF_BOUNDS,
						"sectors " + sector + "+" + count + " exceed file size of " + fileSectors + " sectors"));
			} else {
				usable[i] = true;
				ranges.add(new int[] {sector, sector + count, i});
			}
		}

		// Overlap detection without allocating per-sector state: sort by start sector and compare neighbours.
		ranges.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[2], b[2]));
		int maxEnd = -1;
		int maxEndIndex = -1;
		for (int[] range : ranges) {
			if (range[0] < maxEnd) {
				markOverlap(usable, problems, range[2], maxEndIndex);
				markOverlap(usable, problems, maxEndIndex, range[2]);
			}
			if (range[1] > maxEnd) {
				maxEnd = range[1];
				maxEndIndex = range[2];
			}
		}
		problems.sort((a, b) -> Integer.compare(a.index(), b.index()));
		return new RegionHeader(locations, timestamps, usable, Collections.unmodifiableList(problems));
	}

	private static void markOverlap(boolean[] usable, List<ChunkProblem> problems, int index, int other) {
		if (usable[index]) {
			usable[index] = false;
			problems.add(new ChunkProblem(index, Kind.OVERLAP, "sectors overlap with chunk index " + other));
		}
	}

	private static int readInt(byte[] b, int off) {
		return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
	}

	/** True if the slot has a location entry at all (valid or not). */
	public boolean isAllocated(int index) {
		return locations[index] != 0;
	}

	/** True if the slot is allocated and passed validation. */
	public boolean isUsable(int index) {
		return usable[index];
	}

	public int sectorOffset(int index) {
		return locations[index] >>> 8;
	}

	public int sectorCount(int index) {
		return locations[index] & 0xFF;
	}

	/** Last-modified time of the slot in epoch seconds (0 if never written). */
	public int timestamp(int index) {
		return timestamps[index];
	}

	public int allocatedCount() {
		int count = 0;
		for (int location : locations) {
			if (location != 0) {
				count++;
			}
		}
		return count;
	}

	/** Header-level problems, sorted by chunk index. */
	public List<ChunkProblem> problems() {
		return problems;
	}

	@Override
	public String toString() {
		return "RegionHeader[allocated=" + allocatedCount() + ", problems=" + problems.size() + "]";
	}

	@Override
	public boolean equals(Object o) {
		return o instanceof RegionHeader other && Arrays.equals(locations, other.locations)
				&& Arrays.equals(timestamps, other.timestamps);
	}

	@Override
	public int hashCode() {
		return 31 * Arrays.hashCode(locations) + Arrays.hashCode(timestamps);
	}
}
