package de.mcaseserver.fabric.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import de.mcaseserver.fabric.duck.McaseIoWorker;
import de.mcaseserver.fabric.duck.McaseRegionFileStorage;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.BitSet;
import java.util.concurrent.CompletableFuture;
import net.minecraft.util.thread.PriorityConsecutiveExecutor;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Region cache eviction on the IO worker's own executor, plus the blending cache under its monitor. */
@Mixin(IOWorker.class)
// Interface methods are invoked through the McaseIoWorker cast; the shadowed cache field is final in the target class.
@SuppressWarnings({"UnusedMethod", "UnusedVariable", "SynchronizeOnNonFinalField"})
abstract class IOWorkerMixin implements McaseIoWorker {
	/** Ordinal of IOWorker.Priority.FOREGROUND. */
	private static final int MCASESERVER_FOREGROUND = 0;

	@Shadow
	@Final
	private PriorityConsecutiveExecutor consecutiveExecutor;

	@Shadow
	@Final
	private RegionFileStorage storage;

	@Shadow
	@Final
	private Long2ObjectLinkedOpenHashMap<CompletableFuture<BitSet>> regionCacheForBlender;

	@Override
	public CompletableFuture<Void> mcaseserver$evictRegions(LongSet regionKeys) {
		CompletableFuture<Void> done = consecutiveExecutor.scheduleWithResult(MCASESERVER_FOREGROUND, future -> {
			try {
				((McaseRegionFileStorage) (Object) storage).mcaseserver$evict(regionKeys);
				future.complete(null);
			} catch (Exception e) {
				future.completeExceptionally(e);
			}
		});
		// The blending cache is filled from worldgen threads and guarded by its own monitor.
		synchronized (regionCacheForBlender) {
			for (long key : regionKeys) {
				regionCacheForBlender.remove(key);
			}
		}
		return done;
	}
}
