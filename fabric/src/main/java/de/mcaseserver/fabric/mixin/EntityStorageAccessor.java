package de.mcaseserver.fabric.mixin;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EntityStorage.class)
public interface EntityStorageAccessor {
	@Accessor("simpleRegionStorage")
	SimpleRegionStorage mcaseserver$storage();

	/** Chunks the server remembers as having no entities; their entity data is not read from disk again. */
	@Accessor("emptyChunks")
	LongSet mcaseserver$emptyChunks();
}
