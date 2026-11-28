package de.mcaseserver.core.region;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.region.RegionFileWriter.ExternalSink;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Random;

/** Shared helpers for region tests: synthetic chunks, region encoding and hand-crafted header bytes. */
final class RegionTestSupport {
	static final int SECTOR = RegionFormat.SECTOR_BYTES;
	static final CompressionType[] WRITABLE = {
		CompressionType.GZIP, CompressionType.ZLIB, CompressionType.NONE, CompressionType.LZ4
	};
	/** Small limits so that fuzzed or hostile input cannot make tests allocate much. */
	static final RegionReadLimits TIGHT = new RegionReadLimits(1L << 20, 4 << 20, new NbtLimits(64, 200_000L));

	private RegionTestSupport() {
	}

	/** Synthetic chunk root with DataVersion, position and a few sections of incompressible data. */
	static CompoundTag chunk(int chunkX, int chunkZ, long seed) {
		Random r = new Random(seed);
		CompoundTag root = new CompoundTag();
		root.putInt("DataVersion", 5023);
		root.putInt("xPos", chunkX);
		root.putInt("zPos", chunkZ);
		root.putString("Status", "minecraft:full");
		root.putLong("LastUpdate", r.nextLong());
		ListTag sections = new ListTag();
		int count = 1 + r.nextInt(4);
		for (int i = 0; i < count; i++) {
			CompoundTag section = new CompoundTag();
			section.putByte("Y", (byte) (i - 4));
			long[] palette = new long[16 + r.nextInt(300)];
			for (int j = 0; j < palette.length; j++) {
				palette[j] = r.nextLong();
			}
			section.putLongArray("data", palette);
			byte[] light = new byte[2048];
			r.nextBytes(light);
			section.putByteArray("BlockLight", light);
			sections.add(section);
		}
		root.put("sections", sections);
		return root;
	}

	/** Chunk of region (rx, rz) at slot {@code index}, with matching absolute coordinates. */
	static CompoundTag chunkAt(int regionX, int regionZ, int index, long seed) {
		return chunk(regionX * 32 + (index & 31), regionZ * 32 + (index >> 5), seed + index);
	}

	static Slot slotAt(int regionX, int regionZ, int index, CompressionType compression, int timestamp) {
		return RegionFileWriter.encode(chunkAt(regionX, regionZ, index, 7L), compression, timestamp, NbtLimits.DEFAULT);
	}

	/** Minimal chunk root (a few dozen bytes), small enough for a single sector under any compression. */
	static CompoundTag tinyChunk(int chunkX, int chunkZ) {
		CompoundTag root = new CompoundTag();
		root.putInt("DataVersion", 5023);
		root.putInt("xPos", chunkX);
		root.putInt("zPos", chunkZ);
		return root;
	}

	static Slot tinySlot(int chunkX, int chunkZ, CompressionType compression, int timestamp) {
		return RegionFileWriter.encode(tinyChunk(chunkX, chunkZ), compression, timestamp, NbtLimits.DEFAULT);
	}

	static Slot[] emptySlots() {
		return new Slot[RegionFormat.CHUNKS_PER_REGION];
	}

	static byte[] regionBytes(Slot[] slots, ExternalSink sink) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try {
			RegionFileWriter.write(slots, out, sink);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return out.toByteArray();
	}

	/** Sink writing external chunks as {@code c.<x>.<z>.mcc} next to the region file. */
	static ExternalSink externalSink(Path dir, int regionX, int regionZ) {
		return (index, data) -> Files.write(dir.resolve(mccName(regionX, regionZ, index)), data);
	}

	static String mccName(int regionX, int regionZ, int index) {
		return RegionFormat.externalFileName(regionX * 32 + (index & 31), regionZ * 32 + (index >> 5));
	}

	static Path writeRegion(Path dir, int regionX, int regionZ, Slot[] slots) throws IOException {
		return writeBytes(dir, regionX, regionZ, regionBytes(slots, externalSink(dir, regionX, regionZ)));
	}

	static Path writeBytes(Path dir, int regionX, int regionZ, byte[] bytes) throws IOException {
		Path file = dir.resolve(RegionFormat.regionFileName(regionX, regionZ));
		Files.write(file, bytes);
		return file;
	}

	static byte[] resource(String path) {
		try (InputStream in = RegionTestSupport.class.getResourceAsStream(path)) {
			return Objects.requireNonNull(in, path).readAllBytes();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	// ---- hand-crafted bytes ------------------------------------------------------------------------------------

	static void putInt(byte[] b, int off, int value) {
		b[off] = (byte) (value >>> 24);
		b[off + 1] = (byte) (value >>> 16);
		b[off + 2] = (byte) (value >>> 8);
		b[off + 3] = (byte) value;
	}

	static int getInt(byte[] b, int off) {
		return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
	}

	static void setLocation(byte[] fileOrHeader, int index, int sector, int count) {
		putInt(fileOrHeader, index * 4, (sector << 8) | count);
	}

	static void setTimestamp(byte[] fileOrHeader, int index, int timestamp) {
		putInt(fileOrHeader, SECTOR + index * 4, timestamp);
	}

	/** Byte position of a slot's chunk header inside a complete region file image. */
	static int chunkPosition(byte[] file, int index) {
		return (getInt(file, index * 4) >>> 8) * SECTOR;
	}

	static int sectorCount(byte[] file, int index) {
		return getInt(file, index * 4) & 0xFF;
	}

	/** Overwrites the 5-byte chunk header of a slot in a region file image. */
	static void patchChunkHeader(byte[] file, int index, int length, int compressionId) {
		int pos = chunkPosition(file, index);
		putInt(file, pos, length);
		file[pos + 4] = (byte) compressionId;
	}

	/** Writes a chunk header plus stream at the given sector of a file image. */
	static void putChunk(byte[] file, int sector, int compressionId, byte[] stream) {
		int pos = sector * SECTOR;
		putInt(file, pos, stream.length + 1);
		file[pos + 4] = (byte) compressionId;
		System.arraycopy(stream, 0, file, pos + RegionFormat.CHUNK_HEADER_BYTES, stream.length);
	}
}
