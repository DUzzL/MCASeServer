package de.mcaseserver.web.security;

import de.mcaseserver.core.render.RegionRenderer;
import de.mcaseserver.web.api.WorldApi;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.testsupport.WorldFixtures;
import de.mcaseserver.web.tiles.TileService;
import de.mcaseserver.web.world.DimensionInfo;
import de.mcaseserver.web.world.WorldPaths;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * The security harness plus the world routes over a temporary world: overworld with the two real region fixtures, an
 * empty nether and, outside the world folders, a "sentinel" tree holding valid region files that must never be reachable.
 */
final class WorldApiHarness implements AutoCloseable {
	static final String OVERWORLD = "minecraft:overworld";
	static final String NETHER = "minecraft:the_nether";
	private static final RegionRenderer RENDERER = new RegionRenderer();

	final SecurityHarness h;
	final Path root;
	final Path worldDir;
	final Path netherDir;
	final Path outsideDir;
	final WorldPaths paths;
	final TileService tiles;
	final JobManager jobs;

	WorldApiHarness(Path dir) throws IOException {
		this(dir, new SecurityHarness.Config());
	}

	WorldApiHarness(Path dir, SecurityHarness.Config config) throws IOException {
		root = dir;
		Path panel = Files.createDirectories(dir.resolve("panel"));
		h = new SecurityHarness(panel, config);
		worldDir = WorldFixtures.standardDimension(dir.resolve("server").resolve("world"));
		netherDir = dir.resolve("server").resolve("world").resolve("DIM-1");
		Files.createDirectories(netherDir.resolve("region"));
		// Valid, renderable regions at every place a traversal could end up in: next to the world, above it and in a
		// sibling folder that is named like a dimension.
		outsideDir = dir.resolve("server").resolve("outside");
		WorldFixtures.standardDimension(outsideDir);
		WorldFixtures.standardDimension(dir.resolve("server"));
		WorldFixtures.standardDimension(dir.resolve("server").resolve("world").resolve("DIM1"));
		h.seedStandardAccounts();
		h.bridge.dimensions = List.of(new DimensionInfo(OVERWORLD, worldDir), new DimensionInfo(NETHER, netherDir));
		paths = new WorldPaths(h.bridge.dimensions());
		tiles = new TileService(paths, RENDERER, 1, 64L << 20, 32 << 20, h.bridge::averageTickMillis, 50.0);
		jobs = new JobManager(h.clock, 2, Duration.ofHours(1));
		new WorldApi(h.bridge, paths, tiles, jobs, 32 << 20, 50.0).register(h.router);
	}

	Path regionDir() {
		return worldDir.resolve("region");
	}

	@Override
	public void close() {
		jobs.close();
		tiles.close();
	}
}
