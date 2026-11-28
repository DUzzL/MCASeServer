package de.mcaseserver.core.txn;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Applies a set of file changes all-or-nothing, crash-safe, using a write-ahead manifest.
 *
 * <ol>
 *   <li>Manifest {@code PREPARED} (hashes of originals and new contents) is written atomically.</li>
 *   <li>New contents are written to temp files next to their targets ({@code *.mcase-tmp-<tx>}), forced to disk and
 *       verified (hash plus a caller-supplied structural check).</li>
 *   <li>{@link Hooks#beforeCommit()} decides (for example: no concurrent server access) - it may still abort.</li>
 *   <li>Manifest {@code COMMITTING}. From here on, a crash is completed forward by {@link Recovery}.</li>
 *   <li>For each target: original renamed to {@code *.mcase-undo-<tx>}, temp renamed to the target (atomic renames
 *       within one directory, never copy-and-delete).</li>
 *   <li>Targets verified, manifest {@code COMMITTED}, undo files deleted, manifest deleted.</li>
 * </ol>
 * Temp and undo files live next to their targets so every rename stays on one file system; their names never match
 * the region file pattern, so neither the server nor the panel picks them up.
 */
public final class Transaction {
	static final Pattern TX_ID = Pattern.compile("^[A-Za-z0-9-]{8,64}$");

	/** Callbacks into the caller. */
	public interface Hooks {
		/** Called after each step with a step name; used for progress and, in tests, crash injection. */
		default void step(String name) throws IOException {
		}

		/** Last chance to abort before any target is touched; throw to abort. */
		default void beforeCommit() throws IOException {
		}

		/** Called once after the commit phase ended (successfully or not), if {@link #beforeCommit()} returned. */
		default void afterCommit() {
		}

		Hooks NONE = new Hooks() {
		};
	}

	private Transaction() {
	}

	/**
	 * Executes the changes. On return, all changes are applied and verified.
	 *
	 * @throws TransactionException if the transaction did not complete; see {@link TransactionException#worldUnchanged()}
	 */
	public static void execute(Path journalDir, String txId, List<FileChange> changes, Hooks hooks)
			throws TransactionException {
		if (!TX_ID.matcher(txId).matches()) {
			throw new IllegalArgumentException("invalid transaction id");
		}
		List<FileChange> normalized = validate(changes);
		Manifest manifest = null;
		List<Path> tmpFiles = new ArrayList<>();
		try {
			Files.createDirectories(journalDir);
			List<Manifest.Entry> entries = new ArrayList<>();
			for (FileChange change : normalized) {
				String oldSha = FileOps.sha256(change.target());
				if (change instanceof FileChange.Write write) {
					entries.add(new Manifest.Entry(write.target(), Manifest.Op.WRITE, oldSha, FileOps.sha256(write.content())));
				} else {
					entries.add(new Manifest.Entry(change.target(), Manifest.Op.DELETE, oldSha, null));
				}
			}
			manifest = new Manifest(txId, Manifest.State.PREPARED, entries);
			manifest.save(journalDir);
			hooks.step("prepared");

			for (int i = 0; i < normalized.size(); i++) {
				if (normalized.get(i) instanceof FileChange.Write write) {
					Path tmp = Manifest.tmpPath(write.target(), txId);
					tmpFiles.add(tmp);
					FileOps.writeNew(tmp, write.content());
					if (!entries.get(i).newSha().equals(FileOps.sha256(tmp))) {
						throw new IOException("temp file verification failed: " + tmp.getFileName());
					}
					write.verifier().verify(tmp);
				}
			}
			for (Path tmp : tmpFiles) {
				FileOps.syncDirectory(tmp.getParent());
			}
			hooks.step("tmp-written");
		} catch (IOException | RuntimeException e) {
			throw abortBeforeCommit(journalDir, txId, manifest, tmpFiles, hooks, e);
		}

		try {
			hooks.beforeCommit();
		} catch (IOException | RuntimeException e) {
			throw abortBeforeCommit(journalDir, txId, manifest, tmpFiles, hooks, e);
		}

		try {
			try {
				// Targets must still be exactly what was planned; nothing may have written them since preparing.
				for (Manifest.Entry entry : manifest.entries) {
					if (!java.util.Objects.equals(entry.oldSha(), FileOps.sha256(entry.target()))) {
						throw new IOException("target changed since prepare: " + entry.target().getFileName());
					}
				}
				manifest.state = Manifest.State.COMMITTING;
				manifest.save(journalDir);
				hooks.step("committing");
			} catch (IOException | RuntimeException e) {
				// The manifest may or may not say COMMITTING; no target was touched yet either way.
				throw abortBeforeCommit(journalDir, txId, manifest, tmpFiles, hooks, e);
			}
			try {
				int index = 0;
				for (Manifest.Entry entry : manifest.entries) {
					Path undo = Manifest.undoPath(entry.target(), txId);
					if (entry.oldSha() != null) {
						FileOps.move(entry.target(), undo);
						hooks.step("moved-original-" + index);
					}
					if (entry.op() == Manifest.Op.WRITE) {
						FileOps.move(Manifest.tmpPath(entry.target(), txId), entry.target());
						hooks.step("moved-new-" + index);
					}
					index++;
				}
				syncDirectories(manifest);
				verifyTargets(manifest, normalized);
				hooks.step("verified");
				manifest.state = Manifest.State.COMMITTED;
				manifest.save(journalDir);
				hooks.step("committed");
				Recovery.cleanupCommitted(journalDir, manifest);
			} catch (IOException | RuntimeException e) {
				// Try to finish forward right away; if that fails the manifest stays for startup recovery.
				Recovery.Result result = Recovery.recoverOne(journalDir, Manifest.file(journalDir, txId), hooks);
				switch (result.outcome()) {
					case ROLLED_FORWARD, CLEANED_UP -> {
						return;
					}
					case ROLLED_BACK -> throw new TransactionException("commit failed and was rolled back: " + describe(e),
							true, e);
					case UNRESOLVED -> throw new TransactionException("commit interrupted; recovery pending: "
							+ describe(e), false, e);
				}
			}
		} finally {
			hooks.afterCommit();
		}
	}

	private static List<FileChange> validate(List<FileChange> changes) {
		if (changes.isEmpty()) {
			throw new IllegalArgumentException("no changes");
		}
		// Keyed case-insensitively: Path.equals is case sensitive on macOS and Linux, but APFS (and NTFS) are not, so two
		// spellings can name the same file. World file names are lower case, so this never rejects a legitimate set.
		Set<String> targets = new HashSet<>();
		List<FileChange> normalized = new ArrayList<>();
		for (FileChange change : changes) {
			Path target = change.target().toAbsolutePath().normalize();
			if (!targets.add(target.toString().toLowerCase(Locale.ROOT))) {
				throw new IllegalArgumentException("duplicate target " + target.getFileName());
			}
			if (target.getParent() == null || !Files.isDirectory(target.getParent(), LinkOption.NOFOLLOW_LINKS)) {
				throw new IllegalArgumentException("target directory missing for " + target.getFileName());
			}
			normalized.add(change instanceof FileChange.Write w ? new FileChange.Write(target, w.content(), w.verifier())
					: new FileChange.Delete(target));
		}
		return normalized;
	}

	/**
	 * Undoes a transaction whose targets were not touched yet; returns the exception for the caller to throw. The manifest must stop saying COMMITTING
	 * before any temp file goes away, otherwise recovery would roll forward an incomplete set. If that cannot be
	 * guaranteed, the temp files are kept and the transaction is completed by recovery instead.
	 */
	private static TransactionException abortBeforeCommit(Path journalDir, String txId, Manifest manifest,
			List<Path> tmpFiles, Hooks hooks, Throwable cause) {
		Path file = Manifest.file(journalDir, txId);
		if (manifest != null && manifest.state != Manifest.State.PREPARED) {
			manifest.state = Manifest.State.PREPARED;
			try {
				manifest.save(journalDir);
			} catch (IOException | RuntimeException e) {
				try {
					Files.deleteIfExists(file);
				} catch (IOException e2) {
					// The manifest may still say COMMITTING: keep the temp files and finish forward.
					Recovery.Result result = Recovery.recoverOne(journalDir, file, hooks);
					boolean unchanged = result.outcome() == Recovery.Outcome.ROLLED_BACK;
					return new TransactionException("abort failed, recovery outcome " + result.outcome() + ": "
							+ describe(cause), unchanged, cause);
				}
			}
		}
		for (Path tmp : tmpFiles) {
			try {
				Files.deleteIfExists(tmp);
			} catch (IOException e) {
				// The manifest says PREPARED (or is gone); recovery deletes left-over temp files.
				return new TransactionException("transaction aborted before commit: " + describe(cause), true, cause);
			}
		}
		try {
			Files.deleteIfExists(file);
		} catch (IOException e) {
			// Recovery cleans it up (state PREPARED).
		}
		return new TransactionException("transaction aborted before commit: " + describe(cause), true, cause);
	}

	private static void syncDirectories(Manifest manifest) {
		Set<Path> dirs = new LinkedHashSet<>();
		for (Manifest.Entry entry : manifest.entries) {
			dirs.add(entry.target().getParent());
		}
		dirs.forEach(FileOps::syncDirectory);
	}

	private static void verifyTargets(Manifest manifest, List<FileChange> changes) throws IOException {
		for (int i = 0; i < manifest.entries.size(); i++) {
			Manifest.Entry entry = manifest.entries.get(i);
			String actual = FileOps.sha256(entry.target());
			if (entry.op() == Manifest.Op.WRITE) {
				if (!entry.newSha().equals(actual)) {
					throw new IOException("verification failed for " + entry.target().getFileName());
				}
				((FileChange.Write) changes.get(i)).verifier().verify(entry.target());
			} else if (actual != null) {
				throw new IOException("deleted file still present: " + entry.target().getFileName());
			}
		}
	}

	private static String describe(Throwable e) {
		String message = e.getMessage();
		return e.getClass().getSimpleName() + (message == null ? "" : ": " + message);
	}
}
