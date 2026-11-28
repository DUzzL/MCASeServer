package de.mcaseserver.fabric.duck;

import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.concurrent.CompletableFuture;

/** Added to {@code IOWorker}: evicts all cached state of regions so the next access re-reads the files. */
public interface McaseIoWorker {
	/** Schedules the eviction on the worker's own executor (never racing a read) and completes when done. */
	CompletableFuture<Void> mcaseserver$evictRegions(LongSet regionKeys);
}
