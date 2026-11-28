package de.mcaseserver.fabric.mixin;

import de.mcaseserver.fabric.duck.McaseRegionFileStorage;
import de.mcaseserver.fabric.maintenance.RegionLocks;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Every access to a region file passes {@code getRegionFile}. During a panel write this reports accesses to locked
 * regions (tripwire) and briefly holds them back while the files are being renamed.
 */
@Mixin(RegionFileStorage.class)
// Injector and interface methods are invoked by Mixin and through casts.
@SuppressWarnings({"UnusedMethod", "UnusedVariable"})
abstract class RegionFileStorageMixin implements McaseRegionFileStorage {
	@Shadow
	@Final
	private Long2ObjectLinkedOpenHashMap<Optional<RegionFile>> regionCache;

	@Shadow
	@Final
	private Path folder;

	@Inject(method = "getRegionFile", at = @At("HEAD"))
	private void mcaseserver$checkLock(ChunkPos pos, boolean create, CallbackInfoReturnable<RegionFile> cir) {
		RegionLocks.onAccess(folder, ChunkPos.pack(pos.getRegionX(), pos.getRegionZ()));
	}

	@Override
	public void mcaseserver$evict(LongSet regionKeys) throws IOException {
		IOException failure = null;
		for (long key : regionKeys) {
			Optional<RegionFile> entry = regionCache.remove(key);
			if (entry != null && entry.isPresent()) {
				try {
					entry.get().close();
				} catch (IOException e) {
					failure = e;
				}
			}
		}
		if (failure != null) {
			throw failure;
		}
	}
}
