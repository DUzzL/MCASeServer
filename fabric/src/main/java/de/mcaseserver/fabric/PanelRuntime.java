package de.mcaseserver.fabric;

import de.mcaseserver.core.txn.Recovery;
import de.mcaseserver.fabric.maintenance.MaintenanceController;
import de.mcaseserver.web.PanelWeb;
import de.mcaseserver.web.auth.AuthService;
import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.config.PanelConfig;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The running panel on this server: operator snapshot, web server and status. */
final class PanelRuntime {
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");

	private final MinecraftServer server;
	private final PanelConfig config;
	private final OpSnapshotService ops;
	private PanelWeb web;
	private MaintenanceController maintenance;
	private volatile boolean running;

	private final List<Recovery.Result> recoveries;
	private final List<de.mcaseserver.web.api.ScheduledWrites.Outcome> scheduled;

	PanelRuntime(MinecraftServer server, PanelConfig config, List<Recovery.Result> recoveries,
			List<de.mcaseserver.web.api.ScheduledWrites.Outcome> scheduled) {
		this.server = server;
		this.config = config;
		this.recoveries = recoveries;
		this.scheduled = scheduled;
		this.ops = new OpSnapshotService(server, this::opsChanged);
	}

	OpSnapshotService opService() {
		return ops;
	}

	/** Starts the web panel; failures are logged and leave the panel disabled (the game server keeps running). */
	void start() {
		ops.refresh();
		Path serverDir = server.getServerDirectory();
		try {
			maintenance = new MaintenanceController(server,
					serverDir.resolve("mcaseserver").resolve("state").resolve("maintenance.json"),
					McaseServerMod.journalDir(server), config.write().unloadTimeoutSeconds(), config.write().kickMessage());
			web = new PanelWeb(config, new FabricServerBridge(server, ops, maintenance), serverDir, serverDir.resolve("mcaseserver"),
					serverDir.resolve("logs"), Clock.systemUTC());
			InetSocketAddress address = web.start();
			for (Recovery.Result result : recoveries) {
				if (result.outcome() == Recovery.Outcome.UNRESOLVED) {
					web.blockWrites("Ein unterbrochener Schreibvorgang konnte beim Start nicht aufgelöst werden ("
							+ result.txId() + "). Details im Server-Log. Schreiben ist bis zum nächsten Neustart gesperrt.");
				}
				web.recordSystemEvent("recovery." + result.outcome().name().toLowerCase(java.util.Locale.ROOT),
						java.util.Map.of("tx", result.txId(), "files", Integer.toString(result.targets().size()),
								"detail", result.detail()));
			}
			for (de.mcaseserver.web.api.ScheduledWrites.Outcome outcome : scheduled) {
				java.util.Map<String, String> details = new java.util.HashMap<>();
				details.put("scheduledId", outcome.id());
				details.put("operation", outcome.operation());
				details.put("dimension", outcome.dimension());
				details.put("status", outcome.status());
				details.put("detail", outcome.detail());
				details.put("regionsDone", Integer.toString(outcome.unitsDone()));
				web.recordSystemEvent("ops.scheduled.result", details);
			}
			running = true;
			logStartup(address);
		} catch (Exception e) {
			LOGGER.error("MCASeServer: web panel could not be started; the panel stays disabled. Cause: {}",
					e.toString());
			if (web != null) {
				web.close();
				web = null;
			}
		}
	}

	void stop() {
		running = false;
		if (maintenance != null) {
			maintenance.serverStopping();
		}
		if (web != null) {
			web.close();
			web = null;
		}
	}

	private void opsChanged(OpSnapshot snapshot) {
		if (web != null) {
			web.auth().onOpsChanged(snapshot);
		}
	}

