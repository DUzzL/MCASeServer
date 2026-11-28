package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.selection.ChunkCoord;
import java.util.List;

/**
 * Input of a chunk filter: everything known about one chunk position, with lazy access so that filters that only
 * need the region header never decode NBT.
 *
 * <p>The three parts of a chunk are stored in separate region-format files: the region chunk, the entities chunk
 * and the point-of-interest chunk. Each may be absent. Lazy accessors may throw {@link ChunkUnavailableException}
 * when a part exists but cannot be read; callers (such as {@code FilterRunner}) count such chunks as unreadable.
 *
 * <p>Implementations should cache decoded roots; accessors are called repeatedly. Not required to be thread-safe.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.mca.ChunkData), MIT License.
 */
public interface ChunkData {

	/** How one stored part of a chunk is compressed. */
	record StoredCompression(CompressionType type, boolean external) {
	}

	/** Absolute chunk coordinate of the slot this chunk was read from. */
	ChunkCoord coord();

	/** Last-modified time of the region slot in epoch seconds (from the region file header, 0 if never written). */
	int timestamp();

	/**
	 * Compression of every part that is present (region, entities, poi), without decoding NBT. Empty if no part
	 * exists.
	 */
	List<StoredCompression> storedCompressions();

	/** Decoded root of the region chunk, or {@code null} if absent. */
	CompoundTag region();

	/** Decoded root of the entities chunk, or {@code null} if absent. */
	CompoundTag entities();

	/** Decoded root of the point-of-interest chunk, or {@code null} if absent. */
	CompoundTag poi();

	/**
	 * True if the region file has a chunk at this absolute position, judged by the region header only. Used to find
	 * neighbours of a chunk (border filter); positions in other region files are answered from their headers.
	 */
	boolean chunkGenerated(int chunkX, int chunkZ);
}
