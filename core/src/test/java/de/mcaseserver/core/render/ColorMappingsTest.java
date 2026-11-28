package de.mcaseserver.core.render;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.render.TestChunks.Block;
import de.mcaseserver.core.render.TestChunks.Layout;
import de.mcaseserver.core.version.VersionRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ColorMappingsTest {
	private static final VersionRegistry<ColorMapping> REGISTRY = ColorMappings.registry();

	/** One data version per step of the colour mapping registry, and one in the middle of each range. */
	private static final int[] STEPS = {100, 1451, 1901, 2200, 2504, 2681, 2834, 3080, 3207, 3940, 4536, 4764, 4883,
			4998, 5009};

	private static Tag block(int dataVersion, Block block) {
		return TestChunks.blockTag(dataVersion >= 5009 ? Layout.COMPACT : Layout.ROOT, block);
	}

	@Test
	void registersAllStepsFrom100() {
		assertEquals(STEPS.length, REGISTRY.size());
		assertEquals(java.util.Arrays.stream(STEPS).boxed().toList(),
				java.util.Arrays.stream(REGISTRY.minVersions()).boxed().toList());
		assertNull(REGISTRY.get(99));
		assertNotNull(REGISTRY.get(100));
		assertNotNull(REGISTRY.get(2833));
		assertNotNull(REGISTRY.get(6000));
	}

	@Test
	void preloadParsesEveryBundledTable() {
		assertDoesNotThrow(ColorMappings::preload);
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 2900, 3080, 3207, 3940, 4536, 4764, 4883, 4998, 5009, 5023})
	void knownBlocksHaveTheTableColours(int dataVersion) {
		ColorMapping mapping = REGISTRY.get(dataVersion);

		assertEquals(0xFF7D7D7D, mapping.getRGB(block(dataVersion, TestChunks.STONE), ""));
		// grass block is grey in the table and tinted with the plains grass colour
		int plains = mapping.getRGB(block(dataVersion, TestChunks.GRASS), "minecraft:plains");
		assertEquals(0xFF536C33, plains);
		assertEquals(plains, mapping.getRGB(block(dataVersion, TestChunks.GRASS), ""), "unknown biome uses plains");
		assertEquals(plains, mapping.getRGB(block(dataVersion, TestChunks.GRASS), "mymod:unknown"));
		assertNotEquals(plains, mapping.getRGB(block(dataVersion, TestChunks.GRASS), "minecraft:desert"));
		assertEquals(0xFF2B519C, mapping.getRGB(block(dataVersion, TestChunks.WATER), "minecraft:plains"));
	}

	@ParameterizedTest
	@ValueSource(ints = {2834, 4998, 5009})
	void blockFlags(int dataVersion) {
		ColorMapping mapping = REGISTRY.get(dataVersion);
		for (String id : List.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:barrier",
				"minecraft:light", "minecraft:structure_void")) {
			assertTrue(mapping.isTransparent(block(dataVersion, Block.of(id))), id);
		}
		assertFalse(mapping.isTransparent(block(dataVersion, TestChunks.STONE)));
		assertTrue(mapping.isWater(block(dataVersion, TestChunks.WATER)));
		assertTrue(mapping.isWater(block(dataVersion, Block.of("minecraft:bubble_column"))));
		assertFalse(mapping.isWater(block(dataVersion, TestChunks.STONE)));
		assertTrue(mapping.isFoliage(block(dataVersion, Block.of("minecraft:oak_leaves"))));
		assertFalse(mapping.isFoliage(block(dataVersion, TestChunks.GRASS)));

		assertTrue(mapping.isWaterlogged(block(dataVersion, TestChunks.WATERLOGGED_SLAB)));
		assertFalse(mapping.isWaterlogged(block(dataVersion, TestChunks.STONE)));
		Block dry = new Block("minecraft:oak_slab", Map.of("type", "bottom", "waterlogged", "false"));
		assertFalse(mapping.isWaterlogged(block(dataVersion, dry)));
	}

	@Test
	void unexpectedTagsAreHandledGracefully() {
		for (int dataVersion : new int[] {2834, 5009}) {
			ColorMapping mapping = REGISTRY.get(dataVersion);
			for (Tag odd : List.of(new Tag.IntTag(3), new CompoundTag(), new Tag.StringTag("stone"))) {
				assertEquals(0xFFFFFFFF, mapping.getRGB(odd, ""));
				assertFalse(mapping.isTransparent(odd));
				assertFalse(mapping.isWater(odd));
				assertFalse(mapping.isFoliage(odd));
				assertFalse(mapping.isWaterlogged(odd));
			}
		}
	}

	@Test
	void compactLayoutAcceptsAllIdForms() {
		ColorMapping mapping = REGISTRY.get(5009);
		CompoundTag withEmptyKey = new CompoundTag();
		withEmptyKey.putString("", "minecraft:stone");
		CompoundTag withId = new CompoundTag();
		withId.putString("id", "minecraft:stone");
		Tag string = new Tag.StringTag("minecraft:stone");
		assertEquals(0xFF7D7D7D, mapping.getRGB(withEmptyKey, ""));
		assertEquals(0xFF7D7D7D, mapping.getRGB(withId, ""));
		assertEquals(0xFF7D7D7D, mapping.getRGB(string, ""));
		CompoundTag air = new CompoundTag();
		air.putString("", "minecraft:air");
		assertTrue(mapping.isTransparent(air));
	}

	@Test
	void blocksWithoutTableEntryAreWhiteWithoutFallback() {
		Tag unknown = block(5009, Block.of("mymod:ruby_block"));
		assertEquals(0xFFFFFFFF, REGISTRY.get(5009).getRGB(unknown, ""));
		assertEquals(0xFFFFFFFF, ColorMappings.registry(FallbackColors.NONE).get(5009).getRGB(unknown, ""));
	}

	@Test
	void fallbackIsOnlyAskedForBlocksWithoutTableEntry() {
		List<String> asked = new ArrayList<>();
		FallbackColors fallback = id -> {
			asked.add(id);
			return id.equals("mymod:ruby_block") ? 0x00A01040 : 0;
		};
		for (int dataVersion : new int[] {2834, 5009}) {
			asked.clear();
			ColorMapping mapping = ColorMappings.registry(fallback).get(dataVersion);

			assertEquals(0xFFA01040, mapping.getRGB(block(dataVersion, Block.of("mymod:ruby_block")), ""));
			assertEquals(List.of("mymod:ruby_block"), asked);

			// known blocks never reach the fallback, tinted or not
			assertEquals(0xFF7D7D7D, mapping.getRGB(block(dataVersion, TestChunks.STONE), ""));
			assertEquals(0xFF536C33, mapping.getRGB(block(dataVersion, TestChunks.GRASS), "minecraft:plains"));
			assertEquals(List.of("mymod:ruby_block"), asked);

			// a fallback that does not know the block yields the original white
			assertEquals(0xFFFFFFFF, mapping.getRGB(block(dataVersion, Block.of("mymod:other")), ""));
			assertEquals(List.of("mymod:ruby_block", "mymod:other"), asked);
		}
	}

	@Test
	void regionRendererUsesTheFallbackForUnknownBlocks() {
		TestChunks.Terrain base = TestChunks.flat(70);
		Block ruby = Block.of("mymod:ruby_block");
		TestChunks.Terrain terrain = (x, y, z) -> y == 70 ? ruby : base.blockAt(x, y, z);
		var chunk = TestChunks.chunk(Layout.COMPACT, terrain);
		RenderSettings noShade = new RenderSettings(319, false, false, false, false, false);
		java.util.function.IntFunction<de.mcaseserver.core.region.ChunkReadResult> source = index -> index == 33
				? new de.mcaseserver.core.region.ChunkReadResult.Decoded(chunk,
						de.mcaseserver.core.region.CompressionType.ZLIB, false, 0)
				: new de.mcaseserver.core.region.ChunkReadResult.Absent();

		int pixel = 24 * 512 + 24;
		assertEquals(0xFFFFFFFF, new RegionRenderer().render(source, noShade).pixels()[pixel]);
		RegionRenderer withFallback = new RegionRenderer(id -> id.equals("mymod:ruby_block") ? 0xFF112233 : 0);
		assertEquals(0xFF112233, withFallback.render(source, noShade).pixels()[pixel]);
	}
}
