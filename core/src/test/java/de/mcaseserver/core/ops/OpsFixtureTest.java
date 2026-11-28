package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.OpsTestSupport.assertSameSlot;
import static de.mcaseserver.core.ops.OpsTestSupport.readAllRaw;
import static de.mcaseserver.core.ops.WriteOpsSupport.apply;
import static de.mcaseserver.core.ops.WriteOpsSupport.regionFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.change.ChangeParser;
import de.mcaseserver.core.change.Changes;
import de.mcaseserver.core.filter.NameRegistries;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The write operations on the real Minecraft 26.3 region fixtures. */
class OpsFixtureTest {
	@TempDir
	Path tmp;
	World world;

	@BeforeEach
	void setUp() throws IOException {
		world = World.create(tmp);
	}

	private Path install(String resource, int rx, int rz) throws IOException {
		Path file = regionFile(world.folders().region(), rx, rz);
		try (InputStream in = getClass().getResourceAsStream("/fixtures/world26_3/" + resource)) {
			Files.write(file, in.readAllBytes());
		}
		return file;
	}

	private static int firstTwoChunks(Path file, int[] found) throws IOException {
		var raw = readAllRaw(file);
		int n = 0;
		for (int i = 0; i < 1024 && n < found.length; i++) {
			if (raw[i] instanceof ChunkReadResult.Raw) {
				found[n++] = i;
			}
		}
		return n;
	}

	@Test
	void swappingRealChunksAndBackRestoresEveryChunk() throws Exception {
		Path file = install("deflate/r.-1.0.mca", -1, 0);
		int[] found = new int[2];
		assertEquals(2, firstTwoChunks(file, found));
		var before = readAllRaw(file);
		ChunkCoord a = new RegionCoord(-1, 0).chunk(found[0]);
		ChunkCoord b = new RegionCoord(-1, 0).chunk(found[1]);

		RegionChanges plan = new SwapOperation(world.folders(), a, b, LIMITS).changes();
		assertEquals(List.of(), plan.problems());
		apply(world, plan);
		CompoundTag atB = WriteOpsSupport.read(file, found[1]);
		assertEquals(b.x(), atB.getInt("xPos", 0));
		assertEquals(b.z(), atB.getInt("zPos", 0));
		for (int i = 0; i < 1024; i++) {
			if (i != found[0] && i != found[1]) {
				assertSameSlot(before[i], readAllRaw(file)[i], "bystander " + i);
			}
		}

		apply(world, new SwapOperation(world.folders(), a, b, LIMITS).changes());
		var after = readAllRaw(file);
		for (int i = 0; i < 1024; i++) {
			if (before[i] instanceof ChunkReadResult.Absent) {
				continue;
			}
			var old = (ChunkReadResult.Raw) before[i];
			var now = WriteOpsSupport.readDecoded(file, i);
			assertEquals(old.compression(), now.compression());
			assertEquals(old.timestamp(), now.timestamp());
			// decode the original once more from a copy of the fixture
			assertEquals(originalRoot("deflate/r.-1.0.mca", -1, 0, i), now.root(), "chunk " + i);
		}
		assertEquals(before.length, after.length);
	}

	private CompoundTag originalRoot(String resource, int rx, int rz, int index) throws IOException {
		Path copy = tmp.resolve("copy-" + resource.substring(resource.indexOf('/') + 1));
		if (!Files.exists(copy)) {
			try (InputStream in = getClass().getResourceAsStream("/fixtures/world26_3/" + resource)) {
				Files.write(copy, in.readAllBytes());
			}
		}
		try (var reader = de.mcaseserver.core.region.RegionFileReader.openAs(copy, rx, rz, LIMITS)) {
			return ((ChunkReadResult.Decoded) reader.read(index)).root();
		}
	}

