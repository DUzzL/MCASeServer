package de.mcaseserver.core.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.render.LegacyTestChunks.Block;
import de.mcaseserver.core.render.LegacyTestChunks.Format;
import de.mcaseserver.core.version.VersionRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Registry dispatch and the colour mappings for DataVersions 100 to 2833. */
class LegacyColorMappingsTest {
	private static final VersionRegistry<ColorMapping> MAPPINGS = ColorMappings.registry();
	private static final VersionRegistry<ChunkRenderer> RENDERERS = ChunkRenderers.registry();

	/** Minimum DataVersions of the renderers of the original ({@code @MCVersionImplementation}). */
	private static final int[] RENDERER_STEPS = {100, 1451, 1466, 2203, 2529, 2694, 2709, 2834, 2844, 5009};
	private static final List<Class<? extends ChunkRenderer>> RENDERER_CLASSES = List.of(ChunkRenderer_15w32a.class,
			ChunkRenderer_17w47a.class, ChunkRenderer_18w06a.class, ChunkRenderer_19w36a.class,
			ChunkRenderer_20w17a.class, ChunkRenderer_21w06a.class, ChunkRenderer_21w15a.class,
			ChunkRenderer_21w37a.class, ChunkRenderer_21w43a.class, ChunkRenderer_26_3_snapshot_7.class);

	/** Minimum DataVersions of the colour mappings of the original. */
	private static final int[] MAPPING_STEPS = {100, 1451, 1901, 2200, 2504, 2681, 2834};

	@Test
	void renderersAreRegisteredAtTheVersionsOfTheOriginal() {
		assertEquals(List.of(100, 1451, 1466, 2203, 2529, 2694, 2709, 2834, 2844, 5009),
				java.util.Arrays.stream(RENDERERS.minVersions()).boxed().toList());
		assertNull(RENDERERS.get(99));
		assertNull(RENDERERS.get(0));
		assertNull(RENDERERS.get(-1));
		for (int i = 0; i < RENDERER_STEPS.length; i++) {
			int min = RENDERER_STEPS[i];
			Class<? extends ChunkRenderer> expected = RENDERER_CLASSES.get(i);
			assertInstanceOf(expected, RENDERERS.get(min), "DataVersion " + min);
			assertSame(RENDERERS.get(min), RENDERERS.get(min + 1));
			if (i > 0) {
				assertInstanceOf(RENDERER_CLASSES.get(i - 1), RENDERERS.get(min - 1), "DataVersion " + (min - 1));
			}
		}
		// the renderer of 21w15a is a 20w17a renderer that is registered separately
		assertInstanceOf(ChunkRenderer_20w17a.class, RENDERERS.get(2709));
		assertNotSame(RENDERERS.get(2708), RENDERERS.get(2709));
		assertInstanceOf(ChunkRenderer_26_3_snapshot_7.class, RENDERERS.get(Integer.MAX_VALUE));
	}

	@Test
	void colourMappingsAreRegisteredAtTheVersionsOfTheOriginal() {
		for (int min : MAPPING_STEPS) {
			assertNotNull(MAPPINGS.get(min), "DataVersion " + min);
			assertSame(MAPPINGS.get(min), MAPPINGS.get(min + 1));
			if (min > 100) {
				assertNotSame(MAPPINGS.get(min - 1), MAPPINGS.get(min), "DataVersion " + min);
			}
		}
		assertNull(MAPPINGS.get(99));
		// every renderer has a mapping from the same DataVersion on
		for (int min : RENDERER_STEPS) {
			assertNotNull(MAPPINGS.get(min));
		}
	}

	@Test
	void preloadParsesTheLegacyTables() {
		ColorMappings.preload();
	}

	// ---------------------------------------------------------------- numeric ids

	private static Tag numeric(int id, int data) {
		return NumericColorMapping.blockTag(id << 4 | data);
	}

	@Test
	void numericBlocksHaveTheTableColours() {
		ColorMapping mapping = MAPPINGS.get(100);

		assertEquals(0xFF7D7D7D, mapping.getRGB(numeric(1, 0), "1"));
		assertEquals(0xFF997162, mapping.getRGB(numeric(1, 1), "1"), "granite");
		assertEquals(0xFF9A7D4D, mapping.getRGB(numeric(17, 0), "1"));
		assertEquals(0xFF665131, mapping.getRGB(numeric(17, 12), "1"));
		// a block with a colour in each data value
		assertEquals(0xFF2D1C0C, mapping.getRGB(numeric(17, 13), "1"));
	}

