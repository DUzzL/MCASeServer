package de.mcaseserver.core.ops;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NamedTag;
import de.mcaseserver.core.nbt.NbtException;
import de.mcaseserver.core.nbt.NbtReader;
import de.mcaseserver.core.region.ChunkCompression;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionReadLimits;
import java.io.IOException;
import java.util.List;

/** Reading of single slots for the world operations: raw bytes first, decoding only where needed. */
final class ChunkCodec {
	private ChunkCodec() {
	}

	/**
	 * Reads the compressed stream of an allocated slot.
	 *
	 * @return the stream, or {@code null} after adding a problem (unreadable slot or custom compression)
	 */
	static ChunkReadResult.Raw readRaw(RegionFileReader reader, int index, String what, List<String> problems) {
		ChunkReadResult result = reader.readRaw(index);
		if (result instanceof ChunkReadResult.Raw raw) {
			if (raw.compression() == CompressionType.CUSTOM) {
				problems.add(what + ": custom compression (127) cannot be carried over");
				return null;
			}
			return raw;
		}
		if (result instanceof ChunkReadResult.Failed failed) {
			problems.add(what + ": " + failed.problem().kind() + " (" + failed.problem().detail() + ")");
			return null;
		}
		problems.add(what + ": slot is empty");
		return null;
	}

	/** The result of decoding a stream. */
	record Decoded(CompoundTag root, ChunkReadResult.Raw raw) {
	}

	/**
	 * Decodes a stream to its root compound.
	 *
	 * @return the root, or {@code null} after adding a problem
	 */
	static CompoundTag decode(ChunkReadResult.Raw raw, RegionReadLimits limits, String what, List<String> problems) {
		byte[] nbt;
		try {
			nbt = ChunkCompression.decompress(raw.compression(), raw.data(), 0, raw.data().length,
					limits.maxDecompressedBytes());
		} catch (ChunkCompression.TooLargeException e) {
			problems.add(what + ": TOO_LARGE (" + e.getMessage() + ")");
			return null;
		} catch (IOException e) {
			problems.add(what + ": DECOMPRESSION_FAILED (" + raw.compression() + ")");
			return null;
		}
		try {
			NamedTag root = NbtReader.readCompoundRoot(nbt, limits.nbt());
			return (CompoundTag) root.tag();
		} catch (NbtException e) {
			problems.add(what + ": NBT_INVALID (" + e.getMessage() + ")");
			return null;
		}
	}
}
