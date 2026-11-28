package de.mcaseserver.fabric;

import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.render.RegionRenderer;
import de.mcaseserver.core.render.RenderResult;
import de.mcaseserver.core.render.RenderSettings;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Integration self-test, only active with {@code -Dmcaseserver.selftest=true}: reads and renders the overworld regions
 * with the core library on the real server class path (exercises the server-provided lz4-java and Gson). Runs on its
 * own thread and only reads.
 */
final class SelfTest {
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");

	private SelfTest() {
	}

	static void runIfRequested(MinecraftServer server) {
		if (!Boolean.getBoolean("mcaseserver.selftest")) {
			return;
		}
		Path regionDir = server.getWorldPath(LevelResource.ROOT).resolve("dimensions/minecraft/overworld/region");
		Thread thread = new Thread(() -> run(regionDir), "mcase-selftest");
		thread.setDaemon(true);
		thread.start();
	}

	private static void run(Path regionDir) {
		int files = 0;
		int decoded = 0;
		int failed = 0;
		int corrupted = 0;
		long start = System.nanoTime();
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(regionDir, "r.*.mca")) {
			RegionRenderer renderer = new RegionRenderer();
			for (Path file : stream) {
				if (RegionFormat.parseRegionFileName(file.getFileName().toString()) == null) {
					continue;
				}
				files++;
				try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
					for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
						ChunkReadResult result = reader.read(i);
						if (result instanceof ChunkReadResult.Decoded) {
							decoded++;
						} else if (result instanceof ChunkReadResult.Failed) {
							failed++;
						}
					}
					RenderResult render = renderer.render(reader, RenderSettings.DEFAULT);
					corrupted += render.corruptedChunks().size();
				}
			}
			LOGGER.info("MCASeServer self-test: {} region file(s), {} chunk(s) decoded, {} failed, {} corrupted in "
					+ "render, {} ms", files, decoded, failed, corrupted, (System.nanoTime() - start) / 1_000_000);
		} catch (IOException | RuntimeException | LinkageError e) {
			LOGGER.error("MCASeServer self-test FAILED", e);
		}
	}
}
