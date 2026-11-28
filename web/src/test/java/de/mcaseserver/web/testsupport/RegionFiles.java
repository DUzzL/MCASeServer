package de.mcaseserver.web.testsupport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Builds synthetic region files for world-write tests. The chunk streams are random bytes: deleting chunks only copies
 * raw compressed streams, so they never have to decode.
 */
public final class RegionFiles {
	private RegionFiles() {
	}

	/** One slot with deterministic content that differs per seed. */
	public static Slot slot(long seed, int size, int timestamp) {
		byte[] data = new byte[size];
		new Random(seed).nextBytes(data);
		return new Slot(CompressionType.ZLIB, data, timestamp);
	}

	/** Slots for the given chunk indices of a region; the content depends on region and index. */
	public static Slot[] slots(int regionX, int regionZ, int... indices) {
		Slot[] slots = new Slot[RegionFormat.CHUNKS_PER_REGION];
		for (int index : indices) {
			slots[index] = slot(regionX * 1_000_003L + regionZ * 7_919L + index, 64 + index % 7, 1_700_000_000 + index);
		}
		return slots;
	}

	/** Writes {@code r.<x>.<z>.mca} into a folder with chunks at the given indices; returns the file. */
	public static Path write(Path dir, int regionX, int regionZ, int... indices) {
		try {
			Files.createDirectories(dir);
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			RegionFileWriter.write(slots(regionX, regionZ, indices), out, null);
			Path file = dir.resolve(RegionFormat.regionFileName(regionX, regionZ));
			Files.write(file, out.toByteArray());
			return file;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Reads every slot raw (Raw, Absent or Failed). */
	public static ChunkReadResult[] readAll(Path file) {
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			ChunkReadResult[] all = new ChunkReadResult[RegionFormat.CHUNKS_PER_REGION];
			for (int i = 0; i < all.length; i++) {
				all[i] = reader.readRaw(i);
			}
			return all;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Asserts: every slot in {@code deleted} is absent, every other slot is identical to {@code before}. */
	public static void assertDeleted(ChunkReadResult[] before, Path file, int... deleted) {
		boolean[] gone = new boolean[RegionFormat.CHUNKS_PER_REGION];
		for (int index : deleted) {
			gone[index] = true;
		}
		ChunkReadResult[] after = readAll(file);
		for (int i = 0; i < after.length; i++) {
			if (gone[i]) {
				assertInstanceOf(ChunkReadResult.Absent.class, after[i], "slot " + i + " must be deleted");
			} else if (before[i] instanceof ChunkReadResult.Raw want) {
				ChunkReadResult.Raw got = assertInstanceOf(ChunkReadResult.Raw.class, after[i], "kept slot " + i);
				assertEquals(want.compression(), got.compression(), "kept slot " + i);
				assertEquals(want.timestamp(), got.timestamp(), "kept slot " + i);
				assertArrayEquals(want.data(), got.data(), "kept slot " + i);
			} else {
				assertInstanceOf(ChunkReadResult.Absent.class, after[i], "slot " + i + " was empty before");
			}
		}
	}

	/** Content of every regular file below a directory, keyed by relative path (sorted). */
	public static Map<String, byte[]> snapshot(Path root) {
		Map<String, byte[]> files = new TreeMap<>();
		if (!Files.isDirectory(root)) {
			return files;
		}
		try (Stream<Path> walk = Files.walk(root)) {
			for (Path path : walk.toList()) {
				if (Files.isRegularFile(path)) {
					files.put(root.relativize(path).toString().replace('\\', '/'), Files.readAllBytes(path));
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return files;
	}

	/** Asserts that two snapshots contain the same files with the same bytes. */
	public static void assertSameFiles(Map<String, byte[]> expected, Map<String, byte[]> actual) {
		assertEquals(expected.keySet(), actual.keySet(), "set of files");
		for (Map.Entry<String, byte[]> entry : expected.entrySet()) {
			assertArrayEquals(entry.getValue(), actual.get(entry.getKey()), "content of " + entry.getKey());
		}
	}
}