	private void logStartup(InetSocketAddress address) {
		var n = config.network();
		LOGGER.info("MCASeServer panel listening on {} ({})", address, config.tls().enabled() ? "HTTPS" : "HTTP");
		if (web.tlsFingerprint() != null) {
			LOGGER.info("MCASeServer TLS certificate SHA-256: {}", web.tlsFingerprint());
		}
		if (address.getAddress().isAnyLocalAddress()) {
			LOGGER.warn("MCASeServer panel is reachable on ALL network interfaces ({}). Make sure HTTPS is used.",
					n.bindAddress());
		}
		if (!config.tls().enabled() && n.trustedProxies().isEmpty() && !address.getAddress().isLoopbackAddress()) {
			LOGGER.warn("MCASeServer: neither TLS nor a trusted reverse proxy is configured; remote logins are refused.");
		}
		if (n.allowInsecureHttp()) {
			LOGGER.warn("==============================================================================");
			LOGGER.warn("MCASeServer: network.allowInsecureHttp is ENABLED. Passwords and session cookies");
			LOGGER.warn("can be read by anyone on the network path. Use HTTPS instead.");
			LOGGER.warn("==============================================================================");
		}
		if (n.publicBaseUrl().isEmpty() && !address.getAddress().isLoopbackAddress()) {
			LOGGER.warn("MCASeServer: network.publicBaseUrl is empty; remote browsers are rejected by the Host check "
					+ "until publicBaseUrl or network.allowedHosts is set.");
		}
		if (!server.usesAuthentication()) {
			LOGGER.warn("MCASeServer: server runs with online-mode=false; panel access can only be set up from the "
					+ "server console.");
		}
		if (config.features().unsafeScripts()) {
			LOGGER.warn("MCASeServer: features.unsafeScripts is ENABLED: panel users can run arbitrary code on this host.");
		}
	}

	boolean running() {
		return running && web != null;
	}

	OpSnapshot ops() {
		return ops.current();
	}

	int minPermissionLevel() {
		return config.auth().minPermissionLevel();
	}

	boolean onlineMode() {
		return server.usesAuthentication();
	}

	boolean trustProxyForwardedIdentity() {
		return config.auth().trustProxyForwardedIdentity();
	}

	AuthService auth() {
		return web.auth();
	}

	boolean hasPublicBaseUrl() {
		return !config.network().publicBaseUrl().isEmpty();
	}

	/** Base URL for links in chat: the configured public URL, else a local URL. */
	String baseUrl() {
		String configured = config.network().publicBaseUrl();
		if (!configured.isEmpty()) {
			return configured.endsWith("/") ? configured.substring(0, configured.length() - 1) : configured;
		}
		String scheme = config.tls().enabled() ? "https" : "http";
		return scheme + "://localhost:" + config.network().port();
	}

	/** Accounts are addressed by current operators; former operators can be handled via their UUID later. */
	UUID knownAccountByName(String name) {
		return null;
	}

	List<String> statusLines() {
		List<String> lines = new ArrayList<>();
		if (!running()) {
			lines.add("MCASeServer: Panel ist NICHT aktiv (siehe Server-Log).");
			return lines;
		}
		lines.add("MCASeServer: Panel aktiv auf " + web.address() + " (" + (config.tls().enabled() ? "HTTPS" : "HTTP")
				+ "), URL " + baseUrl());
		lines.add(" Sessions: " + web.auth().sessions().count() + ", Operatoren: " + ops.current().size()
				+ ", Mindeststufe: " + minPermissionLevel());
		if (config.network().allowInsecureHttp()) {
			lines.add(" WARNUNG: allowInsecureHttp ist aktiv.");
		}
		if (!server.usesAuthentication()) {
			lines.add(" Hinweis: online-mode=false, Einrichtung nur über die Konsole.");
		}
		if (web.auditFailures() > 0) {
			lines.add(" WARNUNG: " + web.auditFailures() + " Audit-Einträge konnten nicht geschrieben werden.");
		}
		return lines;
	}

	String reloadTls() {
		try {
			return web.reloadTls();
		} catch (Exception e) {
			LOGGER.error("MCASeServer: TLS reload failed: {}", e.toString());
			return "TLS-Neuladen fehlgeschlagen, siehe Server-Log.";
		}
	}
}
