package de.mcaseserver.core.ops;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.txn.FileChange;
import de.mcaseserver.core.txn.Transaction;
import de.mcaseserver.core.txn.TransactionException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.TreeSet;
import java.util.stream.Stream;

/** Helpers for world-operation tests: synthetic regions, raw slot comparison, applying change sets. */
final class OpsTestSupport {
	static final int SECTOR = RegionFormat.SECTOR_BYTES;
	/** Needs more than 255 sectors, so the region writer moves it to an external .mcc file. */
	static final int EXTERNAL_SIZE = 1_100_000;
	static final RegionReadLimits LIMITS = RegionReadLimits.DEFAULT;

	private OpsTestSupport() {
	}

	/** One world dimension with the three region-format folders plus a journal directory. */
	record World(Path root, RegionFolders folders, Path journal) {
		static World create(Path tmp) throws IOException {
			Path root = tmp.toAbsolutePath().normalize();
			RegionFolders folders = new RegionFolders(Files.createDirectories(root.resolve("region")),
					Files.createDirectories(root.resolve("entities")), Files.createDirectories(root.resolve("poi")));
			return new World(root, folders, root.resolve("journal"));
		}

		DeleteOperation operation() {
			return new DeleteOperation(folders, LIMITS);
		}
	}

	static Slot raw(CompressionType compression, long seed, int size, int timestamp) {
		byte[] data = new byte[size];
		new Random(seed).nextBytes(data);
		return new Slot(compression, data, timestamp);
	}

	static Slot[] emptySlots() {
		return new Slot[RegionFormat.CHUNKS_PER_REGION];
	}

	/** Writes a region file and its external files; returns the region file path. */
	static Path writeRegion(Path dir, int rx, int rz, Slot[] slots) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		RegionFileWriter.write(slots, out, (index, data) -> Files.write(dir.resolve(mccName(rx, rz, index)), data));
		Path file = dir.resolve(RegionFormat.regionFileName(rx, rz));
		Files.write(file, out.toByteArray());
		return file;
	}

	static String mccName(int rx, int rz, int index) {
		return RegionFormat.externalFileName(rx * 32 + (index & 31), rz * 32 + (index >> 5));
	}

	static ChunkSet set(int... indices) {
		ChunkSet set = new ChunkSet();
		for (int i : indices) {
			set.set(i);
		}
		return set;
	}

	/** Reads every slot raw. Entries are Raw, Absent or Failed. */
	static ChunkReadResult[] readAllRaw(Path file) throws IOException {
		try (RegionFileReader reader = RegionFileReader.open(file, LIMITS)) {
			ChunkReadResult[] all = new ChunkReadResult[RegionFormat.CHUNKS_PER_REGION];
			for (int i = 0; i < all.length; i++) {
				all[i] = reader.readRaw(i);
			}
			return all;
		}
	}

	/** Asserts that slot {@code i} is identical in both arrays (kind, compression, external flag, bytes, timestamp). */
	static void assertSameSlot(ChunkReadResult expected, ChunkReadResult actual, String context) {
		if (expected instanceof ChunkReadResult.Raw want) {
			ChunkReadResult.Raw got = assertInstanceOf(ChunkReadResult.Raw.class, actual, context);
			assertEquals(want.compression(), got.compression(), context + " compression");
			assertEquals(want.external(), got.external(), context + " external flag");
			assertEquals(want.timestamp(), got.timestamp(), context + " timestamp");
			assertArrayEquals(want.data(), got.data(), context + " data");
		} else {
			assertInstanceOf(ChunkReadResult.Absent.class, expected, context);
			assertInstanceOf(ChunkReadResult.Absent.class, actual, context);
		}
	}

	/**
	 * Checks a region after a delete: every slot in {@code deleted} is absent, every other slot is exactly as in
	 * {@code before}, and the header is clean.
	 */
	static void assertAfterDelete(ChunkReadResult[] before, Path file, ChunkSet deleted) throws IOException {
		try (RegionFileReader reader = RegionFileReader.open(file, LIMITS)) {
			assertTrue(reader.headerProblems().isEmpty(), () -> reader.headerProblems().toString());
			assertTrue(reader.fileProblem() == null);
		}
		ChunkReadResult[] after = readAllRaw(file);
		for (int i = 0; i < after.length; i++) {
			if (deleted.get(i)) {
				assertInstanceOf(ChunkReadResult.Absent.class, after[i], "deleted slot " + i);
			} else {
				assertSameSlot(before[i], after[i], "kept slot " + i);
			}
		}
	}

	/** Applies the changes of one region as a transaction. */
	static void apply(World world, String txId, RegionChanges changes) throws TransactionException {
		Transaction.execute(world.journal(), txId, changes.changes(), Transaction.Hooks.NONE);
	}

	/** Names of all regular files directly in a directory. */
	static List<String> fileNames(Path dir) throws IOException {
		List<String> names = new ArrayList<>();
		try (Stream<Path> list = Files.list(dir)) {
			list.filter(Files::isRegularFile).forEach(p -> names.add(p.getFileName().toString()));
		}
		return new ArrayList<>(new TreeSet<>(names));
	}

	/** All files of the three folders and the journal, to prove nothing is left over. */
	static List<String> allFiles(World world) throws IOException {
		List<String> names = new ArrayList<>();
		try (Stream<Path> walk = Files.walk(world.root())) {
			for (Path p : walk.toList()) {
				if (Files.isRegularFile(p)) {
					names.add(world.root().relativize(p).toString().replace('\\', '/'));
				}
			}
		}
		return new ArrayList<>(new TreeSet<>(names));
	}

	static void deleteRecursively(Path dir) {
		try (Stream<Path> walk = Files.walk(dir)) {
			for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(p);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	static byte[] resource(String name) throws IOException {
		try (InputStream in = OpsTestSupport.class.getResourceAsStream("/fixtures/world26_3/" + name)) {
			return Objects.requireNonNull(in, name).readAllBytes();
		}
	}

	static List<FileChange> writes(RegionChanges changes) {
		return changes.changes().stream().filter(c -> c instanceof FileChange.Write).toList();
	}

	static List<FileChange> deletes(RegionChanges changes) {
		return changes.changes().stream().filter(c -> c instanceof FileChange.Delete).toList();
	}
}
