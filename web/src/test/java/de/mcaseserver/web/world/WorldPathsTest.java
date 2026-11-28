package de.mcaseserver.web.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.web.testsupport.WorldFixtures;
import de.mcaseserver.web.world.WorldPaths.Kind;
import de.mcaseserver.web.world.WorldPaths.RegionEntry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldPathsTest {
	private static final String OVERWORLD = "minecraft:overworld";
	private static final String NETHER = "minecraft:the_nether";

	@TempDir
	Path dir;

	private static byte[] bytes(int size) {
		return new byte[size];
	}

	private WorldPaths twoDimensions() throws IOException {
		Path overworld = Files.createDirectories(dir.resolve("world"));
		Path nether = Files.createDirectories(dir.resolve("world").resolve("DIM-1"));
		return new WorldPaths(List.of(new DimensionInfo(OVERWORLD, overworld), new DimensionInfo(NETHER, nether)));
	}

	// ------------------------------------------------------------------ dimensions

	@Test
	void onlyReportedDimensionsExist() throws IOException {
		WorldPaths paths = twoDimensions();
		assertTrue(paths.hasDimension(OVERWORLD));
		assertTrue(paths.hasDimension(NETHER));
		assertFalse(paths.hasDimension(null));
		assertFalse(paths.hasDimension(""));
		assertFalse(paths.hasDimension("minecraft:the_end"));
		assertFalse(paths.hasDimension("MINECRAFT:OVERWORLD"));
		assertFalse(paths.hasDimension(OVERWORLD + " "));
		assertFalse(paths.hasDimension(OVERWORLD + "/.."));
		assertFalse(paths.hasDimension("../"));
		assertEquals(Set.of(OVERWORLD, NETHER), Set.copyOf(paths.dimensionIds()));
		assertEquals(2, paths.dimensionIds().size());
	}

	@Test
	void dimensionIdsKeepTheOrderTheServerReported() throws IOException {
		List<DimensionInfo> infos = new ArrayList<>();
		for (String name : List.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end", "custom:alpha",
				"custom:beta", "custom:gamma", "custom:delta")) {
			infos.add(new DimensionInfo(name, Files.createDirectories(dir.resolve(name.replace(':', '_')))));
		}
		List<String> expected = infos.stream().map(DimensionInfo::id).toList();
		// Regression (fixed in phase 4): WorldPaths builds a LinkedHashMap but then stores Map.copyOf(map), whose iteration order is randomized per
		// JVM run; /api/world therefore lists dimensions in a different order on every server start.
		assertEquals(expected, new WorldPaths(infos).dimensionIds());
	}

	@Test
	void unknownDimensionHasNoFiles() throws IOException {
		WorldPaths paths = twoDimensions();
		assertNull(paths.regionFile("minecraft:the_end", Kind.REGION, 0, 0));
		assertNull(paths.regionFile(null, Kind.REGION, 0, 0));
		assertNull(paths.regionFile("../world", Kind.REGION, 0, 0));
		assertEquals(List.of(), paths.listRegions("minecraft:the_end", Kind.REGION));
		assertEquals(List.of(), paths.listRegions(null, Kind.REGION));
	}

	// ------------------------------------------------------------------ regionFile

	@Test
	void regionFileIsComputedInsideTheCanonicalFolder() throws IOException {
		WorldPaths paths = twoDimensions();
		Path realWorld = dir.resolve("world").toRealPath();
		Path file = paths.regionFile(OVERWORLD, Kind.REGION, 3, -4);
		assertEquals(realWorld.resolve("region").resolve("r.3.-4.mca"), file);
		assertEquals(realWorld.resolve("entities").resolve("r.3.-4.mca"), paths.regionFile(OVERWORLD, Kind.ENTITIES, 3, -4));
		assertEquals(realWorld.resolve("poi").resolve("r.3.-4.mca"), paths.regionFile(OVERWORLD, Kind.POI, 3, -4));
		Path nether = dir.resolve("world").resolve("DIM-1").toRealPath();
		assertEquals(nether.resolve("region").resolve("r.0.0.mca"), paths.regionFile(NETHER, Kind.REGION, 0, 0));
	}

	@Test
	void regionFileRejectsCoordinatesOutsideTheWorld() throws IOException {
		WorldPaths paths = twoDimensions();
		int max = RegionFormat.MAX_REGION_COORD;
		assertNotNull(paths.regionFile(OVERWORLD, Kind.REGION, max, -max));
		assertNotNull(paths.regionFile(OVERWORLD, Kind.REGION, -max, max));
		assertNull(paths.regionFile(OVERWORLD, Kind.REGION, max + 1, 0));
		assertNull(paths.regionFile(OVERWORLD, Kind.REGION, 0, max + 1));
		assertNull(paths.regionFile(OVERWORLD, Kind.REGION, -max - 1, 0));
		assertNull(paths.regionFile(OVERWORLD, Kind.REGION, 0, -max - 1));
		assertNull(paths.regionFile(OVERWORLD, Kind.REGION, Integer.MIN_VALUE, 0));
		assertNull(paths.regionFile(OVERWORLD, Kind.REGION, 0, Integer.MIN_VALUE));
		assertNull(paths.regionFile(OVERWORLD, Kind.REGION, Integer.MAX_VALUE, Integer.MAX_VALUE));
	}

	@Test
	void regionFileParentIsAlwaysTheCanonicalFolderForAnyCoordinate() throws IOException {
		WorldPaths paths = twoDimensions();
		Path folder = dir.resolve("world").toRealPath().resolve("region");
		Random random = new Random(20261026L);
		int[] edge = {0, 1, -1, 31, 32, -32, 58594, -58594, 58595, -58595, Integer.MAX_VALUE, Integer.MIN_VALUE,
				Integer.MAX_VALUE - 1, Integer.MIN_VALUE + 1, 65536, -65536};
		List<int[]> pairs = new ArrayList<>();
		for (int x : edge) {
			for (int z : edge) {
				pairs.add(new int[] {x, z});
			}
		}
		for (int i = 0; i < 20_000; i++) {
			pairs.add(new int[] {random.nextInt(), random.nextInt()});
			pairs.add(new int[] {random.nextInt(200_000) - 100_000, random.nextInt(200_000) - 100_000});
		}
		int accepted = 0;
		for (int[] pair : pairs) {
			int x = pair[0];
			int z = pair[1];
			Path file = paths.regionFile(OVERWORLD, Kind.REGION, x, z);
			boolean inside = RegionFormat.isValidRegionCoord(x, z);
			assertEquals(inside, file != null, "x=" + x + " z=" + z);
			if (file != null) {
				accepted++;
				assertEquals(folder, file.getParent());
				assertEquals("r." + x + "." + z + ".mca", file.getFileName().toString());
			}
		}
		assertTrue(accepted > 1000, "the sample must contain accepted coordinates too");
	}

	@Test
	void symlinkedDimensionFolderIsCanonicalizedOnce() throws IOException {
		Path real = Files.createDirectories(dir.resolve("real-world"));
		// The sub-folder must exist at construction time, otherwise WorldPaths keeps the lexical path (documented).
		Files.createDirectories(real.resolve("region"));
		Path other = Files.createDirectories(dir.resolve("other-world"));
		Files.createDirectories(other.resolve("region"));
		Path link = dir.resolve("link-world");
		Assumptions.assumeTrue(WorldFixtures.linkDirectory(link, real), "directory links cannot be created here");
		WorldPaths paths = new WorldPaths(List.of(new DimensionInfo(OVERWORLD, link)));
		Path file = paths.regionFile(OVERWORLD, Kind.REGION, 1, 2);
		assertEquals(real.toRealPath().resolve("region"), file.getParent(), "the link must be resolved to its target");
		assertFalse(file.startsWith(link.toAbsolutePath()), "the link path itself must never appear in resolved paths");

		// Retargeting the link after construction must not change the allowlist.
		Files.delete(link);
		assertTrue(WorldFixtures.linkDirectory(link, other));
		assertEquals(real.toRealPath().resolve("region"), paths.regionFile(OVERWORLD, Kind.REGION, 1, 2).getParent());
	}

	@Test
	void symlinkedDimensionFolderIsCanonicalizedEvenIfASubFolderDoesNotExistYet() throws IOException {
		Path real = Files.createDirectories(dir.resolve("real-world"));
		Path other = Files.createDirectories(dir.resolve("other-world"));
		Path link = dir.resolve("link-world");
		Assumptions.assumeTrue(WorldFixtures.linkDirectory(link, real), "directory links cannot be created here");
		// A dimension that was never visited has no region/entities/poi folder yet.
		WorldPaths paths = new WorldPaths(List.of(new DimensionInfo(OVERWORLD, link)));

		Files.createDirectories(real.resolve("region"));
		Files.createDirectories(other.resolve("region"));
		Files.delete(link);
		assertTrue(WorldFixtures.linkDirectory(link, other));
		for (Kind kind : Kind.values()) {
			Path file = paths.regionFile(OVERWORLD, kind, 1, 2);
			// Regression (fixed in phase 4): canonical() resolves "directory/<kind folder>" and falls back to the lexical path when that folder
			// does not exist, so the operator's link is not resolved at construction time; once the folder appears, every
			// access goes through the link and follows it wherever it points. Canonicalizing info.directory() first
			// (and only then appending the kind folder) would fix this.
			assertEquals(real.toRealPath().resolve(kind.folder()), file.getParent(), kind.toString());
		}
	}

	@Test
	void missingDimensionFolderStillYieldsPathsButNoRegions() {
		Path missing = dir.resolve("does-not-exist");
		WorldPaths paths = new WorldPaths(List.of(new DimensionInfo(OVERWORLD, missing)));
		Path file = paths.regionFile(OVERWORLD, Kind.REGION, 0, 0);
		assertNotNull(file);
		assertEquals(missing.toAbsolutePath().normalize().resolve("region"), file.getParent());
		assertDoesNotThrowListing(paths);
	}

	private static void assertDoesNotThrowListing(WorldPaths paths) {
		try {
			assertEquals(List.of(), paths.listRegions(OVERWORLD, Kind.REGION));
		} catch (IOException e) {
			throw new AssertionError("listing a missing folder must not fail", e);
		}
	}

	// ------------------------------------------------------------------ listRegions

	private static Set<String> names(List<RegionEntry> entries) {
		return entries.stream().map(e -> e.x() + "," + e.z()).collect(Collectors.toSet());
	}

	@Test
	void listRegionsReturnsOnlyCanonicalRegularFilesWithChunks() throws IOException {
		WorldPaths paths = twoDimensions();
		Path region = Files.createDirectories(dir.resolve("world").resolve("region"));
		WorldFixtures.write(region.resolve("r.0.0.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("r.-3.4.mca"), bytes(8192 * 3));
		WorldFixtures.write(region.resolve("r.5.5.mca"), bytes(8193));
		WorldFixtures.write(region.resolve("r.58594.-58594.mca"), bytes(10_000));
		// Must all be ignored:
		WorldFixtures.write(region.resolve("r.1.1.mca"), bytes(8192));
		WorldFixtures.write(region.resolve("r.2.2.mca"), bytes(100));
		WorldFixtures.write(region.resolve("r.3.3.mca"), bytes(0));
		WorldFixtures.write(region.resolve("r.01.0.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("r.0.00.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("r.-0.0.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("r.+1.0.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("r.0.0.mca.tmp"), bytes(9000));
		WorldFixtures.write(region.resolve("r.7.7.mca.bak"), bytes(9000));
		WorldFixtures.write(region.resolve("r.7.7.mcc"), bytes(9000));
		WorldFixtures.write(region.resolve("r.58595.0.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("r.0.-999999.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("r.a.b.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("r..0.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("r.1.2.3.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("x.1.2.mca"), bytes(9000));
		WorldFixtures.write(region.resolve("c.1.2.mcc"), bytes(9000));
		Files.createDirectories(region.resolve("r.9.9.mca"));
		Files.createDirectories(region.resolve("r.8.8.mca").resolve("nested"));
		WorldFixtures.write(region.resolve("r.8.8.mca").resolve("r.0.0.mca"), bytes(9000));

		List<RegionEntry> entries = paths.listRegions(OVERWORLD, Kind.REGION);
		assertEquals(Set.of("0,0", "-3,4", "5,5", "58594,-58594"), names(entries));
		assertEquals(4, entries.size(), "no duplicates");
		for (RegionEntry entry : entries) {
			Path file = region.resolve("r." + entry.x() + "." + entry.z() + ".mca");
			assertEquals(Files.size(file), entry.size());
			assertEquals(Files.getLastModifiedTime(file).toMillis(), entry.lastModifiedMillis());
		}
	}

	@Test
	void listRegionsRespectsTheKindFolder() throws IOException {
		WorldPaths paths = twoDimensions();
		Path world = dir.resolve("world");
		WorldFixtures.write(world.resolve("region").resolve("r.0.0.mca"), bytes(9000));
		WorldFixtures.write(world.resolve("entities").resolve("r.1.1.mca"), bytes(9000));
		WorldFixtures.write(world.resolve("poi").resolve("r.2.2.mca"), bytes(9000));
		WorldFixtures.write(world.resolve("DIM-1").resolve("region").resolve("r.3.3.mca"), bytes(9000));
		assertEquals(Set.of("0,0"), names(paths.listRegions(OVERWORLD, Kind.REGION)));
		assertEquals(Set.of("1,1"), names(paths.listRegions(OVERWORLD, Kind.ENTITIES)));
		assertEquals(Set.of("2,2"), names(paths.listRegions(OVERWORLD, Kind.POI)));
		assertEquals(Set.of("3,3"), names(paths.listRegions(NETHER, Kind.REGION)));
		assertEquals(Set.of(), names(paths.listRegions(NETHER, Kind.ENTITIES)));
	}

	@Test
	void listRegionsOnlyListsFilesThatRegionFileWouldResolve() throws IOException {
		WorldPaths paths = twoDimensions();
		Path region = Files.createDirectories(dir.resolve("world").resolve("region"));
		for (int x = -3; x <= 3; x++) {
			for (int z = -3; z <= 3; z++) {
				WorldFixtures.write(region.resolve("r." + x + "." + z + ".mca"), bytes(8200));
			}
		}
		List<RegionEntry> entries = paths.listRegions(OVERWORLD, Kind.REGION);
		assertEquals(49, entries.size());
		for (RegionEntry entry : entries) {
			Path resolved = paths.regionFile(OVERWORLD, Kind.REGION, entry.x(), entry.z());
			assertNotNull(resolved);
			assertTrue(Files.isRegularFile(resolved));
			assertEquals(Files.size(resolved), entry.size());
		}
	}

	@Test
	void listRegionsIgnoresSymlinkedRegionFiles() throws IOException {
		WorldPaths paths = twoDimensions();
		Path region = Files.createDirectories(dir.resolve("world").resolve("region"));
		Path target = dir.resolve("elsewhere.bin");
		WorldFixtures.write(target, bytes(20_000));
		WorldFixtures.write(region.resolve("r.0.0.mca"), bytes(9000));
		try {
			Files.createSymbolicLink(region.resolve("r.1.0.mca"), target);
		} catch (UnsupportedOperationException | IOException | SecurityException e) {
			Assumptions.abort("symbolic links cannot be created here: " + e);
		}
		assertEquals(Set.of("0,0"), names(paths.listRegions(OVERWORLD, Kind.REGION)));
	}

	@Test
	void symlinkedRegionFolderIsCanonicalizedLikeTheDimensionFolder() throws IOException {
		Path world = Files.createDirectories(dir.resolve("world"));
		Path elsewhere = Files.createDirectories(dir.resolve("elsewhere"));
		WorldFixtures.write(elsewhere.resolve("r.0.0.mca"), bytes(9000));
		Assumptions.assumeTrue(WorldFixtures.linkDirectory(world.resolve("region"), elsewhere),
				"directory links cannot be created here");
		WorldPaths paths = new WorldPaths(List.of(new DimensionInfo(OVERWORLD, world)));
		// The region folder itself is a link: the operator-visible folder is canonicalized at construction (so the
		// listing follows it), but nothing may leave the canonical folder afterwards.
		Path file = paths.regionFile(OVERWORLD, Kind.REGION, 0, 0);
		assertEquals(elsewhere.toRealPath(), file.getParent());
	}

	@Test
	void listRegionsCapIsAnUpperBoundNotAFilter() throws IOException {
		// The cap (500,000) is a private constant and cannot be configured; verify that a modest number of files is
		// returned completely.
		WorldPaths paths = twoDimensions();
		Path region = Files.createDirectories(dir.resolve("world").resolve("region"));
		for (int i = 0; i < 300; i++) {
			WorldFixtures.write(region.resolve("r." + i + ".0.mca"), bytes(8300));
		}
		assertEquals(300, paths.listRegions(OVERWORLD, Kind.REGION).size());
	}
}
