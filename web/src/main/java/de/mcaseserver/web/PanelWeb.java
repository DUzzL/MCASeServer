package de.mcaseserver.web;

import de.mcaseserver.core.render.RegionRenderer;
import de.mcaseserver.web.api.AuthApi;
import de.mcaseserver.web.api.ChunkApi;
import de.mcaseserver.web.api.OverlayApi;
import de.mcaseserver.web.api.ScriptAccess;
import de.mcaseserver.web.api.ExportApi;
import de.mcaseserver.web.api.FilterApi;
import de.mcaseserver.web.api.UploadApi;
import de.mcaseserver.web.api.OpsApi;
import de.mcaseserver.web.ops.PlanStore;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.api.WorldApi;
import de.mcaseserver.web.audit.AuditEvent;
import de.mcaseserver.web.audit.AuditLog;
import de.mcaseserver.web.audit.AuditThrottle;
import de.mcaseserver.web.auth.AccountStore;
import de.mcaseserver.web.auth.AuthEventSink;
import de.mcaseserver.web.auth.AuthService;
import de.mcaseserver.web.auth.OneTimeTokens;
import de.mcaseserver.web.auth.PasswordHasher;
import de.mcaseserver.web.auth.RateLimiter;
import de.mcaseserver.web.auth.SessionManager;
import de.mcaseserver.web.config.PanelConfig;
import de.mcaseserver.web.http.Dispatcher;
import de.mcaseserver.web.http.HttpSettings;
import de.mcaseserver.web.http.PanelHttpServer;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.http.StaticAssets;
import de.mcaseserver.web.http.TlsContexts;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.tiles.TileService;
import de.mcaseserver.web.world.WorldPaths;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Assembles and runs the web panel: audit log, authentication, routes and the HTTP server. Created by the Fabric
 * integration after the configuration was validated.
 */
public final class PanelWeb implements AutoCloseable {
	private final PanelConfig config;
	private final Path serverDir;
	private final AuditLog audit;
	private final AuthService auth;
	private final PanelHttpServer server;
	private final TileService tiles;
	private final JobManager jobs;
	private final OpsApi ops;
	private final String tlsFingerprint;
	private InetSocketAddress address;

