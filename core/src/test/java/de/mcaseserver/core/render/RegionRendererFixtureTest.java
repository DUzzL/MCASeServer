package de.mcaseserver.core.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Renders the region files of a real Minecraft 26.3 server (see fixtures/world26_3/README.md) and writes the images
 * to {@code build/test-output/render/} for inspection.
 *
 * <p>The fixtures were taken right after spawn preparation, so most chunks are proto-chunks at an early generation
 * status (structure starts) that only contain air. MCA Selector draws nothing for air, so those chunks stay
 * transparent; only chunks with other blocks have pixels.
 */
class RegionRendererFixtureTest {
	private static final RegionRenderer RENDERER = new RegionRenderer();
	private static final Set<String> AIR = Set.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air");

	private static Path fixture(String relative) throws URISyntaxException {
		return Path.of(Objects.requireNonNull(RegionRendererFixtureTest.class.getResource("/fixtures/world26_3/" + relative))
				.toURI());
	}

	/** True if any section of the chunk has a palette entry that is not air. */
	private static boolean hasSolidBlocks(CompoundTag root) {
		ListTag sections = root.getList("sections");
		if (sections == null) {
			return false;
		}
		for (CompoundTag section : sections.iterateType(CompoundTag.class)) {
			ListTag palette = section.getCompound("block_states").getList("palette");
			for (Tag entry : palette.elements()) {
				String id;
				if (entry instanceof Tag.StringTag s) {
					id = s.value();
				} else {
					CompoundTag compound = (CompoundTag) entry;
					id = compound.getString("id", compound.getString(""));
				}
				if (!AIR.contains(id)) {
					return true;
				}
			}
		}
		return false;
	}

	/** True if every pixel of the chunk area is non-transparent ({@code opaque}) or exactly 0. */
	private static boolean areaIs(int[] pixels, int index, boolean opaque) {
		int baseX = (index & 31) * 16;
		int baseZ = (index >> 5) * 16;
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int argb = pixels[(baseZ + z) * 512 + baseX + x];
				if (opaque ? argb >>> 24 == 0 : argb != 0) {
					return false;
				}
			}
		}
		return true;
	}

	@ParameterizedTest
	@CsvSource({"deflate/r.-1.0.mca, deflate_r.-1.0", "lz4/r.-1.-1.mca, lz4_r.-1.-1"})
	void rendersRealWorldRegions(String file, String outputName) throws Exception {
		try (RegionFileReader reader = RegionFileReader.open(fixture(file), RegionReadLimits.DEFAULT)) {
			RenderResult result = RENDERER.render(reader, RenderSettings.DEFAULT);
			TestChunks.writePpm(Path.of("build", "test-output", "render", outputName + ".ppm"), result.pixels(),
					result.size());

			assertEquals(512, result.size());
			assertEquals(512 * 512, result.pixels().length);
			assertTrue(result.corruptedChunks().isEmpty(), () -> "corrupted chunks " + result.corruptedChunks());
			assertEquals(0, result.unsupportedChunks());

			int withBlocks = 0;
			for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
				if (!(reader.read(i) instanceof ChunkReadResult.Decoded decoded)) {
					assertTrue(areaIs(result.pixels(), i, false), "absent chunk " + i + " must stay transparent");
					continue;
				}
				if (hasSolidBlocks(decoded.root())) {
					withBlocks++;
					assertTrue(areaIs(result.pixels(), i, true), "chunk " + i + " must be fully drawn");
				} else {
					assertTrue(areaIs(result.pixels(), i, false), "air-only chunk " + i + " draws nothing");
				}
			}
			if (file.startsWith("lz4")) {
				assertTrue(withBlocks > 0, "the lz4 fixture has chunks with terrain");
			}
		}
	}

	@ParameterizedTest
	@CsvSource({"lz4/r.-1.-1.mca"})
	void settingsChangeTheRealWorldImage(String file) throws Exception {
		try (RegionFileReader reader = RegionFileReader.open(fixture(file), RegionReadLimits.DEFAULT)) {
			int[] shaded = RENDERER.render(reader, RenderSettings.DEFAULT).pixels();
			RenderResult flat = RENDERER.render(reader, new RenderSettings(319, false, false, false, false, false));
			TestChunks.writePpm(Path.of("build", "test-output", "render", "lz4_r.-1.-1_noshade.ppm"), flat.pixels(),
					flat.size());
			RenderResult caves = RENDERER.render(reader, new RenderSettings(319, true, true, true, true, false));
			TestChunks.writePpm(Path.of("build", "test-output", "render", "lz4_r.-1.-1_caves.ppm"), caves.pixels(),
					caves.size());

			assertFalse(Arrays.equals(shaded, flat.pixels()), "shade on and off differ");
			assertFalse(Arrays.equals(shaded, caves.pixels()), "caves view differs");
			assertTrue(caves.corruptedChunks().isEmpty());
		}
	}

	@ParameterizedTest
	@CsvSource({"deflate/r.-1.0.mca", "lz4/r.-1.-1.mca"})
	void headerOnlyImageMarksAllocatedChunks(String file) throws Exception {
		try (RegionFileReader reader = RegionFileReader.open(fixture(file), RegionReadLimits.DEFAULT)) {
			int[] image = RegionRenderer.renderHeaderOnly(reader.header());
			assertEquals(RegionRenderer.HEADER_IMAGE_SIZE * RegionRenderer.HEADER_IMAGE_SIZE, image.length);
			int marked = 0;
			for (int i = 0; i < image.length; i++) {
				assertEquals(reader.header().isAllocated(i) ? RegionRenderer.DEFAULT_LOD_COLOR : 0, image[i]);
				marked += image[i] != 0 ? 1 : 0;
			}
			assertEquals(reader.header().allocatedCount(), marked);
			assertEquals(0xFF00A300, RegionRenderer.DEFAULT_LOD_COLOR);
			assertEquals(List.of(0xFF123456), Arrays.stream(RegionRenderer.renderHeaderOnly(reader.header(), 0xFF123456))
					.filter(c -> c != 0).distinct().boxed().toList());
		}
	}
}
