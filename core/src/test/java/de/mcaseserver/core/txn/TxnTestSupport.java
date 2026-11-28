package de.mcaseserver.core.txn;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/** Shared helpers for transaction tests: file-tree snapshots, the mixed scenario and the crash-injection hook. */
final class TxnTestSupport {
	static final String TX = "tx-test-0001";

	private TxnTestSupport() {
	}

	/** Thrown by {@link CrashHook}; stands for the process dying at this point. */
	static final class SimulatedCrash extends RuntimeException {
		private static final long serialVersionUID = 1L;

		SimulatedCrash(String message) {
			super(message);
		}
	}

	static byte[] bytes(long seed, int length) {
		byte[] data = new byte[length];
		new Random(seed).nextBytes(data);
		return data;
	}

	// ---- file trees --------------------------------------------------------------------------------------------------

	/** All regular files under {@code root} (relative path with '/' to content). Directories are not recorded. */
	static Map<String, byte[]> readTree(Path root) {
		Map<String, byte[]> tree = new TreeMap<>();
		try (Stream<Path> walk = Files.walk(root)) {
			for (Path p : walk.toList()) {
				if (Files.isRegularFile(p)) {
					tree.put(root.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return tree;
	}

	/** Deletes everything below {@code root}, keeps {@code root} itself. */
	static void wipe(Path root) {
		try (Stream<Path> walk = Files.walk(root)) {
			List<Path> all = walk.sorted(Comparator.reverseOrder()).toList();
			for (Path p : all) {
				if (!p.equals(root)) {
					Files.delete(p);
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	static void restore(Path root, Map<String, byte[]> tree) {
		wipe(root);
		try {
			for (Map.Entry<String, byte[]> e : tree.entrySet()) {
				Path file = root.resolve(e.getKey());
				Files.createDirectories(file.getParent());
				Files.write(file, e.getValue());
			}
		} catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	static boolean treeEquals(Map<String, byte[]> a, Map<String, byte[]> b) {
		if (!a.keySet().equals(b.keySet())) {
			return false;
		}
		for (Map.Entry<String, byte[]> e : a.entrySet()) {
			if (!Arrays.equals(e.getValue(), b.get(e.getKey()))) {
				return false;
			}
		}
		return true;
	}

	static String describeDiff(Map<String, byte[]> expected, Map<String, byte[]> actual) {
		StringBuilder sb = new StringBuilder();
		TreeSet<String> keys = new TreeSet<>(expected.keySet());
		keys.addAll(actual.keySet());
		for (String key : keys) {
			byte[] e = expected.get(key);
			byte[] a = actual.get(key);
			if (e == null) {
				sb.append("\n  unexpected file: ").append(key);
			} else if (a == null) {
				sb.append("\n  missing file: ").append(key);
			} else if (!Arrays.equals(e, a)) {
				sb.append("\n  content differs: ").append(key);
			}
		}
		return sb.toString();
	}

	static void assertTree(Map<String, byte[]> expected, Map<String, byte[]> actual, String context) {
		if (!treeEquals(expected, actual)) {
			fail(context + ": tree differs:" + describeDiff(expected, actual));
		}
	}

	/** Names of files that must never survive a finished transaction: temp, undo files and anything in the journal. */
	static List<String> leftovers(Map<String, byte[]> tree) {
		List<String> result = new ArrayList<>();
		for (String name : tree.keySet()) {
			if (name.contains(".mcase-tmp-") || name.contains(".mcase-undo-") || name.startsWith("journal/")) {
				result.add(name);
			}
		}
		return result;
	}

	static void assertNoLeftovers(Map<String, byte[]> tree, String context) {
		assertTrue(leftovers(tree).isEmpty(), () -> context + ": leftovers " + leftovers(tree));
	}

	// ---- scenario ----------------------------------------------------------------------------------------------------

	enum Which {
		OLD, NEW
	}

	/**
	 * Mixed transaction over two directories. Layout below {@code root}: {@code a/}, {@code b/}, {@code journal/}.
	 * Changes in order: 0 replace {@code a/r.0.0.mca}, 1 create {@code a/created.mca}, 2 delete existing
	 * {@code b/gone.bin}, 3 delete missing {@code b/absent.bin}, and (with {@code extra}) 4 replace {@code b/second.bin}.
	 */
	static final class Scenario {
		final Path root;
		final Path dirA;
		final Path dirB;
		final Path journal;
		final String txId = TX;
		final Map<String, byte[]> oldTree = new TreeMap<>();
		final Map<String, byte[]> newTree = new TreeMap<>();
		final List<FileChange> changes = new ArrayList<>();

		Scenario(Path rootDir, boolean extra) {
			this.root = rootDir.toAbsolutePath().normalize();
			this.dirA = root.resolve("a");
			this.dirB = root.resolve("b");
			this.journal = root.resolve("journal");

			byte[] untouched = bytes(1, 300);
			byte[] oldRegion = bytes(2, 5000);
			byte[] newRegion = bytes(3, 7000);
			byte[] created = bytes(4, 1234);
			byte[] gone = bytes(5, 999);

			oldTree.put("a/untouched.bin", untouched);
			oldTree.put("a/r.0.0.mca", oldRegion);
			oldTree.put("b/gone.bin", gone);
			newTree.put("a/untouched.bin", untouched);
			newTree.put("a/r.0.0.mca", newRegion);
			newTree.put("a/created.mca", created);

			changes.add(new FileChange.Write(dirA.resolve("r.0.0.mca"), newRegion, FileChange.Verifier.NONE));
			changes.add(new FileChange.Write(dirA.resolve("created.mca"), created, FileChange.Verifier.NONE));
			changes.add(new FileChange.Delete(dirB.resolve("gone.bin")));
			changes.add(new FileChange.Delete(dirB.resolve("absent.bin")));
			if (extra) {
				byte[] oldSecond = bytes(6, 64);
				byte[] newSecond = bytes(7, 65);
				oldTree.put("b/second.bin", oldSecond);
				newTree.put("b/second.bin", newSecond);
				changes.add(new FileChange.Write(dirB.resolve("second.bin"), newSecond, FileChange.Verifier.NONE));
			}
			reset();
		}

		/** Restores the pristine pre-transaction state (no journal). */
		void reset() {
			restore(root, oldTree);
			try {
				Files.createDirectories(dirA);
				Files.createDirectories(dirB);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}

		Path manifestFile() {
			return Manifest.file(journal, txId);
		}

		Path tmp(Path target) {
			return Manifest.tmpPath(target, txId);
		}

		Path undo(Path target) {
			return Manifest.undoPath(target, txId);
		}

		Path target(int index) {
			return changes.get(index).target();
		}

		/** Which of the two consistent states the tree is in; fails if it is neither (a torn mixed state). */
		Which assertAtomic(Map<String, byte[]> actual, String context) {
			if (treeEquals(oldTree, actual)) {
				return Which.OLD;
			}
			if (treeEquals(newTree, actual)) {
				return Which.NEW;
			}
			return fail(context + ": neither entirely old nor entirely new. diff to old:" + describeDiff(oldTree, actual)
					+ "\n  diff to new:" + describeDiff(newTree, actual));
		}
	}

	// ---- hooks -------------------------------------------------------------------------------------------------------

	/** Records every hook call in order. */
	static class RecordingHook implements Transaction.Hooks {
		final List<String> events = new ArrayList<>();

		@Override
		public void step(String name) {
			events.add(name);
		}

		@Override
		public void beforeCommit() {
			events.add("beforeCommit");
		}

		@Override
		public void afterCommit() {
			events.add("afterCommit");
		}
	}

	/**
	 * Simulates process death: at the {@code crashAt}-th {@code step} call (1-based) it snapshots the whole tree of
	 * {@code root} and throws; every later call throws as well, so no in-process cleanup or recovery can make progress
	 * "after death". The snapshot is the authoritative crash state.
	 */
	static final class CrashHook implements Transaction.Hooks {
		final int crashAt;
		final Path root;
		final List<String> steps = new ArrayList<>();
		int afterCommitCalls;
		boolean crashed;
		String crashStep;
		Map<String, byte[]> snapshot;

		CrashHook(int crashAt, Path root) {
			this.crashAt = crashAt;
			this.root = root;
		}

		@Override
		public void step(String name) {
			steps.add(name);
			if (crashed) {
				throw new SimulatedCrash("dead process, step " + name);
			}
			if (steps.size() == crashAt) {
				crashed = true;
				crashStep = name;
				snapshot = readTree(root);
				throw new SimulatedCrash("crash at step " + name);
			}
		}

		@Override
		public void afterCommit() {
			afterCommitCalls++;
		}
	}

	record CrashRun(CrashHook hook, TransactionException thrown) {
	}

	/** Runs the scenario with a crash at the given step number from the pristine state. */
	static CrashRun runWithCrash(Scenario s, int crashAt) {
		s.reset();
		CrashHook hook = new CrashHook(crashAt, s.root);
		TransactionException thrown = null;
		try {
			Transaction.execute(s.journal, s.txId, s.changes, hook);
		} catch (TransactionException e) {
			thrown = e;
		}
		return new CrashRun(hook, thrown);
	}

	/** Step names of an uninterrupted run. */
	static List<String> dryRunSteps(Scenario s) throws TransactionException {
		s.reset();
		RecordingHook hook = new RecordingHook();
		Transaction.execute(s.journal, s.txId, s.changes, hook);
		List<String> steps = new ArrayList<>(hook.events);
		steps.removeIf(e -> e.equals("beforeCommit") || e.equals("afterCommit"));
		s.reset();
		return steps;
	}

	/**
	 * Runs {@link Recovery#recoverAll} on the current state of {@code s.root} and checks the contract: atomic result,
	 * forward for COMMITTING/COMMITTED, back for PREPARED, nothing left over, no UNRESOLVED, and idempotence over two more
	 * runs.
	 */
	static Which recoverAndCheck(Scenario s, String context) throws IOException {
		Manifest.State before = null;
		if (Files.exists(s.manifestFile())) {
			before = Manifest.load(s.manifestFile()).state;
		}
		List<Recovery.Result> results = Recovery.recoverAll(s.journal);
		for (Recovery.Result r : results) {
			assertTrue(r.outcome() != Recovery.Outcome.UNRESOLVED, () -> context + ": unresolved " + r);
		}
		Map<String, byte[]> after = readTree(s.root);
		Which which = s.assertAtomic(after, context + " after recovery (manifest was " + before + ")");
		assertNoLeftovers(after, context + " after recovery");
		if (before == Manifest.State.COMMITTING || before == Manifest.State.COMMITTED) {
			assertEquals(Which.NEW, which, context + ": manifest was " + before);
		} else if (before == Manifest.State.PREPARED) {
			assertEquals(Which.OLD, which, context + ": manifest was PREPARED");
		}
		if (before != null) {
			assertEquals(1, results.size(), context);
			Recovery.Outcome expected = switch (before) {
				case PREPARED -> Recovery.Outcome.ROLLED_BACK;
				case COMMITTING -> Recovery.Outcome.ROLLED_FORWARD;
				case COMMITTED -> Recovery.Outcome.CLEANED_UP;
			};
			assertEquals(expected, results.get(0).outcome(), context);
		}
		for (int i = 0; i < 2; i++) {
			List<Recovery.Result> again = Recovery.recoverAll(s.journal);
			assertTrue(again.isEmpty(), () -> context + ": second recovery found work " + again);
			assertTree(after, readTree(s.root), context + ": recovery not idempotent");
		}
		return which;
	}
}
