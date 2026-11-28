package de.mcaseserver.core.ops;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import de.mcaseserver.core.chunk.WritableChunks;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.txn.FileChange;
import de.mcaseserver.core.txn.Transaction;
import de.mcaseserver.core.txn.TransactionException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Helpers for the tests of the operations that write chunks: building worlds from chunk roots and reading them back. */
final class WriteOpsSupport {
	private static final AtomicInteger TX = new AtomicInteger();

	private WriteOpsSupport() {
	}

	/** Index of an absolute chunk coordinate in its region. */
	static int idx(int chunkX, int chunkZ) {
		return RegionFormat.chunkIndex(chunkX, chunkZ);
	}

	/** The three parts of one chunk and how they are stored. */
	record Chunk(CompoundTag region, CompoundTag entities, CompoundTag poi, CompressionType compression, int timestamp) {
		static Chunk of(int dataVersion, int cx, int cz) {
			return new Chunk(WritableChunks.region(dataVersion, cx, cz), WritableChunks.entities(dataVersion, cx, cz),
					WritableChunks.poi(dataVersion, cx, cz), CompressionType.ZLIB, 1_700_000_000 + cx + cz);
		}

		Chunk compressed(CompressionType type) {
			return new Chunk(region, entities, poi, type, timestamp);
		}

		Chunk stamped(int newTimestamp) {
			return new Chunk(region, entities, poi, compression, newTimestamp);
		}

		Chunk withoutEntities() {
			return new Chunk(region, null, poi, compression, timestamp);
		}

		Chunk regionOnly() {
			return new Chunk(region, null, null, compression, timestamp);
		}
	}

	static Slot slot(CompoundTag root, CompressionType compression, int timestamp) {
		return RegionFileWriter.encode(root, compression, timestamp, NbtLimits.DEFAULT);
	}

	/** Writes the files of one region coordinate for the given chunks (index in region to chunk). */
	static void writeRegion(World world, int rx, int rz, Map<Integer, Chunk> chunks) throws IOException {
		writeRegion(world.folders(), rx, rz, chunks);
	}

	static void writeRegion(RegionFolders folders, int rx, int rz, Map<Integer, Chunk> chunks) throws IOException {
		Slot[] region = OpsTestSupport.emptySlots();
		Slot[] entities = OpsTestSupport.emptySlots();
		Slot[] poi = OpsTestSupport.emptySlots();
		boolean anyRegion = false;
		boolean anyEntities = false;
		boolean anyPoi = false;
		for (Map.Entry<Integer, Chunk> entry : chunks.entrySet()) {
			Chunk chunk = entry.getValue();
			int i = entry.getKey();
			if (chunk.region() != null) {
				region[i] = slot(chunk.region(), chunk.compression(), chunk.timestamp());
				anyRegion = true;
			}
			if (chunk.entities() != null) {
				entities[i] = slot(chunk.entities(), chunk.compression(), chunk.timestamp());
				anyEntities = true;
			}
			if (chunk.poi() != null) {
				poi[i] = slot(chunk.poi(), chunk.compression(), chunk.timestamp());
				anyPoi = true;
			}
		}
		if (anyRegion) {
			OpsTestSupport.writeRegion(folders.region(), rx, rz, region);
		}
		if (anyEntities) {
			OpsTestSupport.writeRegion(folders.entities(), rx, rz, entities);
		}
		if (anyPoi) {
			OpsTestSupport.writeRegion(folders.poi(), rx, rz, poi);
		}
	}

	/** A full region of the given chunk positions at one DataVersion, all parts. */
	static Map<Integer, Chunk> chunks(int dataVersion, int rx, int rz, int... localIndices) {
		Map<Integer, Chunk> map = new HashMap<>();
		for (int i : localIndices) {
			map.put(i, Chunk.of(dataVersion, rx * 32 + (i & 31), rz * 32 + (i >> 5)));
		}
		return map;
	}

	/** Decodes one slot of a region file; {@code null} if the slot is empty. */
	static CompoundTag read(Path file, int index) throws IOException {
		try (RegionFileReader reader = RegionFileReader.open(file, OpsTestSupport.LIMITS)) {
			ChunkReadResult result = reader.read(index);
			if (result instanceof ChunkReadResult.Absent) {
				return null;
			}
			return assertInstanceOf(ChunkReadResult.Decoded.class, result, "slot " + index + " of " + file).root();
		}
	}

	static ChunkReadResult.Decoded readDecoded(Path file, int index) throws IOException {
		try (RegionFileReader reader = RegionFileReader.open(file, OpsTestSupport.LIMITS)) {
			return assertInstanceOf(ChunkReadResult.Decoded.class, reader.read(index));
		}
	}

	static Path regionFile(Path folder, int rx, int rz) {
		return folder.resolve(RegionFormat.regionFileName(rx, rz));
	}

	/** Applies the changes of one region as a transaction with a fresh transaction id. */
	static void apply(World world, RegionChanges changes) throws TransactionException {
		Transaction.execute(world.journal(), "tx-" + String.format("%08d", TX.incrementAndGet()), changes.changes(),
				Transaction.Hooks.NONE);
	}

	/** Applies a list of file changes (for example of several regions merged) as one transaction. */
	static void apply(World world, List<FileChange> changes) throws TransactionException {
		Transaction.execute(world.journal(), "tx-" + String.format("%08d", TX.incrementAndGet()), changes,
				Transaction.Hooks.NONE);
	}

	/** Number of allocated slots in a region file. */
	static int count(Path file) throws IOException {
		try (RegionFileReader reader = RegionFileReader.open(file, OpsTestSupport.LIMITS)) {
			return reader.header().allocatedCount();
		}
	}

	/**
	 * Rewrites a region file with {@code gap} unused sectors in front of every chunk, so that it is fragmented. The
	 * header offsets are adjusted, the chunk bytes stay as they are.
	 */
	static void fragment(Path file, int gap) throws IOException {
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
	}
}
