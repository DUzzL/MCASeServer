package de.mcaseserver.core.render;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.render.LegacyTestChunks.Block;
import de.mcaseserver.core.render.LegacyTestChunks.Format;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Renders hand-built chunks of the layouts before 1.18 (1.12 numeric ids, 1.13 and 1.15 palettes with indices that
 * span longs, 1.16 and 1.17 palettes with padded indices) and checks colours against the colour tables of MCA
 * Selector, settings, and the handling of malformed data.
 */
class LegacyChunkRendererTest {
	private static final RegionRenderer RENDERER = new RegionRenderer();
	private static final RenderSettings NO_SHADE = new RenderSettings(319, false, false, false, false, false);

	/** Chunk (1, 1) of the region, surrounded by absent chunks; its pixels start at (16, 16). */
	private static final int CENTER = 33;

	// colours of the tables of MCA Selector, tinted where the table says so
	/** grass 939393 times the plains grass tint 91bd59. */
	private static final int GRASS_PLAINS = 0xFF536C33;
	/** grass 939393 times the desert grass tint bfb755. */
	private static final int GRASS_DESERT = 0xFF6D6930;
	/** grass 939393 times the ocean (biome 0) grass tint 8eb971. */
	private static final int GRASS_OCEAN = 0xFF516A40;
	private static final int STONE = 0xFF7D7D7D;
	private static final int DIRT = 0xFF866043;
	/** water b0b0b0 times the plains water tint 3f76e4. */
	private static final int WATER_PLAINS = 0xFF2B519C;
	/** water b0b0b0 times the swamp (biome 6) water tint 617b64. */
	private static final int WATER_SWAMP = 0xFF425444;
	/** oak leaves 878787 (1.12, 1.13) times the plains foliage tint 77ab2f. */
	private static final int LEAVES_PLAINS = 0xFF3E5A18;
	/** oak leaves 909090 (1.14 and later tables) times the plains foliage tint 77ab2f. */
	private static final int LEAVES_PLAINS_909090 = 0xFF42601A;

	private static ChunkReadResult decoded(CompoundTag root) {
		return new ChunkReadResult.Decoded(root, CompressionType.ZLIB, false, 0);
	}

	private static IntFunction<ChunkReadResult> center(CompoundTag root) {
		return index -> index == CENTER ? decoded(root) : new ChunkReadResult.Absent();
	}

	private static int pixel(RenderResult result, int x, int z) {
		return result.pixels()[(16 + z) * 512 + 16 + x];
	}