	@Test
	void importingTheLz4FixtureAsIsCopiesTheStreams() throws Exception {
		World source = World.create(tmp.resolve("source"));
		Path file = regionFile(source.folders().region(), -1, -1);
		try (InputStream in = getClass().getResourceAsStream("/fixtures/world26_3/lz4/r.-1.-1.mca")) {
			Files.write(file, in.readAllBytes());
		}
		ImportOperation operation = new ImportOperation(source.folders(), world.folders(),
				ImportOptions.plain(0, 0, 0, false), LIMITS);
		assertEquals(List.of(new RegionCoord(-1, -1)), operation.targetRegions());
		RegionChanges plan = operation.changesFor(new RegionCoord(-1, -1));
		assertEquals(List.of(), plan.problems());
		apply(world, plan);
		var before = readAllRaw(file);
		var after = readAllRaw(regionFile(world.folders().region(), -1, -1));
		int copied = 0;
		for (int i = 0; i < 1024; i++) {
			assertSameSlot(before[i], after[i], "slot " + i);
			if (before[i] instanceof ChunkReadResult.Raw raw) {
				assertEquals(CompressionType.LZ4, raw.compression());
				copied++;
			}
		}
		assertEquals(121, copied);
	}

	@Test
	void defragmentingAFragmentedCopyOfTheFixture() throws Exception {
		Path file = install("lz4/r.-1.-1.mca", -1, -1);
		var before = readAllRaw(file);
		DefragmentOperation operation = new DefragmentOperation(world.folders(), LIMITS);
		RegionChanges compact = operation.changesFor(new RegionCoord(-1, -1), ChunkSet.FULL);
		assertEquals(List.of(), compact.problems());
		// whatever the server left is rewritten at most once; afterwards nothing is left to do
		if (!compact.changes().isEmpty()) {
			apply(world, compact);
		}
		assertEquals(List.of(), operation.changesFor(new RegionCoord(-1, -1), ChunkSet.FULL).changes());

		WriteOpsSupport.fragment(file, 2);
		RegionChanges plan = operation.changesFor(new RegionCoord(-1, -1), ChunkSet.FULL);
		assertEquals(List.of(), plan.problems());
		assertEquals(1, plan.effects().size());
		apply(world, plan);
		var after = readAllRaw(file);
		for (int i = 0; i < 1024; i++) {
			assertSameSlot(before[i], after[i], "slot " + i);
		}
		assertTrue(Files.size(file) % RegionFormat.SECTOR_BYTES == 0);
	}

	@Test
	void everyFieldOnTheRealRegion() throws Exception {
		Path file = install("deflate/r.-1.0.mca", -1, 0);
		Changes changes = ChangeParser.parse("InhabitedTime = 5, Status = full, Biome = desert, "
				+ "ReplaceBlocks = \"air=glass\", DeleteEntities = true, DeleteSections = 5, FixStatus = true, "
				+ "FixHeightmaps = true, DeleteStructureReference = village, PreventRetrogen = true, ForceBlend = true, "
				+ "RemoveLightingInfo = true, LightPopulated = 0, FixStructureReferences = true, Timestamp = 99, "
				+ "Compression = lz4, DataVersion = 5023, LastUpdate = 1", NameRegistries.bundled());
		RegionChanges plan = new ChangeOperation(world.folders(), LIMITS, changes, true).changesFor(
				new RegionCoord(-1, 0), ChunkSet.FULL);
		assertEquals(List.of(), plan.problems());
		assertEquals(18, plan.chunksAffected());
		apply(world, plan);
		for (int i = 0; i < 1024; i++) {
			CompoundTag root = WriteOpsSupport.read(file, i);
			if (root == null) {
				continue;
			}
			var decoded = WriteOpsSupport.readDecoded(file, i);
			assertEquals(CompressionType.LZ4, decoded.compression());
			assertEquals(99, decoded.timestamp());
			assertEquals("minecraft:full", root.getString("Status"));
			assertEquals(1L, root.getLong("LastUpdate", 0));
			// ReplaceBlocks with air filled the sections: a block palette with air is gone
			assertNotEquals(0, root.getList("sections").size(), "sections stay");
		}
	}
}
