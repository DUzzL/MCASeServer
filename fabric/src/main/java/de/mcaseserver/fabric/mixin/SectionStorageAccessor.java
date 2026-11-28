package de.mcaseserver.fabric.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Optional;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SectionStorage.class)
public interface SectionStorageAccessor {
	@Accessor("simpleRegionStorage")
	SimpleRegionStorage mcaseserver$storage();

	@Accessor("storage")
	Long2ObjectMap<Optional<?>> mcaseserver$sections();

	@Accessor("dirtyChunks")
	LongLinkedOpenHashSet mcaseserver$dirtyChunks();

	@Accessor("loadedChunks")
	LongSet mcaseserver$loadedChunks();
}
