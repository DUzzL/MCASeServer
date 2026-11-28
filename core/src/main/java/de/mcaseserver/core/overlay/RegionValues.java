package de.mcaseserver.core.overlay;

import de.mcaseserver.core.selection.ChunkSet;
import java.util.List;
import java.util.Objects;

/**
 * Overlay values of the 1024 chunks of one region, indexed like the region file header ({@code x + 32 * z} of the
 * chunk within the region, see {@code ChunkCoord#index()}).
 *
 * @param status      how the region ended up
 * @param values      the value of every chunk that has one; 0 for the others (read-only: the array is copied in and
 *                    out)
 * @param has         the chunks that have a value; a chunk that is missing, unreadable or not supported for the type
 *                    has none
 * @param unreadable  chunks that exist but could not be read
 * @param unsupported chunks that cannot provide the value of the type (for example {@code #Blocks} before DataVersion
 *                    2834)
 * @param problems    the first few problems as text
 */
@SuppressWarnings("ArrayRecordComponent")
public record RegionValues(Status status, long[] values, ChunkSet has, int unreadable, int unsupported,
		List<String> problems) {
	/** How a region ended up. */
	public enum Status {
		/** The region was scanned (chunks may still be unreadable). */
		OK,
		/** There is no (non-empty) region file for the coordinate. */
		MISSING,
		/** The region file could not be opened or has a truncated header. */
		UNREADABLE,
		/** The computation was cancelled; the values hold the chunks done so far. */
		CANCELLED
	}

	public RegionValues {
		Objects.requireNonNull(status, "status");
		if (values.length != ChunkSet.SIZE) {
			throw new IllegalArgumentException("values must have " + ChunkSet.SIZE + " entries");
		}
		values = values.clone();
		has = has.immutableCopy();
		problems = List.copyOf(problems);
	}

	@Override
	public long[] values() {
		return values.clone();
	}

	/** True if the chunk with this index (0 to 1023) has a value. */
	public boolean hasValue(int index) {
		return has.get(index);
	}

	/** The value of the chunk with this index; 0 if it has none. */
	public long value(int index) {
		return values[index];
	}

	/** Number of chunks that have a value. */
	public int valueCount() {
		return has.size();
	}
}
