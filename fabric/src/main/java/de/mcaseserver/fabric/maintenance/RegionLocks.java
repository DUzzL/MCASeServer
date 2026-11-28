package de.mcaseserver.fabric.maintenance;

import it.unimi.dsi.fastutil.longs.LongSet;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tripwire for region files that a panel write is about to replace. Called from {@code RegionFileStorage} on every
 * region access (any IO thread).
 *
 * <ul>
 *   <li>Armed: an access to a locked region marks the write as tripped and continues normally (the server reads the
 *       untouched originals; the pending transaction will abort before it touches anything).</li>
 *   <li>Committing: an access to a locked region waits until the current transaction's commit is done, then continues
 *       and sees the new files. It also marks the write as tripped: the access may have read and cached a locked region
 *       that a later transaction of the same write would replace, so those later transactions abort.</li>
 * </ul>
 * Checking "not tripped" and switching to committing happen under the same monitor as the access check, so an access
 * can never slip in between.
 */
public final class RegionLocks {
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");
	private static final long MAX_COMMIT_WAIT_MS = 30_000;
	private static final Object MONITOR = new Object();

	private static volatile Map<Path, LongSet> locked = Map.of();
	private static boolean committing;
	private static boolean tripped;
	private static String trippedAt = "";

	private RegionLocks() {
	}

	/** Normalizes a storage folder the same way for both sides of the comparison. */
	public static Path key(Path folder) {
		return folder.toAbsolutePath().normalize();
	}

	/** Arms the tripwire for the given (normalized) folders and region keys ({@code ChunkPos.pack(regionX, regionZ)}). */
	public static void arm(Map<Path, LongSet> regions) {
		synchronized (MONITOR) {
			committing = false;
			tripped = false;
			trippedAt = "";
			locked = Map.copyOf(regions);
		}
	}

	/** Disarms and wakes any waiting access. Always call in a finally block. */
	public static void release() {
		synchronized (MONITOR) {
			locked = Map.of();
			committing = false;
			MONITOR.notifyAll();
		}
	}

	/**
	 * Atomically checks that no locked region was accessed and switches to committing mode.
	 *
	 * @return false if the tripwire fired; the caller must abort
	 */
	public static boolean tryEnterCommit() {
		synchronized (MONITOR) {
			if (tripped) {
				return false;
			}
			committing = true;
			return true;
		}
	}

	/** Ends committing mode (after the renames of one transaction). */
	public static void leaveCommit() {
		synchronized (MONITOR) {
			committing = false;
			MONITOR.notifyAll();
		}
	}

	/** Where the tripwire fired, for the user-facing abort message. */
	public static String trippedAt() {
		synchronized (MONITOR) {
			return tripped ? trippedAt : "";
		}
	}

	/** Called on every region access by the server. */
	public static void onAccess(Path folder, long regionKey) {
		Map<Path, LongSet> current = locked;
		if (current.isEmpty()) {
			return;
		}
		LongSet keys = current.get(key(folder));
		if (keys == null || !keys.contains(regionKey)) {
			return;
		}
		synchronized (MONITOR) {
			if (locked.isEmpty()) {
				return;
			}
			if (!committing) {
				if (!tripped) {
					tripped = true;
					trippedAt = folder.getFileName() + " r." + (int) regionKey + "." + (int) (regionKey >>> 32);
					LOGGER.warn("MCASeServer: server accessed locked region {} during maintenance; the write will abort",
							trippedAt);
				}
				return;
			}
			// The access continues after the commit, so it may read and cache a locked region that a later transaction
			// of the same write would replace. Trip so those later transactions abort; the current one is unaffected.
			if (!tripped) {
				tripped = true;
				trippedAt = folder.getFileName() + " r." + (int) regionKey + "." + (int) (regionKey >>> 32);
				LOGGER.warn("MCASeServer: server accessed locked region {} during a commit; remaining regions of the "
						+ "write will abort", trippedAt);
			}
			long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MAX_COMMIT_WAIT_MS);
			while (committing) {
				long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
				if (remaining <= 0) {
					LOGGER.error("MCASeServer: region access waited {} ms for a commit; continuing", MAX_COMMIT_WAIT_MS);
					return;
				}
				try {
					MONITOR.wait(remaining);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
			}
		}
	}
}
