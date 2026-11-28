package de.mcaseserver.fabric.gametest;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import de.mcaseserver.core.txn.Transaction;
import de.mcaseserver.fabric.maintenance.MaintenanceController;
import de.mcaseserver.fabric.maintenance.RegionLocks;
import de.mcaseserver.web.ops.MaintenanceException;
import de.mcaseserver.web.ops.WorldWrite;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Safe write path invariant (docs/architecture.md section 8.2): a block placed before a world write on another region
 * must be on disk when the write runs and still after it ended, i.e. the maintenance save/synchronize/evict sequence
 * loses nothing.
 *
 * <p>The maintenance runs on a job thread, as in production; the test polls it from the server thread and therefore
 * never blocks the ticks the controller waits for.
 */
public final class MaintenanceGameTest {
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");
	private static final String DIMENSION = "minecraft:overworld";
	/** Far from the test area (spawn, region 0/0), so none of its chunks is loaded. */
	private static final RegionCoord OTHER_REGION = new RegionCoord(31, 31);
	private static final String MARKER_BLOCK = "minecraft:gold_block";
	/** Ticks run unthrottled in the test server; the real limit is {@link #JOB_TIMEOUT_MS}. */
	private static final int MAX_TICKS = 1_000_000;
	private static final long JOB_TIMEOUT_MS = 120_000;
	/** Maintenance sets static state (flags, tripwire), so the jobs of concurrently running tests must not overlap. */
	private static final ExecutorService JOBS = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "mcase-gametest-job");
		thread.setDaemon(true);
		return thread;
	});

	/** Writes an empty region file through a real journaled transaction while holding maintenance. */
	@GameTest(maxTicks = MAX_TICKS)
	public void blockSurvivesMaintenanceOnOtherRegion(GameTestHelper helper) {
		MinecraftServer server = helper.getLevel().getServer();
		BlockPos relative = new BlockPos(1, 1, 1);
		helper.setBlock(relative, Blocks.GOLD_BLOCK);
		ChunkPos chunk = ChunkPos.containing(helper.absolutePos(relative));
		Path dimensionDir = dimensionDir(server);
		Path regionDir = dimensionDir.resolve("region");
		Path target = regionDir.resolve("r." + OTHER_REGION.x() + "." + OTHER_REGION.z() + ".mca");

		Observed seen = new Observed();
		WorldWrite write = new TestWrite(Set.of(OTHER_REGION)) {
			@Override
			public void run(Context context) throws Exception {
				seen.maintenanceActive = MaintenanceController.active();
				seen.autosaveDuringWrite = server.isAutoSave();
				// The invariant: when the write starts, everything the server held is already on disk.
				seen.blockOnDiskDuringWrite = blockOnDisk(regionDir, chunk);
				Transaction.execute(context.journalDir(), "gametest-tx",
						List.of(new FileChange.Write(target, new byte[8192], FileChange.Verifier.NONE)),
						context.hooks());
				seen.ran = true;
			}
		};
		Job job = startJob(server, write, dimensionDir, chunk, 10);
		whenDone(helper, job, () -> {
			try {
				job.done.join();
				helper.assertTrue(seen.ran, "the write did not run");
				helper.assertTrue(seen.maintenanceActive, "maintenance flag was not set during the write");
				helper.assertFalse(seen.autosaveDuringWrite, "autosave was still on during the write");
				helper.assertTrue(seen.blockOnDiskDuringWrite, "marker block not on disk when the write started");
				helper.assertTrue(Files.size(target) == 8192, "the transaction did not create the target file");
				helper.assertFalse(MaintenanceController.active(), "maintenance flag still set");
				helper.assertTrue(server.isAutoSave() == job.autosaveBefore, "autosave state not restored");
				helper.assertTrue(RegionLocks.trippedAt().isEmpty(), "tripwire fired: " + RegionLocks.trippedAt());
				helper.assertTrue(blockOnDisk(regionDir, chunk), "marker block not on disk after the write");
				helper.assertBlockPresent(Blocks.GOLD_BLOCK, relative);
				LOGGER.info("MCASeServer GameTest: marker block was on disk before the job started: {}",
						job.blockOnDiskBefore);
			} catch (CompletionException | IOException e) {
				helper.fail("maintenance failed: " + e);
			} finally {
				try {
					Files.deleteIfExists(target);
				} catch (IOException ignored) {
					// A leftover empty region file in the throw-away test world is harmless.
				}
			}
		});
	}

	/**
	 * Maintenance on the region of the test chunk either aborts cleanly or completes; in both cases the normal state
	 * is restored and the block is still there. GameTest force-loads its chunks, so in practice this exercises the
	 * early refusal ("forceload") that must happen before anybody is kicked or anything is changed.
	 */
	@GameTest(maxTicks = MAX_TICKS)
	public void maintenanceOnLoadedRegionLeavesNormalState(GameTestHelper helper) {
		MinecraftServer server = helper.getLevel().getServer();
		BlockPos relative = new BlockPos(2, 1, 1);
		helper.setBlock(relative, Blocks.GOLD_BLOCK);
		ChunkPos chunk = ChunkPos.containing(helper.absolutePos(relative));
		RegionCoord region = new RegionCoord(chunk.getRegionX(), chunk.getRegionZ());

		WorldWrite write = new TestWrite(Set.of(region)) {
			@Override
			public void run(Context context) {
				// No-op: only the enter and leave sequence is under test.
			}
		};
		Job job = startJob(server, write, dimensionDir(server), chunk, 3);
		whenDone(helper, job, () -> {
			try {
				job.done.join();
				LOGGER.info("MCASeServer GameTest: maintenance on the loaded region completed");
			} catch (CompletionException e) {
				LOGGER.info("MCASeServer GameTest: maintenance on the loaded region aborted: {}", e.getCause().toString());
				helper.assertTrue(e.getCause() instanceof MaintenanceException,
						"unexpected failure: " + e.getCause());
			}
			helper.assertFalse(MaintenanceController.active(), "maintenance flag still set");
			helper.assertTrue(server.isAutoSave() == job.autosaveBefore, "autosave state not restored");
			helper.assertTrue(RegionLocks.trippedAt().isEmpty(), "tripwire fired: " + RegionLocks.trippedAt());
			helper.assertBlockPresent(Blocks.GOLD_BLOCK, relative);
		});
	}

	/**
	 * Calls {@code verify} on the server thread once the job ended and then succeeds the test; {@code verify} reports
	 * problems through the helper. The poll sleeps briefly per tick because the test server ticks unthrottled while
	 * the maintenance waits in wall-clock time.
	 */
	private static void whenDone(GameTestHelper helper, Job job, Runnable verify) {
		long deadline = System.nanoTime() + JOB_TIMEOUT_MS * 1_000_000L;
		AtomicBoolean finished = new AtomicBoolean();
		helper.onEachTick(() -> {
			if (finished.get()) {
				return;
			}
			if (!job.done.isDone()) {
				if (System.nanoTime() > deadline) {
					finished.set(true);
					helper.fail("maintenance job did not finish within " + JOB_TIMEOUT_MS + " ms");
				}
				try {
					Thread.sleep(2);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				return;
			}
			finished.set(true);
			verify.run();
			helper.succeed();
		});
	}

	private static Job startJob(MinecraftServer server, WorldWrite write, Path dimensionDir, ChunkPos probe,
			int unloadTimeoutSeconds) {
		Path work = server.getServerDirectory().resolve("mcaseserver-gametest");
		MaintenanceController controller = new MaintenanceController(server,
				work.resolve("state").resolve("maintenance.json"), work.resolve("journal"), unloadTimeoutSeconds,
				"gametest");
		Map<String, Path> folders = new LinkedHashMap<>();
		for (String folder : List.of("region", "entities", "poi")) {
			folders.put(folder, dimensionDir.resolve(folder));
		}
		Job job = new Job();
		JOBS.execute(() -> {
			try {
				job.autosaveBefore = server.isAutoSave();
				job.blockOnDiskBefore = blockOnDisk(dimensionDir.resolve("region"), probe);
				controller.run(write, Level.OVERWORLD, folders);
				job.done.complete(null);
			} catch (Exception | Error t) {
				job.done.completeExceptionally(t);
			}
		});
		return job;
	}

	private static Path dimensionDir(MinecraftServer server) {
		return server.getWorldPath(LevelResource.ROOT).resolve("dimensions/minecraft/overworld");
	}

	/** Reads the chunk straight from its region file and looks for the marker block in the section palettes. */
	private static boolean blockOnDisk(Path regionDir, ChunkPos chunk) throws IOException {
		Path file = regionDir.resolve("r." + chunk.getRegionX() + "." + chunk.getRegionZ() + ".mca");
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			if (!(reader.read(chunk.x(), chunk.z()) instanceof ChunkReadResult.Decoded decoded)) {
				return false;
			}
			return paletteContains(decoded.root());
		} catch (NoSuchFileException e) {
			return false;
		}
	}

	private static boolean paletteContains(CompoundTag chunkRoot) {
		ListTag sections = chunkRoot.getList("sections");
		if (sections == null) {
			return false;
		}
		for (int i = 0; i < sections.size(); i++) {
			CompoundTag states = sections.getCompound(i).getCompound("block_states");
			ListTag palette = states == null ? null : states.getList("palette");
			if (palette == null) {
				continue;
			}
			for (int p = 0; p < palette.size(); p++) {
				if (MARKER_BLOCK.equals(paletteName(palette, p))) {
					return true;
				}
			}
		}
		return false;
	}

	/** Block name of a palette entry: a compound with "Name", or (newer formats) a plain string. */
	private static String paletteName(ListTag palette, int index) {
		CompoundTag entry = palette.getCompound(index);
		if (entry != null) {
			return entry.getString("Name", "");
		}
		String plain = palette.getString(index);
		return plain == null ? "" : plain;
	}

	/** A write on the overworld with fixed regions; subclasses supply the body. */
	private abstract static class TestWrite implements WorldWrite {
		private final Set<RegionCoord> regions;

		TestWrite(Set<RegionCoord> regions) {
			this.regions = regions;
		}

		@Override
		public String dimension() {
			return DIMENSION;
		}

		@Override
		public Set<RegionCoord> regions() {
			return regions;
		}

		@Override
		public String actor() {
			return "gametest";
		}

		@Override
		public String description() {
			return "GameTest";
		}
	}

	/** Outcome of a maintenance job plus the state seen when it started. */
	private static final class Job {
		final CompletableFuture<Void> done = new CompletableFuture<>();
		volatile boolean autosaveBefore;
		volatile boolean blockOnDiskBefore;
	}

	/** Values recorded on the job thread; read on the server thread after the job completed. */
	private static final class Observed {
		volatile boolean ran;
		volatile boolean maintenanceActive;
		volatile boolean autosaveDuringWrite = true;
		volatile boolean blockOnDiskDuringWrite;
	}
}
