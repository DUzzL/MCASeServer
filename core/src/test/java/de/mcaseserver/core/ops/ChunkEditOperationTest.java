package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.OpsTestSupport.assertSameSlot;
import static de.mcaseserver.core.ops.OpsTestSupport.readAllRaw;
import static de.mcaseserver.core.ops.WriteOpsSupport.apply;
import static de.mcaseserver.core.ops.WriteOpsSupport.idx;
import static de.mcaseserver.core.ops.WriteOpsSupport.read;
import static de.mcaseserver.core.ops.WriteOpsSupport.regionFile;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.WritableChunks;
import com.google.gson.JsonParser;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NbtJson;
import de.mcaseserver.core.nbt.Tag.IntArrayTag;
import de.mcaseserver.core.ops.ChunkEditOperation.Kind;
import de.mcaseserver.core.ops.ChunkEditOperation.PartEdit;
import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.ops.WriteOpsSupport.Chunk;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChunkEditOperationTest {
	private static final int DV = WritableChunks.DV_26_3;
	private static final RegionCoord R = new RegionCoord(0, 0);
	private static final String STALE = "Chunk wurde seit dem Laden geändert";
	private static final PartEdit KEEP = PartEdit.keep();
	private static final PartEdit DELETE = PartEdit.delete();

	@TempDir
	Path tmp;
	World world;

	@BeforeEach
	void setUp() throws IOException {
		world = World.create(tmp);
	}

	private Path regionPath() {
		return regionFile(world.folders().region(), 0, 0);
	}

	private Path entitiesPath() {
		return regionFile(world.folders().entities(), 0, 0);
	}

	private Path poiPath() {
		return regionFile(world.folders().poi(), 0, 0);
	}

	private void writeStandard() throws IOException {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0).compressed(CompressionType.GZIP));
		chunks.put(idx(1, 0), Chunk.of(DV, 1, 0).compressed(CompressionType.ZLIB));
		chunks.put(idx(1, 1), Chunk.of(DV, 1, 1).compressed(CompressionType.LZ4));
		chunks.put(idx(31, 31), Chunk.of(DV, 31, 31).compressed(CompressionType.NONE));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
	}

	private ChunkView view(int x, int z) throws IOException {
		return ChunkView.load(world.folders(), new ChunkCoord(x, z), LIMITS);
	}

	private static String[] hashes(ChunkView view) {
		return new String[] {view.region().hash(), view.entities().hash(), view.poi().hash()};
	}

	private ChunkEditOperation op(ChunkView view, PartEdit region, PartEdit entities, PartEdit poi) {
		return new ChunkEditOperation(world.folders(), LIMITS, view.chunk(), region, entities, poi, hashes(view));
	}

	private RegionChanges plan(ChunkView view, PartEdit region, PartEdit entities, PartEdit poi) throws IOException {
		return op(view, region, entities, poi).changesFor(view.chunk().region());
	}

	private static CompoundTag modified(CompoundTag root) {
		CompoundTag copy = root.copy();
		copy.putLong("InhabitedTime", 424242L);
		return copy;
	}

	private static void assertNoChanges(RegionChanges rc) {
		assertEquals(0, rc.chunksAffected());
		assertEquals(List.of(), rc.changes());
		assertEquals(List.of(), rc.effects());
	}

	// ---- replace -----------------------------------------------------------------------------------------------

	@Test
	void replacingTheRegionPartChangesOnlyThatSlotAndKeepsCompressionAndTimestamp() throws Exception {
		writeStandard();
		var before = readAllRaw(regionPath());
		byte[] entitiesBefore = Files.readAllBytes(entitiesPath());
		byte[] poiBefore = Files.readAllBytes(poiPath());
		ChunkView view = view(0, 0);
		assertEquals(CompressionType.GZIP, view.region().compression());
		CompoundTag edited = modified(view.region().root());

		RegionChanges rc = plan(view, PartEdit.replace(edited), KEEP, KEEP);

		assertEquals(List.of(), rc.problems());
		assertTrue(rc.applicable());
		assertEquals(1, rc.chunksAffected());
		assertEquals(1, rc.effects().size());
		assertEquals(regionPath(), rc.effects().getFirst().file());
		assertEquals(4, rc.effects().getFirst().chunksBefore());
		assertFalse(rc.effects().getFirst().deleteFile());
		assertEquals(1, OpsTestSupport.writes(rc).size());
		apply(world, rc);

		var after = readAllRaw(regionPath());
		for (int i = 0; i < 1024; i++) {
			if (i != 0) {
				assertSameSlot(before[i], after[i], "slot " + i);
			}
		}
		var decoded = WriteOpsSupport.readDecoded(regionPath(), 0);
		assertEquals(edited, decoded.root());
		assertEquals(CompressionType.GZIP, decoded.compression());
		assertEquals(((ChunkReadResult.Raw) before[0]).timestamp(), decoded.timestamp());
		assertArrayEquals(entitiesBefore, Files.readAllBytes(entitiesPath()));
		assertArrayEquals(poiBefore, Files.readAllBytes(poiPath()));

		// the editor's next load sees new region hash, same entities/poi hashes
		ChunkView again = view(0, 0);
		assertNotEquals(view.region().hash(), again.region().hash());
		assertEquals(view.entities().hash(), again.entities().hash());
		assertEquals(edited, again.region().root());
	}

	@Test
	void allThreePartsCanBeReplacedAtOnce() throws Exception {
		writeStandard();
		var regionBefore = readAllRaw(regionPath());
		var entitiesBefore = readAllRaw(entitiesPath());
		var poiBefore = readAllRaw(poiPath());
		ChunkView view = view(1, 1);
		CompoundTag region = modified(view.region().root());
		CompoundTag entities = view.entities().root().copy();
		entities.putString("Marker", "edited");
		CompoundTag poi = view.poi().root().copy();
		poi.putString("Marker", "edited");

		RegionChanges rc = plan(view, PartEdit.replace(region), PartEdit.replace(entities), PartEdit.replace(poi));
		assertEquals(List.of(), rc.problems());
		assertEquals(1, rc.chunksAffected());
		assertEquals(3, rc.effects().size());
		apply(world, rc);

		int i = idx(1, 1);
		assertEquals(region, read(regionPath(), i));
		assertEquals(entities, read(entitiesPath(), i));
		assertEquals(poi, read(poiPath(), i));
		var regionAfter = readAllRaw(regionPath());
		var entitiesAfter = readAllRaw(entitiesPath());
		var poiAfter = readAllRaw(poiPath());
		for (int s = 0; s < 1024; s++) {
			if (s != i) {
				assertSameSlot(regionBefore[s], regionAfter[s], "region " + s);
				assertSameSlot(entitiesBefore[s], entitiesAfter[s], "entities " + s);
				assertSameSlot(poiBefore[s], poiAfter[s], "poi " + s);
			}
		}
	}

	@Test
	void allKeepIsANoOpAndReadsNothingThatCouldFail() throws Exception {
		writeStandard();
		ChunkView view = view(0, 0);
		// even wrong hashes do not matter if nothing is to be written
		ChunkEditOperation op = new ChunkEditOperation(world.folders(), LIMITS, view.chunk(), KEEP, KEEP, KEEP,
				new String[] {"x", "y", "z"});
		RegionChanges rc = op.changesFor(R);
		assertEquals(List.of(), rc.problems());
		assertNoChanges(rc);
		assertFalse(rc.applicable());
	}

	@Test
	void chunkInNegativeRegionIsAddressedCorrectly() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		int index = idx(-1, -1);
		chunks.put(index, Chunk.of(DV, -1, -1));
		chunks.put(idx(-32, -32), Chunk.of(DV, -32, -32));
		WriteOpsSupport.writeRegion(world, -1, -1, chunks);
		ChunkView view = view(-1, -1);
		assertTrue(view.region().exists());
		CompoundTag edited = modified(view.region().root());
		RegionChanges rc = new ChunkEditOperation(world.folders(), LIMITS, view.chunk(), PartEdit.replace(edited), KEEP,
				KEEP, hashes(view)).changesFor(new RegionCoord(-1, -1));
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		assertEquals(edited, read(regionFile(world.folders().region(), -1, -1), index));
	}

	// ---- stale detection -------------------------------------------------------------------------------------

	@Test
	void staleRegionHashIsAProblemAndNothingIsPlanned() throws Exception {
		writeStandard();
		ChunkView view = view(0, 0);
		// somebody else rewrites the chunk
		Map<Integer, Chunk> other = new HashMap<>();
		other.put(idx(0, 0), Chunk.of(DV, 0, 0).compressed(CompressionType.GZIP).stamped(7));
		other.put(idx(1, 0), Chunk.of(DV, 1, 0));
		WriteOpsSupport.writeRegion(world, 0, 0, other);

		RegionChanges rc = plan(view, PartEdit.replace(modified(view.region().root())), KEEP, KEEP);
		assertEquals(List.of(STALE), rc.problems());
		assertNoChanges(rc);
		assertFalse(rc.applicable());
	}

	@Test
	void aChangedKeptPartIsStaleToo() throws Exception {
		writeStandard();
		ChunkView view = view(0, 0);
		// only the entities file is rewritten by somebody else
		Map<Integer, Chunk> other = new HashMap<>();
		other.put(idx(0, 0), new Chunk(null, WritableChunks.entities(DV, 0, 0), null, CompressionType.GZIP, 99));
		WriteOpsSupport.writeRegion(world, 0, 0, other);
		RegionChanges rc = plan(view, KEEP, PartEdit.replace(view.entities().root().copy()), KEEP);
		assertEquals(List.of(STALE), rc.problems());
	}

	@Test
	void expectedAbsentButNowPresentIsStale() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0).regionOnly());
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		ChunkView view = view(0, 0);
		assertEquals(ChunkEditOperation.ABSENT, view.entities().hash());
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);

		RegionChanges rc = plan(view, KEEP, PartEdit.replace(WritableChunks.entities(DV, 0, 0)), KEEP);
		assertEquals(List.of(STALE), rc.problems());
	}

	@Test
	void expectedPresentButNowGoneIsStale() throws Exception {
		writeStandard();
		ChunkView view = view(0, 0);
		Files.delete(entitiesPath());
		RegionChanges rc = plan(view, PartEdit.replace(modified(view.region().root())), KEEP, KEEP);
		assertEquals(List.of(STALE), rc.problems());
	}

	// ---- validation ------------------------------------------------------------------------------------------

	private List<String> problemsOfRegionRoot(CompoundTag root) throws IOException {
		ChunkView view = view(0, 0);
		RegionChanges rc = plan(view, PartEdit.replace(root), KEEP, KEEP);
		assertNoChanges(rc);
		return rc.problems();
	}

	@Test
	void wrongChunkCoordinatesInTheRegionRootAreProblems() throws Exception {
		writeStandard();
		CompoundTag base = view(0, 0).region().root();
		CompoundTag wrongX = base.copy();
		wrongX.putInt("xPos", 5);
		assertEquals(1, problemsOfRegionRoot(wrongX).size());
		assertTrue(problemsOfRegionRoot(wrongX).getFirst().contains("xPos"));

		CompoundTag wrongZ = base.copy();
		wrongZ.putInt("zPos", -1);
		assertTrue(problemsOfRegionRoot(wrongZ).getFirst().contains("zPos"));

		CompoundTag missing = base.copy();
		missing.remove("xPos");
		assertTrue(problemsOfRegionRoot(missing).getFirst().contains("xPos"));

		CompoundTag both = base.copy();
		both.putInt("xPos", 1);
		both.putInt("zPos", 1);
		assertEquals(2, problemsOfRegionRoot(both).size());

		CompoundTag wrongType = base.copy();
		wrongType.putString("xPos", "0");
		assertTrue(problemsOfRegionRoot(wrongType).getFirst().contains("xPos"));
	}

	@Test
	void levelWrappedVersionsCheckTheCoordinatesInsideLevel() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(WritableChunks.DV_21W37A, 0, 0));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		ChunkView view = view(0, 0);
		CompoundTag ok = view.region().root().copy();
		ok.getCompound("Level").putString("Status", "full");
		RegionChanges good = plan(view, PartEdit.replace(ok), KEEP, KEEP);
		assertEquals(List.of(), good.problems());
		assertEquals(1, good.chunksAffected());

		CompoundTag bad = view.region().root().copy();
		bad.getCompound("Level").putInt("xPos", 9);
		RegionChanges rc = plan(view, PartEdit.replace(bad), KEEP, KEEP);
		assertEquals(1, rc.problems().size());
		assertTrue(rc.problems().getFirst().contains("xPos"));

		// a top-level xPos does not count for such versions
		CompoundTag noLevel = new CompoundTag();
		noLevel.putInt("DataVersion", WritableChunks.DV_21W37A);
		noLevel.putInt("xPos", 0);
		noLevel.putInt("zPos", 0);
		rc = plan(view, PartEdit.replace(noLevel), KEEP, KEEP);
		assertEquals(1, rc.problems().size());
		assertTrue(rc.problems().getFirst().contains("Level"));
	}

	@Test
	void dataVersionOfTheRegionRootMustBeInRange() throws Exception {
		writeStandard();
		CompoundTag base = view(0, 0).region().root();
		for (int version : new int[] {5024, 2833, 0, -1, Integer.MAX_VALUE, 100}) {
			CompoundTag root = base.copy();
			root.putInt("DataVersion", version);
			List<String> problems = problemsOfRegionRoot(root);
			assertEquals(1, problems.size(), "version " + version);
			assertTrue(problems.getFirst().contains("DataVersion"), problems.getFirst());
		}
		CompoundTag missing = base.copy();
		missing.remove("DataVersion");
		assertTrue(problemsOfRegionRoot(missing).getFirst().contains("DataVersion"));

		CompoundTag min = base.copy();
		min.putInt("DataVersion", 2844);
		assertEquals(List.of(), plan(view(0, 0), PartEdit.replace(min), KEEP, KEEP).problems());
	}

	@Test
	void entitiesAndPoiRootsAreValidated() throws Exception {
		writeStandard();
		ChunkView view = view(1, 0);

		CompoundTag wrongPosition = view.entities().root().copy();
		wrongPosition.putIntArray("Position", new int[] {1, 5});
		RegionChanges rc = plan(view, KEEP, PartEdit.replace(wrongPosition), KEEP);
		assertEquals(1, rc.problems().size());
		assertTrue(rc.problems().getFirst().contains("Position"));
		assertNoChanges(rc);

		CompoundTag wrongShape = view.entities().root().copy();
		wrongShape.putIntArray("Position", new int[] {1});
		assertEquals(1, plan(view, KEEP, PartEdit.replace(wrongShape), KEEP).problems().size());
		CompoundTag wrongTag = view.entities().root().copy();
		wrongTag.putString("Position", "1,0");
		assertEquals(1, plan(view, KEEP, PartEdit.replace(wrongTag), KEEP).problems().size());

		CompoundTag noPosition = view.entities().root().copy();
		noPosition.remove("Position");
		assertEquals(List.of(), plan(view, KEEP, PartEdit.replace(noPosition), KEEP).problems());

		CompoundTag entitiesTooNew = view.entities().root().copy();
		entitiesTooNew.putInt("DataVersion", 5024);
		rc = plan(view, KEEP, PartEdit.replace(entitiesTooNew), KEEP);
		assertEquals(1, rc.problems().size());
		assertTrue(rc.problems().getFirst().contains("entities"));

		CompoundTag poiTooNew = view.poi().root().copy();
		poiTooNew.putInt("DataVersion", 5024);
		rc = plan(view, KEEP, KEEP, PartEdit.replace(poiTooNew));
		assertEquals(1, rc.problems().size());
		assertTrue(rc.problems().getFirst().contains("poi"));

		// nothing is planned if one of several parts is invalid
		rc = plan(view, PartEdit.replace(modified(view.region().root())), PartEdit.replace(entitiesTooNew), KEEP);
		assertEquals(1, rc.problems().size());
		assertNoChanges(rc);
	}

	@Test
	void validationAppliesOnlyToReplacedParts() throws Exception {
		writeStandard();
		ChunkView view = view(0, 0);
		// an existing part with a weird root is not our business when it is kept or deleted
		RegionChanges rc = plan(view, KEEP, DELETE, KEEP);
		assertEquals(List.of(), rc.problems());
	}

	@Test
	void constructorAndRegionArgumentsAreChecked() throws Exception {
		writeStandard();
		ChunkView view = view(0, 0);
		ChunkEditOperation op = op(view, KEEP, DELETE, KEEP);
		assertThrows(IllegalArgumentException.class, () -> op.changesFor(new RegionCoord(1, 0)));
		assertThrows(IllegalArgumentException.class, () -> new ChunkEditOperation(world.folders(), LIMITS, view.chunk(),
				KEEP, KEEP, KEEP, new String[] {"a", "b"}));
		assertThrows(NullPointerException.class, () -> new ChunkEditOperation(world.folders(), LIMITS, view.chunk(),
				KEEP, KEEP, KEEP, new String[] {"a", null, "c"}));
		assertThrows(NullPointerException.class, () -> PartEdit.replace(null));
		assertNull(new PartEdit(Kind.KEEP, new CompoundTag()).root());
		assertNull(new PartEdit(Kind.DELETE, new CompoundTag()).root());
	}

	// ---- delete ----------------------------------------------------------------------------------------------

	@Test
	void deletingAPartRemovesOnlyThatSlot() throws Exception {
		writeStandard();
		var entitiesBefore = readAllRaw(entitiesPath());
		byte[] regionBefore = Files.readAllBytes(regionPath());
		ChunkView view = view(1, 0);

		RegionChanges rc = plan(view, KEEP, DELETE, KEEP);
		assertEquals(List.of(), rc.problems());
		assertEquals(1, rc.chunksAffected());
		assertEquals(1, rc.effects().size());
		assertEquals(entitiesPath(), rc.effects().getFirst().file());
		apply(world, rc);

		var entitiesAfter = readAllRaw(entitiesPath());
		assertInstanceOf(ChunkReadResult.Absent.class, entitiesAfter[idx(1, 0)]);
		for (int i = 0; i < 1024; i++) {
			if (i != idx(1, 0)) {
				assertSameSlot(entitiesBefore[i], entitiesAfter[i], "slot " + i);
			}
		}
		assertArrayEquals(regionBefore, Files.readAllBytes(regionPath()));
		assertEquals(ChunkEditOperation.ABSENT, view(1, 0).entities().hash());
		assertTrue(view(1, 0).region().exists());
	}

	@Test
	void deletingTheLastChunkOfAFileDeletesTheFile() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(3, 3), Chunk.of(DV, 3, 3));
		chunks.put(idx(4, 3), Chunk.of(DV, 4, 3).regionOnly());
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		ChunkView view = view(3, 3);

		RegionChanges rc = plan(view, KEEP, DELETE, DELETE);
		assertEquals(List.of(), rc.problems());
		assertEquals(2, rc.effects().size());
		assertTrue(rc.effects().stream().allMatch(RegionChanges.FileEffect::deleteFile));
		apply(world, rc);
		assertFalse(Files.exists(entitiesPath()));
		assertFalse(Files.exists(poiPath()));
		assertTrue(Files.exists(regionPath()));
	}

	@Test
	void deletingAllThreePartsOfOneChunk() throws Exception {
		writeStandard();
		ChunkView view = view(1, 1);
		RegionChanges rc = plan(view, DELETE, DELETE, DELETE);
		assertEquals(List.of(), rc.problems());
		assertEquals(1, rc.chunksAffected());
		assertEquals(3, rc.effects().size());
		apply(world, rc);
		ChunkView after = view(1, 1);
		assertFalse(after.region().exists());
		assertFalse(after.entities().exists());
		assertFalse(after.poi().exists());
		assertTrue(view(0, 0).region().exists());
		assertEquals(3, WriteOpsSupport.count(regionPath()));
	}

	@Test
	void deletingAnAbsentPartChangesNothing() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0).regionOnly());
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		ChunkView view = view(0, 0);
		RegionChanges rc = plan(view, KEEP, DELETE, DELETE);
		assertEquals(List.of(), rc.problems());
		assertNoChanges(rc);
		// a chunk that exists nowhere
		RegionChanges missing = plan(view(7, 7), DELETE, DELETE, DELETE);
		assertEquals(List.of(), missing.problems());
		assertNoChanges(missing);
	}

	// ---- create ----------------------------------------------------------------------------------------------

	@Test
	void creatingAMissingEntitiesPartInAnExistingFile() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0));
		chunks.put(idx(1, 0), Chunk.of(DV, 1, 0).withoutEntities());
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		var entitiesBefore = readAllRaw(entitiesPath());
		ChunkView view = view(1, 0);
		assertFalse(view.entities().exists());
		assertEquals(ChunkEditOperation.ABSENT, view.entities().hash());

		CompoundTag entities = WritableChunks.entities(DV, 1, 0);
		RegionChanges rc = plan(view, KEEP, PartEdit.replace(entities), KEEP);
		assertEquals(List.of(), rc.problems());
		assertEquals(1, rc.chunksAffected());
		assertEquals(1, rc.effects().size());
		assertEquals(1, rc.effects().getFirst().chunksBefore());
		apply(world, rc);

		var decoded = WriteOpsSupport.readDecoded(entitiesPath(), idx(1, 0));
		assertEquals(entities, decoded.root());
		assertEquals(CompressionType.ZLIB, decoded.compression());
		assertEquals(0, decoded.timestamp());
		var entitiesAfter = readAllRaw(entitiesPath());
		assertSameSlot(entitiesBefore[idx(0, 0)], entitiesAfter[idx(0, 0)], "other slot");
	}

	@Test
	void creatingAFileThatDoesNotExistYet() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(2, 2), Chunk.of(DV, 2, 2).regionOnly());
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		assertFalse(Files.exists(poiPath()));
		ChunkView view = view(2, 2);

		CompoundTag poi = WritableChunks.poi(DV, 2, 2);
		RegionChanges rc = plan(view, KEEP, KEEP, PartEdit.replace(poi));
		assertEquals(List.of(), rc.problems());
		assertEquals(1, rc.chunksAffected());
		assertEquals(0, rc.effects().getFirst().chunksBefore());
		apply(world, rc);

		assertTrue(Files.isRegularFile(poiPath()));
		assertEquals(poi, read(poiPath(), idx(2, 2)));
		assertEquals(1, WriteOpsSupport.count(poiPath()));
		try (RegionFileReader reader = RegionFileReader.open(poiPath(), LIMITS)) {
			assertTrue(reader.headerProblems().isEmpty());
		}
	}

	@Test
	void creatingARegionPartForAChunkThatHasNone() throws Exception {
		ChunkView view = view(5, 6);
		assertFalse(view.region().exists());
		CompoundTag root = WritableChunks.region(DV, 5, 6);
		RegionChanges rc = plan(view, PartEdit.replace(root), KEEP, KEEP);
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		assertEquals(root, read(regionPath(), idx(5, 6)));
	}

	// ---- external .mcc ---------------------------------------------------------------------------------------

	/** A chunk whose uncompressed NBT is above 1 MiB and is stored without compression, hence in an .mcc file. */
	private static Chunk bigChunk(int cx, int cz, long seed) {
		CompoundTag region = WritableChunks.region(DV, cx, cz);
		byte[] blob = new byte[1_100_000];
		new Random(seed).nextBytes(blob);
		region.putByteArray("blob", blob);
		return new Chunk(region, WritableChunks.entities(DV, cx, cz), WritableChunks.poi(DV, cx, cz),
				CompressionType.NONE, 1_700_000_000);
	}

	private Path mcc(int cx, int cz) {
		return world.folders().region().resolve(RegionFormat.externalFileName(cx, cz));
	}

	@Test
	void editingAnExternalChunkRewritesItsMccFile() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), bigChunk(0, 0, 1));
		chunks.put(idx(1, 0), bigChunk(1, 0, 2));
		chunks.put(idx(2, 0), Chunk.of(DV, 2, 0));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		assertTrue(Files.exists(mcc(0, 0)));
		assertTrue(Files.exists(mcc(1, 0)));
		byte[] otherMcc = Files.readAllBytes(mcc(1, 0));
		var before = readAllRaw(regionPath());
		ChunkView view = view(0, 0);
		assertTrue(view.region().external());
		assertEquals(CompressionType.NONE, view.region().compression());

		CompoundTag edited = modified(view.region().root());
		RegionChanges rc = plan(view, PartEdit.replace(edited), KEEP, KEEP);
		assertEquals(List.of(), rc.problems());
		apply(world, rc);

		assertEquals(edited, read(regionPath(), idx(0, 0)));
		var decoded = WriteOpsSupport.readDecoded(regionPath(), idx(0, 0));
		assertTrue(decoded.external());
		assertArrayEquals(otherMcc, Files.readAllBytes(mcc(1, 0)));
		var after = readAllRaw(regionPath());
		for (int i = 1; i < 1024; i++) {
			assertSameSlot(before[i], after[i], "slot " + i);
		}
	}

	@Test
	void shrinkingAnExternalChunkRemovesItsMccFile() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), bigChunk(0, 0, 1));
		chunks.put(idx(1, 0), bigChunk(1, 0, 2));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		ChunkView view = view(0, 0);
		CompoundTag small = view.region().root().copy();
		small.remove("blob");
		RegionChanges rc = plan(view, PartEdit.replace(small), KEEP, KEEP);
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		assertFalse(Files.exists(mcc(0, 0)));
		assertTrue(Files.exists(mcc(1, 0)));
		assertEquals(small, read(regionPath(), idx(0, 0)));
		assertFalse(view(0, 0).region().external());
		assertTrue(view(1, 0).region().external());
	}

	@Test
	void deletingAnExternalChunkRemovesItsMccFile() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), bigChunk(0, 0, 1));
		chunks.put(idx(1, 0), bigChunk(1, 0, 2));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		ChunkView view = view(0, 0);
		RegionChanges rc = plan(view, DELETE, KEEP, KEEP);
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		assertFalse(Files.exists(mcc(0, 0)));
		assertTrue(Files.exists(mcc(1, 0)));
		assertFalse(view(0, 0).region().exists());
		assertEquals(1, WriteOpsSupport.count(regionPath()));
	}

	@Test
	void growingAnInternalChunkIntoAnMccFile() throws Exception {
		writeStandard();
		ChunkView view = view(1, 0);
		CompoundTag big = view.region().root().copy();
		byte[] blob = new byte[1_100_000];
		new Random(5).nextBytes(blob);
		big.putByteArray("blob", blob);
		// the chunk is ZLIB: random data does not compress, so the stream is above 1 MiB
		RegionChanges rc = plan(view, PartEdit.replace(big), KEEP, KEEP);
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		assertTrue(Files.exists(mcc(1, 0)));
		assertEquals(big, read(regionPath(), idx(1, 0)));
		assertTrue(view(1, 0).region().external());
	}

	// ---- unreadable data -------------------------------------------------------------------------------------

	/** Overwrites the declared length of a slot so that the slot is unreadable (BAD_LENGTH). */
	private static void breakSlot(Path file, int index) throws IOException {
		byte[] bytes = Files.readAllBytes(file);
		int location = ((bytes[index * 4] & 0xFF) << 24) | ((bytes[index * 4 + 1] & 0xFF) << 16)
				| ((bytes[index * 4 + 2] & 0xFF) << 8) | (bytes[index * 4 + 3] & 0xFF);
		int offset = (location >>> 8) * RegionFormat.SECTOR_BYTES;
		bytes[offset] = 0x7f;
		bytes[offset + 1] = (byte) 0xff;
		bytes[offset + 2] = (byte) 0xff;
		bytes[offset + 3] = (byte) 0xff;
		Files.write(file, bytes);
	}

	@Test
	void anUnreadableOtherSlotBlocksTheEditInsteadOfBeingDropped() throws Exception {
		writeStandard();
		breakSlot(regionPath(), idx(1, 1));
		byte[] before = Files.readAllBytes(regionPath());
		ChunkView view = view(0, 0);
		assertNull(view.region().problem());

		RegionChanges rc = plan(view, PartEdit.replace(modified(view.region().root())), KEEP, KEEP);
		assertEquals(1, rc.problems().size(), rc.problems().toString());
		assertTrue(rc.problems().getFirst().contains("BAD_LENGTH"), rc.problems().getFirst());
		assertNoChanges(rc);
		assertArrayEquals(before, Files.readAllBytes(regionPath()));

		// the same applies to delete
		rc = plan(view, DELETE, KEEP, KEEP);
		assertEquals(1, rc.problems().size());
		// edits of the other (healthy) files are not affected
		rc = plan(view, KEEP, PartEdit.replace(view.entities().root().copy()), KEEP);
		assertEquals(List.of(), rc.problems());
	}

	@Test
	void aCorruptEditedSlotCanBeReplacedOrDeletedWhenTheEditorSawIt() throws Exception {
		writeStandard();
		breakSlot(regionPath(), idx(0, 0));
		ChunkView view = view(0, 0);
		assertTrue(view.region().exists());
		assertNotNull(view.region().problem());
		assertNull(view.region().root());
		assertTrue(view.region().hash().startsWith("unreadable:"), view.region().hash());
		int timestamp = view.region().timestamp();
		assertNotEquals(0, timestamp);

		// no slot of the edited file may be unreadable except the edited one, so this works only for this slot
		CompoundTag fresh = WritableChunks.region(DV, 0, 0);
		RegionChanges rc = plan(view, PartEdit.replace(fresh), KEEP, KEEP);
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		var decoded = WriteOpsSupport.readDecoded(regionPath(), idx(0, 0));
		assertEquals(fresh, decoded.root());
		assertEquals(CompressionType.ZLIB, decoded.compression());
		assertEquals(timestamp, decoded.timestamp());
	}

	@Test
	void aCorruptEditedSlotCanBeDeleted() throws Exception {
		writeStandard();
		breakSlot(regionPath(), idx(0, 0));
		ChunkView view = view(0, 0);
		RegionChanges rc = plan(view, DELETE, KEEP, KEEP);
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		assertFalse(view(0, 0).region().exists());
		assertEquals(3, WriteOpsSupport.count(regionPath()));
	}

	@Test
	void aTruncatedHeaderIsAProblem() throws Exception {
		writeStandard();
		Files.write(entitiesPath(), new byte[100]);
		ChunkView view = view(0, 0);
		RegionChanges rc = plan(view, PartEdit.replace(modified(view.region().root())), KEEP, KEEP);
		assertEquals(1, rc.problems().size());
		assertNoChanges(rc);
	}

	// ---- hash ------------------------------------------------------------------------------------------------

	@Test
	void partHashIsSha256OverCompressionExternalFlagTimestampAndData() throws Exception {
		byte[] data = {1, 2, 3, 4, 5};
		var raw = new ChunkReadResult.Raw(CompressionType.ZLIB, false, data, 0x01020304);
		MessageDigest digest = MessageDigest.getInstance("SHA-256");
		digest.update(new byte[] {(byte) CompressionType.ZLIB.id(), 0, 1, 2, 3, 4, 1, 2, 3, 4, 5});
		String expected = HexFormat.of().formatHex(digest.digest());
		assertEquals(expected, ChunkEditOperation.partHash(raw));
		assertEquals(64, expected.length());
		assertEquals("absent", ChunkEditOperation.ABSENT);

		String base = ChunkEditOperation.partHash(raw);
		assertNotEquals(base, ChunkEditOperation.partHash(
				new ChunkReadResult.Raw(CompressionType.GZIP, false, data, 0x01020304)));
		assertNotEquals(base, ChunkEditOperation.partHash(
				new ChunkReadResult.Raw(CompressionType.ZLIB, true, data, 0x01020304)));
		assertNotEquals(base, ChunkEditOperation.partHash(
				new ChunkReadResult.Raw(CompressionType.ZLIB, false, data, 0x01020305)));
		assertNotEquals(base, ChunkEditOperation.partHash(
				new ChunkReadResult.Raw(CompressionType.ZLIB, false, new byte[] {1, 2, 3, 4, 6}, 0x01020304)));
		assertEquals(base, ChunkEditOperation.partHash(
				new ChunkReadResult.Raw(CompressionType.ZLIB, false, data.clone(), 0x01020304)));
	}

	@Test
	void viewHashMatchesPartHashOfTheStoredStream() throws Exception {
		writeStandard();
		try (RegionFileReader reader = RegionFileReader.open(regionPath(), LIMITS)) {
			var raw = assertInstanceOf(ChunkReadResult.Raw.class, reader.readRaw(idx(1, 1)));
			assertEquals(ChunkEditOperation.partHash(raw), view(1, 1).region().hash());
		}
	}

	@Test
	void roundTripKeepsArraysOfTheEditedRoot() throws Exception {
		writeStandard();
		ChunkView view = view(0, 0);
		CompoundTag root = view.entities().root().copy();
		root.put("Position", new IntArrayTag(new int[] {0, 0}));
		root.putFloat("weird", Float.intBitsToFloat(0x7fc00001));
		RegionChanges rc = plan(view, KEEP, PartEdit.replace(root), KEEP);
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		assertEquals(root, read(entitiesPath(), idx(0, 0)));
	}

	// ---- real 26.3 data -------------------------------------------------------------------------------------

	@Test
	void realChunkSurvivesTheJsonEditorRoundTripAndAnEdit() throws Exception {
		for (String resource : new String[] {"deflate/r.-1.0.mca", "lz4/r.-1.-1.mca"}) {
			Path file = world.folders().region().resolve(
					resource.startsWith("deflate") ? "r.-1.0.mca" : "r.-1.-1.mca");
			try (java.io.InputStream in = getClass().getResourceAsStream("/fixtures/world26_3/" + resource)) {
				Files.write(file, in.readAllBytes());
			}
			int rx = -1;
			int rz = resource.startsWith("deflate") ? 0 : -1;
			var before = readAllRaw(file);
			int index = -1;
			for (int i = 0; i < 1024 && index < 0; i++) {
				if (before[i] instanceof ChunkReadResult.Raw) {
					index = i;
				}
			}
			ChunkCoord coord = new RegionCoord(rx, rz).chunk(index);
			ChunkView view = ChunkView.load(world.folders(), coord, LIMITS);
			assertNull(view.region().problem(), resource);
			CompoundTag original = view.region().root();

			// the editor sends the typed JSON text back
			CompoundTag viaJson = NbtJson.compoundFromJson(
					JsonParser.parseString(NbtJson.toJson(original).toString()),
					NbtJson.Limits.DEFAULT);
			assertEquals(original, viaJson);
			viaJson.putLong("InhabitedTime", 31337L);

			RegionChanges rc = new ChunkEditOperation(world.folders(), LIMITS, coord, PartEdit.replace(viaJson), KEEP,
					KEEP, hashes(view)).changesFor(coord.region());
			assertEquals(List.of(), rc.problems(), resource);
			apply(world, rc);

			var after = readAllRaw(file);
			for (int i = 0; i < 1024; i++) {
				if (i != index) {
					assertSameSlot(before[i], after[i], resource + " slot " + i);
				}
			}
			var decoded = WriteOpsSupport.readDecoded(file, index);
			assertEquals(viaJson, decoded.root());
			assertEquals(((ChunkReadResult.Raw) before[index]).compression(), decoded.compression());
			assertEquals(((ChunkReadResult.Raw) before[index]).timestamp(), decoded.timestamp());
		}
	}
}
