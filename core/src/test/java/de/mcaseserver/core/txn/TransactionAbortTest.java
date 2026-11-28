package de.mcaseserver.core.txn;

import static de.mcaseserver.core.txn.TxnTestSupport.assertNoLeftovers;
import static de.mcaseserver.core.txn.TxnTestSupport.assertTree;
import static de.mcaseserver.core.txn.TxnTestSupport.bytes;
import static de.mcaseserver.core.txn.TxnTestSupport.readTree;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import de.mcaseserver.core.txn.TxnTestSupport.Scenario;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Aborted transactions and rejected input: the world must stay untouched. */
class TransactionAbortTest {

	// ---- aborts that report worldUnchanged -------------------------------------------------------------------------

	@Test
	void beforeCommitIoExceptionAbortsWithWorldUnchanged(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, true);
		IOException cause = new IOException("server is busy");
		AtomicInteger afterCommit = new AtomicInteger();
		List<Map<String, byte[]>> atBeforeCommit = new ArrayList<>();
		Transaction.Hooks hooks = new Transaction.Hooks() {
			@Override
			public void beforeCommit() throws IOException {
				atBeforeCommit.add(readTree(s.root));
				throw cause;
			}

			@Override
			public void afterCommit() {
				afterCommit.incrementAndGet();
			}
		};
		TransactionException e = assertThrows(TransactionException.class,
				() -> Transaction.execute(s.journal, s.txId, s.changes, hooks));
		assertTrue(e.worldUnchanged());
		assertSame(cause, e.getCause());
		assertEquals(0, afterCommit.get(), "afterCommit must not run if beforeCommit threw");
		Map<String, byte[]> after = readTree(s.root);
		assertTree(s.oldTree, after, "after abort");
		assertNoLeftovers(after, "after abort");

