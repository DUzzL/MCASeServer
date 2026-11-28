package de.mcaseserver.fabric.maintenance;

import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.Transaction;
import de.mcaseserver.fabric.mixin.ChunkMapAccessor;
import de.mcaseserver.fabric.mixin.EntityStorageAccessor;
import de.mcaseserver.fabric.duck.McaseIoWorker;
import de.mcaseserver.fabric.mixin.PersistentEntitySectionManagerAccessor;
import de.mcaseserver.fabric.mixin.PoiManagerAccessor;
import de.mcaseserver.fabric.mixin.SectionStorageAccessor;
import de.mcaseserver.fabric.mixin.ServerLevelAccessor;
import de.mcaseserver.fabric.mixin.SimpleRegionStorageAccessor;
import de.mcaseserver.web.ops.MaintenanceException;
import de.mcaseserver.web.ops.ServerStateException;
import de.mcaseserver.web.ops.WorldWrite;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.entity.EntityPersistentStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Establishes the safe state for world writes (variant A of architecture.md section 8): all players kicked and joins
 * blocked, affected regions completely unloaded (chunks, entities, POI, pending writes), storages synchronized,
 * autosave paused, server caches of the affected regions evicted, tripwire armed. Normal operation is always restored.
 *
 * <p>Runs on a job thread; every interaction with game state is submitted to the server thread with a timeout.
 */
public final class MaintenanceController {
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");
	private static final long SERVER_CALL_TIMEOUT_S = 30;
	private static final long SYNC_TIMEOUT_S = 120;

	private static volatile boolean active;
	private static volatile String activeMessage = "";

	private final MinecraftServer server;
	private final Path markerFile;
	private final Path journalDir;
	private final int unloadTimeoutSeconds;
	private final String configuredKickMessage;
	private static final long FLUSH_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
	private final Map<ResourceKey<net.minecraft.world.level.Level>, Long> lastFlush =
			new java.util.concurrent.ConcurrentHashMap<>();
	/** Set when the server begins to stop: the server thread no longer runs our tasks, so none are submitted. */
	private volatile boolean stopping;

	public MaintenanceController(MinecraftServer server, Path markerFile, Path journalDir, int unloadTimeoutSeconds,
			String configuredKickMessage) {
		this.server = server;
		this.markerFile = markerFile;
		this.journalDir = journalDir;
		this.unloadTimeoutSeconds = unloadTimeoutSeconds;
		this.configuredKickMessage = configuredKickMessage;
	}

	/** True while a write holds the server in maintenance (read by the login mixin and the join event). */
	public static boolean active() {
		return active;
	}

	public static Component kickMessage() {
		return Component.literal(activeMessage);
	}

	/**
	 * Called on the server thread when the server stops. Pending and future server calls of a running write fail fast,
	 * so the write aborts (or finishes its current transaction) without waiting for the blocked server thread. The
	 * server's own shutdown save re-enables saving ({@code stopServer} clears {@code noSave}).
	 */
	public void serverStopping() {
		stopping = true;
	}

