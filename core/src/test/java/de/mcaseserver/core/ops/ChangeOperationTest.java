package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.OpsTestSupport.assertSameSlot;
import static de.mcaseserver.core.ops.OpsTestSupport.readAllRaw;
import static de.mcaseserver.core.ops.OpsTestSupport.set;
import static de.mcaseserver.core.ops.WriteOpsSupport.apply;
import static de.mcaseserver.core.ops.WriteOpsSupport.idx;
import static de.mcaseserver.core.ops.WriteOpsSupport.read;
import static de.mcaseserver.core.ops.WriteOpsSupport.regionFile;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.change.ChangeParseException;
import de.mcaseserver.core.change.ChangeParser;
import de.mcaseserver.core.change.Changes;
import de.mcaseserver.core.chunk.WritableChunks;
import de.mcaseserver.core.filter.NameRegistries;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag.ByteArrayTag;
import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.ops.WriteOpsSupport.Chunk;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChangeOperationTest {
	private static final RegionCoord R = new RegionCoord(0, 0);
	private static final int DV = WritableChunks.DV_26_3;

	@TempDir
	Path tmp;
	World world;

	@BeforeEach
	void setUp() throws IOException {
		world = World.create(tmp);
	}

	private ChangeOperation op(String text, boolean force) throws ChangeParseException {
		Changes changes = ChangeParser.parse(text, NameRegistries.bundled());
		return new ChangeOperation(world.folders(), LIMITS, changes, force);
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

	@Test
	void onlySelectedChunksAreReEncodedAndOthersStayRaw() throws Exception {
		writeStandard();
		var before = readAllRaw(regionPath());
		byte[] entitiesBefore = Files.readAllBytes(entitiesPath());
		byte[] poiBefore = Files.readAllBytes(poiPath());

		RegionChanges rc = op("InhabitedTime = 99", false).changesFor(R, set(0, idx(1, 1)));
		assertEquals(List.of(), rc.problems());
		assertEquals(2, rc.chunksAffected());
		assertEquals(1, rc.effects().size(), "only the chunk data file changes");
		assertEquals(regionPath(), rc.effects().getFirst().file());
		assertEquals(2, rc.effects().getFirst().chunksAffected());
		assertEquals(4, rc.effects().getFirst().chunksBefore());
		assertEquals(1, OpsTestSupport.writes(rc).size());
		apply(world, rc);

		var after = readAllRaw(regionPath());
		for (int i = 0; i < 1024; i++) {
			if (i == 0 || i == idx(1, 1)) {
				continue;
			}
			assertSameSlot(before[i], after[i], "slot " + i);
		}
		for (int i : new int[] {0, idx(1, 1)}) {
			var decoded = WriteOpsSupport.readDecoded(regionPath(), i);
			assertEquals(99L, decoded.root().getLong("InhabitedTime", 0));
			assertEquals(((ChunkReadResult.Raw) before[i]).compression(), decoded.compression(), "compression kept");
			assertEquals(((ChunkReadResult.Raw) before[i]).timestamp(), decoded.timestamp(), "timestamp kept");
			CompoundTag expected = WritableChunks.region(DV, i & 31, i >> 5);
			expected.putLong("InhabitedTime", 99L);
			assertEquals(expected, decoded.root());
		}
		assertArrayEquals(entitiesBefore, Files.readAllBytes(entitiesPath()));
		assertArrayEquals(poiBefore, Files.readAllBytes(poiPath()));
	}

	@Test
	void nothingChangedMeansNoChanges() throws Exception {
		writeStandard();
		// the value is already there
		RegionChanges same = op("InhabitedTime = 1234", false).changesFor(R, ChunkSet.FULL);
		assertEquals(List.of(), same.changes());
		assertEquals(0, same.chunksAffected());
		assertEquals(List.of(), same.problems());

		// change mode does not create tags
		Map<Integer, Chunk> chunks = new HashMap<>();
		Chunk chunk = Chunk.of(DV, 0, 0);
		chunk.region().remove("InhabitedTime");
		chunks.put(0, chunk);
		World other = World.create(tmp.resolve("other"));
		WriteOpsSupport.writeRegion(other, 0, 0, chunks);
		RegionChanges none = new ChangeOperation(other.folders(), LIMITS,
				ChangeParser.parse("InhabitedTime = 5", NameRegistries.bundled()), false).changesFor(R, ChunkSet.FULL);
		assertEquals(List.of(), none.changes());
		RegionChanges forced = new ChangeOperation(other.folders(), LIMITS,
				ChangeParser.parse("InhabitedTime = 5", NameRegistries.bundled()), true).changesFor(R, ChunkSet.FULL);
		assertEquals(1, OpsTestSupport.writes(forced).size());
		assertEquals(1, forced.chunksAffected());
	}

	@Test
	void emptyChangesAndEmptySelection() throws Exception {
		writeStandard();
		assertEquals(List.of(), op("", false).changesFor(R, ChunkSet.FULL).changes());
		assertEquals(List.of(), op("InhabitedTime = 5", false).changesFor(R, new ChunkSet()).changes());
		assertEquals(List.of(), op("InhabitedTime = 5", false)
				.changesFor(new RegionCoord(5, 5), ChunkSet.FULL).changes(), "no files for that region");
	}

	@Test
	void compressionAndTimestampApplyToAllPartsOfAChunk() throws Exception {
		writeStandard();
		RegionChanges rc = op("Compression = lz4, Timestamp = 12345", false).changesFor(R, set(idx(1, 0)));
		assertEquals(List.of(), rc.problems());
		assertEquals(3, rc.effects().size(), "region, entities and poi follow");
		apply(world, rc);
		for (Path file : List.of(regionPath(), entitiesPath(), poiPath())) {
			var decoded = WriteOpsSupport.readDecoded(file, idx(1, 0));
			assertEquals(CompressionType.LZ4, decoded.compression(), file.toString());
			assertEquals(12345, decoded.timestamp());
		}
		var untouched = WriteOpsSupport.readDecoded(entitiesPath(), 0);
		assertEquals(CompressionType.GZIP, untouched.compression());
		assertEquals(WritableChunks.entities(DV, 1, 0), WriteOpsSupport.readDecoded(entitiesPath(), idx(1, 0)).root());
	}

	@Test
	void deleteEntitiesRewritesOnlyTheEntitiesFile() throws Exception {
		writeStandard();
		byte[] regionBefore = Files.readAllBytes(regionPath());
		RegionChanges rc = op("DeleteEntities = true", false).changesFor(R, set(0, idx(31, 31)));
		assertEquals(List.of(), rc.problems());
		assertEquals(1, rc.effects().size());
		assertEquals(entitiesPath(), rc.effects().getFirst().file());
		assertEquals(2, rc.chunksAffected(), "two chunk positions changed");
		apply(world, rc);
		assertEquals(0, read(entitiesPath(), 0).getList("Entities").size());
		assertEquals(0, read(entitiesPath(), idx(31, 31)).getList("Entities").size());
		assertEquals(4, read(entitiesPath(), idx(1, 0)).getList("Entities").size());
		assertArrayEquals(regionBefore, Files.readAllBytes(regionPath()));
	}

	@Test
	void replaceBlocksEndToEnd() throws Exception {
		writeStandard();
		RegionChanges rc = op("ReplaceBlocks = \"stone=gold_block\"", false).changesFor(R, set(idx(1, 0)));
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		CompoundTag root = read(regionPath(), idx(1, 0));
		ListTag palette = root.getList("sections").getCompound(1).getCompound("block_states").getList("palette");
		assertEquals("minecraft:gold_block", palette.getString(0));
		assertEquals(new de.mcaseserver.core.nbt.Tag.ByteTag((byte) 0), root.get("isLightOn"));
		// the neighbour is untouched
		assertEquals(WritableChunks.region(DV, 0, 0), read(regionPath(), 0));
	}

	@Test
	void levelLayoutChunksAreSupported() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		Chunk chunk = Chunk.of(WritableChunks.DV_21W37A, 0, 0);
		chunk.region().getCompound("Level").remove("Status");
		chunks.put(0, chunk.withoutEntities());
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		RegionChanges rc = op("Status = full, DeleteEntities = true", true).changesFor(R, ChunkSet.FULL);
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		assertEquals("full", read(regionPath(), 0).getCompound("Level").getString("Status"));
	}

	@Test
	void entityOnlyChunksCanBeChanged() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(0, new Chunk(null, WritableChunks.entities(DV, 0, 0), null, CompressionType.ZLIB, 7));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		RegionChanges rc = op("DeleteEntities = true", false).changesFor(R, ChunkSet.FULL);
		assertEquals(List.of(), rc.problems());
		assertEquals(1, rc.chunksAffected());
		apply(world, rc);
		assertEquals(0, read(entitiesPath(), 0).getList("Entities").size());
		assertFalse(Files.exists(regionPath()), "no region file was invented");
	}

	// ---- versions and unreadable data ----

	@Test
	void unsupportedVersionsAreNeverChanged() throws Exception {
		for (int version : new int[] {2000, 2833, 5024}) {
			World w = World.create(tmp.resolve("v" + version));
			Map<Integer, Chunk> chunks = new HashMap<>();
			CompoundTag old = new CompoundTag();
			old.putInt("DataVersion", version);
			old.putLong("InhabitedTime", 5);
			old.putInt("xPos", 0);
			old.putInt("zPos", 0);
			chunks.put(0, new Chunk(old, null, null, CompressionType.ZLIB, 1));
			chunks.put(1, Chunk.of(DV, 1, 0).regionOnly());
			WriteOpsSupport.writeRegion(w, 0, 0, chunks);
			ChangeOperation operation = new ChangeOperation(w.folders(), LIMITS,
					ChangeParser.parse("InhabitedTime = 9", NameRegistries.bundled()), false);

			RegionChanges selected = operation.changesFor(R, set(0, 1));
			assertEquals(1, selected.problems().size(), "" + version);
			assertTrue(selected.problems().getFirst().contains("DataVersion " + version), selected.problems().toString());
			assertEquals(List.of(), selected.changes());

			// not selected: carried over raw while the supported neighbour is changed
			RegionChanges onlyNew = operation.changesFor(R, set(1));
			assertEquals(List.of(), onlyNew.problems());
			var before = readAllRaw(regionFile(w.folders().region(), 0, 0));
			apply(w, onlyNew);
			var after = readAllRaw(regionFile(w.folders().region(), 0, 0));
			assertSameSlot(before[0], after[0], "unsupported chunk");
			assertEquals(9L, read(regionFile(w.folders().region(), 0, 0), 1).getLong("InhabitedTime", 0));
		}
	}

	@Test
	void everyPartOfASelectedChunkMustHaveAWritableVersion() throws Exception {
		CompoundTag oldEntities = WritableChunks.entities(DV, 0, 0);
		oldEntities.putInt("DataVersion", 2000);
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(0, new Chunk(WritableChunks.region(DV, 0, 0), oldEntities, null, CompressionType.ZLIB, 1));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		RegionChanges rc = op("DeleteEntities = true", false).changesFor(R, set(0));
		assertEquals(1, rc.problems().size(), rc.problems().toString());
		assertTrue(rc.problems().getFirst().contains("DataVersion 2000"), rc.problems().toString());
		assertEquals(List.of(), rc.changes());
	}

	@Test
	void changingTheDataVersionIsLimitedToTheWritableRange() throws Exception {
		assertThrows(ChangeParseException.class, () -> op("DataVersion = 6000", true));
		writeStandard();
		RegionChanges rc = op("DataVersion = 4000", false).changesFor(R, set(0));
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		assertEquals(4000, read(regionPath(), 0).getInt("DataVersion", 0));
	}

	@Test
	void unreadableSelectedChunkSkipsTheRegion() throws Exception {
		writeStandard();
		corrupt(regionPath(), idx(1, 0));
		RegionChanges rc = op("InhabitedTime = 5", false).changesFor(R, set(0, idx(1, 0)));
		assertEquals(1, rc.problems().size());
		assertTrue(rc.problems().getFirst().contains("chunk 1,0"), rc.problems().toString());
		assertEquals(List.of(), rc.changes());
	}

	@Test
	void unreadableKeptChunkSkipsOnlyFilesThatWouldBeRewritten() throws Exception {
		writeStandard();
		breakHeader(regionPath(), idx(1, 0));
		// the region file is rewritten, so the chunk with the damaged location entry cannot be carried over
		RegionChanges rewritten = op("InhabitedTime = 5", false).changesFor(R, set(0));
		assertEquals(1, rewritten.problems().size(), rewritten.problems().toString());
		assertEquals(List.of(), rewritten.changes());
		// only the entities file changes: the damaged region chunk does not matter
		RegionChanges entitiesOnly = op("DeleteEntities = true", false).changesFor(R, set(0));
		assertEquals(List.of(), entitiesOnly.problems());
		assertEquals(1, entitiesOnly.effects().size());
	}

	@Test
	void customCompressionCannotBeCarriedOver() throws Exception {
		writeStandard();
		setCompressionId(regionPath(), idx(31, 31), 127);
		RegionChanges rc = op("InhabitedTime = 5", false).changesFor(R, set(0));
		assertEquals(1, rc.problems().size());
		assertTrue(rc.problems().getFirst().contains("custom compression"), rc.problems().toString());
		RegionChanges selected = op("InhabitedTime = 5", false).changesFor(R, set(idx(31, 31)));
		assertEquals(1, selected.problems().size());
	}

	@Test
	void truncatedFilesAreReported() throws Exception {
		writeStandard();
		Files.write(regionPath(), new byte[100]);
		RegionChanges rc = op("InhabitedTime = 5", false).changesFor(R, ChunkSet.FULL);
		assertEquals(1, rc.problems().size());
		assertEquals(List.of(), rc.changes());
	}

	// ---- external files ----

	private static Chunk oversizedEntities(int cx, int cz, int bytes) {
		CompoundTag entities = WritableChunks.entities(DV, cx, cz);
		ListTag list = entities.getList("Entities");
		Random random = new Random(1);
		for (int i = 0; i < bytes / 100_000; i++) {
			CompoundTag pad = new CompoundTag();
			pad.putString("id", "minecraft:marker");
			byte[] data = new byte[100_000];
			random.nextBytes(data);
			pad.put("Data", new ByteArrayTag(data));
			list.add(pad);
		}
		return new Chunk(WritableChunks.region(DV, cx, cz), entities, null, CompressionType.NONE, 5);
	}

	@Test
	void chunksThatBecomeSmallerDropTheirExternalFile() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(0, oversizedEntities(0, 0, 1_200_000));
		chunks.put(1, Chunk.of(DV, 1, 0));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		Path mcc = world.folders().entities().resolve("c.0.0.mcc");
		assertTrue(Files.exists(mcc));

		RegionChanges rc = op("DeleteEntities = true", false).changesFor(R, set(0));
		assertEquals(List.of(), rc.problems());
		assertEquals(1, OpsTestSupport.deletes(rc).size());
		assertEquals(mcc, OpsTestSupport.deletes(rc).getFirst().target());
		apply(world, rc);
		assertFalse(Files.exists(mcc));
		assertEquals(0, read(entitiesPath(), 0).getList("Entities").size());
		assertEquals(4, read(entitiesPath(), 1).getList("Entities").size());
	}

	@Test
	void changingTheCompressionMovesChunksInAndOutOfExternalFiles() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		// 1.2 MB of zeros: tiny with zlib, 1.2 MB without compression
		Chunk big = Chunk.of(DV, 0, 0).compressed(CompressionType.ZLIB);
		big.region().put("padding", new ByteArrayTag(new byte[1_200_000]));
		chunks.put(0, big);
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		Path mcc = world.folders().region().resolve("c.0.0.mcc");
		assertFalse(Files.exists(mcc), "compressed it fits into the region file");

		RegionChanges grow = op("Compression = none", false).changesFor(R, set(0));
		assertEquals(List.of(), grow.problems());
		assertTrue(OpsTestSupport.writes(grow).stream().anyMatch(c -> c.target().equals(mcc)), "the external file is written");
		apply(world, grow);
		assertTrue(Files.exists(mcc));
		assertEquals(1_200_000, read(regionPath(), 0).getByteArray("padding").length);
		assertEquals(CompressionType.NONE, WriteOpsSupport.readDecoded(regionPath(), 0).compression());

		RegionChanges shrink = op("Compression = zlib", false).changesFor(R, set(0));
		assertEquals(List.of(), shrink.problems());
		assertEquals(List.of(mcc), OpsTestSupport.deletes(shrink).stream().map(FileChange::target).toList());
		apply(world, shrink);
		assertFalse(Files.exists(mcc));
		assertEquals(1_200_000, read(regionPath(), 0).getByteArray("padding").length);
	}

	private static byte[] randomBytes(int length) {
		byte[] data = new byte[length];
		new Random(3).nextBytes(data);
		return data;
	}

	@Test
	void externalChunksStayExternalAndAreVerified() throws Exception {
		Map<Integer, Chunk> chunks = new HashMap<>();
		Chunk big = Chunk.of(DV, 0, 0).compressed(CompressionType.NONE);
		big.region().put("padding", new ByteArrayTag(randomBytes(1_200_000)));
		chunks.put(0, big);
		chunks.put(1, Chunk.of(DV, 1, 0));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
		Path mcc = world.folders().region().resolve("c.0.0.mcc");
		assertTrue(Files.exists(mcc));
		byte[] mccBefore = Files.readAllBytes(mcc);

		// change the other chunk: the unchanged external file is not rewritten
		RegionChanges rc = op("InhabitedTime = 5", false).changesFor(R, set(1));
		assertEquals(List.of(), rc.problems());
		assertEquals(List.of(), OpsTestSupport.deletes(rc));
		assertEquals(1, OpsTestSupport.writes(rc).size());
		apply(world, rc);
		assertArrayEquals(mccBefore, Files.readAllBytes(mcc));

		// change the big one: the external file is rewritten and decodes to the new value
		RegionChanges bigChange = op("InhabitedTime = 6", false).changesFor(R, set(0));
		assertEquals(2, OpsTestSupport.writes(bigChange).size());
		apply(world, bigChange);
		assertEquals(6L, read(regionPath(), 0).getLong("InhabitedTime", 0));
		assertEquals(1_200_000, read(regionPath(), 0).getByteArray("padding").length);
	}

	// ---- verifiers ----

	@Test
	void verifiersDetectDamagedFiles() throws Exception {
		writeStandard();
		RegionChanges rc = op("InhabitedTime = 5", false).changesFor(R, set(0));
		FileChange.Write write = (FileChange.Write) OpsTestSupport.writes(rc).getFirst();
		Path candidate = tmp.resolve("candidate.tmp");

		Files.write(candidate, write.content());
		write.verifier().verify(candidate);

		// damage inside the re-encoded chunk 0
		byte[] damaged = write.content().clone();
		flip(damaged, idx(0, 0), 20);
		Files.write(candidate, damaged);
		assertThrows(IOException.class, () -> write.verifier().verify(candidate));

		// damage inside a kept chunk
		damaged = write.content().clone();
		flip(damaged, idx(1, 0), 20);
		Files.write(candidate, damaged);
		assertThrows(IOException.class, () -> write.verifier().verify(candidate));

		// a chunk that should be absent
		damaged = write.content().clone();
		int location = ((damaged[idx(1, 1) * 4] & 0xFF) << 24) | ((damaged[idx(1, 1) * 4 + 1] & 0xFF) << 16)
				| ((damaged[idx(1, 1) * 4 + 2] & 0xFF) << 8) | (damaged[idx(1, 1) * 4 + 3] & 0xFF);
		assertTrue(location != 0);
		int spare = idx(5, 5) * 4;
		System.arraycopy(damaged, idx(1, 1) * 4, damaged, spare, 4);
		Files.write(candidate, damaged);
		assertThrows(IOException.class, () -> write.verifier().verify(candidate), "extra chunk in a slot that is empty");

		// a header that lost a chunk
		damaged = write.content().clone();
		java.util.Arrays.fill(damaged, idx(1, 1) * 4, idx(1, 1) * 4 + 4, (byte) 0);
		Files.write(candidate, damaged);
		assertThrows(IOException.class, () -> write.verifier().verify(candidate));

		// a changed timestamp
		damaged = write.content().clone();
		damaged[RegionFormat.SECTOR_BYTES + idx(0, 0) * 4 + 3] ^= 1;
		Files.write(candidate, damaged);
		assertThrows(IOException.class, () -> write.verifier().verify(candidate));
	}

	private static void flip(byte[] file, int index, int offsetInChunk) {
		int location = ((file[index * 4] & 0xFF) << 24) | ((file[index * 4 + 1] & 0xFF) << 16)
				| ((file[index * 4 + 2] & 0xFF) << 8) | (file[index * 4 + 3] & 0xFF);
		int position = (location >>> 8) * RegionFormat.SECTOR_BYTES + RegionFormat.CHUNK_HEADER_BYTES + offsetInChunk;
		file[position] ^= 0x55;
	}

	/** Overwrites the compressed payload of a slot with garbage. */
	private static void corrupt(Path file, int index) throws IOException {
		byte[] bytes = Files.readAllBytes(file);
		flipAll(bytes, index);
		Files.write(file, bytes);
	}

	private static void flipAll(byte[] file, int index) {
		int location = ((file[index * 4] & 0xFF) << 24) | ((file[index * 4 + 1] & 0xFF) << 16)
				| ((file[index * 4 + 2] & 0xFF) << 8) | (file[index * 4 + 3] & 0xFF);
		int start = (location >>> 8) * RegionFormat.SECTOR_BYTES + RegionFormat.CHUNK_HEADER_BYTES;
		int length = ((file[start - 5] & 0xFF) << 24) | ((file[start - 4] & 0xFF) << 16)
				| ((file[start - 3] & 0xFF) << 8) | (file[start - 2] & 0xFF);
		for (int i = 0; i < length - 1; i++) {
			file[start + i] = (byte) 0xFF;
		}
	}

	/** Lets the location entry of a slot point behind the end of the file. */
	private static void breakHeader(Path file, int index) throws IOException {
		byte[] bytes = Files.readAllBytes(file);
		int location = (1000 << 8) | 1;
		bytes[index * 4] = (byte) (location >>> 24);
		bytes[index * 4 + 1] = (byte) (location >>> 16);
		bytes[index * 4 + 2] = (byte) (location >>> 8);
		bytes[index * 4 + 3] = (byte) location;
		Files.write(file, bytes);
	}

	private static void setCompressionId(Path file, int index, int id) throws IOException {
		byte[] bytes = Files.readAllBytes(file);
		int location = ((bytes[index * 4] & 0xFF) << 24) | ((bytes[index * 4 + 1] & 0xFF) << 16)
				| ((bytes[index * 4 + 2] & 0xFF) << 8) | (bytes[index * 4 + 3] & 0xFF);
		bytes[(location >>> 8) * RegionFormat.SECTOR_BYTES + 4] = (byte) id;
		Files.write(file, bytes);
	}

	// ---- real data ----

	@Test
	void changesTheRealFixtureRegions() throws Exception {
		for (String name : List.of("deflate/r.-1.0.mca", "lz4/r.-1.-1.mca")) {
			World w = World.create(tmp.resolve(name.replace('/', '_')));
			int[] coords = RegionFormat.parseRegionFileName(name.substring(name.indexOf('/') + 1));
			Path file = regionFile(w.folders().region(), coords[0], coords[1]);
			try (InputStream in = getClass().getResourceAsStream("/fixtures/world26_3/" + name)) {
				Files.write(file, in.readAllBytes());
			}
			var before = readAllRaw(file);
			ChangeOperation operation = new ChangeOperation(w.folders(), LIMITS,
					ChangeParser.parse("LastUpdate = 777", NameRegistries.bundled()), false);
			RegionChanges rc = operation.changesFor(new RegionCoord(coords[0], coords[1]), ChunkSet.FULL);
			assertEquals(List.of(), rc.problems(), name);
			assertTrue(rc.chunksAffected() > 10, name);
			apply(w, rc);

			var after = readAllRaw(file);
			int changed = 0;
			for (int i = 0; i < 1024; i++) {
				if (before[i] instanceof ChunkReadResult.Absent) {
					assertInstanceOf(ChunkReadResult.Absent.class, after[i]);
					continue;
				}
				var old = (ChunkReadResult.Raw) before[i];
				var now = WriteOpsSupport.readDecoded(file, i);
				assertEquals(old.compression(), now.compression(), name + " compression of " + i);
				assertEquals(old.timestamp(), now.timestamp());
				var originalRoot = readOriginal(name, coords, i);
				originalRoot.putLong("LastUpdate", 777L);
				assertEquals(originalRoot, now.root(), name + " chunk " + i);
				changed++;
			}
			assertTrue(changed > 10);
		}
	}

	private CompoundTag readOriginal(String name, int[] coords, int index) throws IOException {
		Path copy = tmp.resolve("original-" + name.replace('/', '_'));
		if (!Files.exists(copy)) {
			try (InputStream in = getClass().getResourceAsStream("/fixtures/world26_3/" + name)) {
				Files.write(copy, in.readAllBytes());
			}
		}
		try (var reader = de.mcaseserver.core.region.RegionFileReader.openAs(copy, coords[0], coords[1], LIMITS)) {
			return ((ChunkReadResult.Decoded) reader.read(index)).root();
		}
	}
}
