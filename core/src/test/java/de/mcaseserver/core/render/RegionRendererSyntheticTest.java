package de.mcaseserver.core.render;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.region.ChunkProblem;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.render.TestChunks.Layout;
import de.mcaseserver.core.version.VersionRegistry;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Renders synthetic chunks of every layout and checks colours, shading, settings and error handling. */
class RegionRendererSyntheticTest {
	private static final RegionRenderer RENDERER = new RegionRenderer();
	private static final RenderSettings NO_SHADE = new RenderSettings(319, false, false, false, false, false);

	/** Chunk (1, 1) of the region, surrounded by absent chunks; its pixels start at (16, 16). */
	private static final int CENTER = 33;
	private static final int CENTER_PIXEL = (16 + 8) * 512 + (16 + 8);

	/** grass_block base colour 939393 times the plains grass tint 91bd59. */
	private static final int GRASS_PLAINS = 0xFF536C33;
	private static final int STONE = 0xFF7D7D7D;
	/** water base colour b0b0b0 times the plains water tint 3f76e4. */
	private static final int WATER_PLAINS = 0xFF2B519C;

	private static ChunkReadResult decoded(CompoundTag root) {
		return new ChunkReadResult.Decoded(root, CompressionType.ZLIB, false, 0);
	}

	private static IntFunction<ChunkReadResult> chunks(Map<Integer, ChunkReadResult> map) {
		return index -> map.getOrDefault(index, new ChunkReadResult.Absent());
	}

	private static IntFunction<ChunkReadResult> center(CompoundTag root) {
		return chunks(Map.of(CENTER, decoded(root)));
	}

	private static int pixel(RenderResult result, int chunkX, int chunkZ, int x, int z) {
		return result.pixels()[(chunkZ * 16 + z) * 512 + chunkX * 16 + x];
	}

