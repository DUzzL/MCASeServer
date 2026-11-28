package de.mcaseserver.core.txn;

import static de.mcaseserver.core.txn.TxnTestSupport.assertNoLeftovers;
import static de.mcaseserver.core.txn.TxnTestSupport.assertTree;
import static de.mcaseserver.core.txn.TxnTestSupport.readTree;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.txn.TxnTestSupport.Scenario;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * Open file handles versus the rename-based commit. Platform dependent: on Windows an open handle without
 * FILE_SHARE_DELETE blocks renames, a NIO {@code FileChannel} (what {@link RegionFileReader} uses) does not.
 */
class TransactionOpenHandleTest {
	private static final String OS = System.getProperty("os.name");

	private static byte[] region(int seed) throws IOException {
		RegionFileWriter.Slot[] slots = new RegionFileWriter.Slot[RegionFormat.CHUNKS_PER_REGION];
		slots[seed % 1024] = new RegionFileWriter.Slot(CompressionType.NONE, TxnTestSupport.bytes(seed, 600), 1000 + seed);
		slots[(seed + 1) % 1024] = new RegionFileWriter.Slot(CompressionType.NONE, TxnTestSupport.bytes(seed + 7, 5000), 5);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		RegionFileWriter.write(slots, out, null);
		return out.toByteArray();
	}

	/** Test names carry the platform: the outcome of open-handle tests is platform dependent. */
	@TestFactory
	Stream<DynamicTest> nioReadersNeverBlockTheCommit(@TempDir Path tmp) {
		return Stream.of(
				DynamicTest.dynamicTest("open NIO region reader on target does not block replace/delete on " + OS,
						() -> openNioRegionReaderOnTargetDoesNotBlockReplace(Files.createDirectories(tmp.resolve("one")))),
				DynamicTest.dynamicTest("reader opened during the transaction keeps working on " + OS,
						() -> readerOpenedWhileTheTransactionRunsKeepsWorking(Files.createDirectories(tmp.resolve("two")))));
	}

	private static void openNioRegionReaderOnTargetDoesNotBlockReplace(Path tmp) throws Exception {
		Path root = tmp.toAbsolutePath().normalize();
		Path file = root.resolve("r.0.0.mca");
		byte[] oldBytes = region(3);
		byte[] newBytes = region(9);
		Files.write(file, oldBytes);
		Path other = root.resolve("r.1.0.mca");
		Files.write(other, region(4));

		ChunkReadResult before;
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT);
				RegionFileReader readerOther = RegionFileReader.open(other, RegionReadLimits.DEFAULT)) {
			before = reader.readRaw(3);
			ChunkReadResult.Raw raw = assertInstanceOf(ChunkReadResult.Raw.class, before);
			assertEquals(1003, raw.timestamp());

			// Replace the file with an open reader and delete another file with an open reader.
			Transaction.execute(root.resolve("journal"), TxnTestSupport.TX,
					List.of(new FileChange.Write(file, newBytes, FileChange.Verifier.NONE), new FileChange.Delete(other)),
					Transaction.Hooks.NONE);

			// On this platform ("" + OS) the old handles still serve the old content.
			ChunkReadResult.Raw stillOld = assertInstanceOf(ChunkReadResult.Raw.class, reader.readRaw(3),
					"platform " + OS);
			assertArrayEquals(raw.data(), stillOld.data());
			assertEquals(1003, stillOld.timestamp());
			assertTrue(readerOther.header().allocatedCount() == 2);
			assertInstanceOf(ChunkReadResult.Raw.class, readerOther.readRaw(4));
		}
		assertArrayEquals(newBytes, Files.readAllBytes(file), "platform " + OS);
		assertFalse(Files.exists(other), "platform " + OS);
		assertNoLeftovers(readTree(root), "after closing the readers (" + OS + ")");

		try (RegionFileReader fresh = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			ChunkReadResult.Raw raw = assertInstanceOf(ChunkReadResult.Raw.class, fresh.readRaw(9));
			assertEquals(1009, raw.timestamp());
		}
	}

	private static void readerOpenedWhileTheTransactionRunsKeepsWorking(Path tmp) throws Exception {
		Path root = tmp.toAbsolutePath().normalize();
		Path file = root.resolve("r.0.0.mca");
		Files.write(file, region(3));
		byte[] newBytes = region(9);
		RegionFileReader[] opened = new RegionFileReader[1];
		Transaction.Hooks hooks = new Transaction.Hooks() {
			@Override
			public void step(String name) throws IOException {
				// Opened right after the manifest says COMMITTING, i.e. just before the first rename of the commit.
				if (name.equals("committing")) {
					opened[0] = RegionFileReader.open(file, RegionReadLimits.DEFAULT);
				}
			}
		};
		try {
			Transaction.execute(root.resolve("journal"), TxnTestSupport.TX,
					List.of(new FileChange.Write(file, newBytes, FileChange.Verifier.NONE)), hooks);
			assertInstanceOf(ChunkReadResult.Raw.class, opened[0].readRaw(3));
		} finally {
			opened[0].close();
		}
		assertArrayEquals(newBytes, Files.readAllBytes(file));
		assertNoLeftovers(readTree(root), "after closing (" + OS + ")");
	}

	/**
	 * A handle that does not share delete access (java.io.FileInputStream on Windows) does block the rename. The
	 * transaction must then not leave a torn world: it reports a pending recovery, and once the handle is closed a
	 * recovery brings the whole set to the new state.
	 */
	@Test
	void handleWithoutDeleteSharingBlocksTheCommitButRecoveryCompletesAfterwardsOnWindows(@TempDir Path tmp)
			throws Exception {
		assumeTrue(OS.startsWith("Windows"), "relies on Windows file locking");
		Scenario s = new Scenario(tmp, true);
		Path locked = s.target(4);
		FileInputStream handle = new FileInputStream(locked.toFile());
		boolean effective;
		try {
			Path probe = locked.resolveSibling("probe-rename");
			boolean renamed;
			try {
				Files.move(locked, probe);
				Files.move(probe, locked);
				renamed = true;
			} catch (IOException expected) {
				renamed = false;
			}
			effective = !renamed;
			assumeTrue(effective, "this JDK opens FileInputStream with FILE_SHARE_DELETE");

			// Entry 4 (the last one) is locked: entries 0..3 are already committed when the move fails.
			TransactionException e = assertThrows(TransactionException.class,
					() -> Transaction.execute(s.journal, s.txId, s.changes, Transaction.Hooks.NONE));
			assertFalse(e.worldUnchanged(), "the commit had started");
			assertTrue(Files.exists(s.manifestFile()), "journal must be kept for recovery");
			assertEquals(Manifest.State.COMMITTING, Manifest.load(s.manifestFile()).state);
			assertArrayEquals(s.oldTree.get("b/second.bin"), Files.readAllBytes(locked), "locked file untouched");
		} finally {
			handle.close();
		}
		Map<String, byte[]> live = readTree(s.root);
		assertTrue(live.containsKey("b/second.bin.mcase-tmp-" + s.txId), "verified temp file kept");
		assertEquals(TxnTestSupport.Which.NEW, TxnTestSupport.recoverAndCheck(s, "after releasing the lock"));
		assertTree(s.newTree, readTree(s.root), "final");
	}
}
