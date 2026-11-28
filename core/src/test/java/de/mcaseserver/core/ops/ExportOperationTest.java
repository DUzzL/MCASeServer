package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.EXTERNAL_SIZE;
import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.OpsTestSupport.assertSameSlot;
import static de.mcaseserver.core.ops.OpsTestSupport.emptySlots;
import static de.mcaseserver.core.ops.OpsTestSupport.mccName;
import static de.mcaseserver.core.ops.OpsTestSupport.raw;
import static de.mcaseserver.core.ops.OpsTestSupport.readAllRaw;
import static de.mcaseserver.core.ops.OpsTestSupport.set;
import static de.mcaseserver.core.ops.OpsTestSupport.writeRegion;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Export of selected chunks into a ZIP archive: slot fidelity, external files, problems and statistics. */
class ExportOperationTest {
	private static final RegionCoord R = new RegionCoord(2, -3);

	/** Result of one export run: archive entries by name plus the statistics. */
	private record Exported(Map<String, byte[]> entries, ExportOperation.Stats stats) {
	}

	private static Slot[] slotsAt(int rx, int rz, int... indices) {
		Slot[] slots = emptySlots();
		CompressionType[] types = {CompressionType.ZLIB, CompressionType.GZIP, CompressionType.NONE, CompressionType.LZ4};
		for (int n = 0; n < indices.length; n++) {
			int i = indices[n];
			slots[i] = raw(types[n % types.length], rx * 100_000L + rz * 1000L + i, 40 + 811 * n % 7000,
					1_700_000_000 + 17 * i);
		}
		return slots;
	}

