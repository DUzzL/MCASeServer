package de.mcaseserver.core.txn;

import static de.mcaseserver.core.txn.TxnTestSupport.assertNoLeftovers;
import static de.mcaseserver.core.txn.TxnTestSupport.assertTree;
import static de.mcaseserver.core.txn.TxnTestSupport.readTree;
import static de.mcaseserver.core.txn.TxnTestSupport.recoverAndCheck;
import static de.mcaseserver.core.txn.TxnTestSupport.restore;
import static de.mcaseserver.core.txn.TxnTestSupport.runWithCrash;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.txn.TxnTestSupport.CrashRun;
import de.mcaseserver.core.txn.TxnTestSupport.Scenario;
import de.mcaseserver.core.txn.TxnTestSupport.Which;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Crash injection at every hook step of a mixed transaction. The hook records a snapshot of the directory tree at the
 * crash point (the "power loss" state) and keeps throwing afterwards, so nothing after the crash point can influence
 * that snapshot. Both the snapshot and the live in-process end state are then recovered and checked.
 */
class TransactionCrashTest {
	private static final List<String> BASE_STEPS = List.of("prepared", "tmp-written", "committing", "moved-original-0",
			"moved-new-0", "moved-new-1", "moved-original-2", "verified", "committed");
	private static final int EXTRA_STEP_COUNT = 11;

	static Stream<Arguments> crashPoints() {
		return Stream.concat(IntStream.rangeClosed(1, BASE_STEPS.size()).mapToObj(n -> Arguments.of(false, n)),
				IntStream.rangeClosed(1, EXTRA_STEP_COUNT).mapToObj(n -> Arguments.of(true, n)));
	}

	@Test
	void crashPointsOfTheScenariosAreExactlyTheEnumeratedOnes(@TempDir Path tmp) throws Exception {
		assertEquals(BASE_STEPS, TxnTestSupport.dryRunSteps(new Scenario(tmp, false)));
		assertEquals(EXTRA_STEP_COUNT, TxnTestSupport.dryRunSteps(new Scenario(tmp, true)).size());
	}

	@ParameterizedTest(name = "extra={0}, crash at step #{1}")
	@MethodSource("crashPoints")
	void powerLossSnapshotAtEveryStepRecoversToEntirelyOldOrEntirelyNew(boolean extra, int n, @TempDir Path tmp)
			throws Exception {
		Scenario s = new Scenario(tmp, extra);
		CrashRun run = runWithCrash(s, n);
		assertTrue(run.hook().crashed, "crash point #" + n + " was never reached");
		assertNotNull(run.hook().snapshot);

		// Fresh state: exactly the files that were on disk at the crash point.
		restore(s.root, run.hook().snapshot);
		Which which = recoverAndCheck(s, "snapshot at step " + n + " (" + run.hook().crashStep + ")");

		// Expected direction by crash point: before the manifest says COMMITTING the world is rolled back.
		String step = run.hook().crashStep;
		if (step.equals("prepared") || step.equals("tmp-written")) {
			assertEquals(Which.OLD, which, step);
		} else {
			assertEquals(Which.NEW, which, step);
		}
	}

	@ParameterizedTest(name = "extra={0}, crash at step #{1}")
	@MethodSource("crashPoints")
	void liveStateAfterTheInProcessFailureIsConsistentAndRecoverable(boolean extra, int n, @TempDir Path tmp)
			throws Exception {
		Scenario s = new Scenario(tmp, extra);
		CrashRun run = runWithCrash(s, n);
		assertTrue(run.hook().crashed);
		String step = run.hook().crashStep;
		Map<String, byte[]> live = readTree(s.root);

		if (run.thrown() == null) {
			// execute() absorbed the failure by completing forward itself.
			assertTree(s.newTree, live, "execute returned normally after crash at " + step);
			assertNoLeftovers(live, "execute returned normally");
			return;
		}
		if (run.thrown().worldUnchanged()) {
			assertTree(s.oldTree, live, "worldUnchanged reported after crash at " + step);
			assertNoLeftovers(live, "worldUnchanged reported");
			// The same must hold for a restart: nothing to recover and nothing changes.
			assertTrue(Recovery.recoverAll(s.journal).isEmpty());
			assertTree(s.oldTree, readTree(s.root), "recovery after clean abort");
			return;
		}
		// Not unchanged: the live tree may be mid-commit, but recovery must still end atomically in the new state.
		Which which = recoverAndCheck(s, "live state after crash at " + step);
		assertEquals(Which.NEW, which);
	}

