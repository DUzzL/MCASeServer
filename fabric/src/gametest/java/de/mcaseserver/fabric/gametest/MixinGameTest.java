package de.mcaseserver.fabric.gametest;

import de.mcaseserver.fabric.duck.McaseIoWorker;
import de.mcaseserver.fabric.duck.McaseRegionFileStorage;
import de.mcaseserver.fabric.mixin.ChunkMapAccessor;
import de.mcaseserver.fabric.mixin.CommandSourceStackAccessor;
import de.mcaseserver.fabric.mixin.EntityStorageAccessor;
import de.mcaseserver.fabric.mixin.PersistentEntitySectionManagerAccessor;
import de.mcaseserver.fabric.mixin.PoiManagerAccessor;
import de.mcaseserver.fabric.mixin.SectionStorageAccessor;
import de.mcaseserver.fabric.mixin.ServerLevelAccessor;
import de.mcaseserver.fabric.mixin.SimpleRegionStorageAccessor;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.entity.EntityPersistentStorage;
import org.spongepowered.asm.mixin.MixinEnvironment;

/**
 * Start-up checks: the dedicated server booted with the mod (otherwise this class never runs) and every mixin applied.
 * A mixin config entry that fails to apply, or a non-mixin class in the mixin package, crashes the server at start-up
 * or at the first use of the class; this test also resolves every accessor on live objects.
 */
public final class MixinGameTest {
	/** Forces all mixin targets to load, so a failed mixin application surfaces here and not later at runtime. */
	@GameTest
	public void mixinAuditPasses(GameTestHelper helper) {
		try {
			MixinEnvironment.getCurrentEnvironment().audit();
		} catch (RuntimeException | LinkageError e) {
			helper.fail("mixin audit failed: " + e);
			return;
		}
		helper.succeed();
	}

	/** The duck interfaces are really implemented by the vanilla classes that the mixins target. */
	@GameTest
	public void duckInterfacesAreMixedIn(GameTestHelper helper) {
		helper.assertTrue(McaseRegionFileStorage.class.isAssignableFrom(RegionFileStorage.class),
				"RegionFileStorage must implement McaseRegionFileStorage");
		helper.assertTrue(McaseIoWorker.class.isAssignableFrom(IOWorker.class),
				"IOWorker must implement McaseIoWorker");
		helper.succeed();
	}

	/** Every accessor resolves on live server objects and returns something. */
	@GameTest
	public void accessorsResolve(GameTestHelper helper) {
		ServerLevel level = helper.getLevel();
		ChunkMap chunkMap = level.getChunkSource().chunkMap;
		ChunkMapAccessor map = (ChunkMapAccessor) chunkMap;
		helper.assertTrue(map.mcaseserver$updatingChunkMap() != null, "updatingChunkMap");
		helper.assertTrue(map.mcaseserver$visibleChunkMap() != null, "visibleChunkMap");
		helper.assertTrue(map.mcaseserver$pendingUnloads() != null, "pendingUnloads");
		helper.assertTrue(map.mcaseserver$chunkTypeCache() != null, "chunkTypeCache");
		helper.assertTrue(map.mcaseserver$activeChunkWrites() != null, "activeChunkWrites");
		PoiManager poi = map.mcaseserver$poiManager();
		helper.assertTrue(poi != null, "poiManager");

		SectionStorageAccessor sections = (SectionStorageAccessor) poi;
		helper.assertTrue(sections.mcaseserver$storage() != null, "poi storage");
		helper.assertTrue(sections.mcaseserver$sections() != null, "poi sections");
		helper.assertTrue(sections.mcaseserver$dirtyChunks() != null, "poi dirtyChunks");
		helper.assertTrue(sections.mcaseserver$loadedChunks() != null, "poi loadedChunks");
		helper.assertTrue(((PoiManagerAccessor) poi).mcaseserver$poiLoadedChunks() != null, "poiLoadedChunks");

		var entityManager = ((ServerLevelAccessor) level).mcaseserver$entityManager();
		helper.assertTrue(entityManager != null, "entityManager");
		PersistentEntitySectionManagerAccessor entities = (PersistentEntitySectionManagerAccessor) entityManager;
		helper.assertTrue(entities.mcaseserver$chunkLoadStatuses() != null, "chunkLoadStatuses");
		helper.assertTrue(entities.mcaseserver$chunksToUnload() != null, "chunksToUnload");
		EntityPersistentStorage<?> permanent = entities.mcaseserver$permanentStorage();
		helper.assertTrue(permanent instanceof EntityStorage, "permanentStorage must be an EntityStorage");
		SimpleRegionStorage entityStorage = ((EntityStorageAccessor) permanent).mcaseserver$storage();
		helper.assertTrue(entityStorage != null, "entity storage");

		for (SimpleRegionStorage storage : new SimpleRegionStorage[] {chunkMap, entityStorage,
				sections.mcaseserver$storage()}) {
			IOWorker worker = ((SimpleRegionStorageAccessor) storage).mcaseserver$worker();
			helper.assertTrue(worker instanceof McaseIoWorker, "IOWorker must be a McaseIoWorker");
		}
		helper.assertTrue(((CommandSourceStackAccessor) helper.getLevel().getServer().createCommandSourceStack())
				.mcaseserver$output() != null, "command source output");
		helper.succeed();
	}
}
