package de.mcaseserver.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.ChunkAccessors;
import de.mcaseserver.core.chunk.ChunkData;
import de.mcaseserver.core.chunk.ChunkUnavailableException;
import de.mcaseserver.core.chunk.SimpleChunkData;
import de.mcaseserver.core.filter.FilterContext.PlayerPoint;
import de.mcaseserver.core.filter.FilterTestChunks.PaletteStyle;
import de.mcaseserver.core.filter.FilterTestChunks.Spec;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Evaluates every filter type on hand-built chunks of the supported layouts. */
class FilterEvaluationTest {
	private static final FilterContext NO_CONTEXT = FilterContext.EMPTY;

	private static Filter.Outcome outcome(String query, ChunkData data, FilterContext context) {
		try {
			return FilterParser.parse(query).evaluate(data, context);
		} catch (FilterParseException e) {
			throw new AssertionError(query, e);
		}
	}

	private static boolean matches(String query, ChunkData data) {
		return outcome(query, data, NO_CONTEXT).matched();
	}

	private static Spec fullSpec(int dataVersion, PaletteStyle style) {
		return FilterTestChunks.spec(dataVersion, 7, -3).style(style)
				.blocks("minecraft:stone", "minecraft:grass_block", "minecraft:oak_log")
				.biomes("minecraft:plains", "minecraft:desert")
				.references("minecraft:village", "minecraft:igloo")
				.starts("minecraft:village", "minecraft:mineshaft")
				.entities("minecraft:zombie", "minecraft:pig", "minecraft:zombie")
				.blockEntities(2)
				.protoEntities(3);
	}

	/** DataVersion and palette style of every layout that supports block data. */
	static List<Object[]> blockDataEras() {
		return List.of(
				new Object[] {FilterTestChunks.DV_21W37A, PaletteStyle.NAME},
				new Object[] {FilterTestChunks.DV_1_18, PaletteStyle.NAME},
				new Object[] {FilterTestChunks.DV_1_21, PaletteStyle.NAME},
				new Object[] {5008, PaletteStyle.NAME},
				new Object[] {5009, PaletteStyle.STRING},
				new Object[] {FilterTestChunks.DV_26_3, PaletteStyle.STRING},
				new Object[] {FilterTestChunks.DV_26_3, PaletteStyle.EMPTY_KEY},
				new Object[] {FilterTestChunks.DV_26_3, PaletteStyle.ID});
	}

