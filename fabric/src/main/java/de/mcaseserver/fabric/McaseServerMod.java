package de.mcaseserver.fabric;

import de.mcaseserver.core.McaseCore;
import de.mcaseserver.web.config.ConfigLoader;
import de.mcaseserver.core.txn.Recovery;
import de.mcaseserver.web.api.ScheduledWrites;
import de.mcaseserver.fabric.maintenance.MaintenanceController;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dedicated-server entrypoint. The configuration is loaded before the worlds; the web panel starts once the server is
 * fully started and stops before the server shuts down.
 */
public final class McaseServerMod implements DedicatedServerModInitializer {
	public static final String MOD_ID = "mcaseserver";
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");

	private volatile PanelRuntime runtime;
	private ConfigLoader.LoadResult config;
	private final List<Recovery.Result> recoveries = new ArrayList<>();
	private final List<ScheduledWrites.Outcome> scheduled = new ArrayList<>();

	/** Journal of world-write transactions; inside the world folder so it moves with the world. */
	static Path journalDir(MinecraftServer server) {
		return server.getWorldPath(LevelResource.ROOT).resolve("mcaseserver-journal");
	}

	@Override
	public void onInitializeServer() {
		LOGGER.info("MCASeServer initializing (core {})", McaseCore.VERSION_TAG);
		McaseCommands commands = new McaseCommands(() -> runtime);
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				commands.register(dispatcher));