	private static void assertMarker(RenderResult result, int chunkX, int chunkZ) {
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				assertEquals(CorruptedMarker.pixel(z * 16 + x), pixel(result, chunkX, chunkZ, x, z),
						"marker pixel " + x + "," + z);
			}
		}
	}

	@ParameterizedTest
	@EnumSource(Layout.class)
	void drawsTerrainColourWithoutShading(Layout layout) {
		CompoundTag chunk = TestChunks.chunk(layout, TestChunks.flat(70));
		RenderResult result = RENDERER.render(center(chunk), NO_SHADE);

		assertEquals(512, result.size());
		assertEquals(512 * 512, result.pixels().length);
		assertTrue(result.corruptedChunks().isEmpty());
		assertEquals(0, result.unsupportedChunks());
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				assertEquals(GRASS_PLAINS, pixel(result, 1, 1, x, z));
			}
		}
		assertEquals(0, pixel(result, 0, 0, 5, 5), "absent chunks stay transparent");
		assertEquals(0, pixel(result, 2, 1, 0, 0));
	}

	@ParameterizedTest
	@EnumSource(Layout.class)
	void shadesByAltitudeOnFlatTerrain(Layout layout) {
		CompoundTag chunk = TestChunks.chunk(layout, TestChunks.flat(70));
		RenderResult result = RENDERER.render(center(chunk), RenderSettings.DEFAULT);

		// flat terrain: no slope shade; altitude shade (70 - 64) * 12 / 256 = 0.28125, times 8, truncated to 2
		assertEquals(0xFF556E35, result.pixels()[CENTER_PIXEL]);
	}

	@ParameterizedTest
	@EnumSource(Layout.class)
	void shadesSlopes(Layout layout) {
		// a ramp rising with x: every interior pixel sees a height difference of 2 over its two x neighbours
		CompoundTag chunk = TestChunks.chunk(layout, TestChunks.hills((x, z) -> 60 + x, Integer.MIN_VALUE));
		RenderResult shaded = RENDERER.render(center(chunk), new RenderSettings(319, true, true, false, false, false));
		RenderResult flat = RENDERER.render(center(chunk), NO_SHADE);

		int x = 8;
		int z = 8;
		int expectedShade = 2 * 2 * 8; // (h(x+1) - h(x-1)) * 2 = 4, times 8
		int base = pixel(flat, 1, 1, x, z);
		assertEquals(PixelColors.shade(base, expectedShade), pixel(shaded, 1, 1, x, z));
	}

	@ParameterizedTest
	@EnumSource(Layout.class)
	void renderHeightSelectsTheBlockBelow(Layout layout) {
		CompoundTag chunk = TestChunks.chunk(layout, TestChunks.flat(70));
		RenderSettings below = new RenderSettings(60, false, false, false, false, false);
		RenderResult result = RENDERER.render(center(chunk), below);

		assertEquals(STONE, pixel(result, 1, 1, 3, 3));
		RenderSettings above = new RenderSettings(75, false, false, false, false, false);
		assertEquals(GRASS_PLAINS, pixel(RENDERER.render(center(chunk), above), 1, 1, 3, 3));
	}

	@ParameterizedTest
	@EnumSource(Layout.class)
	void layerOnlyDrawsOneLayer(Layout layout) {
		CompoundTag chunk = TestChunks.chunk(layout, TestChunks.flat(70));
		RenderResult atSurface = RENDERER.render(center(chunk), new RenderSettings(70, true, true, true, false, true));
		assertEquals(GRASS_PLAINS, pixel(atSurface, 1, 1, 4, 4), "layer only is not shaded");
		RenderResult inAir = RENDERER.render(center(chunk), new RenderSettings(71, true, true, true, false, true));
		assertEquals(0, pixel(inAir, 1, 1, 4, 4));
		RenderResult underground = RENDERER.render(center(chunk), new RenderSettings(10, false, false, false, false, true));
		assertEquals(STONE, pixel(underground, 1, 1, 4, 4));
	}

	@ParameterizedTest
	@EnumSource(Layout.class)
	void cavesViewShowsTheFloorOfTheFirstCave(Layout layout) {
		TestChunks.Terrain solid = TestChunks.flat(70);
		// cave between y 50 and 55 below a solid ceiling
		TestChunks.Terrain terrain = (x, y, z) -> y >= 50 && y <= 55 ? TestChunks.AIR : solid.blockAt(x, y, z);
		CompoundTag chunk = TestChunks.chunk(layout, terrain);
		RenderSettings caves = new RenderSettings(319, false, false, false, true, false);
		RenderResult result = RENDERER.render(center(chunk), caves);

		// floor at y 49 is stone, flat shading adds (49 / 4) * 4 = 48 to every channel
		assertEquals(PixelColors.shade(STONE, 48), pixel(result, 1, 1, 5, 5));
		// the caves view applies the flat shade even if shading is switched off, so it differs from the surface view
		assertNotEquals(pixel(RENDERER.render(center(chunk), NO_SHADE), 1, 1, 5, 5), pixel(result, 1, 1, 5, 5));
	}

	@ParameterizedTest
	@EnumSource(Layout.class)
	void drawsWaterAndShadesItByDepth(Layout layout) {
		// terrain at y 55 below the sea at 62
		CompoundTag chunk = TestChunks.chunk(layout, TestChunks.hills((x, z) -> 55, 62));
		RenderResult plain = RENDERER.render(center(chunk), NO_SHADE);
		assertEquals(WATER_PLAINS, pixel(plain, 1, 1, 7, 7));

		RenderSettings waterShade = new RenderSettings(319, true, true, false, false, false);
		int blended = RENDERER.render(center(chunk), waterShade).pixels()[CENTER_PIXEL];
		// depth 7: ratio 0.5 - 0.5 / 40 * 7 between the water colour and the grass below
		int expected = PixelColors.blend(WATER_PLAINS, GRASS_PLAINS, 0.5f - 0.5f / 40f * 7f);
		assertEquals(expected, blended);
		assertNotEquals(WATER_PLAINS, blended);

		RenderSettings noWaterShade = new RenderSettings(319, true, false, false, false, false);
		int surface = RENDERER.render(center(chunk), noWaterShade).pixels()[CENTER_PIXEL];
		// without water shading the water surface is flat terrain: only altitude-free slope shade, here zero
		assertEquals(WATER_PLAINS, surface);
	}

	@ParameterizedTest
	@EnumSource(Layout.class)
	void waterloggedBlocksShowWaterOverTheBlock(Layout layout) {
		TestChunks.Terrain base = TestChunks.flat(50);
		TestChunks.Terrain terrain = (x, y, z) -> y == 51 ? TestChunks.WATERLOGGED_SLAB : base.blockAt(x, y, z);
		CompoundTag chunk = TestChunks.chunk(layout, terrain);

		int slab = pixel(RENDERER.render(center(chunk), NO_SHADE), 1, 1, 2, 2);
		assertNotEquals(WATER_PLAINS, slab);
		RenderSettings waterShade = new RenderSettings(319, true, true, false, false, false);
		int shaded = RENDERER.render(center(chunk), waterShade).pixels()[CENTER_PIXEL];
		assertNotEquals(slab, shaded, "the water over the waterlogged block changes the colour");
	}

	@Test
	void allLayoutsRenderTheSameTerrainIdentically() {
		RenderResult reference = null;
		for (Layout layout : Layout.values()) {
			CompoundTag chunk = TestChunks.chunk(layout, TestChunks.hills((x, z) -> 60 + (x ^ z) % 5, 64));
			RenderResult result = RENDERER.render(center(chunk), RenderSettings.DEFAULT);
			if (reference == null) {
				reference = result;
			} else {
				assertArrayEquals(reference.pixels(), result.pixels(), layout.toString());
			}
		}
	}

	@Test
	void settingsToggleTheOutput() {
		CompoundTag chunk = TestChunks.chunk(Layout.COMPACT, TestChunks.hills((x, z) -> 56 + (x * 3 + z) % 9, 62));
		IntFunction<ChunkReadResult> source = center(chunk);
		RenderSettings def = RenderSettings.DEFAULT;
		int[] reference = RENDERER.render(source, def).pixels();

		assertFalse(Arrays.equals(reference,
				RENDERER.render(source, new RenderSettings(319, false, true, true, false, false)).pixels()), "shade");
		assertFalse(Arrays.equals(reference,
				RENDERER.render(source, new RenderSettings(319, true, false, true, false, false)).pixels()), "shadeWater");
		assertFalse(Arrays.equals(reference,
				RENDERER.render(source, new RenderSettings(319, true, true, false, false, false)).pixels()), "shadeAltitude");
		assertFalse(Arrays.equals(reference,
				RENDERER.render(source, new RenderSettings(40, true, true, true, false, false)).pixels()), "renderHeight");
		assertFalse(Arrays.equals(reference,
				RENDERER.render(source, new RenderSettings(319, true, true, true, true, false)).pixels()), "renderCaves");
		assertFalse(Arrays.equals(reference,
				RENDERER.render(source, new RenderSettings(60, true, true, true, false, true)).pixels()), "renderLayerOnly");
		// renderCaves wins over renderLayerOnly
		assertArrayEquals(RENDERER.render(source, new RenderSettings(319, true, true, true, true, false)).pixels(),
				RENDERER.render(source, new RenderSettings(319, true, true, true, true, true)).pixels());
		// shadeWater and shadeAltitude have no effect without shade
		assertArrayEquals(RENDERER.render(source, new RenderSettings(319, false, false, false, false, false)).pixels(),
				RENDERER.render(source, new RenderSettings(319, false, true, true, false, false)).pixels());
	}

	@Test
	void reducedScaleSamplesEverySecondBlock() {
		CompoundTag chunk = TestChunks.chunk(Layout.COMPACT, TestChunks.flat(70));
		RenderResult half = RENDERER.render(center(chunk), NO_SHADE, 2);

		assertEquals(256, half.size());
		assertEquals(256 * 256, half.pixels().length);
		assertEquals(GRASS_PLAINS, half.pixels()[(8 + 4) * 256 + 8 + 4]);
		assertEquals(0, half.pixels()[0]);
		assertThrows(IllegalArgumentException.class, () -> RENDERER.render(center(chunk), NO_SHADE, 3));
		assertThrows(IllegalArgumentException.class, () -> RENDERER.render(center(chunk), NO_SHADE, 0));
	}

	@Test
	void settingsValidateTheRenderHeight() {
		assertThrows(IllegalArgumentException.class, () -> new RenderSettings(-65, true, true, true, false, false));
		assertThrows(IllegalArgumentException.class, () -> new RenderSettings(320, true, true, true, false, false));
		assertEquals(319, RenderSettings.DEFAULT.renderHeight());
	}

	@Test
	void dataVersionsBelowTheFirstRendererUseTheUnsupportedColour() {
		CompoundTag old = new CompoundTag();
		old.putInt("DataVersion", 99);
		CompoundTag justBelow = TestChunks.chunk(Layout.ROOT, TestChunks.flat(70));
		justBelow.putInt("DataVersion", 0);
		CompoundTag noVersion = new CompoundTag();
		noVersion.putInt("DataVersion", -7);
		Map<Integer, ChunkReadResult> map = new HashMap<>();
		map.put(CENTER, decoded(old));
		map.put(CENTER + 1, decoded(justBelow));
		map.put(CENTER + 2, decoded(noVersion));
		map.put(CENTER + 3, decoded(TestChunks.chunk(Layout.LEVEL, TestChunks.flat(70))));

		for (RenderSettings settings : List.of(RenderSettings.DEFAULT, NO_SHADE)) {
			RenderResult result = RENDERER.render(chunks(map), settings);
			assertEquals(3, result.unsupportedChunks());
			assertTrue(result.corruptedChunks().isEmpty());
			for (int dx = 0; dx < 3; dx++) {
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						assertEquals(RegionRenderer.UNSUPPORTED_VERSION_COLOR, pixel(result, 1 + dx, 1, x, z));
					}
				}
			}
			assertNotEquals(RegionRenderer.UNSUPPORTED_VERSION_COLOR, pixel(result, 4, 1, 8, 8), "2834 is rendered");
		}
	}

	@Test
	void unreadableChunksShowTheCorruptedMarker() {
		Map<Integer, ChunkReadResult> map = new HashMap<>();
		map.put(0, new ChunkReadResult.Failed(new ChunkProblem(0, ChunkProblem.Kind.BAD_LENGTH, "test")));
		map.put(1, new ChunkReadResult.Raw(CompressionType.CUSTOM, false, new byte[0], 0));
		IntFunction<ChunkReadResult> source = index -> {
			if (index == 2) {
				throw new IllegalStateException("reader failed");
			}
			return chunks(map).apply(index);
		};
		for (RenderSettings settings : List.of(NO_SHADE, RenderSettings.DEFAULT)) {
			RenderResult result = RENDERER.render(source, settings);
			assertEquals(List.of(0, 1, 2), result.corruptedChunks());
			if (settings.equals(NO_SHADE)) {
				for (int chunk = 0; chunk < 3; chunk++) {
					assertMarker(result, chunk, 0);
				}
			}
		}
	}

	@Test
	void markerInteriorIsNotShaded() {
		Map<Integer, ChunkReadResult> map = new HashMap<>();
		map.put(CENTER, new ChunkReadResult.Failed(new ChunkProblem(CENTER, ChunkProblem.Kind.NBT_INVALID, "test")));
		RenderResult result = RENDERER.render(chunks(map), RenderSettings.DEFAULT);

		assertEquals(List.of(CENTER), result.corruptedChunks());
		// the marker counts as terrain at height 64: flat, no altitude shade
		assertEquals(CorruptedMarker.pixel(8 * 16 + 8), result.pixels()[CENTER_PIXEL]);
		assertArrayEquals(CorruptedMarker.copy(), RegionRenderer.corruptedMarker());
	}

	@ParameterizedTest
	@EnumSource(Layout.class)
	void corruptedBlockStatesAreMarkedNotThrown(Layout layout) {
		List<Mutation> mutations = List.of(
				new Mutation("palette index out of range", (chunk, section) -> {
					CompoundTag blockStates = section.getCompound("block_states");
					int[] bad = new int[4096];
					Arrays.fill(bad, 15);
					blockStates.putLongArray("data", TestChunks.pack(bad, 4));
				}),
				new Mutation("data too short", (chunk, section) ->
						section.getCompound("block_states").putLongArray("data", new long[100])),
				new Mutation("data too long", (chunk, section) ->
						section.getCompound("block_states").putLongArray("data", new long[257])),
				new Mutation("data empty", (chunk, section) ->
						section.getCompound("block_states").putLongArray("data", new long[0])),
				new Mutation("data of another type", (chunk, section) ->
						section.getCompound("block_states").putIntArray("data", new int[512])),
				new Mutation("palette missing", (chunk, section) -> section.getCompound("block_states").remove("palette")),
				new Mutation("palette empty", (chunk, section) ->
						section.getCompound("block_states").put("palette", new ListTag())),
				new Mutation("palette of numbers", (chunk, section) -> {
					ListTag numbers = new ListTag();
					numbers.add(new Tag.IntTag(1));
					numbers.add(new Tag.IntTag(2));
					section.getCompound("block_states").put("palette", numbers);
				}),
				new Mutation("data missing for several palette entries", (chunk, section) ->
						section.getCompound("block_states").remove("data")),
				new Mutation("block_states of another type", (chunk, section) ->
						section.put("block_states", new Tag.StringTag("broken"))),
				new Mutation("yPos beyond the world", (chunk, section) ->
						holder(layout, chunk).putInt("yPos", Integer.MAX_VALUE)),
				new Mutation("yPos far below the world", (chunk, section) ->
						holder(layout, chunk).putInt("yPos", Integer.MIN_VALUE)));

		for (Mutation mutation : mutations) {
			// the grass section (index 8 -> Y 4) holds the surface; corrupting it hits the first block
			for (int sectionIndex : mutation.sectionIndexes()) {
				CompoundTag chunk = TestChunks.chunk(layout, TestChunks.flat(70));
				mutation.apply(layout, chunk, sectionIndex);
				RenderResult result = assertDoesNotThrow(() -> RENDERER.render(center(chunk), NO_SHADE),
						mutation.name);
				assertEquals(List.of(CENTER), result.corruptedChunks(), mutation.name + " in section " + sectionIndex);
				assertMarker(result, 1, 1);
			}
		}
	}

	@ParameterizedTest
	@EnumSource(Layout.class)
	void corruptedChunkDoesNotAffectNeighbours(Layout layout) {
		CompoundTag good = TestChunks.chunk(layout, TestChunks.flat(70));
		CompoundTag bad = TestChunks.chunk(layout, TestChunks.flat(70));
		TestChunks.sections(layout, bad).getCompound(8).getCompound("block_states").putLongArray("data", new long[3]);
		Map<Integer, ChunkReadResult> map = new HashMap<>();
		map.put(CENTER, decoded(good));
		map.put(CENTER + 1, decoded(bad));
		map.put(CENTER + 2, decoded(good));

		RenderResult result = RENDERER.render(chunks(map), NO_SHADE);
		assertEquals(List.of(CENTER + 1), result.corruptedChunks());
		assertEquals(GRASS_PLAINS, pixel(result, 1, 1, 15, 15));
		assertEquals(GRASS_PLAINS, pixel(result, 3, 1, 0, 0));
		assertMarker(result, 2, 1);
	}

	@Test
	void chunksWithoutSectionsAreLeftTransparent() {
		CompoundTag empty = new CompoundTag();
		empty.putInt("DataVersion", 5023);
		empty.putInt("yPos", -4);
		RenderResult result = RENDERER.render(center(empty), RenderSettings.DEFAULT);
		assertTrue(result.corruptedChunks().isEmpty());
		assertEquals(0, pixel(result, 1, 1, 8, 8));
	}

	@Test
	void mutatedChunksNeverThrow() {
		Random random = new Random(20261026L);
		for (Layout layout : Layout.values()) {
			CompoundTag base = TestChunks.chunk(layout, TestChunks.hills((x, z) -> 56 + (x * 3 + z) % 9, 62));
			for (int round = 0; round < 250; round++) {
				CompoundTag chunk = base.copy();
				int mutations = 1 + random.nextInt(3);
				for (int i = 0; i < mutations; i++) {
					mutate(layout, chunk, random);
				}
				RenderSettings settings = new RenderSettings(random.nextInt(384) - 64, random.nextBoolean(),
						random.nextBoolean(), random.nextBoolean(), random.nextInt(4) == 0, random.nextInt(4) == 0);
				RenderResult result = assertDoesNotThrow(() -> RENDERER.render(center(chunk), settings));
				assertEquals(512 * 512, result.pixels().length);
			}
		}
	}

	private static void mutate(Layout layout, CompoundTag chunk, Random random) {
		ListTag sections = TestChunks.sections(layout, chunk);
		if (sections == null) {
			return;
		}
		CompoundTag section = sections.size() == 0 ? new CompoundTag() : sections.getCompound(random.nextInt(sections.size()));
		CompoundTag blockStates = section.getCompound("block_states");
		CompoundTag biomes = section.getCompound("biomes");
		switch (random.nextInt(14)) {
			case 0 -> section.remove("block_states");
			case 1 -> {
				if (blockStates != null) {
					blockStates.remove("palette");
				}
			}
			case 2 -> {
				if (blockStates != null) {
					blockStates.remove("data");
				}
			}
			case 3 -> {
				if (blockStates != null) {
					long[] data = new long[random.nextInt(600)];
					for (int i = 0; i < data.length; i++) {
						data[i] = random.nextLong();
					}
					blockStates.putLongArray("data", data);
				}
			}
			case 4 -> {
				if (blockStates != null) {
					blockStates.put("palette", new ListTag());
				}
			}
			case 5 -> section.putByte("Y", (byte) random.nextInt(256));
			case 6 -> holder(layout, chunk).putInt("yPos", random.nextBoolean() ? random.nextInt() : random.nextInt(60) - 30);
			case 7 -> {
				if (biomes != null) {
					long[] data = new long[random.nextInt(12)];
					for (int i = 0; i < data.length; i++) {
						data[i] = random.nextLong();
					}
					biomes.putLongArray("data", data);
				}
			}
			case 8 -> {
				if (biomes != null) {
					biomes.put("palette", new ListTag());
				}
			}
			case 9 -> {
				if (biomes != null) {
					ListTag numbers = new ListTag();
					numbers.add(new Tag.IntTag(1));
					biomes.put("palette", numbers);
				}
			}
			case 10 -> section.put("block_states", new Tag.ByteTag((byte) 1));
			case 11 -> chunk.putInt("DataVersion", random.nextInt(6000));
			case 12 -> {
				if (blockStates != null && blockStates.getList("palette") != null && blockStates.getList("palette").size() > 0) {
					ListTag palette = new ListTag();
					for (int i = 0; i < blockStates.getList("palette").size(); i++) {
						palette.add(new CompoundTag());
					}
					blockStates.put("palette", palette);
				}
			}
			default -> holder(layout, chunk).put(layout == Layout.LEVEL ? "Sections" : "sections", new Tag.LongArrayTag(new long[2]));
		}
	}

	private static CompoundTag holder(Layout layout, CompoundTag chunk) {
		return layout == Layout.LEVEL ? chunk.getCompound("Level") : chunk;
	}

	private record Mutation(String name, Mutator mutator) {
		/** Sections to corrupt: the one with the surface and the lowest one, which is never reached by the drawing. */
		int[] sectionIndexes() {
			// an index outside the palette is only found when the voxel is read, so it must be in the surface section
			return name.equals("palette index out of range") ? new int[] {8} : new int[] {8, 0};
		}

		void apply(Layout layout, CompoundTag chunk, int sectionIndex) {
			CompoundTag section = TestChunks.sections(layout, chunk).getCompound(sectionIndex);
			mutator.mutate(chunk, section);
		}
	}

	@FunctionalInterface
	private interface Mutator {
		void mutate(CompoundTag chunk, CompoundTag section);
	}

	@Test
	void failingColourTableLoadIsNotHiddenBehindMarkers() {
		ColorMapping broken = new ColorMapping() {
			@Override
			public int getRGB(Tag block, String biome) {
				throw new ColorMappingLoadException("table is broken");
			}

			@Override
			public boolean isFoliage(Tag block) {
				return false;
			}

			@Override
			public boolean isTransparent(Tag block) {
				return false;
			}

			@Override
			public boolean isWater(Tag block) {
				return false;
			}

			@Override
			public boolean isWaterlogged(Tag block) {
				return false;
			}
		};
		RegionRenderer renderer = new RegionRenderer(ChunkRenderers.registry(),
				VersionRegistry.<ColorMapping>builder().register(2834, broken).build());
		CompoundTag chunk = TestChunks.chunk(Layout.COMPACT, TestChunks.flat(70));

		ColorMappingLoadException e = assertThrows(ColorMappingLoadException.class,
				() -> renderer.render(center(chunk), RenderSettings.DEFAULT));
		assertEquals("table is broken", e.getMessage());
	}

	@Test
	void otherRuntimeFailuresInAColourMappingMarkTheChunk() {
		ColorMapping flaky = new ColorMapping() {
			@Override
			public int getRGB(Tag block, String biome) {
				throw new IllegalStateException("boom");
			}

			@Override
			public boolean isFoliage(Tag block) {
				return false;
			}

			@Override
			public boolean isTransparent(Tag block) {
				return false;
			}

			@Override
			public boolean isWater(Tag block) {
				return false;
			}

			@Override
			public boolean isWaterlogged(Tag block) {
				return false;
			}
		};
		RegionRenderer renderer = new RegionRenderer(ChunkRenderers.registry(),
				VersionRegistry.<ColorMapping>builder().register(2834, flaky).build());
		CompoundTag chunk = TestChunks.chunk(Layout.COMPACT, TestChunks.flat(70));

		RenderResult result = renderer.render(center(chunk), NO_SHADE);
		assertEquals(List.of(CENTER), result.corruptedChunks());
		assertMarker(result, 1, 1);
	}

	@Test
	void writesInspectableImages() throws Exception {
		CompoundTag chunk = TestChunks.chunk(Layout.COMPACT, TestChunks.hills((x, z) -> 56 + (x * 3 + z) % 9, 62));
		CompoundTag bad = TestChunks.chunk(Layout.COMPACT, TestChunks.flat(70));
		TestChunks.sections(Layout.COMPACT, bad).getCompound(8).getCompound("block_states").remove("palette");
		CompoundTag old = new CompoundTag();
		old.putInt("DataVersion", 99);
		Map<Integer, ChunkReadResult> map = new HashMap<>();
		for (int cz = 0; cz < 4; cz++) {
			for (int cx = 0; cx < 4; cx++) {
				map.put(cz * 32 + cx, decoded(chunk));
			}
		}
		map.put(33, decoded(bad));
		map.put(34, decoded(old));
		RenderResult result = RENDERER.render(chunks(map), RenderSettings.DEFAULT);
		TestChunks.writePpm(Path.of("build", "test-output", "render", "synthetic-mixed.ppm"),
				result.pixels(), result.size());
		assertEquals(List.of(33), result.corruptedChunks());
		assertEquals(1, result.unsupportedChunks());
	}

	// Regression for a bug of the original: bits per biome must come from the biome palette size (3 bits for 5..8
	// entries), not from the data array length (which is 4 longs for both 3 and 4 bits).
	@Test
	void biomeBitsFollowThePaletteSize() {
		CompoundTag sixEntryPalette = TestChunks.chunk(Layout.COMPACT, TestChunks.flat(70));
		CompoundTag singleSwamp = sixEntryPalette.copy();
		CompoundTag allPlains = sixEntryPalette.copy();
		int[] indices = new int[64];
		Arrays.fill(indices, 5);
		for (CompoundTag section : TestChunks.sections(Layout.COMPACT, sixEntryPalette).iterateType(CompoundTag.class)) {
			CompoundTag biomes = new CompoundTag();
			ListTag palette = new ListTag();
			for (String biome : new String[] {"minecraft:plains", "minecraft:forest", "minecraft:desert",
					"minecraft:taiga", "minecraft:beach", "minecraft:swamp"}) {
				palette.add(new Tag.StringTag(biome));
			}
			biomes.put("palette", palette);
			biomes.putLongArray("data", TestChunks.pack(indices, 3));
			section.put("biomes", biomes);
		}
		for (CompoundTag section : TestChunks.sections(Layout.COMPACT, singleSwamp).iterateType(CompoundTag.class)) {
			CompoundTag biomes = new CompoundTag();
			ListTag palette = new ListTag();
			palette.add(new Tag.StringTag("minecraft:swamp"));
			biomes.put("palette", palette);
			section.put("biomes", biomes);
		}
		int[] six = RENDERER.render(center(sixEntryPalette), RenderSettings.DEFAULT).pixels();
		int[] swamp = RENDERER.render(center(singleSwamp), RenderSettings.DEFAULT).pixels();
		int[] plains = RENDERER.render(center(allPlains), RenderSettings.DEFAULT).pixels();
		assertArrayEquals(swamp, six);
		assertFalse(Arrays.equals(plains, six), "test terrain must be biome-tinted for this check to mean anything");
	}
}
