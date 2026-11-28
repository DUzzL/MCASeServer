package de.mcaseserver.core.region;

import de.mcaseserver.core.nbt.NbtLimits;

/**
 * Limits for reading region data.
 *
 * @param maxExternalBytes     maximum size of an external .mcc file
 * @param maxDecompressedBytes maximum decompressed size of one chunk
 * @param nbt                  NBT decoding limits
 */
public record RegionReadLimits(long maxExternalBytes, int maxDecompressedBytes, NbtLimits nbt) {
	public static final RegionReadLimits DEFAULT = new RegionReadLimits(64L << 20, 32 << 20, NbtLimits.DEFAULT);

	public RegionReadLimits {
		if (maxExternalBytes < 1 || maxExternalBytes > Integer.MAX_VALUE - 8) {
			throw new IllegalArgumentException("maxExternalBytes out of range");
		}
		if (maxDecompressedBytes < 1 || maxDecompressedBytes > Integer.MAX_VALUE - 8) {
			throw new IllegalArgumentException("maxDecompressedBytes out of range");
		}
		if (nbt == null) {
			throw new IllegalArgumentException("nbt limits required");
		}
	}
}
