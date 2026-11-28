package de.mcaseserver.core.region;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.ChunkReadResult.Decoded;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.Objects;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Reads region files written by a real Minecraft 26.3 server (see fixtures/world26_3/README.md). */
class RealWorldRegionTest {

	static Path fixture(String relative) throws URISyntaxException {
		return Path.of(Objects.requireNonNull(RealWorldRegionTest.class.getResource("/fixtures/world26_3/" + relative))
				.toURI());
	}

	@ParameterizedTest
	@CsvSource({"deflate/r.-1.0.mca, ZLIB, -1, 0", "lz4/r.-1.-1.mca, LZ4, -1, -1"})
	void readsEveryChunkOfVanillaRegion(String file, CompressionType expected, int rx, int rz) throws Exception {
		try (RegionFileReader reader = RegionFileReader.open(fixture(file), RegionReadLimits.DEFAULT)) {
			assertNull(reader.fileProblem());
			assertTrue(reader.headerProblems().isEmpty(), () -> reader.headerProblems().toString());
			assertEquals(rx, reader.regionX());
			assertEquals(rz, reader.regionZ());
			int decoded = 0;
			for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
				ChunkReadResult result = reader.read(i);
				if (result instanceof ChunkReadResult.Absent) {
					continue;
				}
				Decoded chunk = assertInstanceOf(Decoded.class, result, () -> "slot " + result);
				assertEquals(expected, chunk.compression());
				CompoundTag root = chunk.root();
				assertEquals(5023, root.getInt("DataVersion", -1));
				assertEquals(rx * 32 + (i & 31), root.getInt("xPos", Integer.MIN_VALUE));
				assertEquals(rz * 32 + (i >> 5), root.getInt("zPos", Integer.MIN_VALUE));
				decoded++;
			}
			assertEquals(reader.header().allocatedCount(), decoded);
			assertTrue(decoded > 0);
		}
	}

	@ParameterizedTest
	@CsvSource({"deflate/r.-1.0.mca", "lz4/r.-1.-1.mca"})
	void rewriteFromRawSlotsPreservesEveryChunk(String file) throws IOException, URISyntaxException {
		try (RegionFileReader reader = RegionFileReader.open(fixture(file), RegionReadLimits.DEFAULT)) {
			RegionFileWriter.Slot[] slots = new RegionFileWriter.Slot[RegionFormat.CHUNKS_PER_REGION];
			for (int i = 0; i < slots.length; i++) {
				if (reader.readRaw(i) instanceof ChunkReadResult.Raw raw) {
					slots[i] = new RegionFileWriter.Slot(raw.compression(), raw.data(), raw.timestamp());
				}
			}
			Path copy = java.nio.file.Files.createTempDirectory("mcase-region").resolve(fixture(file).getFileName());
			try (var out = java.nio.file.Files.newOutputStream(copy)) {
				RegionFileWriter.write(slots, out, null);
			}
			try (RegionFileReader rewritten = RegionFileReader.open(copy, RegionReadLimits.DEFAULT)) {
				assertTrue(rewritten.headerProblems().isEmpty());
				for (int i = 0; i < slots.length; i++) {
					ChunkReadResult a = reader.read(i);
					ChunkReadResult b = rewritten.read(i);
					if (a instanceof Decoded da) {
						Decoded db = assertInstanceOf(Decoded.class, b);
						assertEquals(da.root(), db.root());
						assertEquals(da.timestamp(), db.timestamp());
					} else {
						assertInstanceOf(ChunkReadResult.Absent.class, b);
					}
				}
			}
		}
	}
}
