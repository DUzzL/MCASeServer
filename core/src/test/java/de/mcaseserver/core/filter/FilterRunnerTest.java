package de.mcaseserver.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.filter.FilterRunner.Action;
import de.mcaseserver.core.filter.FilterRunner.RegionResult;
import de.mcaseserver.core.filter.FilterRunner.RegionStatus;
import de.mcaseserver.core.filter.FilterRunner.Result;
import de.mcaseserver.core.filter.FilterTestChunks.Spec;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FilterRunnerTest {
	private static final RegionReadLimits LIMITS = RegionReadLimits.DEFAULT;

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

	private FilterRunner runner(String query) throws FilterParseException {
		return new FilterRunner(folders(), FilterParser.parse(query), FilterContext.EMPTY, LIMITS, Action.SELECT);
	}

	private static Path writeRegion(Path dir, int rx, int rz, Map<Integer, Slot> slots) throws IOException {
		Slot[] array = new Slot[RegionFormat.CHUNKS_PER_REGION];
		slots.forEach((index, slot) -> array[index] = slot);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		RegionFileWriter.write(array, out, (index, data) -> {
			throw new IOException("no external chunks expected");
		});
		Path file = dir.resolve(RegionFormat.regionFileName(rx, rz));
		Files.write(file, out.toByteArray());
		return file;
	}

	private static Slot slot(CompoundTag root, CompressionType compression, int timestamp) {
		return RegionFileWriter.encode(root, compression, timestamp, NbtLimits.DEFAULT);
	}

	private static ChunkSet set(int... indices) {
		ChunkSet set = new ChunkSet();
		for (int i : indices) {
			set.set(i);
		}
		return set;
	}

	/** Chunks 0..9 of region (0,0): even ones are full, odd ones are at "features". */
	private void writeMixedRegion() throws IOException {
		Map<Integer, Slot> slots = new TreeMap<>();
		Map<Integer, Slot> entitySlots = new TreeMap<>();
		for (int i = 0; i < 10; i++) {
			Spec spec = FilterTestChunks.spec(FilterTestChunks.DV_26_3, i, 0)
					.status(i % 2 == 0 ? "minecraft:full" : "minecraft:features")
					.blocks(i < 5 ? "minecraft:stone" : "minecraft:dirt");
			if (i % 3 == 0) {
				spec.entities("minecraft:zombie", "minecraft:pig");
				entitySlots.put(i, slot(spec.entitiesRoot(), CompressionType.GZIP, 5));
			}
			slots.put(i, slot(spec.region(), CompressionType.ZLIB, 1000 + i));
		}
		writeRegion(regionDir, 0, 0, slots);
		writeRegion(entitiesDir, 0, 0, entitySlots);
	}

	@Test
	void selectsMatchingChunksAndCounts() throws Exception {
		writeMixedRegion();
		Result result = runner("Status = full").run(null, null, FilterRunner.Listener.NONE);
		assertFalse(result.cancelled());
		assertEquals(1, result.regions().size());
		RegionResult region = result.regions().get(0);
		assertEquals(RegionStatus.SCANNED, region.status());
		assertEquals(set(0, 2, 4, 6, 8), region.matched());
		assertEquals(10, region.scanned());
		assertEquals(0, region.unreadable());
		assertEquals(0, region.unsupported());
		assertEquals(5, result.totals().chunksMatched());
		assertEquals(10, result.totals().chunksScanned());
		assertEquals(1, result.totals().regionsScanned());

		assertEquals(set(0, 1, 2, 3, 4), runner("Palette contains stone").run(null, null, FilterRunner.Listener.NONE)
				.regions().get(0).matched());
		assertEquals(set(1, 3), runner("Status != full AND Palette contains stone")
				.run(null, null, FilterRunner.Listener.NONE).regions().get(0).matched());
		assertEquals(set(0, 3, 6, 9), runner("Entities contains \"zombie,pig\"")
				.run(null, null, FilterRunner.Listener.NONE).regions().get(0).matched());
		assertEquals(set(0, 3, 6, 9), runner("#Entities = 2").run(null, null, FilterRunner.Listener.NONE).regions()
				.get(0).matched());
		assertEquals(set(3), runner("Entities intersects pig AND xPos = 3").run(null, null, FilterRunner.Listener.NONE)
				.regions().get(0).matched());
		assertEquals(set(5, 7), runner("Timestamp > 1004 AND Timestamp < 1008 AND Status != full")
				.run(null, null, FilterRunner.Listener.NONE).regions().get(0).matched());
	}

	@Test
	void compressionIsReadFromAllThreeFiles() throws Exception {
		writeMixedRegion();
		// chunks with an entities chunk (GZIP) differ from the region chunk (ZLIB): never "all the same"
		ChunkSet withEntities = set(0, 3, 6, 9);
		ChunkSet zlibOnly = new ChunkSet();
		for (int i = 0; i < 10; i++) {
			if (!withEntities.get(i)) {
				zlibOnly.set(i);
			}
		}
		assertEquals(zlibOnly, runner("Compression = ZLIB").run(null, null, FilterRunner.Listener.NONE).regions()
				.get(0).matched());
		assertEquals(withEntities, runner("Compression != ZLIB").run(null, null, FilterRunner.Listener.NONE).regions()
				.get(0).matched());
		assertEquals(new ChunkSet(), runner("Compression = GZIP").run(null, null, FilterRunner.Listener.NONE).regions()
				.get(0).matched());
	}

	@Test
	void headerOnlyFiltersSurviveUndecodableChunks() throws Exception {
		Map<Integer, Slot> slots = new TreeMap<>();
		slots.put(0, slot(FilterTestChunks.spec(FilterTestChunks.DV_26_3, 0, 0).region(), CompressionType.ZLIB, 10));
		// valid chunk header and sector, but the compressed stream is garbage
		slots.put(1, new Slot(CompressionType.ZLIB, new byte[] {1, 2, 3, 4, 5, 6, 7}, 20));
		slots.put(2, slot(FilterTestChunks.spec(FilterTestChunks.DV_26_3, 2, 0).region(), CompressionType.LZ4, 30));
		writeRegion(regionDir, 0, 0, slots);

		RegionResult header = runner("Timestamp >= 10 AND Compression != LZ4 AND xPos < 2")
				.run(null, null, FilterRunner.Listener.NONE).regions().get(0);
		assertEquals(set(0, 1), header.matched());
		assertEquals(0, header.unreadable());

		RegionResult decoded = runner("DataVersion > 0").run(null, null, FilterRunner.Listener.NONE).regions().get(0);
		assertEquals(set(0, 2), decoded.matched());
		assertEquals(1, decoded.unreadable());
		assertEquals(3, decoded.scanned());
		assertEquals(1, decoded.problems().size());
		assertTrue(decoded.problems().get(0).contains("chunk 1,0"), decoded.problems().toString());

		// a negated filter must not turn an unreadable chunk into a match
		RegionResult negated = runner("!(DataVersion > 0)").run(null, null, FilterRunner.Listener.NONE).regions()
				.get(0);
		assertEquals(new ChunkSet(), negated.matched());
		assertEquals(1, negated.unreadable());
	}

	@Test
	void unreadableAndMissingFilesAreReportedNotThrown() throws Exception {
		writeMixedRegion();
		// truncated header
		Files.write(regionDir.resolve("r.1.0.mca"), new byte[100]);
		// empty region: header only
		Files.write(regionDir.resolve("r.2.0.mca"), new byte[RegionFormat.HEADER_BYTES]);
		// random bytes: header entries point at garbage
		byte[] garbage = new byte[30_000];
		new Random(42).nextBytes(garbage);
		Files.write(regionDir.resolve("r.3.0.mca"), garbage);
		// names that are not region files, and a directory with a region name
		Files.write(regionDir.resolve("r.1.1.mca.bak"), new byte[20_000]);
		Files.write(regionDir.resolve("notes.txt"), new byte[20_000]);
		Files.createDirectory(regionDir.resolve("r.5.5.mca"));

		FilterRunner runner = runner("DataVersion > 0");
		assertEquals(List.of(new RegionCoord(0, 0), new RegionCoord(3, 0)), runner.listRegions());

		Result all = runner.run(null, null, FilterRunner.Listener.NONE);
		assertEquals(2, all.regions().size());
		assertEquals(RegionStatus.SCANNED, all.regions().get(0).status());
		assertEquals(10, all.regions().get(0).matchedCount());
		RegionResult garbageRegion = all.regions().get(1);
		assertEquals(0, garbageRegion.matchedCount());
		assertTrue(garbageRegion.status() == RegionStatus.SCANNED || garbageRegion.status() == RegionStatus.UNREADABLE);
		assertEquals(garbageRegion.scanned(), garbageRegion.unreadable());
		// slots with an invalid header entry never reach filters that do not read the NBT
		RegionResult coordinateOnly = runner("xPos >= -100000 AND Circle contains \"0;0;100000\"")
				.run(List.of(new RegionCoord(3, 0)), null, FilterRunner.Listener.NONE).regions().get(0);
		assertTrue(coordinateOnly.scanned() > 0, "garbage header should have allocated slots");
		assertEquals(0, coordinateOnly.matchedCount());
		assertEquals(coordinateOnly.scanned(), coordinateOnly.unreadable());
		assertFalse(coordinateOnly.problems().isEmpty());

		Result explicit = runner.run(List.of(new RegionCoord(1, 0), new RegionCoord(2, 0), new RegionCoord(7, 7),
				new RegionCoord(0, 0)), null, FilterRunner.Listener.NONE);
		assertEquals(RegionStatus.UNREADABLE, explicit.regions().get(0).status());
		assertFalse(explicit.regions().get(0).problems().isEmpty());
		assertEquals(RegionStatus.SCANNED, explicit.regions().get(1).status());
		assertEquals(0, explicit.regions().get(1).scanned());
		assertEquals(RegionStatus.MISSING, explicit.regions().get(2).status());
		assertEquals(10, explicit.regions().get(3).matchedCount());
		assertEquals(1, explicit.totals().regionsUnreadable());
		assertEquals(1, explicit.totals().regionsMissing());
		assertEquals(2, explicit.totals().regionsScanned());
	}

	@Test
	void unreadableEntitiesFileCountsChunksThatNeedIt() throws Exception {
		writeMixedRegion();
		Files.write(entitiesDir.resolve("r.0.0.mca"), new byte[100]);
		RegionResult needsEntities = runner("#Entities = 0").run(null, null, FilterRunner.Listener.NONE).regions()
				.get(0);
		assertEquals(0, needsEntities.matchedCount());
		assertEquals(10, needsEntities.unreadable());
		RegionResult regionOnly = runner("Status = full").run(null, null, FilterRunner.Listener.NONE).regions().get(0);
		assertEquals(5, regionOnly.matchedCount());
		assertEquals(0, regionOnly.unreadable());
	}

	@Test
	void unsupportedVersionsAreCountedAndNeverMatch() throws Exception {
		Map<Integer, Slot> slots = new TreeMap<>();
		slots.put(0, slot(FilterTestChunks.spec(FilterTestChunks.DV_1_12, 0, 0).region(), CompressionType.ZLIB, 1));
		slots.put(1, slot(FilterTestChunks.spec(FilterTestChunks.DV_1_13, 1, 0).region(), CompressionType.ZLIB, 1));
		slots.put(2, slot(FilterTestChunks.spec(FilterTestChunks.DV_1_21, 2, 0).region(), CompressionType.ZLIB, 1));
		slots.put(3, slot(FilterTestChunks.spec(FilterTestChunks.DV_26_3, 3, 0).blocks("minecraft:dirt").region(),
				CompressionType.ZLIB, 1));
		writeRegion(regionDir, 0, 0, slots);

		RegionResult positive = runner("Palette contains stone").run(null, null, FilterRunner.Listener.NONE).regions()
				.get(0);
		assertEquals(set(2), positive.matched());
		assertEquals(2, positive.unsupported());
		assertEquals(4, positive.scanned());
		RegionResult negated = runner("!(Palette contains stone)").run(null, null, FilterRunner.Listener.NONE)
				.regions().get(0);
		assertEquals(set(3), negated.matched());
		assertEquals(2, negated.unsupported());
		RegionResult supported = runner("InhabitedTime = 100 AND xPos < 2").run(null, null, FilterRunner.Listener.NONE)
				.regions().get(0);
		assertEquals(set(0, 1), supported.matched());
		assertEquals(0, supported.unsupported());
		assertEquals(2, runner("Palette contains stone OR Biome contains plains")
				.run(null, null, FilterRunner.Listener.NONE).totals().chunksUnsupported());
	}

	@Test
	void prefilterSkipsRegionsWithoutOpeningThem() throws Exception {
		writeMixedRegion();
		FilterRunner excluded = runner("xPos >= 32");
		// region (-5,5) has no file: a skipped region is not even looked up
		Result result = excluded.run(List.of(new RegionCoord(0, 0), new RegionCoord(-5, 5)), null,
				FilterRunner.Listener.NONE);
		assertEquals(RegionStatus.SKIPPED, result.regions().get(0).status());
		assertEquals(RegionStatus.SKIPPED, result.regions().get(1).status());
		assertEquals(0, result.totals().chunksScanned());
		assertEquals(2, result.totals().regionsSkipped());

		Result included = runner("xPos >= -1000").run(List.of(new RegionCoord(0, 0), new RegionCoord(-5, 5)), null,
				FilterRunner.Listener.NONE);
		assertEquals(RegionStatus.SCANNED, included.regions().get(0).status());
		assertEquals(RegionStatus.MISSING, included.regions().get(1).status());
	}

	@Test
	void scopeRestrictsTheScannedChunks() throws Exception {
		writeMixedRegion();
		Selection scope = new Selection();
		scope.addChunk(new ChunkCoord(2, 0));
		scope.addChunk(new ChunkCoord(3, 0));
		scope.addChunk(new ChunkCoord(99, 99));
		Result result = runner("Status = full").run(null, scope, FilterRunner.Listener.NONE);
		RegionResult region = result.regions().get(0);
		assertEquals(2, region.scanned());
		assertEquals(set(2), region.matched());
		// a region without selected chunks is skipped without opening it
		Result explicit = runner("Status = full").run(List.of(new RegionCoord(0, 0), new RegionCoord(9, 9)), scope,
				FilterRunner.Listener.NONE);
		assertEquals(RegionStatus.SKIPPED, explicit.regions().get(1).status());
	}

	@Test
	void referencedSelectionsAndSelectionOnlyFiltersAreChecked() throws Exception {
		GroupFilter needsSelection = FilterParser.parse("Selection = area");
		assertThrows(IllegalArgumentException.class,
				() -> new FilterRunner(folders(), needsSelection, FilterContext.EMPTY, LIMITS, Action.SELECT));
		Selection area = new Selection();
		area.addChunk(new ChunkCoord(1, 0));
		FilterContext context = new FilterContext("minecraft:overworld", Set.of(), Set.of(), Map.of("area", area));
		writeMixedRegion();
		FilterRunner runner = new FilterRunner(folders(), needsSelection, context, LIMITS, Action.DELETE);
		assertEquals(set(1), runner.run(null, null, FilterRunner.Listener.NONE).regions().get(0).matched());

		GroupFilter border = FilterParser.parse("Palette contains stone AND Border > 0");
		assertTrue(border.selectionOnly());
		assertThrows(IllegalArgumentException.class,
				() -> new FilterRunner(folders(), border, FilterContext.EMPTY, LIMITS, Action.DELETE));
		assertThrows(IllegalArgumentException.class,
				() -> new FilterRunner(folders(), border, FilterContext.EMPTY, LIMITS, Action.EXPORT));
		new FilterRunner(folders(), border, FilterContext.EMPTY, LIMITS, Action.SELECT);
	}

	@Test
	void cancellationStopsBetweenRegions() throws Exception {
		for (int rx = 0; rx < 5; rx++) {
			writeRegion(regionDir, rx, 0, Map.of(0, slot(FilterTestChunks.spec(FilterTestChunks.DV_26_3, rx * 32, 0)
					.region(), CompressionType.ZLIB, 1)));
		}
		List<Integer> done = new ArrayList<>();
		FilterRunner.Listener stopAfterTwo = new FilterRunner.Listener() {
			@Override
			public void regionDone(RegionResult result, int regionsDone, int regionsTotal) {
				done.add(regionsDone);
				assertEquals(5, regionsTotal);
			}

			@Override
			public boolean isCancelled() {
				return done.size() >= 2;
			}
		};
		Result result = runner("DataVersion > 0").run(null, null, stopAfterTwo);
		assertTrue(result.cancelled());
		assertEquals(2, result.regions().size());
		assertEquals(List.of(1, 2), done);
		assertEquals(2, result.totals().chunksMatched());
	}

	@Test
	void cancellationInsideARegionKeepsThePartialResult() throws Exception {
		writeMixedRegion();
		int[] polls = {0};
		RegionResult partial = runner("DataVersion > 0").scanRegion(new RegionCoord(0, 0), null,
				() -> ++polls[0] > 0);
		assertEquals(RegionStatus.CANCELLED, partial.status());
		assertEquals(0, partial.scanned());
	}

	// ---- border filter ----

	@Test
	void borderFilterMatchesBruteForceAcrossRegions() throws Exception {
		Set<ChunkCoord> present = new HashSet<>();
		for (int x = 28; x <= 33; x++) {
			for (int z = 8; z <= 12; z++) {
				if (!(x == 30 && z == 10)) {
					present.add(new ChunkCoord(x, z));
				}
			}
		}
		present.add(new ChunkCoord(0, 0));
		present.add(new ChunkCoord(-1, 0));
		Map<RegionCoord, Map<Integer, Slot>> byRegion = new TreeMap<>();
		for (ChunkCoord c : present) {
			// one chunk is not fully generated and counts as 9
			String status = c.x() == 33 && c.z() == 12 ? "minecraft:features" : "minecraft:full";
			CompoundTag root = FilterTestChunks.spec(FilterTestChunks.DV_26_3, c.x(), c.z()).status(status).region();
			byRegion.computeIfAbsent(c.region(), r -> new TreeMap<>()).put(c.index(), slot(root,
					CompressionType.ZLIB, 1));
		}
		for (var entry : byRegion.entrySet()) {
			writeRegion(regionDir, entry.getKey().x(), entry.getKey().z(), entry.getValue());
		}
		for (int expected = 0; expected <= 9; expected++) {
			Map<RegionCoord, ChunkSet> want = new TreeMap<>();
			for (ChunkCoord c : present) {
				int missing = 0;
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if ((dx != 0 || dz != 0) && !present.contains(new ChunkCoord(c.x() + dx, c.z() + dz))) {
							missing++;
						}
					}
				}
				boolean full = !(c.x() == 33 && c.z() == 12);
				if ((full ? missing : 9) == expected) {
					want.computeIfAbsent(c.region(), r -> new ChunkSet()).set(c.index());
				}
			}
			String query = expected == 9 ? "Border > 8" : "Border = " + expected;
			Result result = runner(query).run(null, null, FilterRunner.Listener.NONE);
			Map<RegionCoord, ChunkSet> got = new TreeMap<>();
			for (RegionResult r : result.regions()) {
				if (!r.matched().isEmpty()) {
					got.put(r.region(), r.matched());
				}
			}
			assertEquals(want, got, query);
		}
	}

	@Test
	void borderIgnoresUnreadableNeighbourRegions() throws Exception {
		CompoundTag root = FilterTestChunks.spec(FilterTestChunks.DV_26_3, 31, 5).region();
		writeRegion(regionDir, 0, 0, Map.of(RegionFormat.chunkIndex(31, 5), slot(root, CompressionType.ZLIB, 1)));
		Files.write(regionDir.resolve("r.1.0.mca"), new byte[50]);
		RegionResult result = runner("Border = 8").run(List.of(new RegionCoord(0, 0)), null,
				FilterRunner.Listener.NONE).regions().get(0);
		assertEquals(1, result.matchedCount());
	}

	// ---- real 26.3 region files ----

	private static Path fixtureDir(String name) throws URISyntaxException {
		return Path.of(Objects.requireNonNull(FilterRunnerTest.class.getResource("/fixtures/world26_3/" + name))
				.toURI());
	}

	private RegionFolders fixtureFolders(String name) throws URISyntaxException {
		return new RegionFolders(fixtureDir(name), entitiesDir, poiDir);
	}

	private Result scanFixture(String name, RegionCoord region, String query) throws Exception {
		FilterRunner runner = new FilterRunner(fixtureFolders(name), FilterParser.parse(query), FilterContext.EMPTY,
				LIMITS, Action.SELECT);
		assertEquals(List.of(region), runner.listRegions());
		return runner.run(null, null, FilterRunner.Listener.NONE);
	}

	@Test
	void realDeflateRegion() throws Exception {
		RegionCoord region = new RegionCoord(-1, 0);
		Result structureStarts = scanFixture("deflate", region, "Status = \"structure_starts\"");
		assertEquals(18, structureStarts.totals().chunksMatched());
		assertEquals(18, structureStarts.totals().chunksScanned());
		assertEquals(0, structureStarts.totals().chunksUnreadable());
		assertEquals(0, structureStarts.totals().chunksUnsupported());
		assertEquals(18, scanFixture("deflate", region, "Palette contains minecraft:air").totals().chunksMatched());
		assertEquals(0, scanFixture("deflate", region, "Palette contains minecraft:stone").totals().chunksMatched());
		assertEquals(18, scanFixture("deflate", region, "Compression = ZLIB").totals().chunksMatched());
		assertEquals(18, scanFixture("deflate", region, "DataVersion = 5023").totals().chunksMatched());
		assertEquals(18, scanFixture("deflate", region, "Biome contains plains AND yPos = -4").totals()
				.chunksMatched());
		assertEquals(18, scanFixture("deflate", region, "xPos < 0 AND zPos >= 0 AND Border > 8").totals()
				.chunksMatched());
		// the region prefilter excludes the whole region
		Result skipped = scanFixture("deflate", region, "xPos >= 0");
		assertEquals(RegionStatus.SKIPPED, skipped.regions().get(0).status());
	}

	@Test
	void realLz4Region() throws Exception {
		RegionCoord region = new RegionCoord(-1, -1);
		assertEquals(121, scanFixture("lz4", region, "DataVersion = 5023").totals().chunksMatched());
		assertEquals(121, scanFixture("lz4", region, "Compression = LZ4").totals().chunksMatched());
		assertEquals(112, scanFixture("lz4", region, "Status = \"structure_starts\"").totals().chunksMatched());
		assertEquals(5, scanFixture("lz4", region, "Status = biomes").totals().chunksMatched());
		assertEquals(3, scanFixture("lz4", region, "Status = terrain").totals().chunksMatched());
		assertEquals(4, scanFixture("lz4", region, "Palette contains minecraft:stone").totals().chunksMatched());
		assertEquals(3, scanFixture("lz4", region, "Palette contains \"minecraft:lava\"").totals().chunksMatched());
		assertEquals(7, scanFixture("lz4", region, "Biome contains \"frozen_river\"").totals().chunksMatched());
		assertEquals(121, scanFixture("lz4", region, "Palette intersects \"minecraft:air,minecraft:stone\"").totals()
				.chunksMatched());
		assertEquals(121, scanFixture("lz4", region, "Border > 8").totals().chunksMatched());
		Result all = scanFixture("lz4", region, "Palette contains minecraft:stone OR #TileEntities > 0");
		assertEquals(0, all.totals().chunksUnreadable());
		assertEquals(0, all.totals().chunksUnsupported());
	}
}
