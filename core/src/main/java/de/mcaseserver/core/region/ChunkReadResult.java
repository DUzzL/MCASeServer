package de.mcaseserver.core.region;

import de.mcaseserver.core.nbt.CompoundTag;

/** Outcome of reading one chunk slot. */
public sealed interface ChunkReadResult {

	/** The slot is empty. */
	record Absent() implements ChunkReadResult {
	}

	/** The slot could not be read; see {@link ChunkProblem}. */
	record Failed(ChunkProblem problem) implements ChunkReadResult {
	}

	/**
	 * Compressed chunk stream exactly as stored, for raw copies that must preserve data byte for byte.
	 *
	 * @param compression compression of the stream
	 * @param external    true if the stream came from an external .mcc file
	 * @param data        compressed stream without the 5-byte chunk header
	 * @param timestamp   slot timestamp in epoch seconds
	 */
	// The array is shared, not copied, to avoid duplicating up to 1 MiB per chunk; treat it as read-only.
	@SuppressWarnings("ArrayRecordComponent")
	record Raw(CompressionType compression, boolean external, byte[] data, int timestamp) implements ChunkReadResult {
	}

	/** Successfully decoded chunk. */
	record Decoded(CompoundTag root, CompressionType compression, boolean external, int timestamp)
			implements ChunkReadResult {
	}
}
