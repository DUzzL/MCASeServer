package de.mcaseserver.core.region;

/**
 * A problem found while reading one chunk slot of a region file. Problems are reported, never repaired silently.
 *
 * @param index  chunk index inside the region (0..1023), or -1 for problems affecting the whole file
 * @param kind   category
 * @param detail human-readable detail without payload content
 */
public record ChunkProblem(int index, Kind kind, String detail) {
	public enum Kind {
		/** File shorter than the 8 KiB header. */
		HEADER_TRUNCATED,
		/** Sector offset points into the header. */
		SECTOR_IN_HEADER,
		/** Offset set but sector count is zero. */
		ZERO_SECTORS,
		/** Sectors start or end beyond the end of the file. */
		OUT_OF_BOUNDS,
		/** Sector range shared with another chunk. */
		OVERLAP,
		/** Chunk length field is zero, negative or larger than its sectors. */
		BAD_LENGTH,
		/** Unknown compression id. */
		UNKNOWN_COMPRESSION,
		/** Custom compression (id 127); cannot be decoded. */
		CUSTOM_COMPRESSION,
		/** External .mcc file is missing, not a regular file, or too large. */
		EXTERNAL_UNAVAILABLE,
		/** Decompression failed. */
		DECOMPRESSION_FAILED,
		/** Decompressed data exceeds the configured limit. */
		TOO_LARGE,
		/** Decompressed data is not valid NBT. */
		NBT_INVALID,
		/** I/O error while reading the file. */
		IO_ERROR
	}
}
