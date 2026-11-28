package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.EXTERNAL_SIZE;
import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.OpsTestSupport.allFiles;
import static de.mcaseserver.core.ops.OpsTestSupport.apply;
import static de.mcaseserver.core.ops.OpsTestSupport.assertAfterDelete;
import static de.mcaseserver.core.ops.OpsTestSupport.deletes;
import static de.mcaseserver.core.ops.OpsTestSupport.emptySlots;
import static de.mcaseserver.core.ops.OpsTestSupport.fileNames;
import static de.mcaseserver.core.ops.OpsTestSupport.mccName;
import static de.mcaseserver.core.ops.OpsTestSupport.raw;
import static de.mcaseserver.core.ops.OpsTestSupport.readAllRaw;
import static de.mcaseserver.core.ops.OpsTestSupport.resource;
import static de.mcaseserver.core.ops.OpsTestSupport.set;
import static de.mcaseserver.core.ops.OpsTestSupport.writeRegion;
import static de.mcaseserver.core.ops.OpsTestSupport.writes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Delete operation on synthetic regions and the real 26.3 fixtures, end to end through the transaction. */
class DeleteOperationTest {
	private static final RegionCoord R = new RegionCoord(2, -3);
	private static final String TX = "tx-ops-0001";

	private static Slot[] sampleSlots(int rx, int rz, int... indices) {
		Slot[] slots = emptySlots();
		CompressionType[] types = {CompressionType.ZLIB, CompressionType.GZIP, CompressionType.NONE, CompressionType.LZ4};
		for (int n = 0; n < indices.length; n++) {
			int i = indices[n];
			slots[i] = raw(types[n % types.length], rx * 100_000L + rz * 1000L + i, 50 + 997 * n % 9000,
					1_700_000_000 + 13 * i);
		}
		return slots;
	}

	// ---- partial delete -----------------------------------------------------------------------------------------

