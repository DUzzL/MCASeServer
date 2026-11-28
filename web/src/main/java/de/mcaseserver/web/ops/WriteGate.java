package de.mcaseserver.web.ops;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Keeps the panel's own readers (tiles, statistics, planning) away from a dimension while a write changes its files.
 * The server's own accesses are handled by the maintenance tripwire; this gate covers the panel side.
 *
 * <p>Readers enter per region read and leave right after; a write waits until the readers of its dimension are gone.
 */
public final class WriteGate {
	private final Object lock = new Object();
	private final Map<String, Integer> readers = new HashMap<>();
	private String writing;

	/** Enters a read of the dimension; false while a write is active there (the caller must not read). */
	public boolean tryEnterRead(String dimension) {
		synchronized (lock) {
			if (dimension.equals(writing)) {
				return false;
			}
			readers.merge(dimension, 1, Integer::sum);
			return true;
		}
	}

	/**
	 * Enters a read, waiting while a write is active.
	 *
	 * @return false if {@code cancelled} became true while waiting
	 */
	public boolean enterRead(String dimension, BooleanSupplier cancelled) throws InterruptedException {
		while (!tryEnterRead(dimension)) {
			if (cancelled.getAsBoolean()) {
				return false;
			}
			Thread.sleep(500);
		}
		return true;
	}

	public void exitRead(String dimension) {
		synchronized (lock) {
			readers.computeIfPresent(dimension, (d, count) -> count <= 1 ? null : count - 1);
			lock.notifyAll();
		}
	}

	public boolean writing(String dimension) {
		synchronized (lock) {
			return dimension.equals(writing);
		}
	}

	/**
	 * Starts a write: new reads of the dimension are refused, then waits for running ones.
	 *
	 * @throws MaintenanceException if readers did not finish in time (the write must not start)
	 */
	public void beginWrite(String dimension, Duration maxWait) throws MaintenanceException, InterruptedException {
		synchronized (lock) {
			if (writing != null) {
				throw new MaintenanceException("Es läuft bereits ein Schreibvorgang.");
			}
			writing = dimension;
			long deadline = System.nanoTime() + maxWait.toNanos();
			while (readers.containsKey(dimension)) {
				long remaining = deadline - System.nanoTime();
				if (remaining <= 0) {
					writing = null;
					lock.notifyAll();
					throw new MaintenanceException("Lesezugriffe des Panels auf die Dimension enden nicht; nichts geändert.");
				}
				lock.wait(Math.max(1, remaining / 1_000_000));
			}
		}
	}

	public void endWrite() {
		synchronized (lock) {
			writing = null;
			lock.notifyAll();
		}
	}
}
