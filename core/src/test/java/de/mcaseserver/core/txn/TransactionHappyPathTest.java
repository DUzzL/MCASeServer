package de.mcaseserver.core.txn;

import static de.mcaseserver.core.txn.TxnTestSupport.TX;
import static de.mcaseserver.core.txn.TxnTestSupport.assertNoLeftovers;
import static de.mcaseserver.core.txn.TxnTestSupport.assertTree;
import static de.mcaseserver.core.txn.TxnTestSupport.bytes;
import static de.mcaseserver.core.txn.TxnTestSupport.readTree;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.txn.TxnTestSupport.RecordingHook;
import de.mcaseserver.core.txn.TxnTestSupport.Scenario;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Successful transactions: exact end state, no leftovers, hook protocol. */
class TransactionHappyPathTest {

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void mixedTransactionOverTwoDirectoriesAppliesEverything(boolean extra, @TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, extra);
		Transaction.execute(s.journal, s.txId, s.changes, Transaction.Hooks.NONE);
		Map<String, byte[]> after = readTree(s.root);
		assertTree(s.newTree, after, "after execute");
		assertNoLeftovers(after, "after execute");
		assertFalse(Files.exists(s.manifestFile()));
	}

	@Test
	void hookProtocolOfBaseScenarioIsStable(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		RecordingHook hook = new RecordingHook();
		Transaction.execute(s.journal, s.txId, s.changes, hook);
		assertEquals(List.of("prepared", "tmp-written", "beforeCommit", "committing", "moved-original-0", "moved-new-0",
				"moved-new-1", "moved-original-2", "verified", "committed", "afterCommit"), hook.events);
	}

	@Test
	void hookProtocolOfExtendedScenarioIsStable(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, true);
		RecordingHook hook = new RecordingHook();
		Transaction.execute(s.journal, s.txId, s.changes, hook);
		assertEquals(List.of("prepared", "tmp-written", "beforeCommit", "committing", "moved-original-0", "moved-new-0",
				"moved-new-1", "moved-original-2", "moved-original-4", "moved-new-4", "verified", "committed",
				"afterCommit"), hook.events);
	}

	@Test
	void singleKindsOfChange(@TempDir Path tmp) throws Exception {
		Path root = tmp.toAbsolutePath().normalize();
		Path dir = Files.createDirectories(root.resolve("d"));
		Path journal = root.resolve("j");
		Path existing = dir.resolve("existing.bin");
		Files.write(existing, bytes(1, 100));

		// new file
		Path created = dir.resolve("created.bin");
		Transaction.execute(journal, "tx-single-01", List.of(new FileChange.Write(created, bytes(2, 10),
				FileChange.Verifier.NONE)), Transaction.Hooks.NONE);
		assertArrayEquals(bytes(2, 10), Files.readAllBytes(created));

		// replace
		Transaction.execute(journal, "tx-single-02", List.of(new FileChange.Write(existing, bytes(3, 4000),
				FileChange.Verifier.NONE)), Transaction.Hooks.NONE);
		assertArrayEquals(bytes(3, 4000), Files.readAllBytes(existing));

		// delete missing only: nothing happens, nothing remains
		Map<String, byte[]> before = readTree(root);
		Transaction.execute(journal, "tx-single-03", List.of(new FileChange.Delete(dir.resolve("nope.bin"))),
				Transaction.Hooks.NONE);
		assertTree(before, readTree(root), "delete of a missing file");

		// delete existing
		Transaction.execute(journal, "tx-single-04", List.of(new FileChange.Delete(existing)), Transaction.Hooks.NONE);
		assertFalse(Files.exists(existing));
		assertNoLeftovers(readTree(root), "after singles");
	}

	@Test
	void replaceWithIdenticalContentLeavesNoLeftovers(@TempDir Path tmp) throws Exception {
		Path root = tmp.toAbsolutePath().normalize();
		Path file = root.resolve("same.bin");
		Files.write(file, bytes(9, 777));
		Transaction.execute(root.resolve("j"), TX, List.of(new FileChange.Write(file, bytes(9, 777),
				FileChange.Verifier.NONE)), Transaction.Hooks.NONE);
		assertArrayEquals(bytes(9, 777), Files.readAllBytes(file));
		assertNoLeftovers(readTree(root), "identical content");
	}

	@Test
	void emptyAndLargeContent(@TempDir Path tmp) throws Exception {
		Path root = tmp.toAbsolutePath().normalize();
		Path empty = root.resolve("empty.bin");
		Path large = root.resolve("large.bin");
		Files.write(large, bytes(1, 10));
		byte[] big = bytes(5, 3 * 1024 * 1024 + 17);
		Transaction.execute(root.resolve("j"), TX, List.of(new FileChange.Write(empty, new byte[0],
				FileChange.Verifier.NONE), new FileChange.Write(large, big, FileChange.Verifier.NONE)),
				Transaction.Hooks.NONE);
		assertEquals(0, Files.size(empty));
		assertArrayEquals(big, Files.readAllBytes(large));
		assertNoLeftovers(readTree(root), "empty/large");
	}

	@Test
	void unnormalizedAndRelativeLookingTargetsAreNormalized(@TempDir Path tmp) throws Exception {
		Path root = tmp.toAbsolutePath().normalize();
		Path dir = Files.createDirectories(root.resolve("d"));
		Path viaDots = root.resolve("d").resolve("..").resolve("d").resolve("x.bin");
		Transaction.execute(root.resolve("j"), TX, List.of(new FileChange.Write(viaDots, bytes(1, 5),
				FileChange.Verifier.NONE)), Transaction.Hooks.NONE);
		assertArrayEquals(bytes(1, 5), Files.readAllBytes(dir.resolve("x.bin")));
		assertNoLeftovers(readTree(root), "dots");
	}

	@Test
	void sameTxIdCanBeReusedAfterCompletionAndTransactionsCanFollowEachOther(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, true);
		Transaction.execute(s.journal, s.txId, s.changes, Transaction.Hooks.NONE);
		// Second run over the new state: replace with older bytes and recreate the deleted files.
		List<FileChange> back = new ArrayList<>();
		for (Map.Entry<String, byte[]> e : s.oldTree.entrySet()) {
			back.add(new FileChange.Write(s.root.resolve(e.getKey()), e.getValue(), FileChange.Verifier.NONE));
		}
		back.add(new FileChange.Delete(s.root.resolve("a/created.mca")));
		Transaction.execute(s.journal, s.txId, back, Transaction.Hooks.NONE);
		Map<String, byte[]> after = readTree(s.root);
		assertTree(s.oldTree, after, "round trip");
	}

	@Test
	void verifierSeesTempFileBeforeCommitAndTargetAfterCommit(@TempDir Path tmp) throws Exception {
		Path root = tmp.toAbsolutePath().normalize();
		Path target = root.resolve("v.bin");
		Files.write(target, bytes(1, 10));
		byte[] content = bytes(2, 500);
		List<Path> seen = new ArrayList<>();
		List<Boolean> targetWasOld = new ArrayList<>();
		FileChange.Verifier verifier = written -> {
			seen.add(written);
			assertArrayEquals(content, Files.readAllBytes(written));
			targetWasOld.add(Files.exists(target) && Files.size(target) == 10);
		};
		Transaction.execute(root.resolve("j"), TX, List.of(new FileChange.Write(target, content, verifier)),
				Transaction.Hooks.NONE);
		assertEquals(2, seen.size());
		assertTrue(seen.get(0).getFileName().toString().equals("v.bin.mcase-tmp-" + TX), () -> seen.get(0).toString());
		assertEquals(seen.get(0).getParent(), target.getParent(), "temp file must live next to the target");
		assertEquals(target, seen.get(1));
		assertEquals(List.of(true, false), targetWasOld);
	}

	@Test
	void tempAndUndoFilesAreNextToTheirTargetsDuringTheCommit(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		Map<String, Map<String, byte[]>> byStep = new TreeMap<>();
		Transaction.Hooks hook = new Transaction.Hooks() {
			@Override
			public void step(String name) {
				byStep.put(name, readTree(s.root));
			}
		};
		Transaction.execute(s.journal, s.txId, s.changes, hook);
		Map<String, byte[]> atCommitting = byStep.get("committing");
		assertTrue(atCommitting.containsKey("a/r.0.0.mca.mcase-tmp-" + TX));
		assertTrue(atCommitting.containsKey("a/created.mca.mcase-tmp-" + TX));
		assertTrue(atCommitting.containsKey("journal/" + TX + ".json"));
		Map<String, byte[]> atVerified = byStep.get("verified");
		assertTrue(atVerified.containsKey("a/r.0.0.mca.mcase-undo-" + TX));
		assertTrue(atVerified.containsKey("b/gone.bin.mcase-undo-" + TX));
		assertArrayEquals(s.oldTree.get("a/r.0.0.mca"), atVerified.get("a/r.0.0.mca.mcase-undo-" + TX));
		assertArrayEquals(s.oldTree.get("b/gone.bin"), atVerified.get("b/gone.bin.mcase-undo-" + TX));
	}
}
