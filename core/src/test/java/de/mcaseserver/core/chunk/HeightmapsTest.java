package de.mcaseserver.core.chunk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionReadLimits;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HeightmapsTest {
	private static final List<String> KEYS = List.of("WORLD_SURFACE", "OCEAN_FLOOR", "MOTION_BLOCKING",
			"MOTION_BLOCKING_NO_LEAVES");

	/** Reads value {@code index} of a vanilla packed heightmap. */
	private static int height(long[] data, int index, int bits) {
		int perLong = 64 / bits;
		return (int) ((data[index / perLong] >>> ((index % perLong) * bits)) & ((1L << bits) - 1));
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 2860, 3465, 4189, 5009, 5023})
	void computesHeightsOfAKnownChunk(int version) {
		ChunkFormat f = ChunkFormat.of(version);
		CompoundTag root = WritableChunks.region(version, 0, 0);
		CompoundTag body = f.body(root);
		CompoundTag heightmaps = body.getCompound("Heightmaps");
		for (String key : KEYS) {
			long[] data = heightmaps.getLongArray(key);
			assertNotNull(data, key);
			assertEquals(37, data.length, "9 bits, 7 values per long: " + key);
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					boolean chest = x == WritableChunks.CHEST_X && z == WritableChunks.CHEST_Z;
					// section index 4 (Y = 0), local y 2 -> 4 * 16 + 2 + 1; otherwise the top of the uniform stone
					// section at index 1 -> 1 * 16 + 15 + 1
					int expected = chest ? 67 : 32;
					assertEquals(expected, height(data, z * 16 + x, 9), key + " at " + x + "," + z);
				}
			}
		}
	}

	@Test
	void packingMatchesVanillaForOtherWidths() {
		short[] values = new short[256];
		for (int i = 0; i < 256; i++) {
			values[i] = (short) (i * 3 % 400);
		}
		for (int bits : new int[] {9, 10, 11, 12}) {
			long[] data = Heightmaps.pack(values, bits);
			assertEquals((256 + (64 / bits) - 1) / (64 / bits), data.length);
			for (int i = 0; i < 256; i++) {
				assertEquals(values[i], height(data, i, bits));
			}
		}
		assertEquals(43, Heightmaps.pack(values, 10).length);
	}

	@Test
	void recomputingIsIdempotentAndKeepsOtherEntries() {
		ChunkFormat f = ChunkFormat.of(5023);
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		root.getCompound("Heightmaps").putLongArray("WORLD_SURFACE_WG", new long[] {1, 2, 3});
		CompoundTag before = root.copy();
		assertTrue(Heightmaps.recompute(root, f));
		assertEquals(before, root);
		assertArrayEquals(new long[] {1, 2, 3}, root.getCompound("Heightmaps").getLongArray("WORLD_SURFACE_WG"));
	}

	@Test
	void restoresCorruptedHeightmaps() {
		ChunkFormat f = ChunkFormat.of(5023);
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		CompoundTag expected = root.copy();
		root.getCompound("Heightmaps").putLongArray("OCEAN_FLOOR", new long[37]);
		root.getCompound("Heightmaps").remove("WORLD_SURFACE");
		assertTrue(Heightmaps.recompute(root, f));
		assertArrayEquals(expected.getCompound("Heightmaps").getLongArray("OCEAN_FLOOR"),
				root.getCompound("Heightmaps").getLongArray("OCEAN_FLOOR"));
		assertNotNull(root.getCompound("Heightmaps").getLongArray("WORLD_SURFACE"));
	}

	@Test
	void flatChunksGetHeightmapsWrittenAndLevelChunksUseLevel() {
		CompoundTag flat = WritableChunks.region(5023, 0, 0);
		flat.remove("Heightmaps");
		assertTrue(Heightmaps.recompute(flat, ChunkFormat.of(5023)));
		assertNotNull(flat.getCompound("Heightmaps"));

		CompoundTag level = WritableChunks.region(2834, 0, 0);
		level.getCompound("Level").remove("Heightmaps");
		assertTrue(Heightmaps.recompute(level, ChunkFormat.of(2834)));
		assertNotNull(level.getCompound("Level").getCompound("Heightmaps"));
		assertFalse(level.containsKey("Heightmaps"));
	}

	@Test
	void heightmapWidthFollowsTheDimensionNotJustTheSectionsAtHand() {
		ChunkFormat f = ChunkFormat.of(5023);
		// a chunk with sections -4..0 only: 7 bits from its own range ...
		CompoundTag small = WritableChunks.region(5023, 0, 0);
		small.remove("Heightmaps");
		ListTag sections = small.getList("sections");
		while (sections.size() > 5) {
			sections.remove(sections.size() - 1);
		}
		assertTrue(Heightmaps.recompute(small, f));
		assertEquals(29, small.getCompound("Heightmaps").getLongArray("WORLD_SURFACE").length);
		// ... 9 bits when told that the dimension has 24 sections ...
		small.remove("Heightmaps");
		assertEquals(5, Heightmaps.sectionCount(small, f));
		assertTrue(Heightmaps.recompute(small, f, 24));
		assertEquals(37, small.getCompound("Heightmaps").getLongArray("WORLD_SURFACE").length);
		// ... and an existing heightmap decides: 9 bits stay 9 bits
		assertTrue(Heightmaps.recompute(small, f));
		assertEquals(37, small.getCompound("Heightmaps").getLongArray("WORLD_SURFACE").length);
		assertEquals(9, Heightmaps.bitsFor(5, small.getCompound("Heightmaps")));
		assertEquals(7, Heightmaps.bitsFor(5, null));
		// an existing heightmap that is too narrow for the chunk's own sections is not followed
		CompoundTag narrow = new CompoundTag();
		narrow.putLongArray("OCEAN_FLOOR", new long[29]);
		assertEquals(9, Heightmaps.bitsFor(24, narrow));
		CompoundTag unknown = new CompoundTag();
		unknown.putLongArray("OCEAN_FLOOR", new long[5]);
		assertEquals(9, Heightmaps.bitsFor(24, unknown), "a length that fits no width is ignored");
	}

	@Test
	void doesNothingWithoutSections() {
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		root.remove("sections");
		assertFalse(Heightmaps.recompute(root, ChunkFormat.of(5023)));
		CompoundTag empty = WritableChunks.region(5023, 0, 0);
		empty.remove("yPos");
		empty.put("sections", new ListTag());
		assertFalse(Heightmaps.recompute(empty, ChunkFormat.of(5023)));
	}

	@Test
	void leavesDoNotCountForTheNoLeavesMap() {
		ChunkFormat f = ChunkFormat.of(5023);
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		// put a leaves block at the top of section 19 in column 0,0
		CompoundTag section = root.getList("sections").getCompound(23);
		assertEquals(19, section.getInt("Y", 0));
		int[] indices = new int[4096];
		indices[WritableChunks.blockIndex(0, 15, 0)] = 1;
		section.put("block_states", WritableChunks.blockStates(f,
				List.of(BlockState.plain("minecraft:air"), BlockState.plain("minecraft:oak_leaves")), indices));
		assertTrue(Heightmaps.recompute(root, f));
		CompoundTag heightmaps = root.getCompound("Heightmaps");
		assertEquals(24 * 16, height(heightmaps.getLongArray("MOTION_BLOCKING"), 0, 9));
		assertEquals(24 * 16, height(heightmaps.getLongArray("WORLD_SURFACE"), 0, 9));
		assertEquals(32, height(heightmaps.getLongArray("MOTION_BLOCKING_NO_LEAVES"), 0, 9));
	}

	@Test
	void malformedSectionsAreReported() {
		ChunkFormat f = ChunkFormat.of(5023);
		CompoundTag root = WritableChunks.region(5023, 0, 0);
		root.getList("sections").getCompound(0).getCompound("block_states").remove("data");
		assertThrows(ChunkFormatException.class, () -> Heightmaps.recompute(root, f));
	}

	@Test
	void configsFollowTheVersionBreakpoints() {
		assertSame(Heightmaps.config(2834), Heightmaps.config(3079));
		assertNotSame(Heightmaps.config(3079), Heightmaps.config(3080));
		assertSame(Heightmaps.config(5003), Heightmaps.config(5023));
		assertSame(Heightmaps.config(4998), Heightmaps.config(5002));
		assertSame(Heightmaps.config(2834), Heightmaps.config(100), "versions below the first use the first");
		assertTrue(Heightmaps.config(5023).worldSurface().contains("minecraft:oak_planks"));
		assertTrue(Heightmaps.config(5023).leaves().contains("minecraft:oak_leaves"));
		assertFalse(Heightmaps.config(5023).worldSurface().contains("minecraft:air"));
	}

	@Test
	void matchesTheHeightmapsOfARealChunk(@TempDir Path tmp) throws IOException {
		Path file = tmp.resolve("r.-1.-1.mca");
		try (InputStream in = getClass().getResourceAsStream("/fixtures/world26_3/lz4/r.-1.-1.mca")) {
			Files.write(file, in.readAllBytes());
		}
		int compared = 0;
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			for (int i = 0; i < 1024; i++) {
				if (!(reader.read(i) instanceof ChunkReadResult.Decoded decoded)) {
					continue;
				}
				CompoundTag stored = decoded.root().getCompound("Heightmaps");
				CompoundTag copy = decoded.root().copy();
				if (stored == null || !Heightmaps.recompute(copy, ChunkFormat.of(5023))) {
					continue;
				}
				for (String key : KEYS) {
					if (stored.getLongArray(key) != null) {
						compared++;
						assertArrayEquals(stored.getLongArray(key), copy.getCompound("Heightmaps").getLongArray(key),
								"chunk " + i + " " + key);
					}
				}
			}
		}
		assertTrue(compared >= 8, "compared " + compared + " vanilla heightmaps");
	}
}