	/** Runs the write in the safe state. */
	public void run(WorldWrite write, ResourceKey<net.minecraft.world.level.Level> dimension, Map<String, Path> folders)
			throws Exception {
		Map<Long, Boolean> affected = new HashMap<>();
		for (RegionCoord region : write.regions()) {
			affected.put(ChunkPos.pack(region.x(), region.z()), Boolean.TRUE);
		}
		LongSet regionKeys = new LongOpenHashSet(affected.keySet());
		Boolean previousAutosave = null;
		boolean entered = false;
		Throwable primary = null;
		try {
			// Force-loaded chunks never unload; refuse before anybody is kicked.
			List<String> forcedEarly = onServer(() -> {
				ServerLevel target = server.getLevel(dimension);
				return target == null ? List.<String>of() : forcedIn(target, regionKeys);
			});
			if (!forcedEarly.isEmpty()) {
				// FORCED tickets come from /forceload but also from mods and datapacks; the vanilla query only lists the
				// executor's own dimension, so name the dimension and the matching commands.
				throw new MaintenanceException(forcedEarly.size() + " betroffene Chunk(s) in " + write.dimension()
						+ " sind dauerhaft geladen (Forceload-Ticket), z. B. "
						+ String.join(" ", forcedEarly.subList(0, Math.min(5, forcedEarly.size())))
						+ ". Prüfen mit „/execute in " + write.dimension() + " run forceload query“, entfernen mit „/execute in "
						+ write.dimension() + " run forceload remove all“. Kommen sie danach wieder, setzt sie eine andere Mod "
						+ "oder ein Datapack (z. B. Chunk-Loader oder Claim-Mods). Nichts geändert.");
			}
			writeMarker(write);
			String message = configuredKickMessage.isBlank()
					? "Weltbearbeitung (" + write.description() + ") durch " + write.actor()
							+ " läuft. Bitte in einigen Minuten erneut verbinden."
					: configuredKickMessage;
			// Set before submitting: if this call times out, the task may still run later and block joins. The
			// teardown task is queued behind it on the server thread and clears the flag again.
			entered = true;
			previousAutosave = onServer(() -> {
				activeMessage = message;
				active = true;
				for (ServerPlayer player : List.copyOf(server.getPlayerList().getPlayers())) {
					player.connection.disconnect(Component.literal(message));
				}
				// Captured here (a short task) so teardown can always restore it, even if a later task times out
				// after turning autosave off.
				return server.isAutoSave();
			});
			testPause("maintenance-entered");
			LOGGER.info("MCASeServer: maintenance started for {} region(s) in {} by {}", regionKeys.size(),
					write.dimension(), write.actor());
			onServer(() -> server.saveAllChunks(true, false, false));

			ServerLevel level = onServer(() -> server.getLevel(dimension));
			if (level == null) {
				throw new MaintenanceException("Dimension nicht geladen: " + write.dimension());
			}
			waitForUnload(level, regionKeys);

			ChunkMap chunkMap = level.getChunkSource().chunkMap;
			PoiManager poi = ((ChunkMapAccessor) chunkMap).mcaseserver$poiManager();
			SimpleRegionStorage chunkStorage = chunkMap;
			SimpleRegionStorage poiStorage = ((SectionStorageAccessor) poi).mcaseserver$storage();
			EntityPersistentStorage<?> entityStore = ((PersistentEntitySectionManagerAccessor)
					((ServerLevelAccessor) level).mcaseserver$entityManager()).mcaseserver$permanentStorage();
			if (!(entityStore instanceof EntityStorage entityStorage)) {
				throw new MaintenanceException("Unerwarteter Entity-Speicher; Abbruch.");
			}
			SimpleRegionStorage entityRegionStorage = ((EntityStorageAccessor) entityStorage).mcaseserver$storage();
			for (SimpleRegionStorage storage : List.of(chunkStorage, entityRegionStorage, poiStorage)) {
				storage.synchronize(true).get(SYNC_TIMEOUT_S, TimeUnit.SECONDS);
			}

			Map<Path, LongSet> locks = new HashMap<>();
			for (Path folder : folders.values()) {
				locks.put(RegionLocks.key(folder), regionKeys);
			}
			// Armed before the in-memory caches are dropped: from here on every disk access to an affected region
			// trips the write, so nothing read between the unload check and this point can survive unnoticed.
			RegionLocks.arm(locks);
			List<CompletableFuture<Void>> evictions = new ArrayList<>();
			for (SimpleRegionStorage storage : List.of(chunkStorage, entityRegionStorage, poiStorage)) {
				IOWorker worker = ((SimpleRegionStorageAccessor) storage).mcaseserver$worker();
				evictions.add(((McaseIoWorker) worker).mcaseserver$evictRegions(regionKeys));
			}
			for (CompletableFuture<Void> eviction : evictions) {
				eviction.get(SERVER_CALL_TIMEOUT_S, TimeUnit.SECONDS);
			}
			List<String> reloaded = onServer(() -> {
				server.setAutoSave(false);
				// Something may have loaded a chunk of an affected region after waitForUnload and before arming.
				// In-flight saves elsewhere in the dimension do not matter here: a save into an affected region
				// now trips the write instead.
				List<String> loaded = stillLoaded(level, regionKeys, false);
				if (loaded.isEmpty()) {
					evictPoi(poi, regionKeys);
					evictChunkTypes(chunkMap, regionKeys);
					evictEmptyEntityChunks(entityStorage, regionKeys);
				}
				return loaded;
			});
			if (!reloaded.isEmpty()) {
				throw new MaintenanceException("Server hat während der Vorbereitung Chunks der betroffenen Regionen geladen ("
						+ String.join("; ", reloaded.subList(0, Math.min(5, reloaded.size())))
						+ "); abgebrochen, nichts geändert.");
			}
			writeMarker(write);
			if (!RegionLocks.trippedAt().isEmpty()) {
				throw new MaintenanceException("Server hat während der Vorbereitung auf " + RegionLocks.trippedAt()
						+ " zugegriffen; abgebrochen, nichts geändert.");
			}
			Files.createDirectories(journalDir);
			write.run(new ContextImpl(write));
		} catch (Exception | Error e) {
			primary = e;
		}
		// Leaving maintenance always runs; a failure here outranks the write's own outcome.
		RegionLocks.release();
		Exception teardownFailure = null;
		if (entered && stopping) {
			LOGGER.info("MCASeServer: maintenance ended by server shutdown");
		} else if (entered) {
			Boolean restore = previousAutosave;
			try {
				boolean restored = onServer(() -> {
					if (restore != null) {
						server.setAutoSave(restore);
					}
					active = false;
					return restore == null || server.isAutoSave() == restore;
				});
				if (!restored) {
					teardownFailure = new IllegalStateException("autosave state not restored");
				}
			} catch (Exception e) {
				teardownFailure = e;
			}
		}
		active = false;
		try {
			Files.deleteIfExists(markerFile);
		} catch (IOException e) {
			LOGGER.warn("MCASeServer: could not delete the maintenance marker {}", markerFile, e);
		}
		if (teardownFailure != null) {
			LOGGER.error("MCASeServer: could not leave maintenance cleanly; autosave may still be off. Run /save-on or "
					+ "restart the server.", teardownFailure);
			ServerStateException failure = new ServerStateException("Der Normalbetrieb konnte nach dem Schreiben nicht "
					+ "vollständig wiederhergestellt werden (automatisches Speichern evtl. aus). Bitte /save-on ausführen "
					+ "oder den Server neu starten.", teardownFailure);
			if (primary != null) {
				failure.addSuppressed(primary);
			}
			throw failure;
		}
		if (entered && !stopping) {
			LOGGER.info("MCASeServer: maintenance ended");
		}
		if (primary instanceof Exception e) {
			throw e;
		}
		if (primary instanceof Error e) {
			throw e;
		}
	}

