package de.mcaseserver.core.region;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NamedTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.nbt.NbtWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;

/**
 * Serializes a complete region file: header plus densely packed chunk sectors in index order, each chunk padded to
 * whole sectors. Chunks needing more than {@link RegionFormat#MAX_INTERNAL_SECTORS} sectors are written to an external
 * sink (the .mcc file) and replaced by a one-sector stub, exactly like vanilla.
 *
 * <p>This class only produces bytes; atomic placement on disk is the job of the transaction layer.
 */
public final class RegionFileWriter {

	/**
	 * Content of one slot.
	 *
	 * @param compression compression of {@code data}
	 * @param data        compressed chunk stream (without chunk header)
	 * @param timestamp   slot timestamp in epoch seconds
	 */
	// The array is shared, not copied, to avoid duplicating chunk data; treat it as read-only.
	@SuppressWarnings("ArrayRecordComponent")
	public record Slot(CompressionType compression, byte[] data, int timestamp) {
		public Slot {
			Objects.requireNonNull(compression, "compression");
			Objects.requireNonNull(data, "data");
		}
	}

	/** Receives the stream of a chunk that must be stored externally. */
	@FunctionalInterface
	public interface ExternalSink {
		void write(int index, byte[] data) throws IOException;
	}

	private RegionFileWriter() {
	}

	/** Encodes and compresses a chunk root compound into a slot. */
	public static Slot encode(CompoundTag root, CompressionType compression, int timestamp, NbtLimits limits) {
		byte[] nbt = NbtWriter.toBytes(new NamedTag("", root), limits);
		return new Slot(compression, ChunkCompression.compress(compression, nbt), timestamp);
	}

	/**
	 * Writes a region file.
	 *
	 * @param slots    exactly 1024 entries; {@code null} means empty slot
	 * @param out      destination of the region file bytes
	 * @param external destination for oversized chunks; may be {@code null} only if no chunk is oversized
	 * @return number of chunks written externally
	 */
	public static int write(Slot[] slots, OutputStream out, ExternalSink external) throws IOException {
		if (slots.length != RegionFormat.CHUNKS_PER_REGION) {
			throw new IllegalArgumentException("expected 1024 slots");
		}
		byte[] header = new byte[RegionFormat.HEADER_BYTES];
		int[] sectorCounts = new int[RegionFormat.CHUNKS_PER_REGION];
		boolean[] isExternal = new boolean[RegionFormat.CHUNKS_PER_REGION];
		int nextSector = 2;
		int externalCount = 0;
		for (int i = 0; i < slots.length; i++) {
			Slot slot = slots[i];
			if (slot == null) {
				continue;
			}
			if (slot.compression() == CompressionType.CUSTOM) {
				throw new IllegalArgumentException("custom compression cannot be written (slot " + i + ")");
			}
			long size = (long) RegionFormat.CHUNK_HEADER_BYTES + slot.data().length;
			int sectors = (int) ((size + RegionFormat.SECTOR_BYTES - 1) / RegionFormat.SECTOR_BYTES);
			if (sectors > RegionFormat.MAX_INTERNAL_SECTORS) {
				if (external == null) {
					throw new IOException("chunk " + i + " needs an external file but no sink was given");
				}
				isExternal[i] = true;
				externalCount++;
				sectors = 1;
			}
			sectorCounts[i] = sectors;
			putInt(header, i * 4, (nextSector << 8) | sectors);
			putInt(header, RegionFormat.SECTOR_BYTES + i * 4, slot.timestamp());
			nextSector += sectors;
			if (nextSector >= (1 << 24)) {
				throw new IOException("region exceeds the maximum sector offset");
			}
		}
		out.write(header);
		byte[] chunkHeader = new byte[RegionFormat.CHUNK_HEADER_BYTES];
		for (int i = 0; i < slots.length; i++) {
			Slot slot = slots[i];
			if (slot == null) {
				continue;
			}
			int written;
			if (isExternal[i]) {
				external.write(i, slot.data());
				putInt(chunkHeader, 0, 1);
				chunkHeader[4] = (byte) (slot.compression().id() | RegionFormat.EXTERNAL_FLAG);
				out.write(chunkHeader);
				written = RegionFormat.CHUNK_HEADER_BYTES;
			} else {
				putInt(chunkHeader, 0, slot.data().length + 1);
				chunkHeader[4] = (byte) slot.compression().id();
				out.write(chunkHeader);
				out.write(slot.data());
				written = RegionFormat.CHUNK_HEADER_BYTES + slot.data().length;
			}
			int padding = sectorCounts[i] * RegionFormat.SECTOR_BYTES - written;
			out.write(new byte[padding]);
		}
		out.flush();
		return externalCount;
	}

	private static void putInt(byte[] b, int off, int value) {
		b[off] = (byte) (value >>> 24);
		b[off + 1] = (byte) (value >>> 16);
		b[off + 2] = (byte) (value >>> 8);
		b[off + 3] = (byte) value;
	}
}