	@ParameterizedTest
	@MethodSource("blockDataEras")
	void everyFilterOnEveryBlockDataLayout(int dataVersion, PaletteStyle style) {
		Spec spec = fullSpec(dataVersion, style);
		ChunkData data = spec.data().timestamp(1234).compression(CompressionType.ZLIB, false).build();
		boolean flat = !spec.levelWrapped();

		assertTrue(matches("DataVersion = " + dataVersion, data));
		assertTrue(matches("DataVersion >= " + dataVersion + " AND DataVersion < " + (dataVersion + 1), data));
		assertFalse(matches("DataVersion != " + dataVersion, data));
		assertTrue(matches("InhabitedTime = 100", data));
		assertTrue(matches("InhabitedTime > \"4 seconds\" AND InhabitedTime < \"6 seconds\"", data));
		assertTrue(matches("LastUpdate = 200", data));
		assertTrue(matches("LightPopulated = 1", data));
		assertFalse(matches("LightPopulated = 0", data));
		assertTrue(matches("xPos = 7 AND zPos = -3 AND zPos < 0", data));
		assertFalse(matches("xPos = 8", data));
		assertTrue(matches("Timestamp = 1234", data));
		assertTrue(matches("Compression = ZLIB", data));

		assertEquals(flat, matches("yPos = -4", data));
		assertFalse(matches("yPos != -4", data));
		assertEquals(flat, matches("yPos < 0", data));

		assertTrue(matches("Status = full", data));
		assertTrue(matches("Status = minecraft:full", data));
		assertTrue(matches("Status != empty", data));
		assertFalse(matches("Status = empty", data));

		assertTrue(matches("Palette contains minecraft:stone", data));
		assertTrue(matches("Palette contains \"stone,minecraft:oak_log\"", data));
		assertFalse(matches("Palette contains \"stone,dirt\"", data));
		assertTrue(matches("Palette !contains \"stone,dirt\"", data));
		assertTrue(matches("Palette intersects \"dirt,grass_block\"", data));
		assertFalse(matches("Palette intersects \"dirt,sand\"", data));
		assertTrue(matches("Palette = \"stone,grass_block,oak_log\"", data));
		assertTrue(matches("Palette = \"oak_log,grass_block,stone\"", data));
		assertFalse(matches("Palette = \"stone,grass_block\"", data));
		assertTrue(matches("Palette != \"stone,grass_block\"", data));
		assertFalse(matches("Palette != \"stone,grass_block,oak_log\"", data));

		assertTrue(matches("Biome contains minecraft:desert", data));
		assertTrue(matches("Biome contains \"plains,desert\"", data));
		assertFalse(matches("Biome contains \"plains,snowy_taiga\"", data));
		assertTrue(matches("Biome intersects \"snowy_taiga,plains\"", data));
		assertTrue(matches("Biome !contains \"snowy_taiga\"", data));

		// structures are judged by their references, not by their starts
		assertTrue(matches("Structures contains village", data));
		assertTrue(matches("Structures contains \"village,igloo\"", data));
		assertFalse(matches("Structures contains mineshaft", data));
		assertTrue(matches("Structures intersects \"mineshaft,igloo\"", data));
		assertTrue(matches("Structures !contains mineshaft", data));
		assertFalse(matches("Structures contains \"'minecraft:empty_reference'\"", data));

		assertTrue(matches("Entities contains \"zombie,pig\"", data));
		assertFalse(matches("Entities contains skeleton", data));
		assertTrue(matches("Entities intersects \"skeleton,pig\"", data));
		assertTrue(matches("Entities !contains skeleton", data));
		assertTrue(matches("#Entities = 3", data));
		assertTrue(matches("#TileEntities = 2", data));
		assertTrue(matches("#TileEntities > 1 AND #TileEntities <= 2", data));
		assertEquals(flat, matches("#ProtoEntities = 3", data));
		assertEquals(!flat, matches("#ProtoEntities = 0", data));
	}

	@Test
	void structureStartsAreAvailableThroughTheAccessor() {
		Spec spec = fullSpec(FilterTestChunks.DV_1_21, PaletteStyle.NAME);
		ChunkData data = spec.data().build();
		var accessor = ChunkAccessors.forChunk(data);
		assertEquals(Set.of("minecraft:village", "minecraft:mineshaft"), accessor.structureStarts(data));
		assertEquals(Set.of("minecraft:village", "minecraft:igloo"), accessor.structureReferences(data));
		assertEquals(Set.of("minecraft:stone", "minecraft:grass_block", "minecraft:oak_log"),
				accessor.blockNames(data));
	}

	@Test
	void paletteKeyDependsOnDataVersion() {
		// a 26.3 chunk read with the old key finds nothing and the other way round
		ChunkData modern = fullSpec(FilterTestChunks.DV_26_3, PaletteStyle.NAME).data().build();
		assertFalse(matches("Palette contains stone", modern));
		ChunkData old = fullSpec(FilterTestChunks.DV_1_21, PaletteStyle.ID).data().build();
		assertFalse(matches("Palette contains stone", old));
		assertTrue(matches("Palette contains stone", fullSpec(5009, PaletteStyle.ID).data().build()));
		assertTrue(matches("Palette contains stone", fullSpec(5008, PaletteStyle.NAME).data().build()));
	}