	/**
	 * Brings the dimension's files up to date before a panel read job (filter, export): saves the level and waits for
	 * the IO workers. Does nothing while an operator has turned saving off ({@code /save-off}, e.g. for a backup).
	 */
	public void flushForRead(ResourceKey<net.minecraft.world.level.Level> dimension) throws Exception {
		// Each save runs on the server thread; repeated read jobs must not cause repeated lag spikes.
		long now = System.nanoTime();
		Long last = lastFlush.get(dimension);
		if (last != null && now - last < FLUSH_INTERVAL_NANOS) {
			return;
		}
		lastFlush.put(dimension, now);
		ServerLevel level = onServer(() -> {
			ServerLevel target = server.getLevel(dimension);
			if (target == null || !server.isAutoSave() || active) {
				return null;
			}
			target.save(null, false, false);
			return target;
		});
		if (level == null) {
			return;
		}
		ChunkMap chunkMap = level.getChunkSource().chunkMap;
		PoiManager poi = ((ChunkMapAccessor) chunkMap).mcaseserver$poiManager();
		List<SimpleRegionStorage> storages = new ArrayList<>(List.of(chunkMap,
				((SectionStorageAccessor) poi).mcaseserver$storage()));
		EntityPersistentStorage<?> entityStore = ((PersistentEntitySectionManagerAccessor)
				((ServerLevelAccessor) level).mcaseserver$entityManager()).mcaseserver$permanentStorage();
		if (entityStore instanceof EntityStorage entityStorage) {
			storages.add(((EntityStorageAccessor) entityStorage).mcaseserver$storage());
		}
		for (SimpleRegionStorage storage : storages) {
			storage.synchronize(false).get(SYNC_TIMEOUT_S, TimeUnit.SECONDS);
		}
	}