	@Test
	void numericBlocksAreTintedByTheBiomeTables() {
		ColorMapping mapping = MAPPINGS.get(100);

		// grass block 939393 with the grass tints of biome 1 (91bd59), 2 (bfb755) and 6 (6ac44e)
		assertEquals(0xFF536C33, mapping.getRGB(numeric(2, 0), "1"));
		assertEquals(0xFF6D6930, mapping.getRGB(numeric(2, 0), "2"));
		assertEquals(0xFF516A40, mapping.getRGB(numeric(2, 0), "0"));
		// the other grass-tinted ids: tall grass (31), double plant (175) and two ids of 1.9 plants
		for (int id : new int[] {31, 104, 105, 175}) {
			assertEquals(ColorTable.applyTint(0xFF000000 | rgb(id), 0xbfb755), mapping.getRGB(numeric(id, 0), "2"),
					"id " + id);
		}
		// leaves 878787 with the foliage tint 77ab2f; water b0b0b0 with the water tints
		assertEquals(0xFF3E5A18, mapping.getRGB(numeric(18, 0), "1"));
		assertEquals(0xFF2B519C, mapping.getRGB(numeric(9, 0), "1"));
		assertEquals(0xFF2B519C, mapping.getRGB(numeric(8, 3), "1"));
		assertEquals(0xFF425444, mapping.getRGB(numeric(9, 0), "6"));
		assertEquals(0xFF3E5A18, mapping.getRGB(numeric(18, 4), "1"), "decayable leaves");
	}

	/** Colour of the data value 0 of a grass-tinted id in {@code colors.csv}. */
	private static int rgb(int id) {
		return switch (id) {
			case 31 -> 0x7b4f19;
			case 175 -> 0xeac521;
			default -> 0x999999;
		};
	}

	@Test
	void numericBlocksWithoutTableEntryAreBlack() {
		ColorMapping mapping = MAPPINGS.get(100);

		assertEquals(0xFF000000, mapping.getRGB(numeric(54, 9), "1"), "a chest data value that does not exist");
		assertEquals(0xFF000000, mapping.getRGB(NumericColorMapping.blockTag(300 << 4), "1"));
		assertEquals(0xFF000000, mapping.getRGB(NumericColorMapping.blockTag(Integer.MAX_VALUE), "1"));
		assertEquals(0xFF000000, mapping.getRGB(new Tag.IntTag(-1), "1"));
		assertEquals(0xFF000000, mapping.getRGB(new CompoundTag(), "1"));
		assertEquals(0xFF000000, mapping.getRGB(new Tag.StringTag("minecraft:stone"), "1"));
	}

	@Test
	void numericBiomesOutsideTheTableAreOcean() {
		ColorMapping mapping = MAPPINGS.get(100);
		int ocean = mapping.getRGB(numeric(2, 0), "0");

		for (String biome : new String[] {"", null, "x", "-1", "256", "1000", "99999", "1x"}) {
			assertEquals(ocean, mapping.getRGB(numeric(2, 0), biome), String.valueOf(biome));
		}
		// ids without a line in the table use the plains tints of the original
		assertEquals(0xFF536C33, mapping.getRGB(numeric(2, 0), "200"));
	}

	@Test
	void numericBlockFlagsUseTheIdOnly() {
		ColorMapping mapping = MAPPINGS.get(100);
		for (int data = 0; data < 16; data++) {
			for (int id : new int[] {0, 166, 217}) {
				assertTrue(mapping.isTransparent(numeric(id, data)), "transparent " + id);
			}
			for (int id : new int[] {8, 9}) {
				assertTrue(mapping.isWater(numeric(id, data)), "water " + id);
			}
			for (int id : new int[] {18, 106, 161}) {
				assertTrue(mapping.isFoliage(numeric(id, data)), "foliage " + id);
			}
			assertFalse(mapping.isWaterlogged(numeric(9, data)));
		}
		assertFalse(mapping.isTransparent(numeric(1, 0)));
		assertFalse(mapping.isWater(numeric(10, 0)));
		assertFalse(mapping.isFoliage(numeric(161 + 1, 0)));
		assertFalse(mapping.isTransparent(new CompoundTag()));
		assertFalse(mapping.isFoliage(new Tag.StringTag("x")));
	}

	// ---------------------------------------------------------------- palettes

	private static Tag palette(Block block) {
		return LegacyTestChunks.blockTag(Format.SPANNING_COLUMN_BIOMES, block);
	}

