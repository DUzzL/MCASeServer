package de.mcaseserver.core.txn;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Completes or undoes interrupted transactions; runs at server start before any world file is opened. Idempotent: it
 * may itself be interrupted and simply run again.
 *
 * <ul>
 *   <li>{@code PREPARED}: no target was touched; temp files are deleted (rolled back).</li>
 *   <li>{@code COMMITTING}: every entry is driven to its new state using the verified temp files (rolled forward).
 *       An entry that matches neither the old nor the new hash is left untouched and reported (unresolved); its undo
 *       file and the manifest are kept.</li>
 *   <li>{@code COMMITTED}: only cleanup of undo files remains.</li>
 * </ul>
 */
public final class Recovery {
	public enum Outcome {
		ROLLED_BACK, ROLLED_FORWARD, CLEANED_UP, UNRESOLVED
	}

	/**
	 * Result per transaction.
	 *
	 * @param unresolved targets that need manual attention (empty unless outcome is UNRESOLVED)
	 */
	public record Result(String txId, Outcome outcome, List<Path> targets, List<Path> unresolved, String detail) {
	}

	private Recovery() {
	}

	/** Recovers every manifest in the journal directory. */
	public static List<Result> recoverAll(Path journalDir) throws IOException {
		List<Result> results = new ArrayList<>();
		if (!Files.isDirectory(journalDir, LinkOption.NOFOLLOW_LINKS)) {
			return results;
		}
		List<Path> manifests = new ArrayList<>();
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(journalDir, "*.json")) {
			for (Path file : stream) {
				manifests.add(file);
			}
		}
		manifests.sort(null);
		for (Path file : manifests) {
			results.add(recoverOne(journalDir, file, Transaction.Hooks.NONE));
		}
		// Left-over temp files of the manifest writer itself.
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(journalDir, "*.json.tmp")) {
			for (Path file : stream) {
				Files.deleteIfExists(file);
			}
		}
		return results;
	}

	static Result recoverOne(Path journalDir, Path manifestFile, Transaction.Hooks hooks) {
		Manifest manifest;
		try {
			manifest = Manifest.load(manifestFile);
		} catch (IOException e) {
			return new Result(manifestFile.getFileName().toString(), Outcome.UNRESOLVED, List.of(), List.of(),
					"manifest unreadable: " + e.getMessage());
		}
		List<Path> targets = manifest.entries.stream().map(Manifest.Entry::target).toList();
		try {
			Manifest.State found = manifest.state;
			if (manifest.state == Manifest.State.PREPARED) {
				for (Manifest.Entry entry : manifest.entries) {
					Files.deleteIfExists(Manifest.tmpPath(entry.target(), manifest.txId));
				}
				Files.deleteIfExists(manifestFile);
				return new Result(manifest.txId, Outcome.ROLLED_BACK, targets, List.of(), "");
			}
			if (manifest.state == Manifest.State.COMMITTING && !canRollForward(manifest)) {
				// All or nothing: if the new state cannot be reached for every file, go back to the old state.
				List<Path> blocked = rollBackBlockers(manifest);
				if (!blocked.isEmpty()) {
					restoreHoles(manifest);
					return new Result(manifest.txId, Outcome.UNRESOLVED, targets, blocked,
							"neither the old nor the new state can be restored for all files");
				}
				rollBack(manifest, hooks);
				Files.deleteIfExists(manifestFile);
				FileOps.syncDirectory(journalDir);
				return new Result(manifest.txId, Outcome.ROLLED_BACK, targets, List.of(), "");
			}
			if (manifest.state == Manifest.State.COMMITTING) {
				List<Path> unresolved = rollForward(manifest, hooks);
				if (!unresolved.isEmpty()) {
					return new Result(manifest.txId, Outcome.UNRESOLVED, targets, unresolved,
							"files match neither the old nor the new state");
				}
				manifest.state = Manifest.State.COMMITTED;
				manifest.save(journalDir);
			}
			cleanupCommitted(journalDir, manifest);
			return new Result(manifest.txId, found == Manifest.State.COMMITTED ? Outcome.CLEANED_UP
					: Outcome.ROLLED_FORWARD, targets, List.of(), "");
		} catch (IOException | RuntimeException e) {
			return new Result(manifest.txId, Outcome.UNRESOLVED, targets, targets, e.getClass().getSimpleName()
					+ (e.getMessage() == null ? "" : ": " + e.getMessage()));
		}
	}

	/** True if every entry can reach its new state (checked before anything is moved). */
	private static boolean canRollForward(Manifest manifest) throws IOException {
		for (Manifest.Entry entry : manifest.entries) {
			Path target = entry.target();
			String current = FileOps.sha256(target);
			boolean undoFree = !Files.exists(Manifest.undoPath(target, manifest.txId), LinkOption.NOFOLLOW_LINKS);
			if (entry.op() == Manifest.Op.WRITE) {
				if (entry.newSha().equals(current)) {
					continue;
				}
				boolean tmpValid = entry.newSha().equals(FileOps.sha256(Manifest.tmpPath(target, manifest.txId)));
				boolean targetReady = current == null || (current.equals(entry.oldSha()) && undoFree);
				if (!tmpValid || !targetReady) {
					return false;
				}
			} else if (current != null && !(current.equals(entry.oldSha()) && undoFree)) {
				return false;
			}
		}
		return true;
	}

	/** Targets that cannot be brought back to their old state; empty if a roll-back is possible. */
	private static List<Path> rollBackBlockers(Manifest manifest) throws IOException {
		List<Path> blocked = new ArrayList<>();
		for (Manifest.Entry entry : manifest.entries) {
			Path target = entry.target();
			String current = FileOps.sha256(target);
			if (Objects.equals(current, entry.oldSha())) {
				continue;
			}
			boolean currentIsNew = entry.op() == Manifest.Op.WRITE ? entry.newSha().equals(current) : current == null;
			// An absent target whose original sits in the undo file (moved away, new file not moved in) is restorable.
			if (!currentIsNew && current != null) {
				blocked.add(target);
			} else if (entry.oldSha() != null
					&& !entry.oldSha().equals(FileOps.sha256(Manifest.undoPath(target, manifest.txId)))) {
				blocked.add(target);
			}
		}
		return blocked;
	}

	/**
	 * In an unresolvable transaction, puts originals back where a target to be rewritten is missing entirely: the server
	 * would otherwise regenerate a whole region over the hole. Other files are left exactly as found.
	 */
	private static void restoreHoles(Manifest manifest) throws IOException {
		for (Manifest.Entry entry : manifest.entries) {
			Path target = entry.target();
			Path undo = Manifest.undoPath(target, manifest.txId);
			if (entry.op() == Manifest.Op.WRITE && entry.oldSha() != null && FileOps.sha256(target) == null
					&& entry.oldSha().equals(FileOps.sha256(undo))) {
				FileOps.move(undo, target);
			}
		}
	}

	/** Restores every entry's old state; only called after {@link #rollBackBlockers} found nothing. */
	private static void rollBack(Manifest manifest, Transaction.Hooks hooks) throws IOException {
		for (Manifest.Entry entry : manifest.entries) {
			Path target = entry.target();
			Path undo = Manifest.undoPath(target, manifest.txId);
			if (!Objects.equals(FileOps.sha256(target), entry.oldSha())) {
				if (entry.oldSha() == null) {
					Files.deleteIfExists(target);
				} else {
					FileOps.move(undo, target);
				}
				hooks.step("rolled-back-" + target.getFileName());
			}
			Files.deleteIfExists(undo);
			Files.deleteIfExists(Manifest.tmpPath(target, manifest.txId));
		}
		Set<Path> dirs = new LinkedHashSet<>();
		manifest.entries.forEach(e -> dirs.add(e.target().getParent()));
		dirs.forEach(FileOps::syncDirectory);
	}

	/** Drives every entry to its new state; returns targets that could not be resolved. */
	private static List<Path> rollForward(Manifest manifest, Transaction.Hooks hooks) throws IOException {
		List<Path> unresolved = new ArrayList<>();
		for (Manifest.Entry entry : manifest.entries) {
			Path target = entry.target();
			Path tmp = Manifest.tmpPath(target, manifest.txId);
			Path undo = Manifest.undoPath(target, manifest.txId);
			String current = FileOps.sha256(target);
			if (entry.op() == Manifest.Op.WRITE) {
				if (entry.newSha().equals(current)) {
					continue;
				}
				boolean tmpValid = entry.newSha().equals(FileOps.sha256(tmp));
				boolean targetIsOld = current != null && current.equals(entry.oldSha());
				boolean targetFree = current == null;
				if (!tmpValid || !(targetIsOld || targetFree)) {
					unresolved.add(target);
					continue;
				}
				if (targetIsOld) {
					if (Files.exists(undo, LinkOption.NOFOLLOW_LINKS)) {
						unresolved.add(target);
						continue;
					}
					FileOps.move(target, undo);
				}
				FileOps.move(tmp, target);
				hooks.step("recovered-" + target.getFileName());
			} else {
				if (current == null) {
					continue;
				}
				if (!current.equals(entry.oldSha()) || Files.exists(undo, LinkOption.NOFOLLOW_LINKS)) {
					unresolved.add(target);
					continue;
				}
				FileOps.move(target, undo);
				hooks.step("recovered-" + target.getFileName());
			}
		}
		Set<Path> dirs = new LinkedHashSet<>();
		manifest.entries.forEach(e -> dirs.add(e.target().getParent()));
		dirs.forEach(FileOps::syncDirectory);
		return unresolved;
	}

	/** Deletes undo files and then the manifest (in this order, so an undo file never exists without its manifest). */
	static void cleanupCommitted(Path journalDir, Manifest manifest) throws IOException {
		for (Manifest.Entry entry : manifest.entries) {
			Files.deleteIfExists(Manifest.undoPath(entry.target(), manifest.txId));
			Files.deleteIfExists(Manifest.tmpPath(entry.target(), manifest.txId));
		}
		Files.deleteIfExists(Manifest.file(journalDir, manifest.txId));
		FileOps.syncDirectory(journalDir);
	}
}
