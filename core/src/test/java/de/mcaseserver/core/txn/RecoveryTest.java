package de.mcaseserver.core.txn;

import static de.mcaseserver.core.txn.TxnTestSupport.assertNoLeftovers;
import static de.mcaseserver.core.txn.TxnTestSupport.assertTree;
import static de.mcaseserver.core.txn.TxnTestSupport.bytes;
import static de.mcaseserver.core.txn.TxnTestSupport.readTree;
import static de.mcaseserver.core.txn.TxnTestSupport.recoverAndCheck;
import static de.mcaseserver.core.txn.TxnTestSupport.restore;
import static de.mcaseserver.core.txn.TxnTestSupport.runWithCrash;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.txn.TxnTestSupport.CrashHook;
import de.mcaseserver.core.txn.TxnTestSupport.CrashRun;
import de.mcaseserver.core.txn.TxnTestSupport.RecordingHook;
import de.mcaseserver.core.txn.TxnTestSupport.Scenario;
import de.mcaseserver.core.txn.TxnTestSupport.Which;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Recovery: idempotence, nested crashes, every mix of already-done moves, UNRESOLVED handling. */
class RecoveryTest {
	/** Step number of the "committing" step: from this snapshot on the manifest says COMMITTING. */
	private static final int COMMITTING = 3;
	private static final int COMMITTED = 9;

	// ---- idempotence and crashes inside recovery -------------------------------------------------------------------