	/** Waits until no chunk, entity, POI or pending save of the affected regions is loaded or in flight. */
	private void waitForUnload(ServerLevel level, LongSet regionKeys) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(unloadTimeoutSeconds);
		List<String> remaining = List.of();
		while (System.nanoTime() < deadline) {
			remaining = onServer(() -> stillLoaded(level, regionKeys, true));
			if (remaining.isEmpty()) {
				return;
			}
			Thread.sleep(250);
		}
		List<String> forced = onServer(() -> forcedIn(level, regionKeys));
		throw new MaintenanceException("Betroffene Chunks werden vom Server geladen gehalten ("
				+ String.join("; ", remaining.subList(0, Math.min(5, remaining.size())))
				+ (forced.isEmpty() ? "" : "; forceload bei " + String.join(" ", forced.subList(0, Math.min(5, forced.size()))))
				+ "). Ursache z. B. /forceload, Portale, Enderperlen oder der Drachenkampf. Nichts geändert.");
	}

	/** Force-loaded chunks inside the affected regions. Runs on the server thread. */
	private static List<String> forcedIn(ServerLevel level, LongSet regionKeys) {
		List<String> list = new ArrayList<>();
		for (long chunk : level.getForceLoadedChunks()) {
			if (regionKeys.contains(regionOf(chunk))) {
				list.add(ChunkPos.getX(chunk) + "," + ChunkPos.getZ(chunk));
			}
		}
		return list;
	}

	/** Runs on the server thread. */
	private static List<String> stillLoaded(ServerLevel level, LongSet regionKeys, boolean anyChunkWrite) {
		List<String> reasons = new ArrayList<>();
		ChunkMapAccessor map = (ChunkMapAccessor) level.getChunkSource().chunkMap;
		addMatches(map.mcaseserver$updatingChunkMap().keySet(), regionKeys, "geladen", reasons);
		addMatches(map.mcaseserver$visibleChunkMap().keySet(), regionKeys, "sichtbar", reasons);
		addMatches(map.mcaseserver$pendingUnloads().keySet(), regionKeys, "wird gespeichert", reasons);
		if (anyChunkWrite && map.mcaseserver$activeChunkWrites().get() > 0) {
			reasons.add("Chunk-Speichervorgänge laufen");
		}
		PersistentEntitySectionManagerAccessor entities = (PersistentEntitySectionManagerAccessor)
				((ServerLevelAccessor) level).mcaseserver$entityManager();
		addMatches(entities.mcaseserver$chunkLoadStatuses().keySet(), regionKeys, "Entities geladen", reasons);
		addMatches(entities.mcaseserver$chunksToUnload(), regionKeys, "Entities werden entladen", reasons);
		SectionStorageAccessor poi = (SectionStorageAccessor) map.mcaseserver$poiManager();
		addMatches(poi.mcaseserver$dirtyChunks(), regionKeys, "POI ungespeichert", reasons);
		return reasons;
	}

	private static void addMatches(Iterable<Long> chunkKeys, LongSet regionKeys, String what, List<String> out) {
		for (long chunk : chunkKeys) {
			if (regionKeys.contains(regionOf(chunk))) {
				out.add(what + " " + ChunkPos.getX(chunk) + "," + ChunkPos.getZ(chunk));
				if (out.size() > 20) {
					return;
				}
			}
		}
	}

	private static long regionOf(long chunkKey) {
		return ChunkPos.pack(ChunkPos.getX(chunkKey) >> 5, ChunkPos.getZ(chunkKey) >> 5);
	}

	/**
	 * POI sections stay in memory after their chunk unloads; drop those of the affected regions so deleted or replaced
	 * POIs are neither served nor written back. Runs on the server thread.
	 *
	 * <p>Walks the entries that are actually in memory instead of every possible position: a world-wide write covers
	 * tens of thousands of regions, and probing each chunk and section would block the server thread for a long time.
	 */
	private static void evictPoi(PoiManager poi, LongSet regionKeys) {
		SectionStorageAccessor sections = (SectionStorageAccessor) poi;
		sections.mcaseserver$loadedChunks().removeIf((long chunk) -> regionKeys.contains(regionOf(chunk)));
		sections.mcaseserver$dirtyChunks().removeIf((long chunk) -> regionKeys.contains(regionOf(chunk)));
		((PoiManagerAccessor) poi).mcaseserver$poiLoadedChunks().removeIf((long chunk) -> regionKeys.contains(regionOf(chunk)));
		sections.mcaseserver$sections().keySet().removeIf((long section) ->
				regionKeys.contains(ChunkPos.pack(SectionPos.x(section) >> 5, SectionPos.z(section) >> 5)));
	}

	/**
	 * The entity storage remembers chunks without entities and then skips reading their entity data. A write may add
	 * entities there (swap, import, chunk editor); without this the server would ignore them and later overwrite them.
	 * Runs on the server thread.
	 */
	private static void evictEmptyEntityChunks(EntityStorage storage, LongSet regionKeys) {
		((EntityStorageAccessor) storage).mcaseserver$emptyChunks().removeIf((long chunk) -> regionKeys.contains(regionOf(chunk)));
	}

	/** The chunk map caches whether a position holds a full chunk; drop entries of the affected regions. */
	private static void evictChunkTypes(ChunkMap chunkMap, LongSet regionKeys) {
		((ChunkMapAccessor) chunkMap).mcaseserver$chunkTypeCache().keySet().removeIf(chunk -> regionKeys.contains(regionOf(chunk)));
	}

	/**
	 * Test-only delay ({@code -Dmcaseserver.test.sleepAt=<step>:<millis>}) to make shutdown and concurrency races
	 * reproducible; never set in production.
	 */
	private static void testPause(String step) {
		String spec = System.getProperty("mcaseserver.test.sleepAt", "");
		int colon = spec.lastIndexOf(':');
		if (colon <= 0 || !spec.substring(0, colon).equals(step)) {
			return;
		}
		try {
			long millis = Long.parseLong(spec.substring(colon + 1));
			LOGGER.warn("MCASeServer TEST: sleeping {} ms at {}", millis, step);
			Thread.sleep(millis);
		} catch (NumberFormatException e) {
			LOGGER.warn("MCASeServer TEST: invalid mcaseserver.test.sleepAt value");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private <T> T onServer(Callable<T> task) throws Exception {
		if (server.isSameThread()) {
			throw new IllegalStateException("maintenance must not run on the server thread");
		}
		if (stopping) {
			throw new MaintenanceException("Server wird gestoppt; Vorgang abgebrochen.");
		}
		CompletableFuture<T> future = new CompletableFuture<>();
		server.execute(() -> {
			try {
				future.complete(task.call());
			} catch (Throwable t) {
				future.completeExceptionally(t);
			}
		});
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SERVER_CALL_TIMEOUT_S);
		while (true) {
			try {
				return future.get(100, TimeUnit.MILLISECONDS);
			} catch (java.util.concurrent.TimeoutException e) {
				if (stopping) {
					throw new MaintenanceException("Server wird gestoppt; Vorgang abgebrochen.");
				}
				if (System.nanoTime() > deadline) {
					throw e;
				}
			}
		}
	}

	private void writeMarker(WorldWrite write) throws IOException {
		Files.createDirectories(markerFile.getParent());
		String json = "{\"started\":\"" + Instant.now() + "\",\"dimension\":\"" + write.dimension().replace("\"", "")
				+ "\",\"regions\":" + write.regions().size() + "}\n";
		Files.writeString(markerFile, json, StandardCharsets.UTF_8);
	}

	/** Hooks connecting transactions to the tripwire, plus the test-only crash switch. */
	private final class ContextImpl implements WorldWrite.Context {
		private final WorldWrite write;
		private final String haltAt = System.getProperty("mcaseserver.test.haltAt", "");

		ContextImpl(WorldWrite write) {
			this.write = write;
		}

		@Override
		public Transaction.Hooks hooks() {
			return new Transaction.Hooks() {
				@Override
				public void step(String name) {
					testPause(name);
					if (!haltAt.isEmpty() && haltAt.equals(name)) {
						// Test-only crash simulation (-Dmcaseserver.test.haltAt=<step>); never reachable from the panel.
						LOGGER.error("MCASeServer TEST: halting the JVM at transaction step {}", name);
						Runtime.getRuntime().halt(1);
					}
				}

				@Override
				public void beforeCommit() throws IOException {
					if (!RegionLocks.tryEnterCommit()) {
						throw new IOException("Server hat auf " + RegionLocks.trippedAt() + " zugegriffen");
					}
				}

				@Override
				public void afterCommit() {
					RegionLocks.leaveCommit();
				}
			};
		}

		@Override
		public Path journalDir() {
			return journalDir;
		}

		@Override
		public void progress(long done, long total, String message) {
			// Progress is reported by the job itself; nothing to do here.
		}

		@Override
		public boolean cancelled() {
			return false;
		}

		@Override
		public String toString() {
			return "WriteContext[" + write.dimension() + "]";
		}
	}
}