	@ParameterizedTest(name = "extra={0}")
	@ValueSource(booleans = {false, true})
	void crashBeforeTheManifestSaysCommittingNeverTouchesTargetsAndReportsWorldUnchanged(boolean extra,
			@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, extra);
		for (int n = 1; n <= 3; n++) {
			CrashRun run = runWithCrash(s, n);
			assertNotNull(run.thrown(), "crash #" + n);
			assertTrue(run.thrown().worldUnchanged(), "crash #" + n);
			Map<String, byte[]> live = readTree(s.root);
			assertTree(s.oldTree, live, "crash #" + n);
			assertNoLeftovers(live, "crash #" + n);
			assertEquals(n == 3 ? 1 : 0, run.hook().afterCommitCalls, "afterCommit calls, crash #" + n);
		}
	}

	@Test
	void crashAfterTheLastMoveIsCompletedInProcess(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		// Step 7 is the last move, step 8 "verified": recovery needs no more moves, so execute() can finish normally.
		for (int n : new int[] {7, 8}) {
			CrashRun run = runWithCrash(s, n);
			assertNull(run.thrown(), "crash at step " + run.hook().crashStep);
			Map<String, byte[]> live = readTree(s.root);
			assertTree(s.newTree, live, "step " + n);
			assertNoLeftovers(live, "step " + n);
		}
	}

	/**
	 * Regression (inconsistency, fixed): if the hook throws at "committed" - after the manifest says COMMITTED and
	 * every target is verified - the in-process recovery cleans up and finds the work done (outcome CLEANED_UP), but
	 * {@code execute} only returns normally for ROLLED_FORWARD and throws {@code TransactionException("commit
	 * interrupted; recovery pending", worldUnchanged=false)} although nothing is pending any more. A crash at "verified"
	 * with the same end state returns normally (see crashAfterTheLastMoveIsCompletedInProcess).
	 */
	@Test
	void crashAtCommittedStepDoesNotReportAPendingRecoveryForACompletedTransaction(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		CrashRun run = runWithCrash(s, BASE_STEPS.size());
		assertEquals("committed", run.hook().crashStep);
		Map<String, byte[]> live = readTree(s.root);
		assertTree(s.newTree, live, "world is completely new and cleaned up");
		assertNoLeftovers(live, "committed");
		assertNull(run.thrown(), () -> "execute reported: " + run.thrown().getMessage());
	}

	// ---- torn power-loss states of the PREPARED phase ---------------------------------------------------------------

	enum Torn {
		EMPTY_TEMP_FILES, HALF_WRITTEN_TEMP_FILES, STALE_MANIFEST_TEMP_COMMITTING
	}

	@ParameterizedTest
	@EnumSource(Torn.class)
	void tornPreparedPhaseRollsBack(Torn torn, @TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, true);
		CrashRun run = runWithCrash(s, 2);
		assertEquals("tmp-written", run.hook().crashStep);
		restore(s.root, run.hook().snapshot);
		switch (torn) {
			case EMPTY_TEMP_FILES -> truncateTempFiles(s, 0);
			case HALF_WRITTEN_TEMP_FILES -> truncateTempFiles(s, 100);
			case STALE_MANIFEST_TEMP_COMMITTING -> {
				// Power loss inside Manifest.save(COMMITTING): the atomic rename did not happen, the temp file remains.
				Path stale = s.journal.resolve(s.txId + ".json.tmp");
				String committing = Files.readString(s.manifestFile()).replace("PREPARED", "COMMITTING");
				Files.writeString(stale, committing);
			}
		}
		Which which = recoverAndCheck(s, "torn " + torn);
		assertEquals(Which.OLD, which);
	}

	private static void truncateTempFiles(Scenario s, long size) throws IOException {
		int truncated = 0;
		for (FileChange c : s.changes) {
			Path tmpFile = s.tmp(c.target());
			if (Files.exists(tmpFile)) {
				try (FileChannel ch = FileChannel.open(tmpFile, StandardOpenOption.WRITE)) {
					ch.truncate(Math.min(size, ch.size()));
				}
				truncated++;
			}
		}
		assertTrue(truncated >= 3, "expected temp files to exist");
	}

	@Test
	void garbageManifestTempFileInTheJournalIsRemovedAndHarmless(@TempDir Path tmp) throws Exception {
		Scenario s = new Scenario(tmp, false);
		Files.createDirectories(s.journal);
		Files.writeString(s.journal.resolve("whatever.json.tmp"), "{ not json");
		assertTrue(Recovery.recoverAll(s.journal).isEmpty());
		assertTree(s.oldTree, readTree(s.root), "world");
	}

	@Test
	void recoveryOfMissingJournalDirectoryDoesNothing(@TempDir Path tmp) throws Exception {
		assertTrue(Recovery.recoverAll(tmp.resolve("no-such-journal")).isEmpty());
	}
}