	@Test
	void statusNamespaceIsIgnoredOnBothSides() {
		ChunkData namespaced = fullSpec(FilterTestChunks.DV_1_21, PaletteStyle.NAME).status("minecraft:full").data()
				.build();
		ChunkData plain = fullSpec(FilterTestChunks.DV_1_18, PaletteStyle.NAME).status("full").data().build();
		for (ChunkData data : List.of(namespaced, plain)) {
			assertTrue(matches("Status = full", data));
			assertTrue(matches("Status = minecraft:full", data));
			assertTrue(matches("Status != features", data));
		}
		ChunkData custom = fullSpec(FilterTestChunks.DV_1_21, PaletteStyle.NAME).status("mymod:special").data().build();
		assertTrue(matches("Status = \"'mymod:special'\"", custom));
		assertFalse(matches("Status = full", custom));
		// 26.4 is announced to store the status in lower case
		CompoundTag lowerCase = fullSpec(FilterTestChunks.DV_26_3, PaletteStyle.STRING).region();
		lowerCase.remove("Status");
		lowerCase.putString("status", "minecraft:full");
		assertTrue(matches("Status = full", SimpleChunkData.at(7, -3).region(lowerCase).build()));
	}

	@Test
	void missingTagsUseTheDefaultsOfTheOriginal() {
		CompoundTag root = new CompoundTag();
		root.putInt("DataVersion", FilterTestChunks.DV_26_3);
		ChunkData bare = SimpleChunkData.at(0, 0).region(root).build();
		assertTrue(matches("InhabitedTime = 0 AND LastUpdate = 0 AND LightPopulated = 0", bare));
		assertTrue(matches("#Entities = 0 AND #TileEntities = 0 AND #ProtoEntities = 0", bare));
		assertFalse(matches("Palette contains stone", bare));
		assertTrue(matches("Palette !contains stone", bare));
		assertFalse(matches("Palette = stone", bare));
		assertFalse(matches("Status = full", bare));
		assertTrue(matches("Status != full", bare));
		assertFalse(matches("yPos = 0", bare));
		assertFalse(matches("yPos != 0", bare));

		// no DataVersion at all: neither equal nor different
		ChunkData noVersion = SimpleChunkData.at(0, 0).region(new CompoundTag()).build();
		assertFalse(matches("DataVersion = 0", noVersion));
		assertFalse(matches("DataVersion != 0", noVersion));
		assertFalse(matches("DataVersion < 100", noVersion));
		assertTrue(matches("xPos = 0", noVersion));
	}

	@Test
	void chunkWithoutRegionPartOnlyHasTheCoordinate() {
		ChunkData none = SimpleChunkData.at(4, 5).build();
		assertTrue(matches("xPos = 4 AND zPos = 5", none));
		assertFalse(matches("Palette contains stone", none));
		assertFalse(matches("DataVersion = 5023", none));
		assertTrue(matches("Border > 8", none));
	}

	// ---- chunks before DataVersion 2834 ----

	@Test
	void legacyChunksSupportTheLevelFieldsButNotPalettes() {
		Spec legacy = FilterTestChunks.spec(FilterTestChunks.DV_1_12, 7, -3).entities("Zombie", "minecraft:pig")
				.blockEntities(4).inhabitedTime(555).lastUpdate(666).light(1);
		ChunkData data = legacy.data().build();
		assertTrue(matches("DataVersion = 1343", data));
		assertTrue(matches("InhabitedTime = 555 AND LastUpdate = 666", data));
		assertTrue(matches("LightPopulated = 1", data));
		assertTrue(matches("xPos = 7 AND zPos = -3", data));
		assertTrue(matches("#TileEntities = 4", data));
		assertTrue(matches("#Entities = 2", data));
		assertTrue(matches("Entities contains minecraft:pig", data));
		assertTrue(matches("Entities contains \"'Zombie'\"", data));
		assertFalse(matches("Entities contains zombie", data));
		// 1.12 has no generation status
		assertFalse(matches("Status = full", data));
		assertTrue(matches("Status != full", data));
		assertFalse(matches("yPos = -4", data));

		for (String query : List.of("Palette contains stone", "Palette !contains stone", "Palette = stone",
				"Palette != stone", "Biome contains plains", "Biome !contains plains", "Structures contains village",
				"Structures !contains village")) {
			Filter.Outcome o = outcome(query, data, NO_CONTEXT);
			assertFalse(o.matched(), query);
			assertTrue(o.unsupported(), query);
		}
	}