		ServerLifecycleEvents.SERVER_STARTING.register(this::onStarting);
		ServerLifecycleEvents.SERVER_STARTED.register(this::onStarted);
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> onStopping());
		// Logins that passed the login check just before maintenance began are disconnected on join.
		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
			if (MaintenanceController.active()) {
				handler.disconnect(MaintenanceController.kickMessage());
			}
		});
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			PanelRuntime current = runtime;
			if (current != null) {
				current.opService().tick();
			}
		});
	}

	private void onStarting(MinecraftServer server) {
		// Worlds are not loaded yet here (verified for 26.3): complete or undo interrupted world writes first.
		recoverInterruptedWrites(server);
		Path file = FabricLoader.getInstance().getConfigDir().resolve("mcaseserver.json");
		config = ConfigLoader.load(file);
		config.warnings().forEach(w -> LOGGER.warn("MCASeServer config: {}", w));
		config.errors().forEach(e -> LOGGER.error("MCASeServer config: {}", e));
		if (!config.ok()) {
			LOGGER.error("MCASeServer: configuration {} is invalid; the panel is disabled.", file);
		}
		runScheduledWrites(server);
	}

	private void recoverInterruptedWrites(MinecraftServer server) {
		recoveries.clear();
		Path marker = server.getServerDirectory().resolve("mcaseserver").resolve("state").resolve("maintenance.json");
		try {
			if (Files.exists(marker)) {
				LOGGER.warn("MCASeServer: the server stopped during a world write (maintenance marker found); recovering");
				Files.delete(marker);
			}
			List<Recovery.Result> results = Recovery.recoverAll(journalDir(server));
			recoveries.addAll(results);
			for (Recovery.Result result : results) {
				if (result.outcome() == Recovery.Outcome.UNRESOLVED) {
					LOGGER.error("MCASeServer RECOVERY: transaction {} could NOT be resolved ({}); affected files: {}. "
							+ "Undo copies were kept next to the files. Restore from backup if in doubt.",
							result.txId(), result.detail(), result.unresolved());
				} else {
					LOGGER.warn("MCASeServer RECOVERY: transaction {} {} ({} file(s))", result.txId(),
							result.outcome() == Recovery.Outcome.ROLLED_BACK ? "rolled back (world unchanged)"
									: "completed", result.targets().size());
				}
			}
		} catch (IOException | RuntimeException e) {
			LOGGER.error("MCASeServer RECOVERY failed; world writes stay disabled until this is resolved", e);
			recoveries.add(new Recovery.Result("unknown", Recovery.Outcome.UNRESOLVED, List.of(), List.of(), e.toString()));
		}
	}

	/**
	 * Applies writes that operators scheduled for this start (variant C). Runs before any world is loaded, after the
	 * recovery, and only if that recovery left nothing unresolved.
	 */
	private void runScheduledWrites(MinecraftServer server) {
		scheduled.clear();
		Path dir = server.getServerDirectory().resolve("mcaseserver").resolve("state").resolve("pending");
		if (!Files.isDirectory(dir)) {
			return;
		}
		if (recoveries.stream().anyMatch(r -> r.outcome() == Recovery.Outcome.UNRESOLVED)) {
			LOGGER.error("MCASeServer: scheduled world writes are skipped because a recovery is unresolved");
			return;
		}
		if (config == null || !config.ok() || !config.config().enabled()) {
			LOGGER.warn("MCASeServer: scheduled world writes are kept but not applied while the panel is disabled");
			return;
		}
		Path worldRoot = server.getWorldPath(LevelResource.ROOT);
		Path dimensionsRoot = worldRoot.resolve("dimensions").toAbsolutePath().normalize();
		int maxChunkBytes = config.config().limits().maxChunkBytes();
		int minLevel = config.config().auth().minPermissionLevel();
		java.util.Map<java.util.UUID, Integer> opLevels = readOpLevels(server.getServerDirectory().resolve("ops.json"));
		de.mcaseserver.web.auth.AccountStore accounts;
		try {
			accounts = de.mcaseserver.web.auth.AccountStore.load(
					server.getServerDirectory().resolve("mcaseserver").resolve("accounts.json"));
		} catch (IOException | RuntimeException e) {
			LOGGER.error("MCASeServer: scheduled world writes are skipped: accounts cannot be read", e);
			return;
		}
		scheduled.addAll(ScheduledWrites.runAll(dir, journalDir(server),
				server.getServerDirectory().resolve("mcaseserver").resolve("jobs"), id -> {
					// Strict dimension id: namespace:path with plain segments only, resolving inside dimensions/.
					if (id == null || !id.matches("[a-z0-9_.-]{1,64}:[a-z0-9_-]{1,64}(/[a-z0-9_-]{1,64}){0,7}")) {
						return null;
					}
					net.minecraft.resources.Identifier identifier = net.minecraft.resources.Identifier.tryParse(id);
					if (identifier == null) {
						return null;
					}
					Path folder = net.minecraft.world.level.dimension.DimensionType.getStorageFolder(
							net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION,
									identifier), worldRoot).toAbsolutePath().normalize();
					return folder.startsWith(dimensionsRoot) && Files.isDirectory(folder) ? folder : null;
				}, maxChunkBytes, (owner, credentialVersion) -> {
					Integer level = opLevels.get(owner);
					de.mcaseserver.web.auth.Account account = accounts.get(owner);
					return level != null && level >= minLevel && account != null && account.hasPassword()
							&& account.credentialVersion() == credentialVersion;
				}, config.config().features().unsafeScripts()
						? new de.mcaseserver.core.script.ScriptEngine(de.mcaseserver.core.script.ScriptPolicy.on())
						: null));
		for (ScheduledWrites.Outcome outcome : scheduled) {
			if (outcome.status().equals("completed")) {
				LOGGER.warn("MCASeServer: scheduled write {} ({} in {}) applied at start: {} of {} region(s)",
						outcome.id(), outcome.operation(), outcome.dimension(), outcome.unitsDone(), outcome.unitsPlanned());
			} else {
				LOGGER.error("MCASeServer: scheduled write {} ({} in {}) NOT applied: {} - {} ({} of {} region(s) done)",
						outcome.id(), outcome.operation(), outcome.dimension(), outcome.status(), outcome.detail(),
						outcome.unitsDone(), outcome.unitsPlanned());
			}
		}
	}

	/** Operator levels from ops.json (read directly: the player list is not created yet at this point). */
	private static java.util.Map<java.util.UUID, Integer> readOpLevels(Path opsFile) {
		java.util.Map<java.util.UUID, Integer> levels = new java.util.HashMap<>();
		try {
			com.google.gson.JsonArray ops = com.google.gson.JsonParser.parseString(
					Files.readString(opsFile, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonArray();
			for (com.google.gson.JsonElement element : ops) {
				com.google.gson.JsonObject op = element.getAsJsonObject();
				levels.put(java.util.UUID.fromString(op.get("uuid").getAsString()), op.get("level").getAsInt());
			}
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("MCASeServer: ops.json could not be read for scheduled writes; none will be applied");
		}
		return levels;
	}

	private void onStarted(MinecraftServer server) {
		if (config == null || !config.ok() || !config.config().enabled()) {
			if (config != null && config.ok()) {
				LOGGER.info("MCASeServer panel is disabled in the configuration.");
			}
			return;
		}
		PanelRuntime created = new PanelRuntime(server, config.config(), List.copyOf(recoveries),
				List.copyOf(scheduled));
		OpHooks.setListener(created.opService()::markChanged);
		runtime = created;
		created.start();
		SelfTest.runIfRequested(server);
	}

	private void onStopping() {
		PanelRuntime current = runtime;
		runtime = null;
		OpHooks.setListener(() -> {
		});
		if (current != null) {
			current.stop();
		}
	}
}
