package de.mcaseserver.web.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.core.txn.Transaction;
import de.mcaseserver.web.testsupport.RegionFiles;
import de.mcaseserver.web.testsupport.TestProgress;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeleteWriteTest {
	private static final String OP_ID = "del-0123456789abcdef";

	@TempDir
	Path dir;
	OpsWorld world;
	DeletePlan plan;
	TestProgress progress = new TestProgress();

	@BeforeEach
	void setUp() throws Exception {
		world = OpsWorld.create(dir);
		plan = world.plan(OpsWorld.selection());
	}

	private DeleteWrite write() {
		return new DeleteWrite(plan, world.folders, RegionReadLimits.DEFAULT, "Alice", OP_ID, progress);
	}

	private DeleteWrite run(Transaction.Hooks hooks) throws IOException {
		DeleteWrite write = write();
		write.run(world.context(hooks));
		return write;
	}

	/** No journal manifest and no transaction temp or undo file may survive a write. */
	private void assertNoTransactionLeftovers() {
		Map<String, byte[]> files = RegionFiles.snapshot(world.root);
		for (String name : files.keySet()) {
			assertFalse(name.contains(".mcase-"), "left over: " + name);
			assertFalse(name.startsWith("journal/"), "left over in the journal: " + name);
		}
	}

	private static Transaction.Hooks failingBeforeCommit(int onCall) {
		AtomicInteger calls = new AtomicInteger();
		return new Transaction.Hooks() {
			@Override
			public void beforeCommit() throws IOException {
				if (calls.incrementAndGet() == onCall) {
					throw new IOException("the server touched the region");
				}
			}
		};
	}

	@Test
	void identifiesItself() {
		DeleteWrite write = write();
		assertEquals(OpsWorld.DIMENSION, write.dimension());
		assertEquals("Alice", write.actor());
		assertEquals(regions(new RegionCoord(0, 0), new RegionCoord(1, 0)), write.regions());
		assertEquals(DeleteWrite.Status.NOT_STARTED, write.status());
	}

	private static java.util.Set<RegionCoord> regions(RegionCoord... regions) {
		return java.util.Set.of(regions);
	}

	// ------------------------------------------------------------------ success

	@Test
	void deletesTheSelectedChunksAndKeepsEverythingElseByteIdentical() throws Exception {
		ChunkReadResult[] regionBefore = RegionFiles.readAll(world.region(0, 0));
		ChunkReadResult[] entitiesBefore = RegionFiles.readAll(world.entities(0, 0));
		ChunkReadResult[] poiBefore = RegionFiles.readAll(world.poi(0, 0));
		byte[] untouched = Files.readAllBytes(world.region(2, 0));

		DeleteWrite write = run(Transaction.Hooks.NONE);

		assertEquals(DeleteWrite.Status.COMPLETED, write.status());
		RegionFiles.assertDeleted(regionBefore, world.region(0, 0), 0, 1, 2, 3);
		RegionFiles.assertDeleted(entitiesBefore, world.entities(0, 0), 0, 1, 2, 3);
		RegionFiles.assertDeleted(poiBefore, world.poi(0, 0), 0, 1, 2, 3);
		assertFalse(Files.exists(world.region(1, 0)), "all chunks gone: file deleted");
		assertFalse(Files.exists(world.entities(1, 0)));
		assertTrue(Files.exists(world.region(2, 0)));
		org.junit.jupiter.api.Assertions.assertArrayEquals(untouched, Files.readAllBytes(world.region(2, 0)));
		assertNoTransactionLeftovers();

		JsonObject result = write.result();
		assertEquals("delete", result.get("operation").getAsString());
		assertEquals(OP_ID, result.get("opId").getAsString());
		assertEquals(OpsWorld.DIMENSION, result.get("dimension").getAsString());
		assertEquals("completed", result.get("status").getAsString());
		assertEquals("", result.get("detail").getAsString());
		assertEquals(2, result.get("regionsDone").getAsInt());
		assertEquals(2, result.get("regionsPlanned").getAsInt());
		assertEquals(7, result.get("chunksDeleted").getAsLong());
		assertFalse(result.get("worldUnchanged").getAsBoolean());
		assertEquals(7, result.getAsJsonObject("plan").get("chunks").getAsLong());
	}

	@Test
	void aSecondRunOfTheSamePlanFindsNothingLeftAndChangesNothing() throws Exception {
		run(Transaction.Hooks.NONE);
		Map<String, byte[]> after = RegionFiles.snapshot(world.root);
		DeleteWrite again = run(Transaction.Hooks.NONE);
		assertEquals(DeleteWrite.Status.CHANGED_SINCE_PLAN, again.status());
		RegionFiles.assertSameFiles(after, RegionFiles.snapshot(world.root));
	}

	@Test
	void theWriteReportsProgressThroughTheJob() throws Exception {
		run(Transaction.Hooks.NONE);
		assertFalse(progress.messages.isEmpty());
		assertTrue(progress.messages.getLast().startsWith("2/2"), progress.messages.getLast());
	}

	// ------------------------------------------------------------------ changed since plan

	@Test
	void aChunkAddedInsideTheSelectionAfterPlanningChangesNothingAtAll() throws Exception {
		// Planned order is r.0.0 then r.1.0; the later region changes, so a one-pass implementation would already have
		// rewritten r.0.0 when it notices.
		RegionFiles.write(world.folders.region(), 1, 0, 0, 1, 2, 3);
		Map<String, byte[]> before = RegionFiles.snapshot(world.root);

		DeleteWrite write = run(Transaction.Hooks.NONE);

		assertEquals(DeleteWrite.Status.CHANGED_SINCE_PLAN, write.status());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(world.root));
		JsonObject result = write.result();
		assertTrue(result.get("detail").getAsString().contains("r.1.0"), result.get("detail").getAsString());
		assertEquals(0, result.get("regionsDone").getAsInt());
		assertEquals(0, result.get("chunksDeleted").getAsLong());
		assertTrue(result.get("worldUnchanged").getAsBoolean());
		assertEquals("changed_since_plan", result.get("status").getAsString());
	}

	@Test
	void aChunkMissingFromTheFirstRegionAfterPlanningIsDetected() throws Exception {
		// Chunk 0 is selected and was confirmed; it is gone now, so the confirmed count of 4 no longer holds.
		RegionFiles.write(world.folders.region(), 0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
		Map<String, byte[]> before = RegionFiles.snapshot(world.root);
		DeleteWrite write = run(Transaction.Hooks.NONE);
		assertEquals(DeleteWrite.Status.CHANGED_SINCE_PLAN, write.status());
		assertTrue(write.result().get("detail").getAsString().contains("r.0.0"));
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(world.root));
	}

	@Test
	void entityDataChangingAtTheConfirmedPositionsIsNotAChangeOfScope() throws Exception {
		// Only the confirmed region chunk count is strict: the maintenance save may add or drop entity data there.
		RegionFiles.write(world.folders.entities(), 0, 0, 1, 2, 3, 4);
		ChunkReadResult[] entitiesBefore = RegionFiles.readAll(world.entities(0, 0));

		DeleteWrite write = run(Transaction.Hooks.NONE);

		assertEquals(DeleteWrite.Status.COMPLETED, write.status());
		RegionFiles.assertDeleted(entitiesBefore, world.entities(0, 0), 0, 1, 2, 3);
		assertNoTransactionLeftovers();
	}

	@Test
	void aPlannedFileThatVanishedWithNothingLeftToDeleteIsSkipped() throws Exception {
		// Chunk 40 exists in the poi file only.
		Selection poiOnly = new Selection();
		poiOnly.addChunk(new ChunkCoord(8, 1));
		plan = world.plan(poiOnly);
		assertEquals(-1, plan.regions().get(0).regionChunks());
		Files.delete(world.poi(0, 0));
		Map<String, byte[]> before = RegionFiles.snapshot(world.root);

		DeleteWrite write = run(Transaction.Hooks.NONE);

		assertEquals(DeleteWrite.Status.COMPLETED, write.status());
		assertEquals(1, write.result().get("regionsDone").getAsInt());
		assertEquals(0, write.result().get("chunksDeleted").getAsLong());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(world.root));
	}

	@Test
	void aFileDeletedAfterPlanningIsDetected() throws Exception {
		Files.delete(world.region(1, 0));
		Map<String, byte[]> before = RegionFiles.snapshot(world.root);
		DeleteWrite write = run(Transaction.Hooks.NONE);
		assertEquals(DeleteWrite.Status.CHANGED_SINCE_PLAN, write.status());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(world.root));
	}

	@Test
	void aKeptChunkThatBecameCorruptAfterPlanningAbortsBeforeAnythingIsWritten() throws Exception {
		byte[] file = Files.readAllBytes(world.region(0, 0));
		// Slot 9 (kept) now points far beyond the end of the file.
		ByteBuffer.wrap(file).putInt(9 * 4, (500 << 8) | 1);
		Files.write(world.region(0, 0), file);
		Map<String, byte[]> before = RegionFiles.snapshot(world.root);

		DeleteWrite write = run(Transaction.Hooks.NONE);

		assertEquals(DeleteWrite.Status.CHANGED_SINCE_PLAN, write.status());
		assertTrue(write.result().get("detail").getAsString().startsWith("r.0.0: "));
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(world.root));
	}

	@Test
	void aChangedModificationTimeWithTheSameCountsStillCompletes() throws Exception {
		Files.setLastModifiedTime(world.region(0, 0), FileTime.fromMillis(1_000_000_000_000L));
		DeleteWrite write = run(Transaction.Hooks.NONE);
		assertEquals(DeleteWrite.Status.COMPLETED, write.status());
	}

	@Test
	void changesToUnplannedRegionsDoNotMatter() throws Exception {
		RegionFiles.write(world.folders.region(), 2, 0, 0, 1, 2, 3, 4);
		DeleteWrite write = run(Transaction.Hooks.NONE);
		assertEquals(DeleteWrite.Status.COMPLETED, write.status());
		assertTrue(Files.exists(world.region(2, 0)));
	}

	// ------------------------------------------------------------------ cancellation

	@Test
	void aJobCancelledFromTheStartChangesNothing() throws Exception {
		Map<String, byte[]> before = RegionFiles.snapshot(world.root);
		progress.cancelled = true;

		DeleteWrite write = run(Transaction.Hooks.NONE);

		assertEquals(DeleteWrite.Status.CANCELLED, write.status());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(world.root));
		JsonObject result = write.result();
		assertEquals("cancelled", result.get("status").getAsString());
		assertEquals(0, result.get("regionsDone").getAsInt());
		assertTrue(result.get("worldUnchanged").getAsBoolean());
	}

	@Test
	void cancellingBetweenTransactionsKeepsTheFinishedRegionsDeleted() throws Exception {
		Transaction.Hooks cancelAfterFirst = new Transaction.Hooks() {
			@Override
			public void afterCommit() {
				progress.cancelled = true;
			}
		};
		DeleteWrite write = run(cancelAfterFirst);

		assertEquals(DeleteWrite.Status.CANCELLED, write.status());
		JsonObject result = write.result();
		assertEquals(1, result.get("regionsDone").getAsInt());
		assertEquals(4, result.get("chunksDeleted").getAsLong());
		assertFalse(result.get("worldUnchanged").getAsBoolean());
		RegionFiles.assertDeleted(RegionFiles.readAll(world.region(0, 0)), world.region(0, 0), 0, 1, 2, 3);
		assertTrue(Files.exists(world.region(1, 0)), "the second region was not touched");
		assertTrue(Files.exists(world.entities(1, 0)));
		assertNoTransactionLeftovers();
	}

	// ------------------------------------------------------------------ transaction failures

	@Test
	void aRefusedCommitAbortsAndLeavesTheWorldUnchanged() throws Exception {
		Map<String, byte[]> before = RegionFiles.snapshot(world.root);

		DeleteWrite write = run(failingBeforeCommit(1));

		assertEquals(DeleteWrite.Status.ABORTED, write.status());
		RegionFiles.assertSameFiles(before, RegionFiles.snapshot(world.root));
		assertNoTransactionLeftovers();
		JsonObject result = write.result();
		assertEquals("aborted", result.get("status").getAsString());
		assertTrue(result.get("worldUnchanged").getAsBoolean());
		assertEquals(0, result.get("regionsDone").getAsInt());
		assertTrue(result.get("detail").getAsString().startsWith("r.0.0: "), result.get("detail").getAsString());
		assertTrue(result.get("detail").getAsString().contains("the server touched the region"));
	}

	@Test
	void aRefusedCommitOfALaterRegionKeepsEarlierRegionsDeletedAndSaysSo() throws Exception {
		DeleteWrite write = run(failingBeforeCommit(2));

		assertEquals(DeleteWrite.Status.ABORTED, write.status());
		JsonObject result = write.result();
		assertEquals(1, result.get("regionsDone").getAsInt());
		assertFalse(result.get("worldUnchanged").getAsBoolean(), "the first region was already changed");
		assertTrue(result.get("detail").getAsString().startsWith("r.1.0: "));
		RegionFiles.assertDeleted(RegionFiles.readAll(world.region(0, 0)), world.region(0, 0), 0, 1, 2, 3);
		assertTrue(Files.exists(world.region(1, 0)));
		assertNoTransactionLeftovers();
	}

	@Test
	void absolutePathsInAnAbortMessageAreReducedToTheirLastSegment() throws Exception {
		Transaction.Hooks hooks = new Transaction.Hooks() {
			@Override
			public void beforeCommit() throws IOException {
				throw new IOException("cannot lock C:\\srv\\secret-mc\\world\\region\\r.0.0.mca and "
						+ "/home/operator/secret-mc/world/region/r.0.0.mca");
			}
		};

		DeleteWrite write = run(hooks);

		String detail = write.result().get("detail").getAsString();
		assertTrue(detail.startsWith("r.0.0: "), detail);
		assertTrue(detail.contains("r.0.0.mca and r.0.0.mca"), detail);
		assertFalse(detail.contains("secret-mc"), detail);
		assertFalse(detail.contains("operator"), detail);
		assertFalse(detail.contains("C:"), detail);
	}
}
