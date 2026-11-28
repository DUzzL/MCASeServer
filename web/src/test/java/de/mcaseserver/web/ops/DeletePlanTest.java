package de.mcaseserver.web.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.testsupport.RegionFiles;
import de.mcaseserver.web.testsupport.TestProgress;
import de.mcaseserver.web.testsupport.WorldFixtures;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeletePlanTest {
	@TempDir
	Path dir;

	@Test
	void countsChunksAndFilesPerKind() throws Exception {
		OpsWorld world = OpsWorld.create(dir);
		Map<String, byte[]> before = RegionFiles.snapshot(world.root);

		DeletePlan plan = world.plan(OpsWorld.selection());

		DeletePlan.Summary s = plan.summary();
		assertEquals(2, s.regions());
		assertEquals(4 + 3, s.chunks());
		assertEquals(4 + 2, s.entityChunks());
		assertEquals(4, s.poiChunks());
		assertEquals(2, s.filesDeleted(), "region and entities file of r.1.0");
		assertEquals(3, s.filesRewritten(), "region, entities and poi of r.0.0");
		assertEquals(0, s.skippedRegions());
		assertTrue(s.problems().isEmpty());
		assertEquals(OpsWorld.DIMENSION, plan.dimension());
		assertEquals(Set.of(new RegionCoord(0, 0), new RegionCoord(1, 0)), plan.coords());

		DeletePlan.Region first = plan.regions().get(0);
		assertEquals(new RegionCoord(0, 0), first.region());
		assertEquals(4, first.chunks().size());
		assertEquals(4, first.regionChunks());
		assertEquals(4, first.entityChunks());
		assertEquals(4, first.poiChunks());
		DeletePlan.Region second = plan.regions().get(1);
		assertEquals(new RegionCoord(1, 0), second.region());
		assertEquals(3, second.regionChunks());
		assertEquals(2, second.entityChunks());
		assertEquals(-1, second.poiChunks(), "no poi file: not affected");

		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(world.root));
	}

	@Test
	void planningNeverWritesAnything() throws Exception {
		OpsWorld world = OpsWorld.create(dir);
		Map<String, byte[]> before = RegionFiles.snapshot(world.root);
		world.plan(OpsWorld.selection());
		world.plan(OpsWorld.selection());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(world.root));
		assertFalse(java.nio.file.Files.exists(world.journal));
	}

	@Test
	void theSummaryJsonCarriesEveryCounter() throws Exception {
		DeletePlan plan = OpsWorld.create(dir).plan(OpsWorld.selection());
		JsonObject json = plan.summary().toJson();
		assertEquals(2, json.get("regions").getAsInt());
		assertEquals(7, json.get("chunks").getAsLong());
		assertEquals(6, json.get("entityChunks").getAsLong());
		assertEquals(4, json.get("poiChunks").getAsLong());
		assertEquals(2, json.get("filesDeleted").getAsInt());
		assertEquals(3, json.get("filesRewritten").getAsInt());
		assertEquals(0, json.get("skippedRegions").getAsInt());
		assertEquals(0, json.getAsJsonArray("problems").size());
	}

	@Test
	void regionsWithoutFilesAreIgnored() throws Exception {
		OpsWorld world = OpsWorld.create(dir);
		Selection selection = new Selection();
		selection.addRegion(new RegionCoord(9, 9));
		selection.addRegion(new RegionCoord(-4, 3));
		DeletePlan plan = world.plan(selection);
		assertTrue(plan.regions().isEmpty());
		assertEquals(0, plan.summary().regions());
		assertEquals(0, plan.summary().chunks());
	}

	@Test
	void selectedChunksThatDoNotExistAreNotPlanned() throws Exception {
		OpsWorld world = OpsWorld.create(dir);
		Selection selection = new Selection();
		// r.2.0 has chunks 0 and 1 only.
		selection.addChunk(new ChunkCoord(64 + 20, 5));
		DeletePlan plan = world.plan(selection);
		assertTrue(plan.regions().isEmpty());
		assertEquals(0, plan.summary().skippedRegions());
	}

	@Test
	void aPartialSelectionOfAnEntitiesOnlyChunkCountsInThatFile() throws Exception {
		OpsWorld world = OpsWorld.create(dir);
		Selection selection = new Selection();
		// Chunk 40 exists in poi only (not in region or entities).
		selection.addChunk(new ChunkCoord(8, 1));
		DeletePlan plan = world.plan(selection);
		assertEquals(1, plan.regions().size());
		DeletePlan.Region region = plan.regions().get(0);
		assertEquals(-1, region.regionChunks());
		assertEquals(-1, region.entityChunks());
		assertEquals(1, region.poiChunks());
		assertEquals(0, plan.summary().chunks(), "the region file loses nothing");
		assertEquals(1, plan.summary().poiChunks());
		assertEquals(1, plan.summary().filesRewritten());
	}

	@Test
	void anInvertedSelectionCoversEveryExistingRegionExceptTheStoredOnes() throws Exception {
		OpsWorld world = OpsWorld.create(dir);
		Selection selection = new Selection();
		selection.addRegion(new RegionCoord(0, 0));
		selection.setInverted(true);
		DeletePlan plan = world.plan(selection);
		assertEquals(Set.of(new RegionCoord(1, 0), new RegionCoord(2, 0)), plan.coords());
		assertEquals(3 + 2, plan.summary().chunks());
		assertEquals(3, plan.summary().filesDeleted(), "r.1.0 region + entities, r.2.0 region");
	}

	@Test
	void aRegionWhoseKeptChunkIsCorruptIsSkippedAndListed() throws Exception {
		OpsWorld world = OpsWorld.create(dir);
		WorldFixtures.write(world.region(5, 0), WorldFixtures.corruptedRegion());
		Selection selection = OpsWorld.selection();
		// Slot 3 (local x 3, z 0) is readable; the other allocated slots are broken and would be lost by a rewrite.
		selection.addChunk(new ChunkCoord(5 * 32 + 3, 0));

		DeletePlan plan = DeletePlan.compute(OpsWorld.DIMENSION, world.folders, selection,
				Set.of(new RegionCoord(0, 0), new RegionCoord(1, 0), new RegionCoord(5, 0)), RegionReadLimits.DEFAULT,
				new TestProgress(), () -> 0.0, 50.0);

		assertEquals(Set.of(new RegionCoord(0, 0), new RegionCoord(1, 0)), plan.coords(),
				"the good regions are still planned");
		assertEquals(1, plan.summary().skippedRegions());
		assertFalse(plan.summary().problems().isEmpty());
		for (String problem : plan.summary().problems()) {
			assertTrue(problem.startsWith("r.5.0: "), problem);
		}
		assertEquals(7, plan.summary().chunks(), "only the planned regions are counted");
	}

	@Test
	void problemsAreCappedAtFifty() throws Exception {
		OpsWorld world = OpsWorld.create(dir);
		// Many corrupt regions, each selecting its readable slot 3.
		Set<RegionCoord> existing = new java.util.HashSet<>();
		Selection selection = new Selection();
		for (int x = 10; x < 30; x++) {
			WorldFixtures.write(world.region(x, 0), WorldFixtures.corruptedRegion());
			existing.add(new RegionCoord(x, 0));
			selection.addChunk(new ChunkCoord(x * 32 + 3, 0));
		}
		DeletePlan plan = DeletePlan.compute(OpsWorld.DIMENSION, world.folders, selection, existing,
				RegionReadLimits.DEFAULT, new TestProgress(), () -> 0.0, 50.0);
		assertEquals(20, plan.summary().skippedRegions());
		assertEquals(50, plan.summary().problems().size());
		assertTrue(plan.regions().isEmpty());
	}

	@Test
	void aCancelledJobStopsPlanning() {
		OpsWorld world = OpsWorld.create(dir);
		TestProgress progress = new TestProgress();
		progress.cancelled = true;
		assertThrows(InterruptedException.class, () -> DeletePlan.compute(OpsWorld.DIMENSION, world.folders,
				OpsWorld.selection(), OpsWorld.existing(), RegionReadLimits.DEFAULT, progress, () -> 0.0, 50.0));
	}

	@Test
	void theFingerprintChangesWhenAFileChangesAndNotOtherwise() throws Exception {
		OpsWorld world = OpsWorld.create(dir);
		RegionCoord region = new RegionCoord(0, 0);
		String before = DeletePlan.fingerprint(world.folders, region);
		assertEquals(before, DeletePlan.fingerprint(world.folders, region));
		assertTrue(before.endsWith(";"));
		RegionFiles.write(world.folders.entities(), 0, 0, 0, 1, 2, 3, 4, 5);
		assertFalse(before.equals(DeletePlan.fingerprint(world.folders, region)));
		// A missing file is part of the fingerprint as well.
		assertEquals("-;-;-;", DeletePlan.fingerprint(world.folders, new RegionCoord(7, 7)));
	}
}
