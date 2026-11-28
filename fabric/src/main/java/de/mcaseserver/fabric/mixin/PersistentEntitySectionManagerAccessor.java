package de.mcaseserver.fabric.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.entity.EntityPersistentStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PersistentEntitySectionManager.class)
public interface PersistentEntitySectionManagerAccessor {
	@Accessor("permanentStorage")
	EntityPersistentStorage<?> mcaseserver$permanentStorage();

	@Accessor("chunkLoadStatuses")
	Long2ObjectMap<?> mcaseserver$chunkLoadStatuses();

	@Accessor("chunksToUnload")
	LongSet mcaseserver$chunksToUnload();
}