	@ParameterizedTest
	@ValueSource(ints = {1451, 1519, 1901, 2200, 2504, 2681, 2833})
	void paletteBlocksHaveTheTableColours(int dataVersion) {
		ColorMapping mapping = MAPPINGS.get(dataVersion);

		assertEquals(0xFF7D7D7D, mapping.getRGB(palette(LegacyTestChunks.STONE), "1"));
		assertEquals(0xFF866043, mapping.getRGB(palette(LegacyTestChunks.DIRT), "1"));
		// grass block 939393 and water b0b0b0 with the tints of the numeric biome ids
		assertEquals(0xFF536C33, mapping.getRGB(palette(LegacyTestChunks.GRASS), "1"));
		assertEquals(0xFF6D6930, mapping.getRGB(palette(LegacyTestChunks.GRASS), "2"));
		assertEquals(0xFF2B519C, mapping.getRGB(palette(LegacyTestChunks.WATER), "1"));
		assertEquals(0xFF425444, mapping.getRGB(palette(LegacyTestChunks.WATER), "6"));
		// a block that is not in the table is white without fallback
		assertEquals(0xFFFFFFFF, mapping.getRGB(palette(Block.of(0, "mymod:ruby_block")), "1"));
	}

	@Test
	void leavesColoursFollowTheTableOfTheVersion() {
		assertEquals(0xFF3E5A18, MAPPINGS.get(1451).getRGB(palette(LegacyTestChunks.LEAVES), "1"));
		assertEquals(0xFF3E5A18, MAPPINGS.get(1900).getRGB(palette(LegacyTestChunks.LEAVES), "1"));
		assertEquals(0xFF42601A, MAPPINGS.get(1901).getRGB(palette(LegacyTestChunks.LEAVES), "1"));
		assertEquals(0xFF42601A, MAPPINGS.get(2833).getRGB(palette(LegacyTestChunks.LEAVES), "1"));
	}

	@Test
	void tintedBlocksInUnlistedBiomesAreBlackLikeInTheOriginal() {
		ColorMapping mapping = MAPPINGS.get(2230);

		// the tint cache of the original is a zero-filled array per biome id
		assertEquals(0xFF000000, mapping.getRGB(palette(LegacyTestChunks.GRASS), "250"));
		assertEquals(0xFF000000, mapping.getRGB(palette(LegacyTestChunks.GRASS), ""));
		assertEquals(0xFF000000, mapping.getRGB(palette(LegacyTestChunks.GRASS), null));
		// untinted blocks do not depend on the biome
		assertEquals(0xFF7D7D7D, mapping.getRGB(palette(LegacyTestChunks.STONE), "250"));
	}

	@Test
	void paletteBlockFlags() {
		for (int dataVersion : new int[] {1451, 1901, 2833}) {
			ColorMapping mapping = MAPPINGS.get(dataVersion);
			for (String id : List.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:barrier",
					"minecraft:structure_void")) {
				assertTrue(mapping.isTransparent(palette(Block.of(0, id))), id);
			}
			assertFalse(mapping.isTransparent(palette(LegacyTestChunks.STONE)));
			assertTrue(mapping.isWater(palette(LegacyTestChunks.WATER)));
			assertTrue(mapping.isWater(palette(Block.of(0, "minecraft:bubble_column"))));
			assertFalse(mapping.isWater(palette(LegacyTestChunks.STONE)));
			assertTrue(mapping.isFoliage(palette(LegacyTestChunks.LEAVES)));
			assertFalse(mapping.isFoliage(palette(LegacyTestChunks.GRASS)));

			Block waterlogged = new Block(0, 0, "minecraft:oak_slab", Map.of("type", "bottom", "waterlogged", "true"));
			Block dry = new Block(0, 0, "minecraft:oak_slab", Map.of("type", "bottom", "waterlogged", "false"));
			assertTrue(mapping.isWaterlogged(palette(waterlogged)));
			assertFalse(mapping.isWaterlogged(palette(dry)));
			assertFalse(mapping.isWaterlogged(palette(LegacyTestChunks.STONE)));
		}
	}

	@Test
	void paletteMappingsHandleUnexpectedTagsGracefully() {
		for (int dataVersion : new int[] {1451, 2833}) {
			ColorMapping mapping = MAPPINGS.get(dataVersion);
			for (Tag odd : List.of(new Tag.IntTag(3), new CompoundTag(), new Tag.StringTag("stone"))) {
				assertEquals(0xFFFFFFFF, mapping.getRGB(odd, "1"));
				assertFalse(mapping.isTransparent(odd));
				assertFalse(mapping.isWater(odd));
				assertFalse(mapping.isFoliage(odd));
				assertFalse(mapping.isWaterlogged(odd));
			}
		}
	}

	@Test
	void fallbackColoursApplyToLegacyPaletteTablesToo() {
		ColorMapping mapping = ColorMappings.registry(id -> id.equals("mymod:ruby_block") ? 0x00A01040 : 0).get(2230);

		assertEquals(0xFFA01040, mapping.getRGB(palette(Block.of(0, "mymod:ruby_block")), "1"));
		assertEquals(0xFF7D7D7D, mapping.getRGB(palette(LegacyTestChunks.STONE), "1"));
		assertEquals(0xFFFFFFFF, mapping.getRGB(palette(Block.of(0, "mymod:other")), "1"));
	}
}
