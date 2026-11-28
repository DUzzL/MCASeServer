package de.mcaseserver.web.testsupport;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntUnaryOperator;

/**
 * Region, entities and poi files with real, decodable chunks (for operations that decode and rewrite NBT). Every chunk
 * carries a marker in {@code InhabitedTime} so that tests can tell chunks apart after they were moved or copied.
 */
public final class ChunkRegions {
	public static final int DV_26_3 = TestChunks.DV_26_3;
	/** One above the newest DataVersion this build processes. */
	public static final int DV_NEWER = TestChunks.DV_26_3 + 1;
	public static final int TIMESTAMP_BASE = 1_700_000_000;

	private ChunkRegions() {
	}

	/** Absolute chunk x of a local index in a region. */
	public static int chunkX(int regionX, int index) {
		return regionX * 32 + (index & 31);
	}

	/** Absolute chunk z of a local index in a region. */
	public static int chunkZ(int regionZ, int index) {
		return regionZ * 32 + (index >> 5);
	}

	/** Region chunk with the given DataVersion and marker. Versions above 26.3 reuse the 26.3 layout. */
	public static CompoundTag regionChunk(int dataVersion, int cx, int cz, long marker) {
		CompoundTag root = TestChunks.region(Math.min(dataVersion, DV_26_3), cx, cz);
		root.putInt("DataVersion", dataVersion);
		root.putLong("InhabitedTime", marker);
		return root;
	}

	public static CompoundTag entitiesChunk(int dataVersion, int cx, int cz) {
		CompoundTag root = TestChunks.entities(Math.min(dataVersion, DV_26_3), cx, cz);
		root.putInt("DataVersion", dataVersion);
		return root;
	}

	public static CompoundTag poiChunk(int dataVersion, int cx, int cz) {
		CompoundTag root = TestChunks.poi(Math.min(dataVersion, DV_26_3), cx, cz);
		root.putInt("DataVersion", dataVersion);
		return root;
	}

	/** Writes region, entities and poi files of a region coordinate below {@code dimensionDir}; marker = base + index. */
	public static void write(Path dimensionDir, int rx, int rz, int dataVersion, long markerBase, int... indices) {
		write(dimensionDir, rx, rz, index -> dataVersion, markerBase, indices);
	}

	/** Like {@link #write(Path, int, int, int, long, int...)} with a DataVersion per chunk index. */
	public static void write(Path dimensionDir, int rx, int rz, IntUnaryOperator dataVersionOf, long markerBase,
			int... indices) {
		Slot[] region = new Slot[RegionFormat.CHUNKS_PER_REGION];
		Slot[] entities = new Slot[RegionFormat.CHUNKS_PER_REGION];
		Slot[] poi = new Slot[RegionFormat.CHUNKS_PER_REGION];
		for (int index : indices) {
			int cx = chunkX(rx, index);
			int cz = chunkZ(rz, index);
			int dv = dataVersionOf.applyAsInt(index);
			int stamp = TIMESTAMP_BASE + index;
			region[index] = encode(regionChunk(dv, cx, cz, markerBase + index), stamp);
			entities[index] = encode(entitiesChunk(dv, cx, cz), stamp);
			poi[index] = encode(poiChunk(dv, cx, cz), stamp);
		}
		writeFile(dimensionDir.resolve("region"), rx, rz, region);
		writeFile(dimensionDir.resolve("entities"), rx, rz, entities);
		writeFile(dimensionDir.resolve("poi"), rx, rz, poi);
	}

	/** Region file only (no entities or poi). */
	public static void writeRegionOnly(Path dimensionDir, int rx, int rz, int dataVersion, long markerBase,
			int... indices) {
		Slot[] region = new Slot[RegionFormat.CHUNKS_PER_REGION];
		for (int index : indices) {
			region[index] = encode(regionChunk(dataVersion, chunkX(rx, index), chunkZ(rz, index), markerBase + index),
					TIMESTAMP_BASE + index);
		}
		writeFile(dimensionDir.resolve("region"), rx, rz, region);
	}

	/** Writes one region-format file from explicit chunk roots (index to root), e.g. chunks with missing tags. */
	public static void writeRoots(Path folder, int rx, int rz, java.util.Map<Integer, CompoundTag> roots) {
		Slot[] slots = new Slot[RegionFormat.CHUNKS_PER_REGION];
		roots.forEach((index, root) -> slots[index] = encode(root, TIMESTAMP_BASE + index));
		writeFile(folder, rx, rz, slots);
	}

	private static Slot encode(CompoundTag root, int timestamp) {
		return RegionFileWriter.encode(root, CompressionType.ZLIB, timestamp, NbtLimits.DEFAULT);
	}

	private static void writeFile(Path folder, int rx, int rz, Slot[] slots) {
		try {
			Files.createDirectories(folder);
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			RegionFileWriter.write(slots, out, null);
			Files.write(folder.resolve(RegionFormat.regionFileName(rx, rz)), out.toByteArray());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Decoded chunk at a local index, or null if the slot is empty or the file is missing. */
	public static CompoundTag read(Path file, int index) {
		if (!Files.isRegularFile(file)) {
			return null;
		}
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			ChunkReadResult result = reader.read(index);
			if (result instanceof ChunkReadResult.Absent) {
				return null;
			}
			return assertInstanceOf(ChunkReadResult.Decoded.class, result, "slot " + index + " of " + file).root();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Number of allocated slots; 0 if the file is missing. */
	public static int count(Path file) {
		if (!Files.isRegularFile(file)) {
			return 0;
		}
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			return reader.header().allocatedCount();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Marker ({@code InhabitedTime}) of the region chunk at an index, or -1 if there is none. */
	public static long marker(Path regionFile, int index) {
		CompoundTag root = read(regionFile, index);
		return root == null ? -1 : root.getLong("InhabitedTime", -2);
	}

	/**
	 * Rewrites a region file with {@code gap} unused sectors in front of every chunk, so that it is fragmented. The
	 * header offsets are adjusted, the chunk bytes stay as they are.
	 */
	public static void fragment(Path file, int gap) {
		try {
			byte[] original = Files.readAllBytes(file);
			ByteBuffer header = ByteBuffer.wrap(original, 0, RegionFormat.SECTOR_BYTES);
			byte[] newHeader = new byte[RegionFormat.HEADER_BYTES];
			System.arraycopy(original, RegionFormat.SECTOR_BYTES, newHeader, RegionFormat.SECTOR_BYTES,
					RegionFormat.SECTOR_BYTES);
			int nextSector = 2;
			ByteArrayOutputStream body = new ByteArrayOutputStream();
			for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
				int location = header.getInt(i * 4);
				if (location == 0) {
					continue;
				}
				int sector = location >>> 8;
				int count = location & 0xFF;
				body.write(new byte[gap * RegionFormat.SECTOR_BYTES]);
				nextSector += gap;
				body.write(original, sector * RegionFormat.SECTOR_BYTES, count * RegionFormat.SECTOR_BYTES);
				int newLocation = (nextSector << 8) | count;
				newHeader[i * 4] = (byte) (newLocation >>> 24);
				newHeader[i * 4 + 1] = (byte) (newLocation >>> 16);
				newHeader[i * 4 + 2] = (byte) (newLocation >>> 8);
				newHeader[i * 4 + 3] = (byte) newLocation;
				nextSector += count;
			}
			ByteArrayOutputStream result = new ByteArrayOutputStream();
			result.write(newHeader);
			result.write(body.toByteArray());
			Files.write(file, result.toByteArray());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
