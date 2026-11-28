package de.mcaseserver.fabric;

import de.mcaseserver.web.ServerBridge;
import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.fabric.maintenance.MaintenanceController;
import de.mcaseserver.web.ops.MaintenanceException;
import de.mcaseserver.web.ops.WorldWrite;
import de.mcaseserver.web.world.DimensionInfo;
import de.mcaseserver.web.world.PlayerDataFiles;
import de.mcaseserver.web.world.WorldPaths;
import de.mcaseserver.core.filter.FilterContext.PlayerPoint;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

/** {@link ServerBridge} backed by the running server. Never blocks the caller on the server thread. */
final class FabricServerBridge implements ServerBridge {
	private final MinecraftServer server;
	private final OpSnapshotService ops;

	private final List<DimensionInfo> dimensions;
	private final Map<String, ResourceKey<Level>> keys = new HashMap<>();
	private final MaintenanceController maintenance;

	/** Must be created on the server thread after the levels are loaded. */
	FabricServerBridge(MinecraftServer server, OpSnapshotService ops, MaintenanceController maintenance) {
		this.server = server;
		this.ops = ops;
		this.maintenance = maintenance;
		Path root = server.getWorldPath(LevelResource.ROOT);
		List<DimensionInfo> list = new ArrayList<>();
		for (ResourceKey<Level> key : server.levelKeys()) {
			list.add(new DimensionInfo(key.identifier().toString(), DimensionType.getStorageFolder(key, root)));
			keys.put(key.identifier().toString(), key);
		}
		list.sort((a, b) -> a.id().compareTo(b.id()));
		this.dimensions = List.copyOf(list);
	}

	@Override
	public List<DimensionInfo> dimensions() {
		return dimensions;
	}

	/** One write at a time; a second caller waits (write jobs are serialised anyway). */
	@Override
	public synchronized void runWorldWrite(WorldWrite write) throws Exception {
		ResourceKey<Level> key = keys.get(write.dimension());
		DimensionInfo info = dimensions.stream().filter(d -> d.id().equals(write.dimension())).findFirst().orElse(null);
		if (key == null || info == null) {
			throw new MaintenanceException("Unbekannte Dimension: " + write.dimension());
		}
		Map<String, Path> folders = new LinkedHashMap<>();
		for (WorldPaths.Kind kind : WorldPaths.Kind.values()) {
			folders.put(kind.folder(), info.directory().resolve(kind.folder()));
		}
		maintenance.run(write, key, folders);
	}

	@Override
	public void flushForRead(String dimension) throws Exception {
		ResourceKey<Level> key = keys.get(dimension);
		if (key != null) {
			maintenance.flushForRead(key);
		}
	}

	@Override
	public double averageTickMillis() {
		return server.getAverageTickTimeNanos() / 1_000_000.0;
	}

	@Override
	public OpSnapshot ops() {
		return ops.current();
	}

	@Override
	public boolean onlineMode() {
		return server.usesAuthentication();
	}

	@Override
	public boolean notifyPlayer(UUID player, String message) {
		server.execute(() -> {
			ServerPlayer online = server.getPlayerList().getPlayer(player);
			if (online != null) {
				online.sendSystemMessage(Component.literal(message));
			}
		});
		return true;
	}

	@Override
	public List<PlayerPoint> playerLocations() {
		PlayerDataFiles.Players saved = PlayerDataFiles.read(playerDataDir());
		return PlayerDataFiles.merge(saved.locations(), live(player -> PlayerPoint.ofBlock(
				player.level().dimension().identifier().toString(), player.getBlockX(), player.getBlockZ())));
	}

	@Override
	public List<PlayerPoint> playerSpawns() {
		PlayerDataFiles.Players saved = PlayerDataFiles.read(playerDataDir());
		return PlayerDataFiles.merge(saved.spawns(), live(player -> {
			ServerPlayer.RespawnConfig config = player.getRespawnConfig();
			if (config == null) {
				return null;
			}
			var pos = config.respawnData().globalPos();
			return PlayerPoint.ofBlock(pos.dimension().identifier().toString(), pos.pos().getX(), pos.pos().getZ());
		}));
	}

	private Path playerDataDir() {
		return server.getWorldPath(LevelResource.PLAYER_DATA_DIR);
	}

	/** Reads online players on the server thread; empty if the server does not answer within two seconds. */
	private Map<UUID, PlayerPoint> live(java.util.function.Function<ServerPlayer, PlayerPoint> read) {
		java.util.concurrent.CompletableFuture<Map<UUID, PlayerPoint>> future = new java.util.concurrent.CompletableFuture<>();
		server.execute(() -> {
			Map<UUID, PlayerPoint> points = new HashMap<>();
			try {
				for (ServerPlayer player : server.getPlayerList().getPlayers()) {
					PlayerPoint point = read.apply(player);
					if (point != null) {
						points.put(player.getUUID(), point);
					}
				}
			} catch (RuntimeException e) {
				// Partial data is fine for a filter context.
			}
			future.complete(points);
		});
		try {
			return future.get(2, java.util.concurrent.TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return Map.of();
		} catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
			return Map.of();
		}
	}
}