	@Test
	void unsupportedChunksNeverMatchEvenWhenNegatedOrOrdered() {
		ChunkData legacy = FilterTestChunks.spec(FilterTestChunks.DV_1_13, 7, -3).data().build();
		Filter.Outcome negated = outcome("!(Palette contains stone)", legacy, NO_CONTEXT);
		assertFalse(negated.matched());
		assertTrue(negated.unsupported());
		// the unsupported leaf decides the chunk although another branch would match
		Filter.Outcome or = outcome("Palette contains stone OR xPos = 7", legacy, NO_CONTEXT);
		assertFalse(or.matched());
		assertTrue(or.unsupported());
		// leaves that are skipped by short-circuit evaluation do not flag the chunk
		Filter.Outcome shortCircuit = outcome("xPos = 7 OR Palette contains stone", legacy, NO_CONTEXT);
		assertTrue(shortCircuit.matched());
		assertFalse(shortCircuit.unsupported());
		Filter.Outcome skippedAnd = outcome("xPos = 99 AND Palette contains stone", legacy, NO_CONTEXT);
		assertFalse(skippedAnd.matched());
		assertFalse(skippedAnd.unsupported());
		// 1.13 stores a status and no light flag
		assertTrue(matches("Status = full AND LightPopulated = 0", legacy));
	}

	@Test
	void layoutBoundariesFollowTheDataVersion() {
		// 1.17 snapshot range: entities already in their own file, still Level layout, no block data
		Spec spec = FilterTestChunks.spec(FilterTestChunks.DV_1_17_ENTITIES, 1, 1).entities("minecraft:cow");
		ChunkData data = spec.data().build();
		assertTrue(matches("Entities contains cow AND #Entities = 1", data));
		assertTrue(outcome("Biome contains plains", data, NO_CONTEXT).unsupported());
		// the same chunk without the entities file has no entities, it is not read from the region chunk
		ChunkData withoutFile = SimpleChunkData.at(1, 1).region(spec.region()).build();
		assertTrue(matches("#Entities = 0", withoutFile));

		assertEquals(0, ChunkAccessors.registry().minVersions()[0]);
		assertFalse(ChunkAccessors.forDataVersion(2833).supportsBlockData());
		assertTrue(ChunkAccessors.forDataVersion(2834).supportsBlockData());
		assertTrue(ChunkAccessors.forDataVersion(5023).supportsStructures());
		assertSame(ChunkAccessors.forDataVersion(0), ChunkAccessors.forDataVersion(-5));
	}

	@Test
	void accessorDispatchUsesEntitiesChunkWhenThereIsNoRegionChunk() {
		Spec spec = FilterTestChunks.spec(FilterTestChunks.DV_26_3, 0, 0).entities("minecraft:pig");
		ChunkData onlyEntities = SimpleChunkData.at(0, 0).entities(spec.entitiesRoot()).build();
		assertEquals(FilterTestChunks.DV_26_3, ChunkAccessors.effectiveDataVersion(onlyEntities));
		assertTrue(matches("Entities contains pig", onlyEntities));
	}

	// ---- header and context based filters ----

	@Test
	void compressionChecksAllPresentParts() {
		ChunkCoord c = new ChunkCoord(0, 0);
		ChunkData none = SimpleChunkData.at(c).build();
		assertFalse(matches("Compression = ZLIB", none));
		assertTrue(matches("Compression != ZLIB", none));

		ChunkData zlib = SimpleChunkData.at(c).compression(CompressionType.ZLIB, false).build();
		assertTrue(matches("Compression = ZLIB", zlib));
		assertFalse(matches("Compression = GZIP", zlib));
		assertFalse(matches("Compression = \"ZLIB_EXT\"", zlib));
		assertTrue(matches("Compression != LZ4", zlib));

		ChunkData allThree = SimpleChunkData.at(c).compression(CompressionType.LZ4, false)
				.compression(CompressionType.LZ4, false).compression(CompressionType.LZ4, false).build();
		assertTrue(matches("Compression = LZ4", allThree));

		ChunkData mixed = SimpleChunkData.at(c).compression(CompressionType.LZ4, false)
				.compression(CompressionType.ZLIB, false).build();
		assertFalse(matches("Compression = LZ4", mixed));
		assertFalse(matches("Compression = ZLIB", mixed));
		assertTrue(matches("Compression != LZ4", mixed));

		ChunkData external = SimpleChunkData.at(c).compression(CompressionType.GZIP, true).build();
		assertTrue(matches("Compression = \"GZIP_EXT\"", external));
		assertFalse(matches("Compression = GZIP", external));
		ChunkData uncompressed = SimpleChunkData.at(c).compression(CompressionType.NONE, false).build();
		assertTrue(matches("Compression = UNCOMPRESSED", uncompressed));

		ChunkData custom = SimpleChunkData.at(c).compression(CompressionType.CUSTOM, false).build();
		for (CompressionFilter.Kind kind : CompressionFilter.Kind.values()) {
			assertFalse(matches("Compression = \"" + kind.name() + "\"", custom));
		}
	}