	@Test
	void recoveringTheSameStateOnceTwiceAndThreeTimesGivesIdenticalResults(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, true);
		for (int n = 1; n <= 11; n++) {
			Map<String, byte[]> snapshot = runWithCrash(s, n).hook().snapshot;
			restore(s.root, snapshot);
			recoverAndCheck(s, "run once, crash #" + n);
			Map<String, byte[]> afterOnce = readTree(s.root);

			restore(s.root, snapshot);
			Recovery.recoverAll(s.journal);
			Recovery.recoverAll(s.journal);
			Recovery.recoverAll(s.journal);
			assertTree(afterOnce, readTree(s.root), "three runs, crash #" + n);
		}
	}

	@Test
	void crashDuringRecoveryAtEveryRecoveryStepStillConvergesToTheNewState(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, true);
		int nestedCases = 0;
		for (int outer = COMMITTING; outer <= 11; outer++) {
			Map<String, byte[]> outerSnapshot = runWithCrash(s, outer).hook().snapshot;

			// Dry run of the recovery to learn its hook calls.
			restore(s.root, outerSnapshot);
			RecordingHook rec = new RecordingHook();
			Recovery.recoverOne(s.journal, s.manifestFile(), rec);
			int recoverySteps = rec.events.size();

			for (int k = 1; k <= recoverySteps; k++) {
				restore(s.root, outerSnapshot);
				CrashHook crash = new CrashHook(k, s.root);
				Recovery.Result r = Recovery.recoverOne(s.journal, s.manifestFile(), crash);
				assertTrue(crash.crashed);
				assertEquals(Recovery.Outcome.UNRESOLVED, r.outcome(), "interrupted recovery must not claim success");
				restore(s.root, crash.snapshot);
				Which which = recoverAndCheck(s, "outer crash #" + outer + ", recovery crash #" + k);
				assertEquals(Which.NEW, which);
				nestedCases++;
			}
		}
		assertTrue(nestedCases >= 10, "expected several nested crash points, got " + nestedCases);
	}

	// ---- COMMITTING with any combination of already-done moves ------------------------------------------------------

	/**
	 * Replace entry: 0 = original + temp (nothing moved), 1 = undo + temp (original moved away), 2 = new + undo.
	 * Create entry: 0 = temp, 1 = new. Delete entry: 0 = original, 1 = undo.
	 */
	@Test
	void committingStateWithEveryCombinationOfDoneMovesRollsForward(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		Map<String, byte[]> committing = runWithCrash(s, COMMITTING).hook().snapshot;
		int combos = 0;
		for (int replace = 0; replace <= 2; replace++) {
			for (int create = 0; create <= 1; create++) {
				for (int delete = 0; delete <= 1; delete++) {
					restore(s.root, committing);
					Path replaceTarget = s.target(0);
					Path createTarget = s.target(1);
					Path deleteTarget = s.target(2);
					if (replace >= 1) {
						Files.move(replaceTarget, s.undo(replaceTarget));
					}
					if (replace == 2) {
						Files.move(s.tmp(replaceTarget), replaceTarget);
					}
					if (create == 1) {
						Files.move(s.tmp(createTarget), createTarget);
					}
					if (delete == 1) {
						Files.move(deleteTarget, s.undo(deleteTarget));
					}
					Which which = recoverAndCheck(s, "replace=" + replace + " create=" + create + " delete=" + delete);
					assertEquals(Which.NEW, which);
					combos++;
				}
			}
		}
		assertEquals(12, combos);
	}

	@ParameterizedTest
	@ValueSource(ints = {0, 1, 2, 3})
	void committedStateWithAnySubsetOfUndoFilesAlreadyDeletedIsCleanedUp(int mask, @TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		Map<String, byte[]> committed = runWithCrash(s, COMMITTED).hook().snapshot;
		restore(s.root, committed);
		assertTrue(Files.exists(s.undo(s.target(0))) && Files.exists(s.undo(s.target(2))));
		if ((mask & 1) != 0) {
			Files.delete(s.undo(s.target(0)));
		}
		if ((mask & 2) != 0) {
			Files.delete(s.undo(s.target(2)));
		}
		assertEquals(Which.NEW, recoverAndCheck(s, "COMMITTED, undo mask " + mask));
	}

	@Test
	void committingStateWhereTheNewFileAlreadyExistsAndTempWasConsumedIsNoProblem(@TempDir Path tmp) throws Exception {
		// Same as the "create=1" combination but additionally with the manifest still COMMITTING and nothing else done.
		Scenario s = new Scenario(tmp, false);
		restore(s.root, runWithCrash(s, COMMITTING).hook().snapshot);
		Files.move(s.tmp(s.target(1)), s.target(1));
		assertEquals(Which.NEW, recoverAndCheck(s, "only the create done"));
	}

	// ---- UNRESOLVED -------------------------------------------------------------------------------------------------

	@Test
	void replaceTargetModifiedByThirdPartyIsLeftAloneAndNothingElseIsMoved(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, true);
		// State after "moved-original-0": target 0 is absent, its undo holds the original, tmp0 is ready.
		restore(s.root, runWithCrash(s, 4).hook().snapshot);
		Path target = s.target(0);
		assertFalse(Files.exists(target));
		byte[] foreign = bytes(99, 321);
		Files.write(target, foreign);
		Map<String, byte[]> before = readTree(s.root);

		List<Recovery.Result> results = Recovery.recoverAll(s.journal);
		assertEquals(1, results.size());
		Recovery.Result r = results.get(0);
		assertEquals(Recovery.Outcome.UNRESOLVED, r.outcome());
		assertEquals(List.of(target), r.unresolved());
		assertTrue(r.targets().contains(target));

		Map<String, byte[]> after = readTree(s.root);
		assertArrayEquals(foreign, Files.readAllBytes(target), "foreign file untouched");
		assertArrayEquals(s.oldTree.get("a/r.0.0.mca"), Files.readAllBytes(s.undo(target)), "undo kept with old bytes");
		assertTrue(Files.exists(s.tmp(target)), "verified temp kept so a human can finish");
		assertEquals(Manifest.State.COMMITTING, Manifest.load(s.manifestFile()).state, "manifest kept");
		// All or nothing: neither state is reachable for every file, so recovery moves nothing at all.
		assertTree(before, after, "recovery left the tree as found");

		// Idempotent: same verdict, same state, on every further run.
		for (int i = 0; i < 2; i++) {
			List<Recovery.Result> again = Recovery.recoverAll(s.journal);
			assertEquals(Recovery.Outcome.UNRESOLVED, again.get(0).outcome());
			assertEquals(List.of(target), again.get(0).unresolved());
			assertTree(after, readTree(s.root), "state after repeated unresolved recovery");
		}
	}

	@Test
	void originalMovedAwayButTempLostIsRolledBackNotLeftAsAHole(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		// After "moved-original-0" the target is absent and its original is in the undo file; the temp file is lost.
		restore(s.root, runWithCrash(s, 4).hook().snapshot);
		Path target = s.target(0);
		assertFalse(Files.exists(target));
		Files.delete(s.tmp(target));
		Recovery.Result r = Recovery.recoverAll(s.journal).get(0);
		assertEquals(Recovery.Outcome.ROLLED_BACK, r.outcome(), r.detail());
		s.assertAtomic(readTree(s.root), "rolled back");
		assertArrayEquals(s.oldTree.get("a/r.0.0.mca"), Files.readAllBytes(target));
		assertFalse(Files.exists(s.manifestFile()));
	}

	@Test
	void unresolvableTransactionStillPutsAMissingOriginalBack(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		restore(s.root, runWithCrash(s, 4).hook().snapshot);
		Path target = s.target(0);
		Files.delete(s.tmp(target));
		byte[] foreign = bytes(96, 40);
		Files.write(s.target(1), foreign);
		Recovery.Result r = Recovery.recoverAll(s.journal).get(0);
		assertEquals(Recovery.Outcome.UNRESOLVED, r.outcome());
		assertArrayEquals(s.oldTree.get("a/r.0.0.mca"), Files.readAllBytes(target), "no hole the server would regenerate");
		assertArrayEquals(foreign, Files.readAllBytes(s.target(1)), "the foreign file is left alone");
		assertTrue(Files.exists(s.manifestFile()));
	}

	@Test
	void deleteTargetModifiedByThirdPartyIsLeftAloneAndReported(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		restore(s.root, runWithCrash(s, COMMITTING).hook().snapshot);
		Path deleteTarget = s.target(2);
		byte[] foreign = bytes(98, 50);
		Files.write(deleteTarget, foreign);

		List<Recovery.Result> results = Recovery.recoverAll(s.journal);
		Recovery.Result r = results.get(0);
		assertEquals(Recovery.Outcome.UNRESOLVED, r.outcome());
		assertEquals(List.of(deleteTarget), r.unresolved());
		assertArrayEquals(foreign, Files.readAllBytes(deleteTarget));
		assertFalse(Files.exists(s.undo(deleteTarget)), "nothing may be moved for an unresolved entry");
		assertTrue(Files.exists(s.manifestFile()));
		Map<String, byte[]> after = readTree(s.root);
		// No target was touched at COMMITTING, so roll-back is impossible only for the foreign file: nothing is moved.
		assertFalse(after.containsKey("a/created.mca"));
		assertArrayEquals(s.oldTree.get("a/r.0.0.mca"), after.get("a/r.0.0.mca"));
	}

	@Test
	void createTargetAppearingBetweenCrashAndRecoveryIsNotOverwritten(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		restore(s.root, runWithCrash(s, COMMITTING).hook().snapshot);
		byte[] foreign = bytes(97, 20);
		Files.write(s.target(1), foreign);
		Recovery.Result r = Recovery.recoverAll(s.journal).get(0);
		assertEquals(Recovery.Outcome.UNRESOLVED, r.outcome());
		assertEquals(List.of(s.target(1)), r.unresolved());
		assertArrayEquals(foreign, Files.readAllBytes(s.target(1)));
	}

	@Test
	void unreadableManifestIsReportedUnresolvedAndNothingIsTouched(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		restore(s.root, runWithCrash(s, COMMITTING).hook().snapshot);
		Files.writeString(s.manifestFile(), "{\"format\":1,\"txId\":");
		Map<String, byte[]> before = readTree(s.root);
		List<Recovery.Result> results = Recovery.recoverAll(s.journal);
		assertEquals(1, results.size());
		assertEquals(Recovery.Outcome.UNRESOLVED, results.get(0).outcome());
		assertTree(before, readTree(s.root), "world and journal untouched");
	}

	@ParameterizedTest
	@ValueSource(strings = {"{}", "[]", "null", "{\"format\":2,\"txId\":\"tx-test-0001\",\"state\":\"COMMITTING\",\"entries\":[]}",
			"{\"format\":1,\"txId\":\"tx-test-0001\",\"state\":\"BOGUS\",\"entries\":[]}"})
	void structurallyInvalidManifestsAreUnresolvedNotCrashes(String json, @TempDir Path tmp) throws Exception {
		Path journal = Files.createDirectories(tmp.resolve("j"));
		Files.writeString(journal.resolve("tx-test-0001.json"), json);
		List<Recovery.Result> results = Recovery.recoverAll(journal);
		assertEquals(1, results.size());
		assertEquals(Recovery.Outcome.UNRESOLVED, results.get(0).outcome());
		assertTrue(Files.exists(journal.resolve("tx-test-0001.json")));
	}

	/**
	 * Regression (hardening, fixed): {@code Manifest.load} does not validate {@code txId} against the id pattern the
	 * writer enforces. A manifest whose txId contains path separators makes {@code Recovery.cleanupCommitted} delete
	 * {@code journalDir/<txId>.json} - outside the journal directory - and builds undo/temp names from it. Recovery
	 * should refuse such a manifest (UNRESOLVED) and delete nothing.
	 */
	// Regression (was a hardening bug, fixed): Manifest.load accepts any txId; a traversing txId makes recovery delete outside the journal.
	@Test
	void manifestWithPathTraversingTxIdIsRejectedAndNothingOutsideTheJournalIsDeleted(@TempDir Path tmp) throws Exception {
		Path journal = Files.createDirectories(tmp.resolve("journal"));
		Path victim = tmp.resolve("victim.json");
		Files.writeString(victim, "precious");
		String json = "{\"format\":1,\"txId\":\"../victim\",\"state\":\"COMMITTED\",\"entries\":[]}";
		Files.writeString(journal.resolve("tx-test-0001.json"), json);
		List<Recovery.Result> results = Recovery.recoverAll(journal);
		assertEquals(1, results.size());
		assertTrue(Files.exists(victim), "recovery deleted a file outside the journal directory");
		assertEquals(Recovery.Outcome.UNRESOLVED, results.get(0).outcome());
	}

	// ---- Regression: abort() after COMMITTING was saved --------------------------------------------------------------------

	/**
	 * Regression (was a medium bug, fixed): {@code Transaction.abort} (used when {@code step("committing")} fails after the manifest was already
	 * saved as COMMITTING, and reported to the caller as {@code worldUnchanged == true}) deletes the temp files
	 * <em>before</em> the manifest. If the process dies, or a delete fails, in between, a manifest saying COMMITTING
	 * stays behind without (all of) its temp files. Recovery then rolls <em>forward</em> whatever it still can: WRITE
	 * entries whose temp file is gone are UNRESOLVED, but the other entries (creates whose temp file is left, deletes)
	 * are applied. The result is a torn world: some targets new, others old.
	 *
	 * <p>Reproduction: take the state at {@code committing}, delete a prefix of the temp files in abort's deletion order
	 * (mask 1 = first temp file, mask 3 = both), run {@code Recovery.recoverAll}. Fix: abort() must delete (or revert to PREPARED) the manifest first.
	 */
	@ParameterizedTest(name = "temp files already deleted by the interrupted abort: mask {0}")
	@ValueSource(ints = {1, 3})
	void powerLossInsideAbortAfterCommittingWasSavedLeavesAConsistentWorld(int mask, @TempDir Path tmp)
			throws Exception {
		Scenario s = new Scenario(tmp, false);
		restore(s.root, runWithCrash(s, COMMITTING).hook().snapshot);
		assertEquals(Manifest.State.COMMITTING, Manifest.load(s.manifestFile()).state);
		if ((mask & 1) != 0) {
			Files.delete(s.tmp(s.target(0)));
		}
		if ((mask & 2) != 0) {
			Files.delete(s.tmp(s.target(1)));
		}
		Recovery.recoverAll(s.journal);
		s.assertAtomic(readTree(s.root), "after recovery of an interrupted abort");
	}

	/**
	 * Same defect without a power loss, reachable on Windows: a handle opened without FILE_SHARE_DELETE on one temp file
	 * makes abort() stop early (the delete throws, abort returns) and leave the COMMITTING manifest behind, although
	 * execute() told the caller {@code worldUnchanged == true}. A later recovery then changes the world.
	 */
	@Test
	void abortThatCannotDeleteATempFileKeepsItsWorldUnchangedPromiseOnWindows(@TempDir Path tmp) throws Exception {
		org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows"),
				"relies on Windows file locking");
		Scenario s = new Scenario(tmp, false);
		Path lockedTmp = s.tmp(s.target(1));
		java.io.FileInputStream[] lock = new java.io.FileInputStream[1];
		boolean[] lockEffective = {false};
		Transaction.Hooks hooks = new Transaction.Hooks() {
			@Override
			public void step(String name) throws IOException {
				if (name.equals("committing")) {
					lock[0] = new java.io.FileInputStream(lockedTmp.toFile());
					Path probe = lockedTmp.resolveSibling("probe-rename");
					try {
						Files.move(lockedTmp, probe);
						Files.move(probe, lockedTmp);
					} catch (IOException expected) {
						lockEffective[0] = true;
					}
					throw new IOException("progress callback failed");
				}
			}
		};
		TransactionException e = null;
		try {
			e = org.junit.jupiter.api.Assertions.assertThrows(TransactionException.class,
					() -> Transaction.execute(s.journal, s.txId, s.changes, hooks));
		} finally {
			lock[0].close();
		}
		org.junit.jupiter.api.Assumptions.assumeTrue(lockEffective[0], "JDK opens files with FILE_SHARE_DELETE here");
		assertTrue(e.worldUnchanged());
		assertTree(s.oldTree, readTree(s.root).entrySet().stream()
				.filter(en -> !en.getKey().contains(".mcase-") && !en.getKey().startsWith("journal/"))
				.collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)), "world");
		// "Unchanged" was promised, so a later start-up recovery must not change the world.
		Recovery.recoverAll(s.journal);
		Map<String, byte[]> after = readTree(s.root);
		assertTree(s.oldTree, after, "after recovery following an aborted transaction with worldUnchanged=true");
		assertNoLeftovers(after, "after recovery");
	}

	// ---- no-op sanity ---------------------------------------------------------------------------------------------

	@Test
	void recoveryOnCleanWorldWithEmptyJournalDoesNothing(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		Files.createDirectories(s.journal);
		assertTrue(Recovery.recoverAll(s.journal).isEmpty());
		assertTree(s.oldTree, readTree(s.root), "world");
	}

	@Test
	void crashRunsAreIsolatedFromEachOther(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		CrashRun first = runWithCrash(s, 5);
		CrashRun second = runWithCrash(s, 5);
		assertEquals(first.hook().crashStep, second.hook().crashStep);
		TxnTestSupport.assertTree(first.hook().snapshot, second.hook().snapshot, "deterministic snapshot");
	}
}
