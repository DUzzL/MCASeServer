package de.mcaseserver.fabric.mixin;

import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ChunkMap.class)
public interface ChunkMapAccessor {
	@Accessor("updatingChunkMap")
	Long2ObjectLinkedOpenHashMap<ChunkHolder> mcaseserver$updatingChunkMap();

	@Accessor("visibleChunkMap")
	Long2ObjectLinkedOpenHashMap<ChunkHolder> mcaseserver$visibleChunkMap();

	@Accessor("pendingUnloads")
	Long2ObjectLinkedOpenHashMap<ChunkHolder> mcaseserver$pendingUnloads();

	@Accessor("chunkTypeCache")
	Long2ByteMap mcaseserver$chunkTypeCache();

	@Accessor("activeChunkWrites")
	AtomicInteger mcaseserver$activeChunkWrites();

	@Accessor("poiManager")
	PoiManager mcaseserver$poiManager();
}
