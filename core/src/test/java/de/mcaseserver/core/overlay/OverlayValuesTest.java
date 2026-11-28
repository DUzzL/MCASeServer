package de.mcaseserver.core.overlay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.ChunkAccessor;
import de.mcaseserver.core.chunk.ChunkAccessors;
import de.mcaseserver.core.chunk.SimpleChunkData;
import de.mcaseserver.core.chunk.WritableChunks;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OverlayValuesTest {
	private static final RegionReadLimits LIMITS = RegionReadLimits.DEFAULT;
	private static final RegionCoord R00 = new RegionCoord(0, 0);

	@TempDir
	Path tmp;

	private Path regionDir;
	private Path entitiesDir;
	private Path poiDir;

	@BeforeEach
	void createFolders() throws IOException {
		regionDir = Files.createDirectories(tmp.resolve("region"));
		entitiesDir = Files.createDirectories(tmp.resolve("entities"));
		poiDir = Files.createDirectories(tmp.resolve("poi"));
	}

	private RegionFolders folders() {
		return new RegionFolders(regionDir, entitiesDir, poiDir);
	}

	private static Slot slot(CompoundTag root, int timestamp) {
		return RegionFileWriter.encode(root, CompressionType.ZLIB, timestamp, NbtLimits.DEFAULT);
	}

	private static void writeRegion(Path dir, int rx, int rz, Map<Integer, Slot> slots) throws IOException {
		Slot[] array = new Slot[RegionFormat.CHUNKS_PER_REGION];
		slots.forEach((index, slot) -> array[index] = slot);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		RegionFileWriter.write(array, out, (index, data) -> {
			throw new IOException("no external chunks expected");
		});
		Files.write(dir.resolve(RegionFormat.regionFileName(rx, rz)), out.toByteArray());
	}

	private static Overlay overlay(OverlayType type, String data) {
		return Overlay.parse(type, true, "0", "100", 0f, 1f, data, ZoneOffset.UTC);
	}

	private RegionValues compute(Overlay overlay) {
		return OverlayValues.compute(folders(), R00, overlay, LIMITS);
	}

	/** A region with chunks at indices 0 (chunk 0,0), 1 (1,0) and 33 (1,1). */
	private void writeSimpleRegion(int dataVersion) throws IOException {
		writeRegion(regionDir, 0, 0, Map.of(
				0, slot(WritableChunks.region(dataVersion, 0, 0), 1_000),
				1, slot(WritableChunks.region(dataVersion, 1, 0), 2_000),
				33, slot(WritableChunks.region(dataVersion, 1, 1), 3_000)));
	}

	// ---- one test per type on synthetic chunks ------------------------------------------------------------------------

	@Test
	void simpleValuesOfAllLayouts() throws IOException {
		for (int version : WritableChunks.LAYOUT_VERSIONS) {
			writeSimpleRegion(version);
			RegionValues inhabited = compute(overlay(OverlayType.INHABITED_TIME, null));
			assertEquals(RegionValues.Status.OK, inhabited.status());
			assertEquals(3, inhabited.valueCount(), "version " + version);
			assertTrue(inhabited.hasValue(0) && inhabited.hasValue(1) && inhabited.hasValue(33));
			assertFalse(inhabited.hasValue(2));
			assertEquals(1234, inhabited.value(0));
			assertEquals(0, inhabited.value(2), "no value stays 0");

			assertEquals(5678, compute(overlay(OverlayType.LAST_UPDATE, null)).value(1));
			assertEquals(version, compute(overlay(OverlayType.DATA_VERSION, null)).value(33));
			assertEquals(1, compute(overlay(OverlayType.TILE_ENTITY_AMOUNT, null)).value(0));
			RegionValues timestamps = compute(overlay(OverlayType.TIMESTAMP, null));
			assertEquals(1_000, timestamps.value(0));
			assertEquals(2_000, timestamps.value(1));
			assertEquals(3_000, timestamps.value(33));
			assertEquals(3, timestamps.valueCount());
		}
	}

	@Test
	void entitiesComeFromTheEntitiesFileFromTheEntitiesVersion() throws IOException {
		writeSimpleRegion(5023);
		// no entities file: 0 entities, but the chunk has a value
		RegionValues none = compute(overlay(OverlayType.ENTITY_AMOUNT, null));
		assertEquals(3, none.valueCount());
		assertEquals(0, none.value(0));
		writeRegion(entitiesDir, 0, 0, Map.of(1, slot(WritableChunks.entities(5023, 1, 0), 1)));
		RegionValues some = compute(overlay(OverlayType.ENTITY_AMOUNT, null));
		assertEquals(0, some.value(0));
		assertEquals(4, some.value(1));
		assertEquals(3, some.valueCount());
	}

	@Test
	void entitiesOfOldChunksAreInTheRegionChunk() throws IOException {
		CompoundTag old = new CompoundTag();
		CompoundTag level = new CompoundTag();
		ListTag entities = new ListTag();
		entities.add(new CompoundTag());
		entities.add(new CompoundTag());
		level.put("Entities", entities);
		ListTag tiles = new ListTag();
		tiles.add(new CompoundTag());
		level.put("TileEntities", tiles);
		level.putLong("InhabitedTime", 77L);
		old.put("Level", level);
		old.putInt("DataVersion", 1343);
		writeRegion(regionDir, 0, 0, Map.of(5, slot(old, 9)));
		assertEquals(2, compute(overlay(OverlayType.ENTITY_AMOUNT, null)).value(5));
		assertEquals(1, compute(overlay(OverlayType.TILE_ENTITY_AMOUNT, null)).value(5));
		assertEquals(77, compute(overlay(OverlayType.INHABITED_TIME, null)).value(5));
		assertEquals(1343, compute(overlay(OverlayType.DATA_VERSION, null)).value(5));
	}

	@Test
	void averageHeightFromTheWorldSurfaceHeightmap() throws IOException {
		for (int version : WritableChunks.LAYOUT_VERSIONS) {
			writeSimpleRegion(version);
			RegionValues values = compute(overlay(OverlayType.AVERAGE_HEIGHT, null));
			assertEquals(3, values.valueCount(), "version " + version);
			// 255 columns end at y = -33 (top of the stone section -3), one at y = 2 (the chest): (255 * -33 + 2) / 256
			assertEquals(-32, values.value(0), "version " + version);
		}
	}

	@Test
	void averageHeightOfFlatWorldsAndEmptyColumns() throws IOException {
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		CompoundTag heightmaps = root.getCompound("Heightmaps");
		// 9 bits, 7 per long: set the first column to 100 and all others to 0
		long[] data = new long[37];
		data[0] = 100;
		heightmaps.putLongArray("WORLD_SURFACE", data);
		writeRegion(regionDir, 0, 0, Map.of(0, slot(root, 1)));
		// only one column has a block: -64 + 100 - 1 = 35, divided by 256 -> 0 (columns without blocks add 0)
		assertEquals(0, compute(overlay(OverlayType.AVERAGE_HEIGHT, null)).value(0));
		data[0] = 100L | (100L << 9) | (100L << 18) | (100L << 27) | (100L << 36) | (100L << 45) | (100L << 54);
		for (int i = 1; i < 37; i++) {
			data[i] = data[0];
		}
		heightmaps.putLongArray("WORLD_SURFACE", data);
		writeRegion(regionDir, 0, 0, Map.of(0, slot(root, 1)));
		// 256 columns of 100: y = 35 everywhere
		assertEquals(35, compute(overlay(OverlayType.AVERAGE_HEIGHT, null)).value(0));
	}

	@Test
	void averageHeightNeedsAWorldSurfaceHeightmapAndANewEnoughVersion() throws IOException {
		CompoundTag noHeightmap = WritableChunks.region(5023, 0, 0);
		noHeightmap.getCompound("Heightmaps").remove("WORLD_SURFACE");
		CompoundTag proto = WritableChunks.region(5023, 4, 0);
		proto.putString("Status", "minecraft:features");
		CompoundTag badLength = WritableChunks.region(5023, 1, 0);
		badLength.getCompound("Heightmaps").putLongArray("WORLD_SURFACE", new long[5]);
		CompoundTag old = new CompoundTag();
		old.putInt("DataVersion", 1343);
		old.put("Level", new CompoundTag());
		writeRegion(regionDir, 0, 0, Map.of(0, slot(noHeightmap, 1), 1, slot(badLength, 1), 2, slot(old, 1),
				3, slot(WritableChunks.region(5023, 3, 0), 1), 4, slot(proto, 1)));
		RegionValues values = compute(overlay(OverlayType.AVERAGE_HEIGHT, null));
		assertEquals(1, values.valueCount());
		assertTrue(values.hasValue(3));
		assertEquals(4, values.unsupported());
		assertEquals(0, values.unreadable());
	}

	@Test
	void heightBitsPreferTheWidthOfTheSectionCount() {
		assertEquals(9, OverlayValues.heightBits(37, 24));
		assertEquals(9, OverlayValues.heightBits(37, 1));
		assertEquals(8, OverlayValues.heightBits(32, 16));
		assertEquals(11, OverlayValues.heightBits(52, 100));
		assertEquals(12, OverlayValues.heightBits(52, 200));
		assertEquals(-1, OverlayValues.heightBits(5, 24));
		assertEquals(-1, OverlayValues.heightBits(0, 24));
	}

	@Test
	void blockAmountCountsListedBlocksIncludingUniformSections() throws IOException {
		for (int version : WritableChunks.LAYOUT_VERSIONS) {
			writeSimpleRegion(version);
			// section -4: i % 3 == 0 -> stone (1366), 1 -> deepslate (1365), 2 -> oak_log (1365); section -3: 4096 stone
			assertEquals(1366 + 4096, compute(overlay(OverlayType.BLOCK_AMOUNT, "stone")).value(0), "version " + version);
			assertEquals(1365 + 1365, compute(overlay(OverlayType.BLOCK_AMOUNT, "minecraft:deepslate, oak_log"))
					.value(1));
			assertEquals(1, compute(overlay(OverlayType.BLOCK_AMOUNT, "chest")).value(33));
			assertEquals(0, compute(overlay(OverlayType.BLOCK_AMOUNT, "'mod:unknown'")).value(0));
			// air: 22 air sections minus the one with the chest
			assertEquals(21 * 4096 + 4095, compute(overlay(OverlayType.BLOCK_AMOUNT, "air")).value(0));
		}
	}

	@Test
	void blockAmountIsUnsupportedBeforeThePaletteFormat() throws IOException {
		CompoundTag old = new CompoundTag();
		old.putInt("DataVersion", 1343);
		old.put("Level", new CompoundTag());
		writeRegion(regionDir, 0, 0, Map.of(0, slot(old, 1), 1, slot(WritableChunks.region(5023, 1, 0), 1)));
		RegionValues values = compute(overlay(OverlayType.BLOCK_AMOUNT, "stone"));
		assertEquals(1, values.valueCount());
		assertEquals(1, values.unsupported());
	}

	@Test
	void pathOverlays() throws IOException {
		writeSimpleRegion(5023);
		assertEquals(5023, compute(overlay(OverlayType.PATH, "region/DataVersion")).value(0));
		assertEquals(24, compute(overlay(OverlayType.PATH, "region/sections.size")).value(0));
		assertEquals(-4, compute(overlay(OverlayType.PATH, "region/sections/[0]/Y")).value(0));
		assertEquals(1, compute(overlay(OverlayType.PATH, "region/block_entities.size")).value(1));
		assertEquals(37, compute(overlay(OverlayType.PATH, "region/Heightmaps/WORLD_SURFACE.size")).value(0));
		// a path that does not exist gives 0 for a chunk that exists
		RegionValues missing = compute(overlay(OverlayType.PATH, "region/nothing/here"));
		assertEquals(3, missing.valueCount());
		assertEquals(0, missing.value(0));
	}

	@Test
	void pathOverlaysCanReadTheEntitiesAndPoiParts() throws IOException {
		writeSimpleRegion(5023);
		writeRegion(entitiesDir, 0, 0, Map.of(1, slot(WritableChunks.entities(5023, 1, 0), 1)));
		writeRegion(poiDir, 0, 0, Map.of(0, slot(WritableChunks.poi(5023, 0, 0), 1)));
		RegionValues entities = compute(overlay(OverlayType.PATH, "entities/Entities.size"));
		assertEquals(4, entities.value(1));
		// chunks without an entities chunk have no value
		assertEquals(1, entities.valueCount());
		RegionValues poi = compute(overlay(OverlayType.PATH, "poi/DataVersion"));
		assertEquals(5023, poi.value(0));
		assertEquals(1, poi.valueCount());
	}

	// ---- failures never throw -------------------------------------------------------------------------------------------

	@Test
	void missingRegionAndFile() throws IOException {
		RegionValues missing = compute(overlay(OverlayType.INHABITED_TIME, null));
		assertEquals(RegionValues.Status.MISSING, missing.status());
		assertEquals(0, missing.valueCount());
		Files.write(regionDir.resolve("r.0.0.mca"), new byte[0]);
		assertEquals(RegionValues.Status.MISSING, compute(overlay(OverlayType.INHABITED_TIME, null)).status());
		Files.write(regionDir.resolve("r.0.0.mca"), new byte[100]);
		RegionValues truncated = compute(overlay(OverlayType.INHABITED_TIME, null));
		assertEquals(RegionValues.Status.UNREADABLE, truncated.status());
		assertEquals(0, truncated.valueCount());
		assertFalse(truncated.problems().isEmpty());
	}

	@Test
	void corruptChunksHaveNoValueAndAreCounted() throws IOException {
		CompoundTag badPalette = WritableChunks.region(5023, 2, 0);
		// a section whose data array has the wrong length: only #Blocks needs to decode it
		CompoundTag states = badPalette.getList("sections").getCompound(0).getCompound("block_states");
		states.putLongArray("data", new long[3]);
		Slot garbage = new Slot(CompressionType.ZLIB, new byte[] {1, 2, 3, 4, 5}, 5);
		writeRegion(regionDir, 0, 0, Map.of(0, slot(WritableChunks.region(5023, 0, 0), 1), 1, garbage,
				2, slot(badPalette, 1)));
		RegionValues time = compute(overlay(OverlayType.INHABITED_TIME, null));
		assertTrue(time.hasValue(0));
		assertFalse(time.hasValue(1));
		assertTrue(time.hasValue(2));
		assertEquals(1, time.unreadable());
		assertEquals(1, time.problems().size());
		assertTrue(time.problems().getFirst().startsWith("chunk 1,0"), time.problems().getFirst());

		RegionValues blocks = compute(overlay(OverlayType.BLOCK_AMOUNT, "stone"));
		assertTrue(blocks.hasValue(0));
		assertFalse(blocks.hasValue(1));
		assertFalse(blocks.hasValue(2));
		assertEquals(2, blocks.unreadable());
		// the timestamp does not need the chunk
		RegionValues timestamps = compute(overlay(OverlayType.TIMESTAMP, null));
		assertEquals(3, timestamps.valueCount());
	}

	@Test
	void unreadableEntitiesFileOnlyAffectsOverlaysThatNeedIt() throws IOException {
		writeSimpleRegion(5023);
		Files.write(entitiesDir.resolve("r.0.0.mca"), new byte[10]);
		RegionValues entities = compute(overlay(OverlayType.ENTITY_AMOUNT, null));
		assertEquals(0, entities.valueCount());
		assertEquals(3, entities.unreadable());
		assertEquals(3, compute(overlay(OverlayType.INHABITED_TIME, null)).valueCount());
	}

	@Test
	void cancelStopsTheScan() throws IOException {
		writeSimpleRegion(5023);
		RegionValues values = OverlayValues.compute(folders(), R00, overlay(OverlayType.INHABITED_TIME, null), LIMITS,
				() -> true);
		assertEquals(RegionValues.Status.CANCELLED, values.status());
		assertEquals(0, values.valueCount());
		AtomicInteger polls = new AtomicInteger();
		RegionValues later = OverlayValues.compute(folders(), R00, overlay(OverlayType.INHABITED_TIME, null), LIMITS,
				() -> polls.incrementAndGet() > 1);
		assertEquals(RegionValues.Status.OK, later.status());
		assertEquals(3, later.valueCount());
	}

	@Test
	void rejectsRegionsOutsideTheWorld() {
		assertThrows(IllegalArgumentException.class, () -> OverlayValues.compute(folders(),
				new RegionCoord(Integer.MAX_VALUE, 0), overlay(OverlayType.INHABITED_TIME, null), LIMITS));
	}

	@Test
	void resultIsDefensivelyCopied() throws IOException {
		writeSimpleRegion(5023);
		RegionValues values = compute(overlay(OverlayType.INHABITED_TIME, null));
		long[] copy = values.values();
		copy[0] = -1;
		assertEquals(1234, values.value(0));
		assertThrows(IllegalArgumentException.class,
				() -> new RegionValues(RegionValues.Status.OK, new long[5], values.has(), 0, 0, List.of()));
	}

	// ---- the real 26.3 regions ----------------------------------------------------------------------------------------------

	private static Path fixtureDir(String name) throws URISyntaxException {
		return Path.of(Objects.requireNonNull(OverlayValuesTest.class.getResource("/fixtures/world26_3/" + name))
				.toURI());
	}

	private RegionFolders fixture(String name) throws URISyntaxException {
		return new RegionFolders(fixtureDir(name), entitiesDir, poiDir);
	}

	/** Independent reading path: the region reader and the chunk accessor, chunk by chunk. */
	@Test
	void fixtureValuesMatchADirectReadOfEveryChunk() throws Exception {
		for (Object[] region : new Object[][] {{"deflate", new RegionCoord(-1, 0), "r.-1.0.mca"},
			{"lz4", new RegionCoord(-1, -1), "r.-1.-1.mca"}}) {
			RegionFolders folders = fixture((String) region[0]);
			RegionCoord coord = (RegionCoord) region[1];
			RegionValues inhabited = OverlayValues.compute(folders, coord, overlay(OverlayType.INHABITED_TIME, null), LIMITS);
			RegionValues timestamps = OverlayValues.compute(folders, coord, overlay(OverlayType.TIMESTAMP, null), LIMITS);
			RegionValues dataVersions = OverlayValues.compute(folders, coord, overlay(OverlayType.DATA_VERSION, null),
					LIMITS);
			RegionValues tiles = OverlayValues.compute(folders, coord, overlay(OverlayType.TILE_ENTITY_AMOUNT, null),
					LIMITS);
			RegionValues sectionCount = OverlayValues.compute(folders, coord,
					overlay(OverlayType.PATH, "region/sections.size"), LIMITS);
			assertEquals(RegionValues.Status.OK, inhabited.status());
			int readable = 0;
			try (RegionFileReader reader = RegionFileReader.open(folders.region().resolve((String) region[2]), LIMITS)) {
				for (int i = 0; i < 1024; i++) {
					ChunkReadResult result = reader.read(i);
					if (!(result instanceof ChunkReadResult.Decoded decoded)) {
						assertFalse(inhabited.hasValue(i), "chunk " + i);
						continue;
					}
					readable++;
					ChunkCoord chunk = coord.chunk(i);
					SimpleChunkData data = SimpleChunkData.at(chunk).timestamp(reader.header().timestamp(i))
							.region(decoded.root()).build();
					ChunkAccessor accessor = ChunkAccessors.forChunk(data);
					assertTrue(inhabited.hasValue(i), "chunk " + i);
					assertEquals(accessor.inhabitedTime(data), inhabited.value(i), "chunk " + i);
					assertEquals(reader.header().timestamp(i), timestamps.value(i));
					assertEquals(5023, dataVersions.value(i));
					assertEquals(accessor.blockEntityCount(data), tiles.value(i));
					assertEquals(decoded.root().getList("sections").size(), sectionCount.value(i));
				}
			}
			assertTrue(readable > 0);
			assertEquals(readable, inhabited.valueCount());
			assertEquals(readable, timestamps.valueCount());
			assertEquals(0, inhabited.unreadable());
		}
	}

	private static boolean isAir(String id) {
		return id.equals("minecraft:air") || id.equals("minecraft:cave_air") || id.equals("minecraft:void_air");
	}

	private static String blockId(Tag entry) {
		if (entry instanceof Tag.StringTag s) {
			return s.value();
		}
		CompoundTag c = (CompoundTag) entry;
		String id = c.getString("Name");
		if (id == null) {
			id = c.getString("");
		}
		return id != null ? id : c.getString("id");
	}

	/** Average height by scanning all blocks (including sections with a single palette entry), like the original. */
	private static long scanAverageHeight(CompoundTag root) {
		long sum = 0;
		ListTag sections = root.getList("sections");
		int lowest = root.getInt("yPos", 0);
		for (int x = 0; x < 16; x++) {
			column:
			for (int z = 0; z < 16; z++) {
				for (int s = sections.size() - 1; s >= 0; s--) {
					CompoundTag section = sections.getCompound(s);
					CompoundTag states = section.getCompound("block_states");
					if (states == null) {
						continue;
					}
					ListTag palette = states.getList("palette");
					long[] data = states.getLongArray("data");
					for (int y = 15; y >= 0; y--) {
						int index = y * 256 + z * 16 + x;
						int paletteIndex = 0;
						if (palette.size() > 1) {
							int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
							int perLong = 64 / bits;
							paletteIndex = (int) ((data[index / perLong] >>> ((index % perLong) * bits))
									& ((1L << bits) - 1));
						}
						String id = blockId(palette.get(paletteIndex));
						if (!isAir(id)) {
							sum += 16L * section.getInt("Y", lowest) + y;
							continue column;
						}
					}
				}
			}
		}
		return sum / 256;
	}

	/** Number of blocks with one of the ids, by decoding every section the plain way (single-entry palettes too). */
	private static long scanBlockCount(CompoundTag root, Set<String> ids) {
		ListTag sections = root.getList("sections");
		long count = 0;
		if (sections == null) {
			return 0;
		}
		for (Tag tag : sections.elements()) {
			CompoundTag states = ((CompoundTag) tag).getCompound("block_states");
			if (states == null || states.getList("palette") == null) {
				continue;
			}
			ListTag palette = states.getList("palette");
			long[] data = states.getLongArray("data");
			for (int k = 0; k < 4096; k++) {
				int paletteIndex = 0;
				if (palette.size() > 1) {
					int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
					int perLong = 64 / bits;
					paletteIndex = (int) ((data[k / perLong] >>> ((k % perLong) * bits)) & ((1L << bits) - 1));
				}
				if (ids.contains(blockId(palette.get(paletteIndex)))) {
					count++;
				}
			}
		}
		return count;
	}

	@Test
	void fixtureBlockCountsMatchAPlainScan() throws Exception {
		RegionFolders folders = fixture("lz4");
		RegionCoord coord = new RegionCoord(-1, -1);
		Set<String> ids = Set.of("minecraft:stone", "minecraft:water", "minecraft:bedrock");
		RegionValues counts = OverlayValues.compute(folders, coord,
				overlay(OverlayType.BLOCK_AMOUNT, "stone, water, bedrock"), LIMITS);
		RegionValues heights = OverlayValues.compute(folders, coord, overlay(OverlayType.AVERAGE_HEIGHT, null), LIMITS);
		long total = 0;
		int decodedChunks = 0;
		try (RegionFileReader reader = RegionFileReader.open(folders.region().resolve("r.-1.-1.mca"), LIMITS)) {
			for (int i = 0; i < 1024; i++) {
				if (!(reader.read(i) instanceof ChunkReadResult.Decoded decoded)) {
					continue;
				}
				decodedChunks++;
				CompoundTag root = decoded.root();
				assertTrue(counts.hasValue(i), "chunk " + i);
				assertEquals(scanBlockCount(root, ids), counts.value(i), "chunk " + i);
				total += counts.value(i);
				// heightmaps of chunks that are still being generated are placeholders: no value
				if (!"minecraft:full".equals(root.getString("Status"))) {
					assertFalse(heights.hasValue(i), "chunk " + i + " is not full");
				} else {
					assertEquals(scanAverageHeight(root), heights.value(i), "chunk " + i);
				}
			}
		}
		assertTrue(decodedChunks > 0);
		assertTrue(total > 0, "the spawn chunks contain stone or water");
		assertEquals(decodedChunks, counts.valueCount());
		assertEquals(0, heights.unreadable());
		assertEquals(decodedChunks, heights.valueCount() + heights.unsupported());
	}

	@Test
	void averageHeightEqualsABlockScanOfFullChunks() throws IOException {
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		writeRegion(regionDir, 0, 0, Map.of(0, slot(root, 1)));
		RegionValues values = compute(overlay(OverlayType.AVERAGE_HEIGHT, null));
		assertEquals(scanAverageHeight(root), values.value(0));
		assertEquals(-32, values.value(0));
	}

	@Test
	void fixtureOfPartiallyGeneratedRegionHasChunksWithoutValues() throws Exception {
		RegionFolders folders = fixture("deflate");
		RegionCoord coord = new RegionCoord(-1, 0);
		RegionValues heights = OverlayValues.compute(folders, coord, overlay(OverlayType.AVERAGE_HEIGHT, null), LIMITS);
		RegionValues inhabited = OverlayValues.compute(folders, coord, overlay(OverlayType.INHABITED_TIME, null), LIMITS);
		assertEquals(0, heights.unreadable());
		assertEquals(inhabited.valueCount(), heights.valueCount() + heights.unsupported());
		assertEquals(0, heights.valueCount(), "no chunk of the region is fully generated");
		assertTrue(inhabited.valueCount() > 0);
	}
}