	private static Exported export(World w, RegionCoord region, ChunkSet chunks) throws IOException {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		ExportOperation.Stats stats = new ExportOperation.Stats();
		ExportOperation operation = new ExportOperation(w.folders(), LIMITS);
		try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
			operation.exportRegion(region, chunks, zip, stats);
		}
		return new Exported(readZip(buffer.toByteArray()), stats);
	}

	private static Map<String, byte[]> readZip(byte[] archive) throws IOException {
		Map<String, byte[]> entries = new TreeMap<>();
		try (ZipInputStream in = new ZipInputStream(new java.io.ByteArrayInputStream(archive))) {
			ZipEntry entry;
			while ((entry = in.getNextEntry()) != null) {
				assertTrue(entries.put(entry.getName(), in.readAllBytes()) == null, "duplicate entry " + entry.getName());
			}
		}
		return entries;
	}

	/** Writes an exported entry to a temp file with the given region name and reads all slots back. */
	private static ChunkReadResult[] readBack(Path dir, Map<String, byte[]> entries, String entry, RegionCoord region)
			throws IOException {
		Path scratch = Files.createDirectories(dir);
		Path file = scratch.resolve("extracted.mca");
		Files.write(file, entries.get(entry));
		for (Map.Entry<String, byte[]> e : entries.entrySet()) {
			String name = e.getKey();
			if (name.endsWith(".mcc") && name.startsWith(entry.substring(0, entry.indexOf('/') + 1))) {
				Files.write(scratch.resolve(name.substring(name.indexOf('/') + 1)), e.getValue());
			}
		}
		try (RegionFileReader reader = RegionFileReader.openAs(file, region.x(), region.z(), LIMITS)) {
			assertTrue(reader.headerProblems().isEmpty(), reader.headerProblems().toString());
			ChunkReadResult[] all = new ChunkReadResult[RegionFormat.CHUNKS_PER_REGION];
			for (int i = 0; i < all.length; i++) {
				all[i] = reader.readRaw(i);
			}
			return all;
		}
	}

	private static String regionName(RegionCoord region) {
		return RegionFormat.regionFileName(region.x(), region.z());
	}

	// ---- selection fidelity -----------------------------------------------------------------------------------

	@Test
	void partialSelectionExportsOnlySelectedChunksByteIdentical(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		int[] present = {0, 5, 31, 32, 500, 1023};
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), present));
		ChunkReadResult[] before = readAllRaw(source);

		// 7 is selected but not allocated; 31 and 32 are allocated but not selected.
		Exported result = export(w, R, set(0, 5, 500, 1023, 7));

		assertEquals(List.of("region/" + regionName(R)), new ArrayList<>(result.entries().keySet()));
		ChunkReadResult[] after = readBack(tmp.resolve("out"), result.entries(), "region/" + regionName(R), R);
		for (int i = 0; i < after.length; i++) {
			if (i == 0 || i == 5 || i == 500 || i == 1023) {
				assertSameSlot(before[i], after[i], "selected slot " + i);
			} else {
				assertInstanceOf(ChunkReadResult.Absent.class, after[i], "unselected/unallocated slot " + i);
			}
		}
		assertEquals(4, result.stats().chunks());
		assertEquals(1, result.stats().files());
		assertEquals(result.entries().get("region/" + regionName(R)).length, result.stats().bytes());
		assertEquals(0, result.stats().problemCount());
		assertTrue(result.stats().problems().isEmpty());
	}

	@Test
	void sourceFilesAreNotModified(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), 1, 2, 3));
		byte[] before = Files.readAllBytes(source);
		export(w, R, set(1, 2));
		assertArrayEquals(before, Files.readAllBytes(source));
	}

	@Test
	void everyCompressionTypeAndTimestampSurvives(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Slot[] slots = emptySlots();
		CompressionType[] types = {CompressionType.GZIP, CompressionType.ZLIB, CompressionType.NONE, CompressionType.LZ4};
		for (int i = 0; i < types.length; i++) {
			slots[10 + i] = raw(types[i], 900 + i, 300 + i * 1000, 1_650_000_000 + i * 123_457);
		}
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slots);
		ChunkReadResult[] before = readAllRaw(source);

		Exported result = export(w, R, set(10, 11, 12, 13));
		ChunkReadResult[] after = readBack(tmp.resolve("out"), result.entries(), "region/" + regionName(R), R);
		for (int i = 10; i < 14; i++) {
			assertSameSlot(before[i], after[i], "slot " + i);
			assertEquals(types[i - 10], ((ChunkReadResult.Raw) after[i]).compression());
		}
		assertEquals(4, result.stats().chunks());
	}

	@Test
	void fullSelectionReproducesAllChunks(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), 0, 1, 2, 3, 700, 1023));
		ChunkReadResult[] before = readAllRaw(source);
		Exported result = export(w, R, ChunkSet.FULL);
		ChunkReadResult[] after = readBack(tmp.resolve("out"), result.entries(), "region/" + regionName(R), R);
		for (int i = 0; i < after.length; i++) {
			assertSameSlot(before[i], after[i], "slot " + i);
		}
		assertEquals(6, result.stats().chunks());
	}

	// ---- folders ------------------------------------------------------------------------------------------------

	@Test
	void entitiesAndPoiAreExportedAndOnlyRegionChunksAreCounted(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Path region = writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), 1, 2, 3));
		Path entities = writeRegion(w.folders().entities(), R.x(), R.z(), slotsAt(R.x(), R.z(), 1, 2, 3, 4, 5));
		Path poi = writeRegion(w.folders().poi(), R.x(), R.z(), slotsAt(R.x(), R.z(), 2, 9));
		ChunkReadResult[] regionBefore = readAllRaw(region);
		ChunkReadResult[] entitiesBefore = readAllRaw(entities);
		ChunkReadResult[] poiBefore = readAllRaw(poi);

		Exported result = export(w, R, set(1, 2, 4, 9));

		String name = regionName(R);
		assertEquals(List.of("entities/" + name, "poi/" + name, "region/" + name),
				new ArrayList<>(result.entries().keySet()));
		ChunkReadResult[] r = readBack(tmp.resolve("out-r"), result.entries(), "region/" + name, R);
		ChunkReadResult[] e = readBack(tmp.resolve("out-e"), result.entries(), "entities/" + name, R);
		ChunkReadResult[] p = readBack(tmp.resolve("out-p"), result.entries(), "poi/" + name, R);
		for (int i = 0; i < r.length; i++) {
			boolean inRegion = i == 1 || i == 2;
			boolean inEntities = i == 1 || i == 2 || i == 4;
			boolean inPoi = i == 2 || i == 9;
			if (inRegion) {
				assertSameSlot(regionBefore[i], r[i], "region slot " + i);
			} else {
				assertInstanceOf(ChunkReadResult.Absent.class, r[i], "region slot " + i);
			}
			if (inEntities) {
				assertSameSlot(entitiesBefore[i], e[i], "entities slot " + i);
			} else {
				assertInstanceOf(ChunkReadResult.Absent.class, e[i], "entities slot " + i);
			}
			if (inPoi) {
				assertSameSlot(poiBefore[i], p[i], "poi slot " + i);
			} else {
				assertInstanceOf(ChunkReadResult.Absent.class, p[i], "poi slot " + i);
			}
		}
		assertEquals(2, result.stats().chunks(), "only the region folder is counted");
		assertEquals(3, result.stats().files());
		long total = 0;
		for (byte[] entry : result.entries().values()) {
			total += entry.length;
		}
		assertEquals(total, result.stats().bytes());
	}

	@Test
	void entitiesOnlyRegionIsExportedWithZeroChunkCount(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		writeRegion(w.folders().entities(), R.x(), R.z(), slotsAt(R.x(), R.z(), 3, 4));
		Exported result = export(w, R, set(3));
		assertEquals(List.of("entities/" + regionName(R)), new ArrayList<>(result.entries().keySet()));
		assertEquals(0, result.stats().chunks());
		assertEquals(1, result.stats().files());
	}

	@Test
	void missingFoldersAndMissingRegionProduceNothing(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Exported result = export(w, R, ChunkSet.FULL);
		assertTrue(result.entries().isEmpty());
		assertEquals(0, result.stats().chunks());
		assertEquals(0, result.stats().files());
		assertEquals(0, result.stats().bytes());
		assertEquals(0, result.stats().problemCount());
	}

	@Test
	void otherRegionsAreNotTouched(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), 1));
		writeRegion(w.folders().region(), R.x() + 1, R.z(), slotsAt(R.x() + 1, R.z(), 1));
		Exported result = export(w, R, set(1));
		assertEquals(List.of("region/" + regionName(R)), new ArrayList<>(result.entries().keySet()));
	}

	// ---- no entry cases ----------------------------------------------------------------------------------------

	@Test
	void fileWithoutSelectedAllocatedChunkProducesNoEntry(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), 1, 2, 3));
		writeRegion(w.folders().entities(), R.x(), R.z(), slotsAt(R.x(), R.z(), 8));

		Exported none = export(w, R, new ChunkSet());
		assertTrue(none.entries().isEmpty());
		assertEquals(0, none.stats().files());

		Exported unallocated = export(w, R, set(4, 5, 6));
		assertTrue(unallocated.entries().isEmpty(), unallocated.entries().keySet().toString());
		assertEquals(0, unallocated.stats().chunks());
		assertEquals(0, unallocated.stats().bytes());
		assertEquals(0, unallocated.stats().problemCount());
	}

	@Test
	void emptyRegionFileProducesNoEntry(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		writeRegion(w.folders().region(), R.x(), R.z(), emptySlots());
		Exported result = export(w, R, ChunkSet.FULL);
		assertTrue(result.entries().isEmpty());
	}

	// ---- external chunks ---------------------------------------------------------------------------------------

	@Test
	void oversizedChunkIsExportedAsMccEntryAndReadsBack(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Slot[] slots = slotsAt(R.x(), R.z(), 3, 40);
		slots[40] = raw(CompressionType.ZLIB, 4242, EXTERNAL_SIZE, 1_700_123_456);
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slots);
		ChunkReadResult[] before = readAllRaw(source);
		assertTrue(((ChunkReadResult.Raw) before[40]).external());

		Exported result = export(w, R, set(40, 3));

		String mcc = "region/" + mccName(R.x(), R.z(), 40);
		assertEquals("region/c.72.-95.mcc", mcc);
		assertEquals(java.util.Set.of("region/" + regionName(R), mcc), result.entries().keySet());
		assertEquals(((ChunkReadResult.Raw) before[40]).data().length, result.entries().get(mcc).length);
		ChunkReadResult[] after = readBack(tmp.resolve("out"), result.entries(), "region/" + regionName(R), R);
		assertSameSlot(before[40], after[40], "oversized slot");
		assertSameSlot(before[3], after[3], "regular slot");
		assertTrue(((ChunkReadResult.Raw) after[40]).external());
		assertEquals(2, result.stats().chunks());
		assertEquals(2, result.stats().files());
		assertEquals(result.entries().get(mcc).length + result.entries().get("region/" + regionName(R)).length,
				result.stats().bytes());
	}

	@Test
	void unselectedOversizedChunkProducesNoMccEntry(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Slot[] slots = slotsAt(R.x(), R.z(), 3);
		slots[40] = raw(CompressionType.ZLIB, 4242, EXTERNAL_SIZE, 1_700_123_456);
		writeRegion(w.folders().region(), R.x(), R.z(), slots);

		Exported result = export(w, R, set(3));

		assertEquals(List.of("region/" + regionName(R)), new ArrayList<>(result.entries().keySet()));
		assertEquals(1, result.stats().files());
	}

	@Test
	void missingExternalFileIsReportedAndTheChunkLeftOut(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Slot[] slots = slotsAt(R.x(), R.z(), 3);
		slots[40] = raw(CompressionType.ZLIB, 4242, EXTERNAL_SIZE, 1_700_123_456);
		writeRegion(w.folders().region(), R.x(), R.z(), slots);
		Files.delete(w.folders().region().resolve(mccName(R.x(), R.z(), 40)));

		Exported result = export(w, R, set(3, 40));

		assertEquals(List.of("region/" + regionName(R)), new ArrayList<>(result.entries().keySet()));
		assertEquals(1, result.stats().chunks());
		assertEquals(1, result.stats().problemCount());
		assertTrue(result.stats().problems().get(0).contains("EXTERNAL_UNAVAILABLE"), result.stats().problems().toString());
		ChunkReadResult[] after = readBack(tmp.resolve("out"), result.entries(), "region/" + regionName(R), R);
		assertInstanceOf(ChunkReadResult.Absent.class, after[40]);
		assertInstanceOf(ChunkReadResult.Raw.class, after[3]);
	}

	// ---- problems ------------------------------------------------------------------------------------------------

	private static void patchLocation(Path file, int index, int sector, int count) throws IOException {
		byte[] b = Files.readAllBytes(file);
		int v = (sector << 8) | count;
		b[index * 4] = (byte) (v >>> 24);
		b[index * 4 + 1] = (byte) (v >>> 16);
		b[index * 4 + 2] = (byte) (v >>> 8);
		b[index * 4 + 3] = (byte) v;
		Files.write(file, b);
	}

	/** Rewrites the compression id of a chunk's 5-byte header in place (the writer refuses to produce id 127). */
	private static void patchCompression(Path file, int index, int compressionId) throws IOException {
		byte[] b = Files.readAllBytes(file);
		int location = ((b[index * 4] & 0xFF) << 16) | ((b[index * 4 + 1] & 0xFF) << 8) | (b[index * 4 + 2] & 0xFF);
		b[location * RegionFormat.SECTOR_BYTES + 4] = (byte) compressionId;
		Files.write(file, b);
	}

	@Test
	void corruptSelectedChunkIsLeftOutAndReportedWhileOthersAreExported(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), 0, 5, 6, 7));
		ChunkReadResult[] before = readAllRaw(source);
		patchLocation(source, 5, 100_000, 3);

		Exported result = export(w, R, set(0, 5, 6));

		ChunkReadResult[] after = readBack(tmp.resolve("out"), result.entries(), "region/" + regionName(R), R);
		assertSameSlot(before[0], after[0], "slot 0");
		assertSameSlot(before[6], after[6], "slot 6");
		assertInstanceOf(ChunkReadResult.Absent.class, after[5]);
		assertInstanceOf(ChunkReadResult.Absent.class, after[7]);
		assertEquals(2, result.stats().chunks());
		assertEquals(1, result.stats().problemCount());
		String problem = result.stats().problems().get(0);
		assertTrue(problem.contains("OUT_OF_BOUNDS"), problem);
		assertTrue(problem.contains((R.x() * 32 + 5) + "," + (R.z() * 32)), problem);
		assertTrue(problem.contains("region/" + regionName(R)), problem);
	}

	@Test
	void corruptUnselectedChunkIsIgnored(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), 0, 5));
		patchLocation(source, 5, 100_000, 3);
		Exported result = export(w, R, set(0));
		assertEquals(0, result.stats().problemCount());
		assertEquals(1, result.stats().chunks());
	}

	@Test
	void onlyCorruptSelectionProducesNoEntryButIsReported(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), 0, 5));
		patchLocation(source, 5, 100_000, 3);
		Exported result = export(w, R, set(5));
		assertTrue(result.entries().isEmpty());
		assertEquals(1, result.stats().problemCount());
		assertEquals(0, result.stats().chunks());
	}

	@Test
	void problemListIsCappedAtFiftyButCountIsComplete(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		int[] indices = new int[61];
		for (int i = 0; i < indices.length; i++) {
			indices[i] = i;
		}
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), indices));
		for (int i = 0; i < 60; i++) {
			patchLocation(source, i, 100_000 + i, 1);
		}
		ChunkSet all = new ChunkSet();
		for (int i = 0; i <= 60; i++) {
			all.set(i);
		}

		Exported result = export(w, R, all);

		assertEquals(60, result.stats().problemCount());
		assertEquals(50, result.stats().problems().size());
		assertEquals(1, result.stats().chunks(), "only chunk 60 is intact");
	}

	@Test
	void problemCountAccumulatesAcrossCalls(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Path a = writeRegion(w.folders().region(), 0, 0, slotsAt(0, 0, 1, 2, 3));
		Path b = writeRegion(w.folders().region(), 1, 0, slotsAt(1, 0, 1, 2, 3));
		patchLocation(a, 1, 100_000, 1);
		patchLocation(b, 2, 100_000, 1);
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		ExportOperation.Stats stats = new ExportOperation.Stats();
		ExportOperation operation = new ExportOperation(w.folders(), LIMITS);
		try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
			operation.exportRegion(new RegionCoord(0, 0), set(1, 2, 3), zip, stats);
			operation.exportRegion(new RegionCoord(1, 0), set(1, 2, 3), zip, stats);
		}
		Map<String, byte[]> entries = readZip(buffer.toByteArray());
		assertEquals(List.of("region/r.0.0.mca", "region/r.1.0.mca"), new ArrayList<>(entries.keySet()));
		assertEquals(2, stats.problemCount());
		assertEquals(4, stats.chunks());
		assertEquals(2, stats.files());
	}

	@Test
	void customCompressionChunkIsReportedNotExported(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Slot[] slots = slotsAt(R.x(), R.z(), 1, 2);
		slots[9] = raw(CompressionType.ZLIB, 77, 200, 1_700_000_999);
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slots);
		patchCompression(source, 9, 127);
		ChunkReadResult[] before = readAllRaw(source);
		assertEquals(CompressionType.CUSTOM, ((ChunkReadResult.Raw) before[9]).compression());

		Exported result = export(w, R, set(1, 9));

		ChunkReadResult[] after = readBack(tmp.resolve("out"), result.entries(), "region/" + regionName(R), R);
		assertSameSlot(before[1], after[1], "slot 1");
		assertInstanceOf(ChunkReadResult.Absent.class, after[9]);
		assertEquals(1, result.stats().chunks());
		assertEquals(1, result.stats().problemCount());
		String problem = result.stats().problems().get(0);
		assertTrue(problem.contains("127"), problem);
		assertTrue(problem.contains((R.x() * 32 + 9) + "," + (R.z() * 32)), problem);
	}

	@Test
	void onlyCustomCompressionSelectedProducesNoEntry(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		Slot[] slots = slotsAt(R.x(), R.z(), 1);
		slots[9] = raw(CompressionType.ZLIB, 77, 200, 1_700_000_999);
		Path source = writeRegion(w.folders().region(), R.x(), R.z(), slots);
		patchCompression(source, 9, 127);
		Exported result = export(w, R, set(9));
		assertTrue(result.entries().isEmpty());
		assertEquals(1, result.stats().problemCount());
	}

	@Test
	void problemsInEntitiesFolderNameTheFolderAndDoNotCountChunks(@TempDir Path tmp) throws Exception {
		World w = World.create(tmp.resolve("world"));
		writeRegion(w.folders().region(), R.x(), R.z(), slotsAt(R.x(), R.z(), 1));
		Path entities = writeRegion(w.folders().entities(), R.x(), R.z(), slotsAt(R.x(), R.z(), 1, 2));
		patchLocation(entities, 2, 100_000, 1);
		Exported result = export(w, R, set(1, 2));
		assertEquals(1, result.stats().chunks());
		assertEquals(1, result.stats().problemCount());
		assertTrue(result.stats().problems().get(0).startsWith("entities/"), result.stats().problems().toString());
	}

	// ---- stats object ---------------------------------------------------------------------------------------------

	@Test
	void problemsListIsADefensiveCopy() {
		ExportOperation.Stats stats = new ExportOperation.Stats();
		List<String> list = stats.problems();
		org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class, () -> list.add("x"));
	}
}