	@Test
	void headerOnlyFiltersDoNotTouchTheNbt() {
		ChunkData trap = new ChunkData() {
			@Override
			public ChunkCoord coord() {
				return new ChunkCoord(3, 4);
			}

			@Override
			public int timestamp() {
				return 77;
			}

			@Override
			public List<StoredCompression> storedCompressions() {
				return List.of(new StoredCompression(CompressionType.ZLIB, false));
			}

			@Override
			public CompoundTag region() {
				throw new ChunkUnavailableException("must not be read");
			}

			@Override
			public CompoundTag entities() {
				throw new ChunkUnavailableException("must not be read");
			}

			@Override
			public CompoundTag poi() {
				throw new ChunkUnavailableException("must not be read");
			}

			@Override
			public boolean chunkGenerated(int chunkX, int chunkZ) {
				return false;
			}
		};
		assertTrue(matches("xPos = 3 AND zPos = 4 AND Timestamp = 77 AND Compression = ZLIB", trap));
		assertTrue(matches("Circle contains \"3;4;0\" AND Selection != nothing", trap));
		assertThrows(ChunkUnavailableException.class, () -> matches("DataVersion = 1", trap));
		assertThrows(ChunkUnavailableException.class, () -> matches("Palette contains stone", trap));
		assertThrows(ChunkUnavailableException.class, () -> matches("#Entities = 0", trap));
	}

	@Test
	void borderCountsMissingNeighbours() {
		Spec full = FilterTestChunks.spec(FilterTestChunks.DV_26_3, 10, 10);
		// all neighbours but the north west and the east one exist
		Set<ChunkCoord> present = Set.of(new ChunkCoord(10, 9), new ChunkCoord(11, 9), new ChunkCoord(9, 10),
				new ChunkCoord(9, 11), new ChunkCoord(10, 11), new ChunkCoord(11, 11));
		ChunkData data = full.data().generated((x, z) -> present.contains(new ChunkCoord(x, z))).build();
		assertTrue(matches("Border = 2", data));
		assertFalse(matches("Border = 1", data));
		assertTrue(matches("Border > 0 AND Border <= 8", data));

		ChunkData surrounded = full.data().generated((x, z) -> true).build();
		assertTrue(matches("Border = 0", surrounded));
		ChunkData alone = full.data().generated((x, z) -> false).build();
		assertTrue(matches("Border = 8", alone));

		// chunks that are not fully generated count as 9, even if all neighbours exist
		ChunkData partial = FilterTestChunks.spec(FilterTestChunks.DV_26_3, 10, 10).status("minecraft:features").data()
				.generated((x, z) -> true).build();
		assertTrue(matches("Border > 8", partial));
		assertFalse(matches("Border = 0", partial));
		// the status of old worlds counts as well
		ChunkData oldFull = FilterTestChunks.spec(FilterTestChunks.DV_1_13, 10, 10).status("full").data()
				.generated((x, z) -> true).build();
		assertTrue(matches("Border = 0", oldFull));
	}