	private static void assertArea(int expected, RenderResult result) {
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				assertEquals(expected, pixel(result, x, z), () -> "pixel at " + Integer.toHexString(expected));
			}
		}
	}

	private static void assertMarker(RenderResult result) {
		assertEquals(List.of(CENTER), result.corruptedChunks());
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				assertEquals(CorruptedMarker.pixel(z * 16 + x), pixel(result, x, z), "marker pixel " + x + "," + z);
			}
		}
	}

	private static RenderResult render(CompoundTag chunk, RenderSettings settings) {
		return RENDERER.render(center(chunk), settings);
	}

	@ParameterizedTest
	@EnumSource(Format.class)
	void drawsTheTopBlockInTheColourOfTheTable(Format format) {
		CompoundTag chunk = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		RenderResult result = render(chunk, NO_SHADE);

		assertTrue(result.corruptedChunks().isEmpty());
		assertEquals(0, result.unsupportedChunks());
		assertArea(GRASS_PLAINS, result);
		assertEquals(0, result.pixels()[0], "absent chunks stay transparent");
	}

	@ParameterizedTest
	@EnumSource(Format.class)
	void renderHeightSelectsTheBlockBelow(Format format) {
		CompoundTag chunk = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);

		assertArea(DIRT, render(chunk, new RenderSettings(68, false, false, false, false, false)));
		assertArea(STONE, render(chunk, new RenderSettings(60, false, false, false, false, false)));
	}

	@ParameterizedTest
	@EnumSource(Format.class)
	void lowestRenderHeightReachesTheBedrock(Format format) {
		CompoundTag chunk = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		int bedrock = ColorMappings.registry().get(format.dataVersion)
				.getRGB(LegacyTestChunks.blockTag(format, LegacyTestChunks.BEDROCK), "1");

		// heights below the chunk are clamped to the lowest block of the chunk for the layouts that start at y 0
		assertArea(bedrock, render(chunk, new RenderSettings(-64, false, false, false, false, false)));
	}

	@ParameterizedTest
	@EnumSource(Format.class)
	void drawsWaterAndLeavesWithTheirBiomeTints(Format format) {
		LegacyTestChunks.Terrain terrain = (x, y, z) -> {
			Block base = LegacyTestChunks.flat(format, 40).blockAt(x, y, z);
			return base.equals(LegacyTestChunks.AIR) && y <= 62 ? LegacyTestChunks.WATER : base;
		};
		RenderResult plains = render(LegacyTestChunks.chunk(format, terrain, 1), NO_SHADE);
		RenderResult swamp = render(LegacyTestChunks.chunk(format, terrain, 6), NO_SHADE);

		assertEquals(WATER_PLAINS, pixel(plains, 0, 0));
		assertEquals(WATER_SWAMP, pixel(swamp, 0, 0));

		LegacyTestChunks.Terrain dry = (x, y, z) -> x == 3 && z == 4 && y == 41 ? LegacyTestChunks.LEAVES
				: LegacyTestChunks.flat(format, 40).blockAt(x, y, z);
		RenderResult leaves = render(LegacyTestChunks.chunk(format, dry, 1), NO_SHADE);
		assertEquals(format.dataVersion >= 1901 ? LEAVES_PLAINS_909090 : LEAVES_PLAINS, pixel(leaves, 3, 4));
		assertEquals(GRASS_PLAINS, pixel(leaves, 4, 4));
	}

	@ParameterizedTest
	@EnumSource(Format.class)
	void waterShadingBlendsTheBottomIntoTheWater(Format format) {
		LegacyTestChunks.Terrain terrain = (x, y, z) -> {
			Block base = LegacyTestChunks.flat(format, 55).blockAt(x, y, z);
			return base.equals(LegacyTestChunks.AIR) && y <= 62 ? LegacyTestChunks.WATER : base;
		};
		CompoundTag chunk = LegacyTestChunks.chunk(format, terrain, 1);
		RenderResult shaded = render(chunk, RenderSettings.DEFAULT);

		assertTrue(shaded.corruptedChunks().isEmpty());
		int pixel = pixel(shaded, 8, 8);
		assertEquals(0xFF, pixel >>> 24);
		assertNotEquals(GRASS_PLAINS, pixel);
		assertNotEquals(WATER_PLAINS, pixel, "the grass bottom at depth 7 shines through");
	}

	@ParameterizedTest
	@EnumSource(Format.class)
	void shadingKeepsEveryPixelOpaque(Format format) {
		CompoundTag chunk = LegacyTestChunks.chunk(format, (x, y, z) -> LegacyTestChunks.flat(format, 40 + (x + z) % 5)
				.blockAt(x, y, z), 1);
		for (RenderSettings settings : List.of(RenderSettings.DEFAULT,
				new RenderSettings(319, true, false, true, false, false))) {
			RenderResult result = render(chunk, settings);
			assertTrue(result.corruptedChunks().isEmpty());
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					assertEquals(0xFF, pixel(result, x, z) >>> 24);
				}
			}
		}
	}

	@ParameterizedTest
	@EnumSource(Format.class)
	void cavesViewShowsTheFloorOfTheFirstCave(Format format) {
		LegacyTestChunks.Terrain terrain = (x, y, z) -> {
			if (y > 80 || (y >= 40 && y <= 45)) {
				return LegacyTestChunks.AIR;
			}
			return y == 39 ? LegacyTestChunks.DIRT : LegacyTestChunks.STONE;
		};
		CompoundTag chunk = LegacyTestChunks.chunk(format, terrain, 1);
		RenderResult result = render(chunk, new RenderSettings(319, true, true, true, true, false));

		// the cave floor at y 39 is shaded by its altitude, as done for the caves view
		assertArea(PixelColors.shade(DIRT, (39 / 4) * 4), result);
	}

	@ParameterizedTest
	@EnumSource(Format.class)
	void layerViewDrawsOnlyTheLayerAtTheRenderHeight(Format format) {
		CompoundTag chunk = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		RenderSettings layer = new RenderSettings(70, true, true, true, false, true);

		assertArea(GRASS_PLAINS, render(chunk, layer));
		assertArea(DIRT, render(chunk, new RenderSettings(68, true, true, true, false, true)));
		// above the surface there are only transparent blocks
		assertArea(0, render(chunk, new RenderSettings(71, true, true, true, false, true)));
		// inside the section without block data
		assertArea(0, render(chunk, new RenderSettings(200, true, true, true, false, true)));
	}

	@Test
	void reducedScaleSamplesEverySecondBlock() {
		CompoundTag chunk = LegacyTestChunks.chunk(Format.PADDED, LegacyTestChunks.flat(Format.PADDED, 70), 1);
		RenderResult result = RENDERER.render(center(chunk), NO_SHADE, 2);

		assertEquals(256, result.size());
		for (int z = 0; z < 8; z++) {
			for (int x = 0; x < 8; x++) {
				assertEquals(GRASS_PLAINS, result.pixels()[(8 + z) * 256 + 8 + x]);
			}
		}
		assertEquals(0, result.pixels()[7 * 256 + 8]);
	}

	// ---------------------------------------------------------------- biomes

	@ParameterizedTest
	@EnumSource(value = Format.class, names = {"NUMERIC", "SPANNING_BYTE_BIOMES", "SPANNING_COLUMN_BIOMES"})
	void biomesOfColumnsAreIndexedByZAndX(Format format) {
		int[] biomes = new int[256];
		for (int i = 0; i < biomes.length; i++) {
			biomes[i] = (i / 16) % 2 == 0 ? 1 : 2;
		}
		RenderResult result = render(LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), biomes), NO_SHADE);

		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				assertEquals(z % 2 == 0 ? GRASS_PLAINS : GRASS_DESERT, pixel(result, x, z), "column " + x + "," + z);
			}
		}
	}

	@ParameterizedTest
	@EnumSource(value = Format.class, names = {"SPANNING_QUART_BIOMES", "PADDED", "PADDED_FROM_Y_MIN", "PADDED_21W15A"})
	void biomesOfQuartsAreIndexedByYZAndX(Format format) {
		int surface = 70;
		// the quart layer of the surface block, counted from the lowest block of the chunk
		int layer = (surface - format.yMin * 16) >> 2;
		int[] biomes = new int[format.biomeEntries()];
		for (int i = 0; i < biomes.length; i++) {
			int qx = i & 3;
			int qz = i >> 2 & 3;
			boolean surfaceLayer = i >> 4 == layer;
			biomes[i] = surfaceLayer && qx >= 2 && qz < 2 ? 2 : 1;
		}
		RenderResult result = render(LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, surface), biomes),
				NO_SHADE);

		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int expected = x >= 8 && z < 8 ? GRASS_DESERT : GRASS_PLAINS;
				assertEquals(expected, pixel(result, x, z), "column " + x + "," + z);
			}
		}
	}

	@ParameterizedTest
	@EnumSource(Format.class)
	void missingOrMismatchedBiomesFallBackToBiomeZero(Format format) {
		CompoundTag missing = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		missing.getCompound("Level").remove("Biomes");
		CompoundTag wrongLength = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		if (format.byteBiomes()) {
			wrongLength.getCompound("Level").putByteArray("Biomes", new byte[17]);
		} else if (format == Format.PADDED_FROM_Y_MIN) {
			// too short for the quart of the surface
			wrongLength.getCompound("Level").putIntArray("Biomes", new int[100]);
		} else {
			wrongLength.getCompound("Level").putIntArray("Biomes", new int[17]);
		}
		CompoundTag wrongType = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		wrongType.getCompound("Level").putString("Biomes", "plains");

		assertArea(GRASS_OCEAN, render(missing, NO_SHADE));
		assertArea(GRASS_OCEAN, render(wrongLength, NO_SHADE));
		assertArea(GRASS_OCEAN, render(wrongType, NO_SHADE));
	}

	@Test
	void biomeIdsOutsideTheByteRangeAreOcean() {
		int[] biomes = new int[256];
		Arrays.fill(biomes, 300);
		biomes[0] = -1;
		RenderResult result = render(LegacyTestChunks.chunk(Format.SPANNING_COLUMN_BIOMES,
				LegacyTestChunks.flat(Format.SPANNING_COLUMN_BIOMES, 70), biomes), NO_SHADE);

		assertArea(GRASS_OCEAN, result);
	}

	// ---------------------------------------------------------------- block decoding

	/** Index of the palette entry at a position of the decoding tests. */
	private static int paletteIndexAt(int x, int y, int z, int size) {
		return (x * 31 + z * 17 + y * 5 + (x ^ z) * 7) % size;
	}

	@ParameterizedTest
	@EnumSource(value = Format.class, names = {"SPANNING_BYTE_BIOMES", "SPANNING_COLUMN_BIOMES",
			"SPANNING_QUART_BIOMES", "PADDED", "PADDED_FROM_Y_MIN", "PADDED_21W15A"})
	void paletteIndicesAreDecodedForEveryPaletteSize(Format format) {
		RegionRenderer renderer = new RegionRenderer(LegacyTestChunks.testColors());
		// 4 bits per block up to 16 entries, 5 (12 per long) up to 32, 11 bits (5 per long) up to 2048
		int[] sizes = {2, 16, 17, 20, 33, 300, 1100};
		int[] heights = format.yMin == 0 ? new int[] {0, 15, 16, 70, 255} : new int[] {-64, -49, 0, 70, 319};
		for (int size : sizes) {
			List<Block> palette = LegacyTestChunks.testPalette(size);
			for (int y : heights) {
				int[] indices = new int[4096];
				for (int i = 0; i < indices.length; i++) {
					indices[i] = paletteIndexAt(i & 15, i >> 8, (i >> 4) & 15, size);
				}
				// the same voxel pattern in every section: the layer is selected by the section of the height
				ListTag sections = new ListTag();
				sections.add(LegacyTestChunks.paletteSection(format, Math.floorDiv(y, 16), palette, indices));
				CompoundTag chunk = LegacyTestChunks.wrap(format, sections, new int[format.biomeEntries()]);
				RenderResult result = renderer.render(center(chunk), new RenderSettings(y, false, false, false, false, true));

				assertTrue(result.corruptedChunks().isEmpty(), "palette of " + size + " at y " + y);
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						int expected = LegacyTestChunks.testColor(paletteIndexAt(x, Math.floorMod(y, 16), z, size));
						assertEquals(expected, pixel(result, x, z), "palette " + size + " y " + y + " at " + x + "," + z);
					}
				}
			}
		}
	}

	@Test
	void packedIndicesAreOnlyReadWithTheirOwnPacking() {
		// 20 entries need 5 bits: 64 / 5 = 12 indices per long (padded) against 4096 * 5 / 64 = 320 longs (spanning)
		List<Block> palette = LegacyTestChunks.testPalette(20);
		int[] indices = new int[4096];
		for (int i = 0; i < indices.length; i++) {
			indices[i] = i % 20;
		}
		ListTag spanning = new ListTag();
		spanning.add(LegacyTestChunks.paletteSection(Format.SPANNING_COLUMN_BIOMES, 0, palette, indices));
		CompoundTag spanningChunk = LegacyTestChunks.wrap(Format.SPANNING_COLUMN_BIOMES, spanning, new int[256]);
		ListTag padded = new ListTag();
		padded.add(LegacyTestChunks.paletteSection(Format.PADDED, 0, palette, indices));
		CompoundTag paddedChunk = LegacyTestChunks.wrap(Format.PADDED, padded, new int[1024]);

		assertEquals(320, spanning.getCompound(0).getLongArray("BlockStates").length);
		assertEquals(342, padded.getCompound(0).getLongArray("BlockStates").length);
		// a padded array in a 1.13 chunk, and the other way round, does not fit and is reported as corrupted
		paddedChunk.putInt("DataVersion", Format.SPANNING_COLUMN_BIOMES.dataVersion);
		spanningChunk.putInt("DataVersion", Format.PADDED.dataVersion);
		RenderSettings layer = new RenderSettings(0, false, false, false, false, true);
		assertMarker(render(paddedChunk, layer));
		assertMarker(render(spanningChunk, layer));
	}

	@Test
	void numericIdsAndDataAreDecoded() {
		RegionRenderer renderer = new RegionRenderer();
		ColorMapping mapping = ColorMappings.registry().get(Format.NUMERIC.dataVersion);
		Random random = new Random(7);
		for (int y : new int[] {0, 5, 15, 16, 255}) {
			Block[] voxels = new Block[4096];
			for (int i = 0; i < voxels.length; i++) {
				voxels[i] = new Block(random.nextInt(256), random.nextInt(16), "unused", Map.of());
			}
			ListTag sections = new ListTag();
			sections.add(LegacyTestChunks.numericSection(y >> 4, voxels));
			CompoundTag chunk = LegacyTestChunks.wrap(Format.NUMERIC, sections, new int[256]);
			RenderResult result = renderer.render(center(chunk), new RenderSettings(y, false, false, false, false, true));

			assertTrue(result.corruptedChunks().isEmpty());
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					Block block = voxels[(y & 15) * 256 + z * 16 + x];
					Tag tag = NumericColorMapping.blockTag(block.id() << 4 | block.data());
					int expected = mapping.isTransparent(tag) ? 0 : mapping.getRGB(tag, "0");
					assertEquals(expected, pixel(result, x, z), "block " + block.id() + ":" + block.data());
				}
			}
		}
	}

	@Test
	void idsAboveTheByteRangeComeFromTheAddArray() {
		Block mod = new Block(300, 0, "unused", Map.of());
		LegacyTestChunks.Terrain terrain = (x, y, z) -> y < 70 ? LegacyTestChunks.STONE : y == 70 ? mod : LegacyTestChunks.AIR;
		RenderResult result = render(LegacyTestChunks.chunk(Format.NUMERIC, terrain, 1), NO_SHADE);

		// id 300 has no colour in the table: black, and not the colour of id 44 that the low byte alone would give
		assertArea(0xFF000000, result);
	}

	@Test
	void chunksWithoutDataVersionAreRenderedLikeMinecraft19() {
		CompoundTag chunk = LegacyTestChunks.chunk(Format.NUMERIC, LegacyTestChunks.flat(Format.NUMERIC, 70), 1);
		chunk.remove("DataVersion");
		RenderResult plain = render(chunk, NO_SHADE);
		assertEquals(0, plain.unsupportedChunks());
		assertArea(GRASS_PLAINS, plain);

		// 15w32a stored the DataVersion in the level
		CompoundTag inLevel = chunk.copy();
		inLevel.getCompound("Level").putInt("DataVersion", 169);
		assertArea(GRASS_PLAINS, render(inLevel, NO_SHADE));
	}

	@ParameterizedTest
	@ValueSource(ints = {99, 1, 0, -1, Integer.MIN_VALUE})
	void dataVersionsBelowTheFirstRendererAreUnsupported(int dataVersion) {
		CompoundTag chunk = LegacyTestChunks.chunk(Format.NUMERIC, LegacyTestChunks.flat(Format.NUMERIC, 70), 1);
		chunk.putInt("DataVersion", dataVersion);
		RenderResult result = render(chunk, NO_SHADE);

		assertEquals(1, result.unsupportedChunks());
		assertArea(RegionRenderer.UNSUPPORTED_VERSION_COLOR, result);
	}

	// ---------------------------------------------------------------- 21w06a and the 0..255 layouts

	@Test
	void chunksStartingBelowZeroAreDrawnFromYPos() {
		Format format = Format.PADDED_FROM_Y_MIN;
		CompoundTag chunk = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, -20), 1);

		assertArea(GRASS_PLAINS, render(chunk, NO_SHADE));
		assertArea(STONE, render(chunk, new RenderSettings(-30, false, false, false, false, false)));
		assertArea(GRASS_PLAINS, render(chunk, new RenderSettings(-20, false, false, false, false, true)));
		int bedrock = ColorMappings.registry().get(format.dataVersion)
				.getRGB(LegacyTestChunks.blockTag(format, LegacyTestChunks.BEDROCK), "1");
		assertArea(bedrock, render(chunk, new RenderSettings(-64, false, false, false, false, true)));
	}

	@Test
	void sinceTwentyOneW15aChunksAreLimitedToZeroTo255Again() {
		Format format = Format.PADDED_FROM_Y_MIN;
		CompoundTag below = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, -20), 1);
		CompoundTag above = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		below.putInt("DataVersion", 2709);
		above.putInt("DataVersion", 2709);

		// the sections below y 0 are ignored, so the chunk with its surface at -20 shows nothing
		assertArea(0, render(below, NO_SHADE));
		// 1536 biome entries do not fit the 1024 of these versions, so the biome is 0 (ocean)
		assertArea(GRASS_OCEAN, render(above, NO_SHADE));
		below.putInt("DataVersion", 2708);
		assertArea(GRASS_PLAINS, render(below, NO_SHADE));
	}

	@Test
	void theLowestSectionDefaultsToMinusFourWithoutYPos() {
		Format format = Format.PADDED_FROM_Y_MIN;
		CompoundTag chunk = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, -20), 1);
		chunk.getCompound("Level").remove("yPos");

		assertArea(GRASS_PLAINS, render(chunk, NO_SHADE));
	}

	// ---------------------------------------------------------------- malformed data

	/** A damage to apply to the section of the chunk that holds the surface (y 64 to 79). */
	private record Damage(String name, Format format, Consumer<CompoundTag> apply) {
		@Override
		public String toString() {
			return name;
		}
	}

	private static CompoundTag surfaceSection(CompoundTag chunk) {
		for (CompoundTag section : LegacyTestChunks.sections(chunk).iterateType(CompoundTag.class)) {
			if (section.getInt("Y", 99) == 4) {
				return section;
			}
		}
		throw new IllegalStateException("no surface section");
	}

	private static List<Damage> damages() {
		List<Damage> damages = new ArrayList<>();
		for (Format format : EnumSet.allOf(Format.class)) {
			if (!format.palette) {
				damages.add(new Damage("Blocks too short", format, c -> surfaceSection(c).putByteArray("Blocks", new byte[4095])));
				damages.add(new Damage("Blocks too long", format, c -> surfaceSection(c).putByteArray("Blocks", new byte[4097])));
				damages.add(new Damage("Blocks as int array", format, c -> surfaceSection(c).putIntArray("Blocks", new int[4096])));
				damages.add(new Damage("Data too short", format, c -> surfaceSection(c).putByteArray("Data", new byte[2047])));
				damages.add(new Damage("Data as string", format, c -> surfaceSection(c).putString("Data", "x")));
				damages.add(new Damage("Add too short", format, c -> surfaceSection(c).putByteArray("Add", new byte[10])));
				continue;
			}
			damages.add(new Damage("empty palette", format, c -> surfaceSection(c).put("Palette", new ListTag())));
			damages.add(new Damage("palette is not a list", format, c -> surfaceSection(c).putInt("Palette", 3)));
			damages.add(new Damage("palette of strings", format, c -> {
				ListTag strings = new ListTag();
				strings.add(new Tag.StringTag("minecraft:stone"));
				surfaceSection(c).put("Palette", strings);
			}));
			damages.add(new Damage("BlockStates removed", format, c -> surfaceSection(c).remove("BlockStates")));
			damages.add(new Damage("BlockStates empty", format, c -> surfaceSection(c).putLongArray("BlockStates", new long[0])));
			damages.add(new Damage("BlockStates one long short", format, c -> {
				long[] states = surfaceSection(c).getLongArray("BlockStates");
				surfaceSection(c).putLongArray("BlockStates", Arrays.copyOf(states, states.length - 1));
			}));
			damages.add(new Damage("BlockStates too long", format, c -> {
				long[] states = surfaceSection(c).getLongArray("BlockStates");
				surfaceSection(c).putLongArray("BlockStates", Arrays.copyOf(states, states.length + 1));
			}));
			damages.add(new Damage("BlockStates as byte array", format, c -> surfaceSection(c).putByteArray("BlockStates", new byte[2048])));
			damages.add(new Damage("palette index out of range", format, c -> {
				long[] states = surfaceSection(c).getLongArray("BlockStates");
				Arrays.fill(states, -1L);
			}));
		}
		damages.add(new Damage("yPos too high", Format.PADDED_FROM_Y_MIN, c -> c.getCompound("Level").putInt("yPos", 500)));
		damages.add(new Damage("yPos too low", Format.PADDED_FROM_Y_MIN, c -> c.getCompound("Level").putInt("yPos", -500)));
		return damages;
	}

	@Test
	void malformedSectionsShowTheCorruptedMarker() {
		List<RenderSettings> modes = List.of(RenderSettings.DEFAULT, NO_SHADE,
				new RenderSettings(319, true, true, true, true, false),
				new RenderSettings(70, true, true, true, false, true),
				new RenderSettings(70, false, false, false, false, true));
		for (Damage damage : damages()) {
			CompoundTag chunk = LegacyTestChunks.chunk(damage.format(), LegacyTestChunks.flat(damage.format(), 70), 1);
			damage.apply().accept(chunk);
			for (RenderSettings mode : modes) {
				RenderResult result = assertDoesNotThrow(() -> render(chunk, mode), damage.name());
				assertEquals(List.of(CENTER), result.corruptedChunks(), damage.name());
				// shading changes the marker pixels at its edges, so the pattern is only compared without shading
				if (!mode.shade() || mode.renderLayerOnly()) {
					assertMarker(result);
				}
			}
		}
	}

	@ParameterizedTest
	@EnumSource(Format.class)
	void chunksWithoutUsableSectionsAreLeftTransparent(Format format) {
		CompoundTag noLevel = new CompoundTag();
		noLevel.putInt("DataVersion", format.dataVersion);
		CompoundTag notAList = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		notAList.getCompound("Level").put("Sections", new Tag.LongArrayTag(new long[2]));
		CompoundTag noSections = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		noSections.getCompound("Level").remove("Sections");
		CompoundTag intSections = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		ListTag ints = new ListTag();
		ints.add(new Tag.IntTag(1));
		intSections.getCompound("Level").put("Sections", ints);
		CompoundTag emptySections = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		emptySections.getCompound("Level").put("Sections", new ListTag());
		CompoundTag levelIsInt = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		levelIsInt.putInt("Level", 1);

		for (CompoundTag chunk : List.of(noLevel, notAList, noSections, intSections, emptySections, levelIsInt)) {
			for (RenderSettings settings : List.of(RenderSettings.DEFAULT, NO_SHADE,
					new RenderSettings(70, false, false, false, false, true),
					new RenderSettings(319, false, false, false, true, false))) {
				RenderResult result = render(chunk, settings);
				assertTrue(result.corruptedChunks().isEmpty());
				assertArea(0, result);
			}
		}
	}

	@ParameterizedTest
	@EnumSource(value = Format.class, names = {"SPANNING_BYTE_BIOMES", "SPANNING_COLUMN_BIOMES",
			"SPANNING_QUART_BIOMES", "PADDED", "PADDED_FROM_Y_MIN", "PADDED_21W15A"})
	void sectionsWithOnlyLightDataAreSkipped(Format format) {
		CompoundTag chunk = LegacyTestChunks.chunk(format, LegacyTestChunks.flat(format, 70), 1);
		CompoundTag lightOnly = new CompoundTag();
		lightOnly.putByte("Y", (byte) 17);
		lightOnly.putByteArray("SkyLight", new byte[2048]);
		LegacyTestChunks.sections(chunk).add(lightOnly);
		CompoundTag below = new CompoundTag();
		below.putByte("Y", (byte) -1);
		below.putByteArray("SkyLight", new byte[2048]);
		LegacyTestChunks.sections(chunk).add(below);

		RenderResult result = render(chunk, NO_SHADE);
		assertTrue(result.corruptedChunks().isEmpty());
		assertArea(GRASS_PLAINS, result);
	}

	@Test
	void aSingleEntryPaletteNeedsNoBlockStates() {
		for (Format format : List.of(Format.SPANNING_COLUMN_BIOMES, Format.PADDED)) {
			CompoundTag chunk = LegacyTestChunks.chunk(format, (x, y, z) -> y < 32 ? LegacyTestChunks.STONE
					: LegacyTestChunks.AIR, 1);
			// sections of one block: vanilla writes zeroed block states, other tools omit them
			CompoundTag withStates = chunk.copy();
			CompoundTag without = chunk.copy();
			for (CompoundTag section : LegacyTestChunks.sections(without).iterateType(CompoundTag.class)) {
				section.remove("BlockStates");
			}
			assertArea(STONE, render(withStates, NO_SHADE));
			assertArea(STONE, render(without, NO_SHADE));
		}
	}

	@Test
	void mutatedChunksNeverThrow() {
		Random random = new Random(20261027L);
		for (Format format : Format.values()) {
			CompoundTag base = LegacyTestChunks.chunk(format, (x, y, z) -> LegacyTestChunks.flat(format, 40 + (x * 3 + z) % 9)
					.blockAt(x, y, z), 1);
			for (int round = 0; round < 300; round++) {
				CompoundTag chunk = base.copy();
				int mutations = 1 + random.nextInt(4);
				for (int i = 0; i < mutations; i++) {
					mutate(chunk, random);
				}
				RenderSettings settings = new RenderSettings(random.nextInt(384) - 64, random.nextBoolean(),
						random.nextBoolean(), random.nextBoolean(), random.nextInt(4) == 0, random.nextInt(4) == 0);
				int scale = 1 << random.nextInt(5);
				RenderResult result = assertDoesNotThrow(() -> RENDERER.render(center(chunk), settings, scale));
				assertEquals(512 / scale, result.size());
			}
		}
	}

	private static void collect(Tag tag, List<CompoundTag> compounds, List<ListTag> lists) {
		if (tag instanceof CompoundTag compound) {
			compounds.add(compound);
			compound.entrySet().forEach(entry -> collect(entry.getValue(), compounds, lists));
		} else if (tag instanceof ListTag list) {
			lists.add(list);
			list.elements().forEach(element -> collect(element, compounds, lists));
		}
	}

	private static Tag randomTag(Random random) {
		int length = random.nextInt(5) == 0 ? random.nextInt(5000) : random.nextInt(8);
		return switch (random.nextInt(9)) {
			case 0 -> new Tag.IntTag(random.nextInt());
			case 1 -> new Tag.StringTag("x" + random.nextInt(9));
			case 2 -> new Tag.ByteTag((byte) random.nextInt());
			case 3 -> new Tag.ByteArrayTag(new byte[length]);
			case 4 -> new Tag.IntArrayTag(random.ints(length, -3, 400).toArray());
			case 5 -> new Tag.LongArrayTag(random.longs(length).toArray());
			case 6 -> new ListTag();
			case 7 -> new CompoundTag();
			default -> new Tag.LongTag(random.nextLong());
		};
	}

	private static void mutate(CompoundTag chunk, Random random) {
		List<CompoundTag> compounds = new ArrayList<>();
		List<ListTag> lists = new ArrayList<>();
		collect(chunk, compounds, lists);
		CompoundTag target = compounds.get(random.nextInt(compounds.size()));
		List<String> keys = new ArrayList<>(target.keySet());
		if (keys.isEmpty()) {
			target.put("Y", randomTag(random));
			return;
		}
		String key = keys.get(random.nextInt(keys.size()));
		switch (random.nextInt(5)) {
			case 0 -> target.remove(key);
			case 1, 2 -> target.put(key, randomTag(random));
			case 3 -> {
				Tag tag = target.get(key);
				if (tag instanceof Tag.LongArrayTag array && array.value().length > 0) {
					long[] copy = array.value().clone();
					copy[random.nextInt(copy.length)] = random.nextLong();
					target.putLongArray(key, random.nextBoolean() ? copy : Arrays.copyOf(copy, copy.length - 1));
				} else if (tag instanceof Tag.ByteArrayTag array && array.value().length > 0) {
					target.putByteArray(key, Arrays.copyOf(array.value(), random.nextInt(array.value().length)));
				} else if (tag instanceof Tag.IntArrayTag array && array.value().length > 0) {
					target.putIntArray(key, Arrays.copyOf(array.value(), random.nextInt(array.value().length)));
				} else if (!lists.isEmpty()) {
					lists.get(random.nextInt(lists.size())).clear();
				}
			}
			default -> {
				if (random.nextInt(4) == 0) {
					chunk.putInt("DataVersion", random.nextInt(3000));
				} else {
					target.putInt(key, random.nextInt(40) - 20);
				}
			}
		}
	}
}
