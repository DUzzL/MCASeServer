package de.mcaseserver.core.chunk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.change.ChangeParseException;
import de.mcaseserver.core.change.ChangeParser;
import de.mcaseserver.core.change.Changes;
import de.mcaseserver.core.filter.NameRegistries;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NamedTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.nbt.NbtReader;
import de.mcaseserver.core.nbt.NbtWriter;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionReadLimits;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The write support against real Minecraft 26.3 chunks (DataVersion 5023). */
class FixtureChunksTest {
	@TempDir
	Path tmp;

	private List<CompoundTag> chunks() throws IOException {
		List<CompoundTag> result = new ArrayList<>();
		for (String name : List.of("deflate/r.-1.0.mca", "lz4/r.-1.-1.mca")) {
			Path file = tmp.resolve(name.substring(name.indexOf('/') + 1));
			try (InputStream in = getClass().getResourceAsStream("/fixtures/world26_3/" + name)) {
				Files.write(file, in.readAllBytes());
			}
			try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
				for (int i = 0; i < 1024; i++) {
					if (reader.read(i) instanceof ChunkReadResult.Decoded decoded) {
						result.add(decoded.root());
					}
				}
			}
		}
		return result;
	}

	@Test
	void relocatingRealChunksThereAndBackIsTheIdentity() throws IOException {
		List<CompoundTag> chunks = chunks();
		assertTrue(chunks.size() > 100);
		ChunkRelocator relocator = ChunkRelocator.keepingUuids();
		for (CompoundTag original : chunks) {
			CompoundTag moved = original.copy();
			assertTrue(relocator.relocateRegionChunk(moved, 1234, -4321, 0));
			assertNotEquals(original, moved);
			assertEquals(original.getInt("xPos", 0) + 1234, moved.getInt("xPos", 0));
			assertTrue(relocator.relocateRegionChunk(moved, -1234, 4321, 0));
			assertEquals(original, moved);
		}
	}

	@Test
	void realPalettesAndBiomesSurviveDecodingAndEncoding() throws IOException {
		int containers = 0;
		for (CompoundTag chunk : chunks()) {
			for (Tag tag : chunk.getList("sections").elements()) {
				CompoundTag section = (CompoundTag) tag;
				CompoundTag blocks = section.getCompound("block_states");
				PalettedContainer decoded = PalettedContainer.decode(blocks.getList("palette"),
						blocks.getLongArray("data"), PalettedContainer.BLOCK_ENTRIES, PalettedContainer.BLOCK_MIN_BITS);
				assertArrayEquals(blocks.getLongArray("data"), decoded.toData());
				CompoundTag biomes = section.getCompound("biomes");
				PalettedContainer decodedBiomes = PalettedContainer.decode(biomes.getList("palette"),
						biomes.getLongArray("data"), PalettedContainer.BIOME_ENTRIES, PalettedContainer.BIOME_MIN_BITS);
				assertArrayEquals(biomes.getLongArray("data"), decodedBiomes.toData());
				containers += 2;
			}
		}
		assertTrue(containers > 5000);
	}

	@Test
	void allFieldsOnRealChunksKeepThemEncodable() throws IOException, ChangeParseException {
		Changes changes = ChangeParser.parse("DataVersion = 5023, InhabitedTime = 1, Timestamp = 5, Compression = lz4, "
				+ "LastUpdate = 2, Status = full, Biome = desert, ReplaceBlocks = \"stone=gold_block, dirt=sand\", "
				+ "DeleteEntities = true, DeleteSections = \"-4:-3\", FixStatus = true, FixHeightmaps = true, "
				+ "DeleteStructureReference = village, PreventRetrogen = true, ForceBlend = true, "
				+ "RemoveLightingInfo = true, LightPopulated = 0, FixStructureReferences = true",
				NameRegistries.bundled());
		int processed = 0;
		for (CompoundTag original : chunks()) {
			CompoundTag root = original.copy();
			ChunkParts parts = new ChunkParts(new ChunkParts.Part(root, CompressionType.ZLIB, 1), null, null);
			changes.apply(parts, true);
			byte[] bytes = NbtWriter.toBytes(new NamedTag("", root), NbtLimits.DEFAULT);
			assertEquals(root, NbtReader.readCompoundRoot(bytes, NbtLimits.DEFAULT).tag());
			assertEquals(CompressionType.LZ4, parts.region().compression());
			assertEquals(5, parts.region().timestamp());
			assertEquals("minecraft:full", root.getString("Status"));
			assertTrue(root.getCompound("blending_data") != null);
			processed++;
		}
		assertTrue(processed > 100);
	}

	@Test
	void replacingBlocksOnRealChunksOnlyChangesWhatMatches() throws IOException {
		int changed = 0;
		for (CompoundTag original : chunks()) {
			CompoundTag root = original.copy();
			ChunkParts parts = new ChunkParts(new ChunkParts.Part(root, CompressionType.ZLIB, 1), null, null);
			var replacements = java.util.Map.of("minecraft:stone", BlockReplacement.ofName("minecraft:gold_block", null));
			boolean result = ChunkEdits.replaceBlocks(parts, replacements);
			boolean hadStone = false;
			for (Tag tag : original.getList("sections").elements()) {
				for (Tag entry : ((CompoundTag) tag).getCompound("block_states").getList("palette").elements()) {
					hadStone |= entry.equals(new Tag.StringTag("minecraft:stone"))
							|| (entry instanceof CompoundTag c && "minecraft:stone".equals(c.getString("")));
				}
			}
			assertEquals(hadStone, result);
			if (!result) {
				assertEquals(original, root);
			} else {
				changed++;
				for (Tag tag : root.getList("sections").elements()) {
					for (Tag entry : ((CompoundTag) tag).getCompound("block_states").getList("palette").elements()) {
						assertTrue(!entry.equals(new Tag.StringTag("minecraft:stone")));
					}
				}
			}
		}
		assertTrue(changed >= 1);
	}
}