	@Test
	void partialDeleteKeepsEveryOtherSlotByteIdenticalAndCountsCorrectly(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		int[] present = {0, 5, 31, 32, 500, 1023};
		Path file = writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), present));
		ChunkReadResult[] before = readAllRaw(file);
		byte[] bytesBefore = Files.readAllBytes(file);

		// 7 and 999 are not present in the file and must not be counted.
		ChunkSet delete = set(5, 500, 7, 999);
		RegionChanges rc = w.operation().changesFor(R, delete);

		assertTrue(rc.problems().isEmpty(), rc.problems().toString());
		assertEquals(2, rc.chunksAffected());
		assertEquals(1, rc.effects().size());
		RegionChanges.FileEffect effect = rc.effects().get(0);
		assertEquals(file, effect.file());
		assertEquals(6, effect.chunksBefore());
		assertEquals(2, effect.chunksAffected());
		assertFalse(effect.deleteFile());
		assertEquals(1, rc.changes().size());
		assertInstanceOf(FileChange.Write.class, rc.changes().get(0));
		assertEquals(file, rc.changes().get(0).target());
		assertArrayEquals(bytesBefore, Files.readAllBytes(file), "changesFor must not write anything");

		apply(w, TX, rc);

		assertAfterDelete(before, file, delete);
		ChunkReadResult[] after = readAllRaw(file);
		for (int i : new int[] {0, 31, 32, 1023}) {
			assertInstanceOf(ChunkReadResult.Raw.class, after[i]);
		}
		assertEquals(List.of(file.getFileName().toString()), fileNames(w.folders().region()));
		assertEquals(List.of("region/" + file.getFileName()), allFiles(w));
	}

	@Test
	void deletingChunksThatAreNotInTheFileChangesNothing(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Path file = writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 1, 2, 3));
		byte[] before = Files.readAllBytes(file);
		RegionChanges rc = w.operation().changesFor(R, set(0, 4, 1023));
		assertTrue(rc.effects().isEmpty());
		assertTrue(rc.changes().isEmpty());
		assertTrue(rc.problems().isEmpty());
		assertEquals(0, rc.chunksAffected());
		assertArrayEquals(before, Files.readAllBytes(file));
	}

	@Test
	void emptySelectionChangesNothing(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 1, 2, 3));
		for (ChunkSet none : List.of(new ChunkSet(), ChunkSet.EMPTY)) {
			RegionChanges rc = w.operation().changesFor(R, none);
			assertTrue(rc.effects().isEmpty());
			assertTrue(rc.changes().isEmpty());
			assertTrue(rc.problems().isEmpty());
			assertEquals(R, rc.region());
		}
	}

	@Test
	void missingFilesAndMissingFoldersChangeNothing(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		RegionChanges rc = w.operation().changesFor(R, ChunkSet.FULL);
		assertTrue(rc.effects().isEmpty() && rc.changes().isEmpty() && rc.problems().isEmpty());

		// Folders that do not exist at all (e.g. a world without entities/poi).
		RegionFolders ghost = new RegionFolders(tmp.resolve("g1"), tmp.resolve("g2"), tmp.resolve("g3"));
		RegionChanges rc2 = new DeleteOperation(ghost, LIMITS).changesFor(R, ChunkSet.FULL);
		assertTrue(rc2.effects().isEmpty() && rc2.changes().isEmpty() && rc2.problems().isEmpty());
	}

	@Test
	void directoryWithARegionFileNameAndEmptyRegionFileAreIgnored(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Files.createDirectories(w.folders().entities().resolve(RegionFormat.regionFileName(R.x(), R.z())));
		Files.write(w.folders().region().resolve(RegionFormat.regionFileName(R.x(), R.z())), new byte[0]);
		RegionChanges rc = w.operation().changesFor(R, ChunkSet.FULL);
		assertTrue(rc.effects().isEmpty(), rc.effects().toString());
		assertTrue(rc.changes().isEmpty());
		assertTrue(rc.problems().isEmpty());
	}

	@Test
	void truncatedHeaderIsAProblemNotARewrite(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Path file = w.folders().region().resolve(RegionFormat.regionFileName(R.x(), R.z()));
		Files.write(file, new byte[100]);
		RegionChanges rc = w.operation().changesFor(R, ChunkSet.FULL);
		assertFalse(rc.problems().isEmpty());
		assertTrue(rc.changes().isEmpty());
		assertEquals(100, Files.size(file));
	}

	@Test
	void regionCoordinateOutsideTheWorldIsRejected(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		assertThrows(IllegalArgumentException.class,
				() -> w.operation().changesFor(new RegionCoord(RegionFormat.MAX_REGION_COORD + 1, 0), ChunkSet.FULL));
	}

	// ---- whole file ---------------------------------------------------------------------------------------------

	@Test
	void deletingAllExistingChunksDeletesTheFileInsteadOfWritingAnEmptyOne(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Path file = writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 3, 4, 900));

		// Exactly the existing chunks, and (second run) all 1024.
		for (ChunkSet delete : List.of(set(3, 4, 900), ChunkSet.FULL, set(3, 4, 900, 1, 2))) {
			RegionChanges rc = w.operation().changesFor(R, delete);
			assertTrue(rc.problems().isEmpty());
			assertEquals(3, rc.chunksAffected());
			assertEquals(1, rc.effects().size());
			assertTrue(rc.effects().get(0).deleteFile());
			assertEquals(3, rc.effects().get(0).chunksBefore());
			assertEquals(1, rc.changes().size());
			assertEquals(new FileChange.Delete(file), rc.changes().get(0));
		}
		apply(w, TX, w.operation().changesFor(R, set(3, 4, 900)));
		assertFalse(Files.exists(file));
		assertEquals(List.of(), allFiles(w));
	}

	@Test
	void wholeRegionOverRegionEntitiesAndPoiIsOneChangeSetInThatOrder(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Path region = writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 1, 2, 3, 4));
		Path entities = writeRegion(w.folders().entities(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 2, 9));
		Path poi = writeRegion(w.folders().poi(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 1));
		Path other = writeRegion(w.folders().region(), R.x() + 1, R.z(), sampleSlots(R.x() + 1, R.z(), 1));

		RegionChanges rc = w.operation().changesFor(R, ChunkSet.FULL);
		assertTrue(rc.problems().isEmpty());
		assertEquals(4, rc.chunksAffected(), "only the chunk data file is counted for users");
		assertEquals(List.of(region, entities, poi), rc.effects().stream().map(RegionChanges.FileEffect::file).toList());
		assertEquals(List.of(4, 2, 1), rc.effects().stream().map(RegionChanges.FileEffect::chunksBefore).toList());
		assertTrue(rc.effects().stream().allMatch(RegionChanges.FileEffect::deleteFile));
		assertEquals(3, deletes(rc).size());
		assertTrue(writes(rc).isEmpty());

		apply(w, TX, rc);
		assertFalse(Files.exists(region));
		assertFalse(Files.exists(entities));
		assertFalse(Files.exists(poi));
		assertTrue(Files.exists(other), "neighbouring region must not be touched");
		assertEquals(List.of("region/" + other.getFileName()), allFiles(w));
	}

	@Test
	void partialDeleteOverThreeFoldersRewritesEachAndDeletesFilesThatBecomeEmpty(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Path region = writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 1, 2, 3, 4));
		Path entities = writeRegion(w.folders().entities(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 2, 9));
		Path poi = writeRegion(w.folders().poi(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 2));
		ChunkReadResult[] regionBefore = readAllRaw(region);
		ChunkReadResult[] entitiesBefore = readAllRaw(entities);

		ChunkSet delete = set(2, 4);
		RegionChanges rc = w.operation().changesFor(R, delete);
		assertTrue(rc.problems().isEmpty());
		assertEquals(2, rc.chunksAffected());
		assertEquals(List.of(false, false, true), rc.effects().stream().map(RegionChanges.FileEffect::deleteFile).toList());
		assertEquals(List.of(2, 1, 1), rc.effects().stream().map(RegionChanges.FileEffect::chunksAffected).toList());

		apply(w, TX, rc);
		assertAfterDelete(regionBefore, region, delete);
		assertAfterDelete(entitiesBefore, entities, delete);
		assertFalse(Files.exists(poi));
		assertEquals(List.of("entities/" + entities.getFileName(), "region/" + region.getFileName()), allFiles(w));
	}

	// ---- external chunks --------------------------------------------------------------------------------------------

	@Test
	void externalFilesOfDeletedChunksAreDeletedAndOfKeptChunksCarriedOverIdentically(@TempDir Path tmp)
			throws Exception {
		World w = World.create(tmp);
		Path dir = w.folders().region();
		Slot[] slots = emptySlots();
		slots[3] = raw(CompressionType.NONE, 31, EXTERNAL_SIZE, 111);
		slots[4] = raw(CompressionType.NONE, 41, EXTERNAL_SIZE + 77, 222);
		slots[9] = raw(CompressionType.ZLIB, 91, 700, 333);
		Path file = writeRegion(dir, R.x(), R.z(), slots);
		Path mcc3 = dir.resolve(mccName(R.x(), R.z(), 3));
		Path mcc4 = dir.resolve(mccName(R.x(), R.z(), 4));
		assertTrue(Files.exists(mcc3) && Files.exists(mcc4));
		byte[] mcc4Bytes = Files.readAllBytes(mcc4);
		// An unrelated mcc of another region in the same folder must stay.
		Path foreign = dir.resolve(RegionFormat.externalFileName(9999, 9999));
		Files.write(foreign, new byte[] {1, 2, 3});
		ChunkReadResult[] before = readAllRaw(file);
		assertTrue(((ChunkReadResult.Raw) before[3]).external());

		ChunkSet delete = set(3);
		RegionChanges rc = w.operation().changesFor(R, delete);
		assertTrue(rc.problems().isEmpty(), rc.problems().toString());
		assertEquals(1, rc.chunksAffected());
		assertTrue(deletes(rc).contains(new FileChange.Delete(mcc3)), rc.changes().toString());
		assertFalse(deletes(rc).contains(new FileChange.Delete(mcc4)));
		assertFalse(deletes(rc).contains(new FileChange.Delete(foreign)));
		FileChange.Write mcc4Write = writes(rc).stream().map(c -> (FileChange.Write) c)
				.filter(c -> c.target().equals(mcc4)).findFirst().orElse(null);
		assertTrue(mcc4Write != null, "kept external chunk's .mcc must be part of the change set");
		assertArrayEquals(mcc4Bytes, mcc4Write.content(), "rewritten with identical bytes");

		apply(w, TX, rc);
		assertFalse(Files.exists(mcc3));
		assertArrayEquals(mcc4Bytes, Files.readAllBytes(mcc4));
		assertTrue(Files.exists(foreign));
		assertAfterDelete(before, file, delete);
		ChunkReadResult.Raw kept = assertInstanceOf(ChunkReadResult.Raw.class, readAllRaw(file)[4]);
		assertTrue(kept.external());
		assertEquals(222, kept.timestamp());
		assertEquals(List.of(file.getFileName().toString(), mccName(R.x(), R.z(), 4),
				RegionFormat.externalFileName(9999, 9999)).stream().sorted().toList(), fileNames(dir));
	}

	@Test
	void deletingAllChunksOfARegionWithExternalChunksRemovesRegionExternalsAndOrphans(@TempDir Path tmp)
			throws Exception {
		World w = World.create(tmp);
		Path dir = w.folders().region();
		Slot[] slots = emptySlots();
		slots[3] = raw(CompressionType.NONE, 31, EXTERNAL_SIZE, 111);
		slots[4] = raw(CompressionType.NONE, 41, EXTERNAL_SIZE, 222);
		slots[9] = raw(CompressionType.ZLIB, 91, 700, 333);
		Path file = writeRegion(dir, R.x(), R.z(), slots);
		Path orphan = dir.resolve(mccName(R.x(), R.z(), 100));
		Files.write(orphan, new byte[] {9, 9, 9});
		Path foreign = dir.resolve(RegionFormat.externalFileName(-5000, 5000));
		Files.write(foreign, new byte[] {1});
		// Not matching the strict name pattern: must not be touched either.
		Path odd = dir.resolve("c.01.02.mcc.bak");
		Files.write(odd, new byte[] {1});

		RegionChanges rc = w.operation().changesFor(R, set(3, 4, 9));
		assertTrue(rc.problems().isEmpty());
		assertTrue(rc.effects().get(0).deleteFile());
		List<Path> targets = rc.changes().stream().map(FileChange::target).toList();
		assertEquals(targets.size(), new HashSet<>(targets).size(), "no target twice: " + targets);
		assertEquals(Set.of(file, dir.resolve(mccName(R.x(), R.z(), 3)), dir.resolve(mccName(R.x(), R.z(), 4)), orphan),
				new HashSet<>(targets));

		apply(w, TX, rc);
		assertEquals(List.of(foreign.getFileName().toString(), odd.getFileName().toString()).stream().sorted().toList(),
				fileNames(dir));
	}

	@Test
	void externalFilesOfEntitiesFolderAreHandledPerFolder(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Slot[] chunkSlots = sampleSlots(R.x(), R.z(), 3, 4);
		Path region = writeRegion(w.folders().region(), R.x(), R.z(), chunkSlots);
		Slot[] entitySlots = emptySlots();
		entitySlots[3] = raw(CompressionType.NONE, 5, EXTERNAL_SIZE, 1);
		entitySlots[6] = raw(CompressionType.NONE, 6, 100, 2);
		Path entities = writeRegion(w.folders().entities(), R.x(), R.z(), entitySlots);
		Path entitiesMcc = w.folders().entities().resolve(mccName(R.x(), R.z(), 3));
		assertTrue(Files.exists(entitiesMcc));
		ChunkReadResult[] entitiesBefore = readAllRaw(entities);

		ChunkSet delete = set(3);
		RegionChanges rc = w.operation().changesFor(R, delete);
		assertTrue(rc.problems().isEmpty());
		assertEquals(1, rc.chunksAffected(), "counted on the chunk data file only");
		assertTrue(deletes(rc).contains(new FileChange.Delete(entitiesMcc)));
		apply(w, TX, rc);
		assertFalse(Files.exists(entitiesMcc));
		assertAfterDelete(entitiesBefore, entities, delete);
		assertTrue(Files.exists(region));
	}

	// ---- broken kept slots ------------------------------------------------------------------------------------------

	private static void patchLocation(Path file, int index, int sector, int count) throws IOException {
		byte[] b = Files.readAllBytes(file);
		int v = (sector << 8) | count;
		b[index * 4] = (byte) (v >>> 24);
		b[index * 4 + 1] = (byte) (v >>> 16);
		b[index * 4 + 2] = (byte) (v >>> 8);
		b[index * 4 + 3] = (byte) v;
		Files.write(file, b);
	}

	private static int locationOf(Path file, int index) throws IOException {
		byte[] b = Files.readAllBytes(file);
		return ((b[index * 4] & 0xFF) << 24) | ((b[index * 4 + 1] & 0xFF) << 16) | ((b[index * 4 + 2] & 0xFF) << 8)
				| (b[index * 4 + 3] & 0xFF);
	}

	private static void patchChunkHeader(Path file, int index, int length, int compressionId) throws IOException {
		byte[] b = Files.readAllBytes(file);
		int pos = (locationOf(file, index) >>> 8) * RegionFormat.SECTOR_BYTES;
		b[pos] = (byte) (length >>> 24);
		b[pos + 1] = (byte) (length >>> 16);
		b[pos + 2] = (byte) (length >>> 8);
		b[pos + 3] = (byte) length;
		b[pos + 4] = (byte) compressionId;
		Files.write(file, b);
	}

	private static void assertSkippedWithProblem(RegionChanges rc, String kind) {
		assertFalse(rc.problems().isEmpty(), "a broken kept slot must be reported");
		assertTrue(rc.changes().isEmpty(), "nothing may be applied for a region with problems: " + rc.changes());
		assertTrue(rc.problems().stream().anyMatch(p -> p.contains(kind)), rc.problems() + " should mention " + kind);
	}

	@Test
	void keptSlotOutOfBoundsIsReportedAndNothingIsRewrittenButDeletingExactlyThatSlotWorks(@TempDir Path tmp)
			throws Exception {
		World w = World.create(tmp);
		Path file = writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 0, 5, 6, 7));
		patchLocation(file, 5, 100_000, 3);
		byte[] broken = Files.readAllBytes(file);
		ChunkReadResult[] before = readAllRaw(file);
		assertInstanceOf(ChunkReadResult.Failed.class, before[5]);

		RegionChanges keepBroken = w.operation().changesFor(R, set(0));
		assertSkippedWithProblem(keepBroken, "OUT_OF_BOUNDS");
		assertTrue(keepBroken.problems().get(0).contains((R.x() * 32 + 5) + "," + (R.z() * 32)),
				keepBroken.problems().toString());

		RegionChanges deleteBroken = w.operation().changesFor(R, set(5));
		assertTrue(deleteBroken.problems().isEmpty(), deleteBroken.problems().toString());
		assertEquals(1, deleteBroken.chunksAffected());
		apply(w, TX, deleteBroken);
		assertAfterDelete(before, file, set(5));
		assertFalse(java.util.Arrays.equals(broken, Files.readAllBytes(file)));
	}

	@Test
	void overlappingSlotsAreBothBrokenSoBothMustBeDeleted(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Path file = writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 0, 6, 7, 8));
		patchLocation(file, 7, locationOf(file, 6) >>> 8, locationOf(file, 6) & 0xFF);
		ChunkReadResult[] before = readAllRaw(file);
		assertInstanceOf(ChunkReadResult.Failed.class, before[6]);
		assertInstanceOf(ChunkReadResult.Failed.class, before[7]);

		assertSkippedWithProblem(w.operation().changesFor(R, set(0)), "OVERLAP");
		assertSkippedWithProblem(w.operation().changesFor(R, set(0, 6)), "OVERLAP");

		RegionChanges both = w.operation().changesFor(R, set(6, 7));
		assertTrue(both.problems().isEmpty(), both.problems().toString());
		apply(w, TX, both);
		assertAfterDelete(before, file, set(6, 7));
		assertInstanceOf(ChunkReadResult.Raw.class, readAllRaw(file)[0]);
		assertInstanceOf(ChunkReadResult.Raw.class, readAllRaw(file)[8]);
	}

	@Test
	void keptExternalChunkWithMissingMccIsReportedButDeletingItWorks(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Slot[] slots = sampleSlots(R.x(), R.z(), 0, 1, 2);
		slots[4] = raw(CompressionType.NONE, 44, EXTERNAL_SIZE, 44);
		Path file = writeRegion(w.folders().region(), R.x(), R.z(), slots);
		Files.delete(w.folders().region().resolve(mccName(R.x(), R.z(), 4)));
		ChunkReadResult[] before = readAllRaw(file);

		assertSkippedWithProblem(w.operation().changesFor(R, set(0)), "EXTERNAL_UNAVAILABLE");

		RegionChanges rc = w.operation().changesFor(R, set(4));
		assertTrue(rc.problems().isEmpty(), rc.problems().toString());
		apply(w, TX, rc);
		assertAfterDelete(before, file, set(4));
	}

	@ParameterizedTest
	@CsvSource({"0, 2, BAD_LENGTH", "-5, 2, BAD_LENGTH", "2000000000, 2, BAD_LENGTH", "100, 9, UNKNOWN_COMPRESSION"})
	void keptSlotWithBrokenChunkHeaderIsReported(int length, int compressionId, String kind, @TempDir Path tmp)
			throws Exception {
		World w = World.create(tmp);
		Path file = writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 0, 1, 2));
		patchChunkHeader(file, 1, length, compressionId);
		assertSkippedWithProblem(w.operation().changesFor(R, set(0)), kind);

		ChunkReadResult[] before = readAllRaw(file);
		RegionChanges rc = w.operation().changesFor(R, set(1));
		assertTrue(rc.problems().isEmpty());
		apply(w, TX, rc);
		assertAfterDelete(before, file, set(1));
	}

	/**
	 * Regression (was a medium bug, fixed): a kept slot with custom compression (id 127) is read as {@code Raw(CUSTOM)} and handed to
	 * {@code RegionFileWriter.write}, which throws {@code IllegalArgumentException("custom compression cannot be
	 * written")} straight out of {@code changesFor}. Every other unusable kept slot becomes an entry in
	 * {@code problems}; this one aborts the caller (an unchecked exception in a batch over a whole world). The class
	 * documentation promises raw copies ("never decoded or re-encoded"), so the chunk should either be carried over or
	 * be reported in {@code problems}.
	 *
	 * <p>Reproduction: region with chunks 0 and 1, set the compression byte of chunk 1 to 127, delete chunk 0.
	 */
	@Test
	void keptSlotWithCustomCompressionIsNeverAnUncheckedExceptionButEitherCopiedOrReported(@TempDir Path tmp)
			throws Exception {
		World w = World.create(tmp);
		Path file = writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 0, 1));
		patchChunkHeader(file, 1, 51, 127);
		ChunkReadResult[] before = readAllRaw(file);
		ChunkReadResult.Raw custom = assertInstanceOf(ChunkReadResult.Raw.class, before[1]);
		assertEquals(CompressionType.CUSTOM, custom.compression());

		RegionChanges rc = assertDoesNotThrow(() -> w.operation().changesFor(R, set(0)));
		if (rc.problems().isEmpty()) {
			// Carried over: must be byte-identical after applying.
			apply(w, TX, rc);
			assertAfterDelete(before, file, set(0));
		} else {
			assertTrue(rc.changes().isEmpty());
		}
	}

	// ---- change verifier --------------------------------------------------------------------------------------------

	@Test
	void verifierOfTheRewrittenRegionAcceptsTheRealContentAndRejectsDeviations(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Path file = writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 1, 2, 3));
		RegionChanges rc = w.operation().changesFor(R, set(2));
		FileChange.Write write = (FileChange.Write) rc.changes().get(0);
		Path probe = w.folders().region().resolve(file.getFileName() + ".mcase-tmp-verifytest");

		Files.write(probe, write.content());
		write.verifier().verify(probe);

		byte[] content = write.content().clone();
		// Different timestamp for a kept slot.
		content[RegionFormat.SECTOR_BYTES + 3 * 4 + 3] ^= 1;
		Files.write(probe, content);
		assertThrows(IOException.class, () -> write.verifier().verify(probe));

		// Different payload byte of a kept chunk.
		content = write.content().clone();
		int pos = (((content[1 * 4] & 0xFF) << 16 | (content[1 * 4 + 1] & 0xFF) << 8 | (content[1 * 4 + 2] & 0xFF))
				* RegionFormat.SECTOR_BYTES) + RegionFormat.CHUNK_HEADER_BYTES + 5;
		content[pos] ^= 0x55;
		Files.write(probe, content);
		assertThrows(IOException.class, () -> write.verifier().verify(probe));

		// The deleted slot reappears (header entry copied from a kept slot: overlap with that slot).
		content = write.content().clone();
		System.arraycopy(content, 1 * 4, content, 2 * 4, 4);
		Files.write(probe, content);
		assertThrows(IOException.class, () -> write.verifier().verify(probe));

		// Last sector missing.
		Files.write(probe, java.util.Arrays.copyOf(write.content(), write.content().length - RegionFormat.SECTOR_BYTES));
		assertThrows(IOException.class, () -> write.verifier().verify(probe));
	}

	// ---- real 26.3 fixtures -----------------------------------------------------------------------------------------

	@ParameterizedTest
	@CsvSource({"deflate/r.-1.0.mca, -1, 0", "lz4/r.-1.-1.mca, -1, -1"})
	void partialDeleteOnRealFixtureKeepsEveryOtherChunkByteIdenticalAndStillDecodable(String fixture, int rx, int rz,
			@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		Path file = w.folders().region().resolve(RegionFormat.regionFileName(rx, rz));
		Files.write(file, resource(fixture));
		ChunkReadResult[] before = readAllRaw(file);
		List<Integer> allocated = new ArrayList<>();
		for (int i = 0; i < before.length; i++) {
			if (before[i] instanceof ChunkReadResult.Raw) {
				allocated.add(i);
			}
		}
		assertTrue(allocated.size() > 4);
		ChunkSet delete = new ChunkSet();
		int expectedDeleted = 0;
		for (int n = 0; n < allocated.size(); n++) {
			if (n % 3 == 0) {
				delete.set(allocated.get(n));
				expectedDeleted++;
			}
		}
		// Plus a few absent slots that must be ignored.
		for (int i = 0; i < before.length && delete.size() < expectedDeleted + 5; i++) {
			if (!(before[i] instanceof ChunkReadResult.Raw)) {
				delete.set(i);
			}
		}

		RegionChanges rc = w.operation().changesFor(new RegionCoord(rx, rz), delete);
		assertTrue(rc.problems().isEmpty(), rc.problems().toString());
		assertEquals(expectedDeleted, rc.chunksAffected());
		assertEquals(allocated.size(), rc.effects().get(0).chunksBefore());
		apply(w, TX, rc);

		assertAfterDelete(before, file, delete);
		// Decoded content of the kept chunks is unchanged, too.
		Path original = w.root().resolve("original.mca");
		Files.write(original, resource(fixture));
		try (RegionFileReader a = RegionFileReader.openAs(original, rx, rz, LIMITS);
				RegionFileReader b = RegionFileReader.open(file, LIMITS)) {
			for (int i : allocated) {
				if (!delete.get(i)) {
					assertEquals(a.read(i), b.read(i), "decoded slot " + i);
				}
			}
		}
		assertEquals(Set.of("region/" + file.getFileName(), "original.mca"), new HashSet<>(allFiles(w)));
	}

	@ParameterizedTest
	@CsvSource({"deflate/r.-1.0.mca, -1, 0", "lz4/r.-1.-1.mca, -1, -1"})
	void deletingEverythingOfARealFixtureRemovesTheFile(String fixture, int rx, int rz, @TempDir Path tmp)
			throws Exception {
		World w = World.create(tmp);
		Path file = w.folders().region().resolve(RegionFormat.regionFileName(rx, rz));
		Files.write(file, resource(fixture));
		RegionChanges rc = w.operation().changesFor(new RegionCoord(rx, rz), ChunkSet.FULL);
		assertTrue(rc.problems().isEmpty());
		assertTrue(rc.effects().get(0).deleteFile());
		apply(w, TX, rc);
		assertFalse(Files.exists(file));
		assertEquals(List.of(), allFiles(w));
	}

	@Test
	void realFixtureInAllThreeFoldersIsRewrittenAsOneUnit(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		String name = RegionFormat.regionFileName(-1, -1);
		List<Path> files = new ArrayList<>();
		for (Path folder : w.folders().all()) {
			Path f = folder.resolve(name);
			Files.write(f, resource("lz4/r.-1.-1.mca"));
			files.add(f);
		}
		ChunkReadResult[] before = readAllRaw(files.get(0));
		ChunkSet delete = new ChunkSet();
		for (int i = 0; i < 1024; i += 2) {
			delete.set(i);
		}
		RegionChanges rc = w.operation().changesFor(new RegionCoord(-1, -1), delete);
		assertTrue(rc.problems().isEmpty());
		assertEquals(3, rc.effects().size());
		assertEquals(3, writes(rc).size());
		apply(w, TX, rc);
		for (Path f : files) {
			assertAfterDelete(before, f, delete);
		}
		assertEquals(3, allFiles(w).size());
	}

	@Test
	void changeSetOfARegionWithProblemsInOneFolderIsEmptyForAllFolders(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp);
		writeRegion(w.folders().region(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 1, 2, 3));
		Path entities = writeRegion(w.folders().entities(), R.x(), R.z(), sampleSlots(R.x(), R.z(), 1, 2, 3));
		patchLocation(entities, 3, 50_000, 1);
		RegionChanges rc = w.operation().changesFor(R, set(1));
		assertFalse(rc.problems().isEmpty());
		assertTrue(rc.changes().isEmpty(), "the three files form one atomic change set");
	}
}