	@Test
	void circleUsesTheSlotCoordinate() {
		assertTrue(matches("Circle contains \"0;0;5\"", SimpleChunkData.at(3, 4).build()));
		assertFalse(matches("Circle contains \"0;0;5\"", SimpleChunkData.at(4, 4).build()));
		assertTrue(matches("Circle contains \"0;0;5,100;100;0\"", SimpleChunkData.at(100, 100).build()));
		assertFalse(matches("Circle contains \"0;0;0\"", SimpleChunkData.at(1, 0).build()));
		assertTrue(matches("Circle contains \"0;0;0\"", SimpleChunkData.at(0, 0).build()));
		assertTrue(matches("Circle !contains \"0;0;5\"", SimpleChunkData.at(4, 4).build()));
		// the NBT position tags are not used
		CompoundTag moved = FilterTestChunks.spec(FilterTestChunks.DV_26_3, 500, 500).region();
		assertTrue(matches("Circle contains \"0;0;5\"", SimpleChunkData.at(1, 1).region(moved).build()));
		assertTrue(matches("xPos = 1 AND zPos = 1", SimpleChunkData.at(1, 1).region(moved).build()));
	}

	@Test
	void playerFiltersUseTheContext() {
		FilterContext context = new FilterContext("minecraft:overworld",
				List.of(PlayerPoint.ofBlock("minecraft:overworld", 100, -50), PlayerPoint.ofBlock("0", -1, -1),
						PlayerPoint.ofBlock("minecraft:the_nether", 0, 0)),
				List.of(PlayerPoint.ofBlock("minecraft:overworld", 1000, 1000)), Map.of());
		ChunkData player = SimpleChunkData.at(6, -4).build();
		ChunkData otherPlayer = SimpleChunkData.at(-1, -1).build();
		ChunkData spawn = SimpleChunkData.at(62, 62).build();
		ChunkData nobody = SimpleChunkData.at(0, 0).build();

		assertTrue(outcome("PlayerLocation contains minecraft:overworld", player, context).matched());
		assertTrue(outcome("PlayerLocation contains 0", otherPlayer, context).matched());
		assertFalse(outcome("PlayerLocation contains \"minecraft:the_nether\"", player, context).matched());
		assertTrue(outcome("PlayerLocation contains -1", nobody, context).matched());
		assertFalse(outcome("PlayerLocation contains 0", nobody, context).matched());
		assertFalse(outcome("PlayerLocation contains 0", spawn, context).matched());
		assertTrue(outcome("PlayerLocation !contains 0", spawn, context).matched());
		assertTrue(outcome("PlayerSpawn contains 0", spawn, context).matched());
		assertFalse(outcome("PlayerSpawn contains 0", player, context).matched());
		assertFalse(outcome("PlayerLocation contains 0", player, FilterContext.EMPTY).matched());
	}

	@Test
	void selectionFilterUsesNamedSelections() {
		Selection area = new Selection();
		area.addChunk(new ChunkCoord(1, 2));
		area.addRegion(new RegionCoord(5, 5));
		FilterContext context = new FilterContext("minecraft:overworld", Set.of(), Set.of(), Map.of("area", area));
		area.addChunk(new ChunkCoord(9, 9)); // later changes of the caller's selection do not leak in
		assertTrue(outcome("Selection = area", SimpleChunkData.at(1, 2).build(), context).matched());
		assertFalse(outcome("Selection = area", SimpleChunkData.at(9, 9).build(), context).matched());
		assertTrue(outcome("Selection = area", SimpleChunkData.at(5 * 32 + 7, 5 * 32 + 31).build(), context).matched());
		assertTrue(outcome("Selection != area", SimpleChunkData.at(0, 0).build(), context).matched());
		assertFalse(outcome("Selection != area", SimpleChunkData.at(1, 2).build(), context).matched());
		// a selection the context does not hold behaves as empty here; FilterRunner refuses to start without it
		assertFalse(outcome("Selection = other", SimpleChunkData.at(1, 2).build(), context).matched());
		assertTrue(context.hasSelection("area"));
		assertFalse(context.hasSelection("other"));
	}

	@Test
	void contextRejectsBadDimensions() {
		assertThrows(IllegalArgumentException.class, () -> new FilterContext("C:\\worlds\\w", Set.of(), Set.of(), Map.of()));
		assertThrows(IllegalArgumentException.class, () -> new PlayerPoint("../x", 0, 0));
		assertEquals("minecraft:the_end", FilterContext.normalizeDimension("1"));
		assertEquals("minecraft:custom", FilterContext.normalizeDimension("custom"));
		assertNull(FilterContext.normalizeDimension("7"));
	}
}
