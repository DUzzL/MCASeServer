package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.OpsTestSupport.assertSameSlot;
import static de.mcaseserver.core.ops.OpsTestSupport.deleteRecursively;
import static de.mcaseserver.core.ops.OpsTestSupport.fileNames;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.statistics.Statistics;
import net.jqwik.api.constraints.IntRange;

/**
 * Random synthetic regions and random delete sets through {@code changesFor} plus a real transaction. Slot payloads are
 * random bytes (the delete path never decodes chunks), with sizes around the sector boundaries.
 */
class DeleteOperationPropertyTest {
	/** Payload sizes where chunk header (5 bytes) + data crosses a sector boundary. */
	private static final int[] BOUNDARY_SIZES = {0, 1, 4090, 4091, 4092, 8186, 8187, 8188, 12283, 12284};
	private static final CompressionType[] TYPES = {CompressionType.GZIP, CompressionType.ZLIB, CompressionType.NONE,
			CompressionType.LZ4};

	private static int size(Random r) {
		int roll = r.nextInt(100);
		if (roll < 55) {
			return r.nextInt(300);
		}
		if (roll < 90) {
			return BOUNDARY_SIZES[r.nextInt(BOUNDARY_SIZES.length)];
		}
		return r.nextInt(14000);
	}

	@Property(tries = 100, seed = "20261026")
	void deleteKeepsExactlyTheOtherSlotsByteIdentical(@ForAll long seed, @ForAll @IntRange(min = 0, max = 100) int density,
			@ForAll @IntRange(min = 0, max = 100) int deleteChance) throws Exception {
		Random r = new Random(seed);
		Path tmp = Files.createTempDirectory("mcase-delete-prop");
		try {
			World w = World.create(tmp);
			int rx = r.nextInt(2001) - 1000;
			int rz = r.nextInt(2001) - 1000;
			Slot[] slots = new Slot[RegionFormat.CHUNKS_PER_REGION];
			ChunkSet present = new ChunkSet();
			for (int i = 0; i < slots.length; i++) {
				if (r.nextInt(100) < density) {
					byte[] data = new byte[size(r)];
					r.nextBytes(data);
					slots[i] = new Slot(TYPES[r.nextInt(TYPES.length)], data, r.nextInt());
					present.set(i);
				}
			}
			Path file = OpsTestSupport.writeRegion(w.folders().region(), rx, rz, slots);
			ChunkReadResult[] before = OpsTestSupport.readAllRaw(file);
			ChunkSet delete = new ChunkSet();
			for (int i = 0; i < slots.length; i++) {
				if (r.nextInt(100) < deleteChance) {
					delete.set(i);
				}
			}

			RegionCoord region = new RegionCoord(rx, rz);
			RegionChanges rc = w.operation().changesFor(region, delete);
			assertTrue(rc.problems().isEmpty(), rc.problems().toString());

			ChunkSet expectedPresent = present.copy();
			expectedPresent.andNot(delete);
			ChunkSet expectedDeleted = present.copy();
			expectedDeleted.and(delete);
			assertEquals(expectedDeleted.size(), rc.chunksAffected());

			String branch = expectedDeleted.isEmpty() ? "nothing deleted" : expectedPresent.isEmpty() ? "all deleted"
					: "partial";
			Statistics.label("branch").collect(branch);
			Statistics.label("branch").coverage(checker -> {
				checker.check("nothing deleted").count(c -> c > 0);
				checker.check("all deleted").count(c -> c > 0);
				checker.check("partial").count(c -> c > 10);
			});
			if (expectedDeleted.isEmpty()) {
				assertTrue(rc.changes().isEmpty());
				assertTrue(rc.effects().isEmpty());
				assertEquals(List.of(file.getFileName().toString()), fileNames(w.folders().region()));
				return;
			}
			OpsTestSupport.apply(w, "tx-prop-0001", rc);

			if (expectedPresent.isEmpty()) {
				assertFalse(Files.exists(file), "all chunks deleted: file must be gone");
				assertEquals(List.of(), OpsTestSupport.allFiles(w));
				return;
			}
			try (RegionFileReader reader = RegionFileReader.open(file, LIMITS)) {
				assertTrue(reader.headerProblems().isEmpty());
				assertNull(reader.fileProblem());
				assertEquals(expectedPresent.size(), reader.header().allocatedCount());
				for (int i = 0; i < slots.length; i++) {
					ChunkReadResult after = reader.readRaw(i);
					if (expectedPresent.get(i)) {
						assertSameSlot(before[i], after, "slot " + i);
					} else {
						assertInstanceOf(ChunkReadResult.Absent.class, after, "slot " + i);
					}
				}
			}
			assertEquals(List.of("region/" + file.getFileName()), OpsTestSupport.allFiles(w));
		} finally {
			deleteRecursively(tmp);
		}
	}
}