	/**
	 * @param serverDir server working directory (relative TLS paths resolve against it)
	 * @param dataDir   the mod's data directory ({@code mcaseserver/})
	 * @param logDir    directory for the audit log ({@code logs/})
	 */
	public PanelWeb(PanelConfig config, ServerBridge bridge, Path serverDir, Path dataDir, Path logDir, Clock clock)
			throws IOException, GeneralSecurityException {
		this.config = config;
		this.serverDir = serverDir;
		this.audit = new AuditLog(logDir, config.audit().retentionDays(), clock);
		AuditThrottle throttle = new AuditThrottle(clock);
		AuthEventSink sink = (type, account, name, client, sessionTag, details) -> {
			Map<String, String> logged = throttle.admit(type, client == null ? null : client.ip(), details);
			if (logged != null) {
				audit.log(new AuditEvent(type, account, name, client == null ? null : client.ip(),
						client == null ? null : client.proxyChain(), client == null ? null : client.userAgent(),
						sessionTag, logged, null));
			}
		};

		AccountStore accounts = AccountStore.load(dataDir.resolve("accounts.json"));
		var a = config.auth();
		var s = config.sessions();
		SessionManager sessions = new SessionManager(clock, Duration.ofMinutes(s.idleTimeoutMinutes()),
				Duration.ofMinutes(s.maxLifetimeMinutes()), s.maxPerAccount());
		PasswordHasher hasher = new PasswordHasher(a.argon2().memoryKiB(), a.argon2().iterations(),
				a.argon2().parallelism(), 2);
		Duration stepUp = Duration.ofMinutes(Math.max(2, a.stepUpGraceMinutes()));
		this.auth = new AuthService(clock, new AuthService.Settings(a.minPermissionLevel(), a.requireTotp(),
				a.allowIngameTokenLogin(), stepUp, Duration.ofMinutes(15), Duration.ofMinutes(2)), accounts, sessions,
				new OneTimeTokens(clock), hasher, new RateLimiter(clock, config.rateLimits().loginPerIpPerMinute()),
				bridge, sink);

		var n = config.network();
		HttpSettings http = new HttpSettings(n.bindAddress(), n.port(), n.publicBaseUrl(), n.allowedHosts(),
				n.trustedProxies(), n.ipAllowlist(), n.allowInsecureHttp(), config.tls().enabled(), config.tls().hsts(),
				config.rateLimits().maxConnections(), config.rateLimits().maxConnectionsPerIp(), 256 * 1024, 2, 32,
				java.util.Set.of("/api/ops/plan", ExportApi.EXPORT_PATH, ExportApi.IMAGE_PATH, FilterApi.RUN_PATH,
						UploadApi.CHUNK_PATH), 4 * 1024 * 1024 + 64 * 1024);
		StaticAssets assets = StaticAssets.load(PanelWeb.class);
		Router router = new Router();
		AuthApi authApi = new AuthApi(auth, bridge, assets);
		authApi.register(router);

		var limits = config.limits();
		WorldPaths paths = new WorldPaths(bridge.dimensions());
		int tileThreads = limits.tileThreads() > 0 ? limits.tileThreads()
				: Math.max(1, Runtime.getRuntime().availableProcessors() / 4);
		WriteGate gate = new WriteGate();
		this.tiles = new TileService(paths, new RegionRenderer(), tileThreads, limits.tileCacheMemoryMb() * 1024L * 1024L,
				limits.maxChunkBytes(), bridge::averageTickMillis, limits.pauseAboveMspt(), gate);
		this.jobs = new JobManager(clock, limits.maxConcurrentJobs(), Duration.ofDays(config.jobs().retentionDays()),
				dataDir.resolve("jobs"));
		new WorldApi(bridge, paths, tiles, jobs, limits.maxChunkBytes(), limits.pauseAboveMspt(), gate).register(router);
		UploadApi uploads = new UploadApi(bridge, jobs, sink, dataDir.resolve("uploads"), limits.maxUploadBytes(),
				Duration.ofHours(config.jobs().exportRetentionHours()), clock);
		uploads.register(router);
		this.ops = new OpsApi(bridge, auth, paths, jobs, new PlanStore(clock, Duration.ofMinutes(10)), sink,
				limits.maxChunkBytes(), limits.pauseAboveMspt(), gate);
		ops.useUploads(uploads);
		ScriptAccess scriptAccess = new ScriptAccess(config.features().unsafeScripts(), clock,
				dataDir.resolve("scripts"), sink);
		ops.useScripts(scriptAccess);
		ops.useScheduledDir(dataDir.resolve("state").resolve("pending"));
		ops.register(router);
		FilterApi filters = new FilterApi(bridge, paths, jobs, limits.maxChunkBytes(), limits.pauseAboveMspt(), gate,
				clock);
		filters.register(router);
		filters.useScripts(scriptAccess);
		new ChunkApi(paths, limits.maxChunkBytes(), gate).register(router);
		new OverlayApi(paths, tiles, limits.maxChunkBytes(), gate).register(router);
		ops.useFilterResults(filters);
		ExportApi export = new ExportApi(bridge, paths, jobs, sink, dataDir.resolve("exports"),
				Duration.ofHours(config.jobs().exportRetentionHours()), limits.maxExportBytes(), limits.maxChunkBytes(),
				limits.pauseAboveMspt(), gate, clock);
		export.useFilterResults(filters);
		export.register(router);
		Dispatcher dispatcher = new Dispatcher(http, router, assets, auth);
		authApi.bind(dispatcher);

		TlsContexts.Loaded tls = config.tls().enabled() ? TlsContexts.load(config.tls(), serverDir) : null;
		this.tlsFingerprint = tls == null ? null : tls.fingerprint();
		this.server = new PanelHttpServer(http, dispatcher, tls == null ? null : tls::context);
	}

	public InetSocketAddress start() throws InterruptedException {
		address = server.start();
		Map<String, String> details = new HashMap<>();
		details.put("address", address.toString());
		details.put("tls", Boolean.toString(config.tls().enabled()));
		audit.log(new AuditEvent("panel.started", null, null, null, null, null, null, details, null));
		return address;
	}

	/** Audit entry for events outside a request (start-up recovery and similar). */
	public void recordSystemEvent(String type, Map<String, String> details) {
		audit.log(new AuditEvent(type, null, null, null, null, null, null, details, null));
	}

	/** Disables world writes, e.g. while an interrupted write could not be recovered. */
	public void blockWrites(String reason) {
		ops.blockWrites(reason);
	}

	public AuthService auth() {
		return auth;
	}

	public InetSocketAddress address() {
		return address;
	}

	public String tlsFingerprint() {
		return tlsFingerprint;
	}

	public long auditFailures() {
		return audit.failureCount();
	}

	/** Reloads the TLS certificate for new connections. */
	public String reloadTls() throws IOException, GeneralSecurityException {
		if (!config.tls().enabled()) {
			return "TLS ist nicht aktiviert.";
		}
		TlsContexts.Loaded loaded = TlsContexts.load(config.tls(), serverDir);
		server.updateSslContext(loaded.context());
		audit.log(new AuditEvent("tls.reloaded", null, null, null, null, null, null, Map.of(), null));
		return "Zertifikat neu geladen, SHA-256 " + loaded.fingerprint();
	}

	@Override
	public void close() {
		server.close();
		// Give a running world write the chance to finish its current region and leave maintenance cleanly.
		jobs.close(Duration.ofSeconds(90));
		tiles.close();
		auth.sessions().revokeAll();
		audit.log(new AuditEvent("panel.stopped", null, null, null, null, null, null, Map.of(), null));
		audit.close();
	}
}