		// At beforeCommit time every temp file exists and every target is still old.
		Map<String, byte[]> seen = atBeforeCommit.get(0);
		assertTrue(seen.containsKey("a/r.0.0.mca.mcase-tmp-" + s.txId));
		assertTrue(seen.containsKey("journal/" + s.txId + ".json"));
		for (Map.Entry<String, byte[]> old : s.oldTree.entrySet()) {
			assertTrue(java.util.Arrays.equals(old.getValue(), seen.get(old.getKey())), old.getKey());
		}
	}

	@Test
	void beforeCommitRuntimeExceptionAbortsWithWorldUnchanged(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		IllegalStateException cause = new IllegalStateException("boom");
		Transaction.Hooks hooks = new Transaction.Hooks() {
			@Override
			public void beforeCommit() {
				throw cause;
			}
		};
		TransactionException e = assertThrows(TransactionException.class,
				() -> Transaction.execute(s.journal, s.txId, s.changes, hooks));
		assertTrue(e.worldUnchanged());
		assertSame(cause, e.getCause());
		Map<String, byte[]> after = readTree(s.root);
		assertTree(s.oldTree, after, "after abort");
		assertNoLeftovers(after, "after abort");
	}

	@ParameterizedTest
	@ValueSource(strings = {"prepared", "tmp-written", "committing"})
	void checkedExceptionFromStepBeforeTheFirstMoveAbortsWithWorldUnchanged(String failAt, @TempDir Path tmp)
			throws Exception {
		Scenario s = new Scenario(tmp, true);
		AtomicInteger afterCommit = new AtomicInteger();
		Transaction.Hooks hooks = new Transaction.Hooks() {
			@Override
			public void step(String name) throws IOException {
				if (name.equals(failAt)) {
					throw new IOException("step failed " + name);
				}
			}

			@Override
			public void afterCommit() {
				afterCommit.incrementAndGet();
			}
		};
		TransactionException e = assertThrows(TransactionException.class,
				() -> Transaction.execute(s.journal, s.txId, s.changes, hooks));
		assertTrue(e.worldUnchanged(), failAt);
		Map<String, byte[]> after = readTree(s.root);
		assertTree(s.oldTree, after, "after abort at " + failAt);
		assertNoLeftovers(after, "after abort at " + failAt);
		// afterCommit is documented as "after the commit phase ended, if beforeCommit returned".
		assertEquals(failAt.equals("committing") ? 1 : 0, afterCommit.get(), failAt);
	}

	@ParameterizedTest
	@ValueSource(strings = {"io", "runtime", "second-write-only"})
	void verifierFailureOnTempFileAbortsWithWorldUnchanged(String mode, @TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, true);
		List<FileChange> changes = new ArrayList<>();
		int writes = 0;
		for (FileChange c : s.changes) {
			if (c instanceof FileChange.Write w) {
				writes++;
				boolean failing = mode.equals("second-write-only") ? writes == 2 : writes == 1;
				FileChange.Verifier verifier = !failing ? FileChange.Verifier.NONE : switch (mode) {
					case "runtime" -> written -> {
						throw new IllegalArgumentException("structurally invalid");
					};
					default -> written -> {
						throw new IOException("structurally invalid");
					};
				};
				changes.add(new FileChange.Write(w.target(), w.content(), verifier));
			} else {
				changes.add(c);
			}
		}
		TransactionException e = assertThrows(TransactionException.class,
				() -> Transaction.execute(s.journal, s.txId, changes, Transaction.Hooks.NONE));
		assertTrue(e.worldUnchanged());
		assertNotNull(e.getCause());
		Map<String, byte[]> after = readTree(s.root);
		assertTree(s.oldTree, after, "after verifier failure");
		assertNoLeftovers(after, "after verifier failure");
	}

	@Test
	void targetThatIsADirectoryAbortsWithWorldUnchanged(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		Files.createDirectories(s.dirB.resolve("dir-target"));
		List<FileChange> changes = new ArrayList<>(s.changes);
		changes.add(new FileChange.Write(s.dirB.resolve("dir-target"), bytes(1, 5), FileChange.Verifier.NONE));
		TransactionException e = assertThrows(TransactionException.class,
				() -> Transaction.execute(s.journal, s.txId, changes, Transaction.Hooks.NONE));
		assertTrue(e.worldUnchanged());
		Map<String, byte[]> after = readTree(s.root);
		assertTree(s.oldTree, after, "after abort");
		assertTrue(Files.isDirectory(s.dirB.resolve("dir-target")));
	}

	// ---- rejected input ---------------------------------------------------------------------------------------------

	@Test
	void missingTargetDirectoryIsRejectedBeforeAnythingIsWritten(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		List<FileChange> changes = new ArrayList<>(s.changes);
		changes.add(new FileChange.Write(s.root.resolve("no-such-dir").resolve("x.bin"), bytes(1, 5),
				FileChange.Verifier.NONE));
		Files.deleteIfExists(s.journal);
		assertThrows(IllegalArgumentException.class,
				() -> Transaction.execute(s.journal, s.txId, changes, Transaction.Hooks.NONE));
		Map<String, byte[]> after = readTree(s.root);
		assertTree(s.oldTree, after, "after rejection");
		assertFalse(Files.exists(s.journal), "journal must not even be created");
		assertFalse(Files.exists(s.root.resolve("no-such-dir")));
	}

	@Test
	void missingTargetDirectoryOfADeleteIsRejectedToo(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		List<FileChange> changes = new ArrayList<>(s.changes);
		changes.add(new FileChange.Delete(s.root.resolve("no-such-dir").resolve("x.bin")));
		assertThrows(IllegalArgumentException.class,
				() -> Transaction.execute(s.journal, s.txId, changes, Transaction.Hooks.NONE));
		assertTree(s.oldTree, readTree(s.root), "after rejection");
	}

	@Test
	void duplicateTargetsAreRejected(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		Path target = s.dirA.resolve("r.0.0.mca");
		Path viaDots = s.dirA.resolve("..").resolve("a").resolve(".").resolve("r.0.0.mca");
		List<List<FileChange>> bad = List.of(
				List.of(new FileChange.Delete(target), new FileChange.Delete(target)),
				List.of(new FileChange.Write(target, bytes(1, 5), FileChange.Verifier.NONE), new FileChange.Delete(target)),
				List.of(new FileChange.Write(target, bytes(1, 5), FileChange.Verifier.NONE),
						new FileChange.Write(viaDots, bytes(2, 5), FileChange.Verifier.NONE)));
		for (List<FileChange> changes : bad) {
			assertThrows(IllegalArgumentException.class,
					() -> Transaction.execute(s.journal, s.txId, changes, Transaction.Hooks.NONE));
			assertTree(s.oldTree, readTree(s.root), "after rejection");
		}
		assertFalse(Files.exists(s.journal));
	}

	@Test
	void duplicateTargetsDifferingOnlyInCaseAreRejectedOnCaseInsensitiveFileSystems(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		Path upper = s.dirA.resolve("R.0.0.MCA");
		assumeTrue(Files.exists(upper), "file system is case sensitive");
		List<FileChange> changes = List.of(
				new FileChange.Write(s.dirA.resolve("r.0.0.mca"), bytes(1, 5), FileChange.Verifier.NONE),
				new FileChange.Write(upper, bytes(2, 5), FileChange.Verifier.NONE));
		assertThrows(IllegalArgumentException.class,
				() -> Transaction.execute(s.journal, s.txId, changes, Transaction.Hooks.NONE));
		assertTree(s.oldTree, readTree(s.root), "after rejection");
	}

	@Test
	void emptyChangeListIsRejected(@TempDir Path tmp) {
		assertThrows(IllegalArgumentException.class,
				() -> Transaction.execute(tmp.resolve("j"), TxnTestSupport.TX, List.of(), Transaction.Hooks.NONE));
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "short", "1234567", "has space 123", "../../etc/passwd", "tx/with/slash1", "tx\\back\\slash",
			"tx-with-dot.json", "tx_underscore", "tx-ünicode-1", "tx-newline-1\n", "0123456789-0123456789-0123456789-0123456789-0123456789-0123456789"})
	void invalidTransactionIdsAreRejected(String id, @TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		assertThrows(IllegalArgumentException.class,
				() -> Transaction.execute(s.journal, id, s.changes, Transaction.Hooks.NONE), "id [" + id + "]");
		assertTree(s.oldTree, readTree(s.root), "after rejection");
		assertFalse(Files.exists(s.journal));
	}

	@ParameterizedTest
	@ValueSource(strings = {"12345678", "tx-test-0001", "ABCDEFGH", "a-b-c-d-", "0123456789-0123456789-0123456789-0123456789-0123456789-012345678"})
	void boundaryValidTransactionIdsAreAccepted(String id, @TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		assertTrue(id.length() >= 8 && id.length() <= 64);
		Transaction.execute(s.journal, id, s.changes, Transaction.Hooks.NONE);
		assertTree(s.newTree, readTree(s.root), "after execute with id " + id);
	}
}
