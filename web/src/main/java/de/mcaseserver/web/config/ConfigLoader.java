package de.mcaseserver.web.config;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads and validates {@code config/mcaseserver.json}.
 *
 * <p>The file is parsed into a Gson tree and mapped by hand (no reflection-based binding). Missing keys keep
 * their defaults. Unknown keys produce a warning, wrong types and out-of-range values produce an error; both name
 * the JSON path. Nothing here throws for bad input: if {@link LoadResult#ok()} is {@code false} the caller must
 * not start the panel (the Minecraft server keeps running).</p>
 *
 * <p>Secret values ({@code tls.keystorePassword}) are never copied into warnings or errors. The parser is Gson's
 * lenient {@link JsonParser}, so comments and unquoted keys are tolerated; the file written on first start is
 * strict JSON.</p>
 */
public final class ConfigLoader {
	/** Text of the {@code _doc} entry in the generated file. */
	public static final String DOC_TEXT = "MCASeServer configuration. Read docs/security.md before changing network,"
		+ " tls or auth settings. Unknown keys are reported as warnings; invalid values disable the panel (not the"
		+ " server). File paths are relative to the server directory. features.unsafeScripts allows code execution"
		+ " on the host and must stay false unless every panel user is fully trusted.";

	private static final long MAX_FILE_BYTES = 1L << 20;
	private static final int MAX_MESSAGES = 200;
	private static final int MAX_LIST_ENTRIES = 1000;
	private static final int MAX_IMPORT_ROOTS = 64;
	private static final int MAX_PATH_CHARS = 1024;
	private static final long MAX_RATE = 1_000_000L;

	private static final Pattern HOSTNAME = Pattern.compile(
		"[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?([.][a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*");
	private static final Pattern PORT = Pattern.compile("[0-9]{1,5}");
	private static final Pattern JSON_LOCATION = Pattern.compile("at line [0-9]+ column [0-9]+( path [$][A-Za-z0-9_.\\[\\]]*)?");

	private ConfigLoader() {
	}

	/**
	 * Outcome of loading the configuration.
	 *
	 * @param config   the configuration; if there are errors this is the defaults with {@code enabled=false}, never
	 *                 a partially valid mix
	 * @param warnings non-fatal findings (unknown keys, suspicious combinations)
	 * @param errors   fatal findings; the panel must not start if this is non-empty
	 */
	public record LoadResult(PanelConfig config, List<String> warnings, List<String> errors) {
		public LoadResult {
			warnings = List.copyOf(warnings);
			errors = List.copyOf(errors);
		}

		/** Returns {@code true} if the configuration is usable. */
		public boolean ok() {
			return errors.isEmpty();
		}
	}

	/**
	 * Loads the configuration. If the file does not exist, the defaults are written to it (atomically) and returned.
	 * Failing to write the defaults is only a warning.
	 */
	public static LoadResult load(Path file) {
		if (Files.notExists(file)) {
			List<String> warnings = new ArrayList<>();
			try {
				writeDefaults(file);
			} catch (IOException | RuntimeException e) {
				warnings.add("Could not write default configuration file: " + describe(e));
			}
			return new LoadResult(PanelConfig.defaults(), warnings, List.of());
		}
		String text;
		try {
			if (Files.size(file) > MAX_FILE_BYTES) {
				return failure("Configuration file is larger than " + MAX_FILE_BYTES + " bytes");
			}
			text = Files.readString(file, StandardCharsets.UTF_8);
		} catch (IOException | RuntimeException e) {
			return failure("Could not read configuration file: " + describe(e));
		}
		return parse(text);
	}

	/** Parses and validates configuration text. Never throws. */
	public static LoadResult parse(String json) {
		Mapper mapper = new Mapper();
		PanelConfig config;
		try {
			config = mapper.map(json);
		} catch (RuntimeException e) {
			return failure("Internal error while reading configuration: " + e.getClass().getSimpleName());
		}
		if (!mapper.errors.isEmpty()) {
			config = PanelConfig.defaults().withEnabled(false);
		}
		return new LoadResult(config, mapper.warnings, mapper.errors);
	}

	/** Builds the JSON tree for a configuration, including the leading {@code _doc} entry. */
	public static JsonObject toJson(PanelConfig c) {
		JsonObject root = new JsonObject();
		root.addProperty("_doc", DOC_TEXT);
		root.addProperty("enabled", c.enabled());

		NetworkConfig n = c.network();
		JsonObject network = new JsonObject();
		network.addProperty("bindAddress", n.bindAddress());
		network.addProperty("port", n.port());
		network.addProperty("publicBaseUrl", n.publicBaseUrl());
		network.add("allowedHosts", stringArray(n.allowedHosts()));
		network.add("trustedProxies", cidrArray(n.trustedProxies()));
		network.add("ipAllowlist", cidrArray(n.ipAllowlist()));
		network.addProperty("allowInsecureHttp", n.allowInsecureHttp());
		root.add("network", network);

		TlsConfig t = c.tls();
		JsonObject tls = new JsonObject();
		tls.addProperty("enabled", t.enabled());
		tls.addProperty("certFile", t.certFile());
		tls.addProperty("keyFile", t.keyFile());
		tls.addProperty("keystoreFile", t.keystoreFile());
		tls.addProperty("keystorePassword", t.keystorePassword());
		tls.addProperty("hsts", t.hsts());
		root.add("tls", tls);

		AuthConfig a = c.auth();
		JsonObject auth = new JsonObject();
		auth.addProperty("minPermissionLevel", a.minPermissionLevel());
		auth.addProperty("requireTotp", a.requireTotp());
		auth.addProperty("allowIngameTokenLogin", a.allowIngameTokenLogin());
		auth.addProperty("trustProxyForwardedIdentity", a.trustProxyForwardedIdentity());
		auth.addProperty("stepUpGraceMinutes", a.stepUpGraceMinutes());
		JsonObject argon2 = new JsonObject();
		argon2.addProperty("memoryKiB", a.argon2().memoryKiB());
		argon2.addProperty("iterations", a.argon2().iterations());
		argon2.addProperty("parallelism", a.argon2().parallelism());
		auth.add("argon2", argon2);
		root.add("auth", auth);

		SessionConfig s = c.sessions();
		JsonObject sessions = new JsonObject();
		sessions.addProperty("idleTimeoutMinutes", s.idleTimeoutMinutes());
		sessions.addProperty("maxLifetimeMinutes", s.maxLifetimeMinutes());
		sessions.addProperty("maxPerAccount", s.maxPerAccount());
		root.add("sessions", sessions);

		RateLimitConfig r = c.rateLimits();
		JsonObject rate = new JsonObject();
		rate.addProperty("loginPerIpPerMinute", r.loginPerIpPerMinute());
		rate.addProperty("maxConnections", r.maxConnections());
		rate.addProperty("maxConnectionsPerIp", r.maxConnectionsPerIp());
		root.add("rateLimits", rate);

		LimitsConfig l = c.limits();
		JsonObject limits = new JsonObject();
		limits.addProperty("tileThreads", l.tileThreads());
		limits.addProperty("maxConcurrentJobs", l.maxConcurrentJobs());
		limits.addProperty("tileCacheMemoryMb", l.tileCacheMemoryMb());
		limits.addProperty("tileCacheDiskMb", l.tileCacheDiskMb());
		limits.addProperty("maxHeapFraction", l.maxHeapFraction());
		limits.addProperty("pauseAboveMspt", l.pauseAboveMspt());
		limits.addProperty("maxUploadBytes", l.maxUploadBytes());
		limits.addProperty("maxExportBytes", l.maxExportBytes());
		limits.addProperty("maxChunkBytes", l.maxChunkBytes());
		limits.addProperty("maxSelectionCsvBytes", l.maxSelectionCsvBytes());
		root.add("limits", limits);

		JsonObject write = new JsonObject();
		write.addProperty("unloadTimeoutSeconds", c.write().unloadTimeoutSeconds());
		write.addProperty("kickMessage", c.write().kickMessage());
		root.add("write", write);

		JsonObject features = new JsonObject();
		features.addProperty("unsafeScripts", c.features().unsafeScripts());
		root.add("features", features);

		JsonObject jobs = new JsonObject();
		jobs.addProperty("retentionDays", c.jobs().retentionDays());
		jobs.addProperty("exportRetentionHours", c.jobs().exportRetentionHours());
		root.add("jobs", jobs);

		JsonObject paths = new JsonObject();
		paths.add("importRoots", stringArray(c.paths().importRoots()));
		root.add("paths", paths);

		JsonObject audit = new JsonObject();
		audit.addProperty("retentionDays", c.audit().retentionDays());
		root.add("audit", audit);
		return root;
	}

	/** Renders a configuration as pretty-printed JSON (trailing newline included). */
	public static String toJsonString(PanelConfig config) {
		return new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(toJson(config)) + "\n";
	}

	private static JsonArray stringArray(List<String> values) {
		JsonArray array = new JsonArray();
		values.forEach(array::add);
		return array;
	}

	private static JsonArray cidrArray(List<Cidr> values) {
		JsonArray array = new JsonArray();
		values.forEach(v -> array.add(v.toString()));
		return array;
	}

	private static LoadResult failure(String message) {
		return new LoadResult(PanelConfig.defaults().withEnabled(false), List.of(), List.of(message));
	}

	private static String describe(Exception e) {
		return e.getClass().getSimpleName();
	}

	private static void writeDefaults(Path file) throws IOException {
		Path absolute = file.toAbsolutePath();
		Path dir = absolute.getParent();
		Files.createDirectories(dir);
		Path temp = Files.createTempFile(dir, absolute.getFileName() + ".", ".tmp");
		try {
			Files.writeString(temp, toJsonString(PanelConfig.defaults()), StandardCharsets.UTF_8);
			try {
				Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(temp, absolute);
			}
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	// ---- validation helpers shared with tests ----

	/**
	 * Normalizes an allowed host entry ({@code host}, {@code host:port}, {@code [ipv6]} or {@code [ipv6]:port}) to
	 * lower case, or returns {@code null} if it is not valid. No DNS lookups; ASCII only.
	 */
	static String normalizeHost(String raw) {
		if (raw == null || raw.isEmpty() || raw.length() > 300) {
			return null;
		}
		for (int i = 0; i < raw.length(); i++) {
			if (raw.charAt(i) >= 0x80) {
				return null;
			}
		}
		String s = raw.toLowerCase(Locale.ROOT);
		String host;
		String portPart = null;
		if (s.startsWith("[")) {
			int close = s.indexOf(']');
			if (close < 0) {
				return null;
			}
			String literal = s.substring(1, close);
			String rest = s.substring(close + 1);
			if (literal.indexOf(':') < 0) {
				return null;
			}
			try {
				Cidr.parseLiteral(literal);
			} catch (IllegalArgumentException e) {
				return null;
			}
			if (!rest.isEmpty()) {
				if (rest.charAt(0) != ':') {
					return null;
				}
				portPart = rest.substring(1);
			}
			host = "[" + literal + "]";
		} else {
			int colon = s.indexOf(':');
			if (colon >= 0) {
				if (s.indexOf(':', colon + 1) >= 0) {
					return null;
				}
				host = s.substring(0, colon);
				portPart = s.substring(colon + 1);
			} else {
				host = s;
			}
			if (host.length() > 253 || !HOSTNAME.matcher(host).matches()) {
				return null;
			}
		}
		if (portPart != null) {
			if (!PORT.matcher(portPart).matches()) {
				return null;
			}
			int port = Integer.parseInt(portPart);
			if (port < 1 || port > 65535) {
				return null;
			}
		}
		return s;
	}

	/** Returns a problem description for an invalid {@code publicBaseUrl}, or {@code null} if it is acceptable. */
	static String checkPublicBaseUrl(String value) {
		if (value.isEmpty()) {
			return null;
		}
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c <= 0x20 || c >= 0x7F) {
				return "must be plain ASCII without spaces or control characters";
			}
		}
		URI uri;
		try {
			uri = new URI(value);
		} catch (URISyntaxException e) {
			return "is not a valid URL";
		}
		String scheme = uri.getScheme();
		if (scheme == null || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))) {
			return "must be an absolute http:// or https:// URL";
		}
		if (uri.getRawUserInfo() != null) {
			return "must not contain user information";
		}
		String host = uri.getHost();
		if (host == null || normalizeHost(host) == null) {
			return "must contain a valid host name or IP address";
		}
		int port = uri.getPort();
		if (port != -1 && (port < 1 || port > 65535)) {
			return "has an invalid port";
		}
		String path = uri.getRawPath();
		if (path != null && !path.isEmpty() && !path.equals("/")) {
			return "must not contain a path (the panel needs its own origin)";
		}
		if (uri.getRawQuery() != null || value.indexOf('?') >= 0) {
			return "must not contain a query";
		}
		if (uri.getRawFragment() != null || value.indexOf('#') >= 0) {
			return "must not contain a fragment";
		}
		return null;
	}

	/** Returns a problem description for an invalid import root, or {@code null} if it is acceptable. */
	static String checkImportRoot(String value) {
		if (value.isEmpty()) {
			return "must not be empty";
		}
		if (value.indexOf(':') >= 0) {
			return "must be a relative path (no drive letters or colons)";
		}
		if (value.charAt(0) == '/' || value.charAt(0) == '\\') {
			return "must be a relative path";
		}
		String trimmed = value;
		if (trimmed.endsWith("/") || trimmed.endsWith("\\")) {
			trimmed = trimmed.substring(0, trimmed.length() - 1);
		}
		if (trimmed.isEmpty()) {
			return "must be a relative path";
		}
		for (String segment : trimmed.split("[/\\\\]", -1)) {
			if (segment.isEmpty()) {
				return "must not contain empty path segments";
			}
			if (segment.length() >= 2 && segment.chars().allMatch(ch -> ch == '.')) {
				return "must not contain '..' segments";
			}
		}
		return null;
	}

	// ---- mapping ----

	private static final class Mapper {
		final List<String> warnings = new ArrayList<>();
		final List<String> errors = new ArrayList<>();
		private final PanelConfig defaults = PanelConfig.defaults();

		PanelConfig map(String json) {
			JsonElement parsed;
			try {
				parsed = JsonParser.parseString(json);
			} catch (RuntimeException e) {
				Matcher m = JSON_LOCATION.matcher(String.valueOf(e.getMessage()));
				error("", "malformed JSON" + (m.find() ? " " + m.group() : ""));
				return defaults;
			}
			if (parsed == null || !parsed.isJsonObject()) {
				error("", "the configuration must be a JSON object");
				return defaults;
			}
			JsonObject root = parsed.getAsJsonObject();
			unknownKeys(root, "", Set.of("_doc", "enabled", "network", "tls", "auth", "sessions", "rateLimits",
				"limits", "write", "features", "jobs", "paths", "audit"));
			return new PanelConfig(
				bool(root, "", "enabled", defaults.enabled()),
				network(section(root, "", "network")),
				tls(section(root, "", "tls")),
				auth(section(root, "", "auth")),
				sessions(section(root, "", "sessions")),
				rateLimits(section(root, "", "rateLimits")),
				limits(section(root, "", "limits")),
				write(section(root, "", "write")),
				features(section(root, "", "features")),
				jobs(section(root, "", "jobs")),
				paths(section(root, "", "paths")),
				audit(section(root, "", "audit")));
		}

		private NetworkConfig network(JsonObject o) {
			NetworkConfig d = defaults.network();
			if (o == null) {
				return d;
			}
			String p = "network";
			unknownKeys(o, p, Set.of("bindAddress", "port", "publicBaseUrl", "allowedHosts", "trustedProxies",
				"ipAllowlist", "allowInsecureHttp"));
			String bind = string(o, p, "bindAddress", d.bindAddress(), 64);
			try {
				Cidr.parseLiteral(bind);
			} catch (IllegalArgumentException e) {
				error(p + ".bindAddress", "must be a literal IPv4 or IPv6 address (host names are not resolved)");
				bind = d.bindAddress();
			}
			int port = (int) integer(o, p, "port", d.port(), 1, 65535);
			String url = string(o, p, "publicBaseUrl", d.publicBaseUrl(), 2048);
			String urlProblem = checkPublicBaseUrl(url);
			if (urlProblem != null) {
				error(p + ".publicBaseUrl", urlProblem);
				url = d.publicBaseUrl();
			}
			Set<String> hosts = new LinkedHashSet<>();
			boolean hostsPresent = strings(o, p, "allowedHosts", MAX_LIST_ENTRIES, (path, value) -> {
				String normalized = normalizeHost(value);
				if (normalized == null) {
					error(path, "must be a host name or host:port without scheme, path, '@' or spaces (was "
						+ quote(value) + ")");
				} else {
					hosts.add(normalized);
				}
			});
			List<Cidr> proxies = cidrs(o, p, "trustedProxies", d.trustedProxies());
			for (Cidr cidr : proxies) {
				if (cidr.prefixLength() == 0) {
					warning(p + ".trustedProxies", "contains " + cidr
						+ " which trusts forwarding headers from every client");
				}
			}
			List<Cidr> allow = cidrs(o, p, "ipAllowlist", d.ipAllowlist());
			boolean insecure = bool(o, p, "allowInsecureHttp", d.allowInsecureHttp());
			return new NetworkConfig(bind, port, url, hostsPresent ? List.copyOf(hosts) : d.allowedHosts(), proxies,
				allow, insecure);
		}

		private List<Cidr> cidrs(JsonObject o, String path, String key, List<Cidr> def) {
			List<Cidr> out = new ArrayList<>();
			boolean present = strings(o, path, key, MAX_LIST_ENTRIES, (elementPath, value) -> {
				try {
					out.add(Cidr.parse(value));
				} catch (IllegalArgumentException e) {
					error(elementPath, "must be an IPv4/IPv6 address or CIDR such as 10.0.0.0/8 or fd00::/8 (was "
						+ quote(value) + ")");
				}
			});
			return present ? out : def;
		}

		private TlsConfig tls(JsonObject o) {
			TlsConfig d = defaults.tls();
			if (o == null) {
				return d;
			}
			String p = "tls";
			unknownKeys(o, p, Set.of("enabled", "certFile", "keyFile", "keystoreFile", "keystorePassword", "hsts"));
			boolean enabled = bool(o, p, "enabled", d.enabled());
			String cert = string(o, p, "certFile", d.certFile(), MAX_PATH_CHARS);
			String key = string(o, p, "keyFile", d.keyFile(), MAX_PATH_CHARS);
			String keystore = string(o, p, "keystoreFile", d.keystoreFile(), MAX_PATH_CHARS);
			String password = string(o, p, "keystorePassword", d.keystorePassword(), 1024);
			boolean hsts = bool(o, p, "hsts", d.hsts());
			if (enabled) {
				boolean pem = !cert.isEmpty() || !key.isEmpty();
				boolean store = !keystore.isEmpty();
				if (!pem && !store) {
					error(p, "enabled but neither certFile+keyFile nor keystoreFile is set");
				} else if (pem && store) {
					error(p, "set either certFile+keyFile or keystoreFile, not both");
				} else if (pem && (cert.isEmpty() || key.isEmpty())) {
					error(p, "certFile and keyFile must be set together");
				}
				if (!store && !password.isEmpty()) {
					warning(p + ".keystorePassword", "is ignored without keystoreFile");
				}
			}
			return new TlsConfig(enabled, cert, key, keystore, password, hsts);
		}

		private AuthConfig auth(JsonObject o) {
			AuthConfig d = defaults.auth();
			if (o == null) {
				return d;
			}
			String p = "auth";
			unknownKeys(o, p, Set.of("minPermissionLevel", "requireTotp", "allowIngameTokenLogin",
				"trustProxyForwardedIdentity", "stepUpGraceMinutes", "argon2"));
			int level = (int) integer(o, p, "minPermissionLevel", d.minPermissionLevel(), 1, 4);
			boolean totp = bool(o, p, "requireTotp", d.requireTotp());
			boolean ingame = bool(o, p, "allowIngameTokenLogin", d.allowIngameTokenLogin());
			boolean proxyIdentity = bool(o, p, "trustProxyForwardedIdentity", d.trustProxyForwardedIdentity());
			int grace = (int) integer(o, p, "stepUpGraceMinutes", d.stepUpGraceMinutes(), 0, 60);
			Argon2Config a = d.argon2();
			JsonObject ao = section(o, p, "argon2");
			if (ao != null) {
				String ap = p + ".argon2";
				unknownKeys(ao, ap, Set.of("memoryKiB", "iterations", "parallelism"));
				a = new Argon2Config(
					(int) integer(ao, ap, "memoryKiB", a.memoryKiB(), 8192, 1_048_576),
					(int) integer(ao, ap, "iterations", a.iterations(), 1, 10),
					(int) integer(ao, ap, "parallelism", a.parallelism(), 1, 4));
			}
			return new AuthConfig(level, totp, ingame, proxyIdentity, grace, a);
		}

		private SessionConfig sessions(JsonObject o) {
			SessionConfig d = defaults.sessions();
			if (o == null) {
				return d;
			}
			String p = "sessions";
			unknownKeys(o, p, Set.of("idleTimeoutMinutes", "maxLifetimeMinutes", "maxPerAccount"));
			int before = errors.size();
			int idle = (int) integer(o, p, "idleTimeoutMinutes", d.idleTimeoutMinutes(), 1, 1440);
			int lifetime = (int) integer(o, p, "maxLifetimeMinutes", d.maxLifetimeMinutes(), 1, 10080);
			int perAccount = (int) integer(o, p, "maxPerAccount", d.maxPerAccount(), 1, 20);
			if (errors.size() == before && lifetime < idle) {
				error(p + ".maxLifetimeMinutes", "must not be smaller than idleTimeoutMinutes");
			}
			return new SessionConfig(idle, lifetime, perAccount);
		}

		private RateLimitConfig rateLimits(JsonObject o) {
			RateLimitConfig d = defaults.rateLimits();
			if (o == null) {
				return d;
			}
			String p = "rateLimits";
			unknownKeys(o, p, Set.of("loginPerIpPerMinute", "maxConnections", "maxConnectionsPerIp"));
			int login = (int) integer(o, p, "loginPerIpPerMinute", d.loginPerIpPerMinute(), 1, MAX_RATE);
			int total = (int) integer(o, p, "maxConnections", d.maxConnections(), 1, MAX_RATE);
			int perIp = (int) integer(o, p, "maxConnectionsPerIp", d.maxConnectionsPerIp(), 1, MAX_RATE);
			if (perIp > total) {
				warning(p + ".maxConnectionsPerIp", "is larger than maxConnections; the global limit applies first");
			}
			return new RateLimitConfig(login, total, perIp);
		}

		private LimitsConfig limits(JsonObject o) {
			LimitsConfig d = defaults.limits();
			if (o == null) {
				return d;
			}
			String p = "limits";
			unknownKeys(o, p, Set.of("tileThreads", "maxConcurrentJobs", "tileCacheMemoryMb", "tileCacheDiskMb",
				"maxHeapFraction", "pauseAboveMspt", "maxUploadBytes", "maxChunkBytes", "maxSelectionCsvBytes", "maxExportBytes"));
			long mib = 1L << 20;
			return new LimitsConfig(
				(int) integer(o, p, "tileThreads", d.tileThreads(), 0, 64),
				(int) integer(o, p, "maxConcurrentJobs", d.maxConcurrentJobs(), 1, 16),
				(int) integer(o, p, "tileCacheMemoryMb", d.tileCacheMemoryMb(), 16, 8192),
				(int) integer(o, p, "tileCacheDiskMb", d.tileCacheDiskMb(), 0, 1_048_576),
				decimal(o, p, "maxHeapFraction", d.maxHeapFraction(), "0.05", "0.8"),
				(int) integer(o, p, "pauseAboveMspt", d.pauseAboveMspt(), 10, 1000),
				integer(o, p, "maxUploadBytes", d.maxUploadBytes(), mib, 16L << 30),
				(int) integer(o, p, "maxChunkBytes", d.maxChunkBytes(), mib, 256 * mib),
				(int) integer(o, p, "maxSelectionCsvBytes", d.maxSelectionCsvBytes(), 64L << 10, 256 * mib),
				integer(o, p, "maxExportBytes", d.maxExportBytes(), mib, 1L << 40));
		}

		private WriteConfig write(JsonObject o) {
			WriteConfig d = defaults.write();
			if (o == null) {
				return d;
			}
			String p = "write";
			unknownKeys(o, p, Set.of("unloadTimeoutSeconds", "kickMessage"));
			return new WriteConfig(
				(int) integer(o, p, "unloadTimeoutSeconds", d.unloadTimeoutSeconds(), 5, 600),
				string(o, p, "kickMessage", d.kickMessage(), 256));
		}

		private FeaturesConfig features(JsonObject o) {
			FeaturesConfig d = defaults.features();
			if (o == null) {
				return d;
			}
			unknownKeys(o, "features", Set.of("unsafeScripts"));
			return new FeaturesConfig(bool(o, "features", "unsafeScripts", d.unsafeScripts()));
		}

		private JobsConfig jobs(JsonObject o) {
			JobsConfig d = defaults.jobs();
			if (o == null) {
				return d;
			}
			String p = "jobs";
			unknownKeys(o, p, Set.of("retentionDays", "exportRetentionHours"));
			return new JobsConfig(
				(int) integer(o, p, "retentionDays", d.retentionDays(), 1, 3650),
				(int) integer(o, p, "exportRetentionHours", d.exportRetentionHours(), 1, 87_600));
		}

		private PathsConfig paths(JsonObject o) {
			PathsConfig d = defaults.paths();
			if (o == null) {
				return d;
			}
			String p = "paths";
			unknownKeys(o, p, Set.of("importRoots"));
			List<String> roots = new ArrayList<>();
			boolean present = strings(o, p, "importRoots", MAX_IMPORT_ROOTS, (path, value) -> {
				String problem = value.length() > MAX_PATH_CHARS ? "is too long" : checkImportRoot(value);
				if (problem != null) {
					error(path, problem + " (was " + quote(value) + ")");
				} else {
					roots.add(value);
				}
			});
			return new PathsConfig(present ? roots : d.importRoots());
		}

		private AuditConfig audit(JsonObject o) {
			AuditConfig d = defaults.audit();
			if (o == null) {
				return d;
			}
			unknownKeys(o, "audit", Set.of("retentionDays"));
			return new AuditConfig((int) integer(o, "audit", "retentionDays", d.retentionDays(), 1, 3650));
		}

		// ---- primitives ----

		private JsonObject section(JsonObject parent, String path, String key) {
			JsonElement e = parent.get(key);
			if (e == null) {
				return null;
			}
			if (!e.isJsonObject()) {
				error(join(path, key), "must be an object");
				return null;
			}
			return e.getAsJsonObject();
		}

		private void unknownKeys(JsonObject o, String path, Set<String> known) {
			for (String key : o.keySet()) {
				if (!known.contains(key)) {
					warning(join(path, quoteKey(key)), "unknown key (ignored)");
				}
			}
		}

		private boolean bool(JsonObject o, String path, String key, boolean def) {
			JsonElement e = o.get(key);
			if (e == null) {
				return def;
			}
			if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean()) {
				error(join(path, key), "must be true or false");
				return def;
			}
			return e.getAsBoolean();
		}

		/** Never echoes the value, so it is safe for secrets. */
		private String string(JsonObject o, String path, String key, String def, int maxChars) {
			JsonElement e = o.get(key);
			if (e == null) {
				return def;
			}
			String p = join(path, key);
			if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
				error(p, "must be a string");
				return def;
			}
			String value = e.getAsString();
			if (value.length() > maxChars) {
				error(p, "is too long (maximum " + maxChars + " characters)");
				return def;
			}
			for (int i = 0; i < value.length(); i++) {
				char c = value.charAt(i);
				if (c < 0x20 || c == 0x7F) {
					error(p, "must not contain control characters");
					return def;
				}
			}
			return value;
		}

		/**
		 * Feeds each string element to {@code sink} together with its JSON path.
		 *
		 * @return {@code true} if the key holds a valid array (even if some elements were rejected)
		 */
		private boolean strings(JsonObject o, String path, String key, int maxEntries,
				BiConsumer<String, String> sink) {
			JsonElement e = o.get(key);
			if (e == null) {
				return false;
			}
			String p = join(path, key);
			if (!e.isJsonArray()) {
				error(p, "must be an array of strings");
				return false;
			}
			JsonArray array = e.getAsJsonArray();
			if (array.size() > maxEntries) {
				error(p, "has too many entries (maximum " + maxEntries + ")");
				return false;
			}
			for (int i = 0; i < array.size(); i++) {
				JsonElement item = array.get(i);
				String itemPath = p + "[" + i + "]";
				if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
					error(itemPath, "must be a string");
				} else {
					sink.accept(itemPath, item.getAsString());
				}
			}
			return true;
		}

		private long integer(JsonObject o, String path, String key, long def, long min, long max) {
			JsonElement e = o.get(key);
			if (e == null) {
				return def;
			}
			String p = join(path, key);
			BigDecimal value = number(e, p);
			if (value == null) {
				return def;
			}
			if (value.signum() != 0 && value.stripTrailingZeros().scale() > 0) {
				error(p, "must be an integer (was " + show(value) + ")");
				return def;
			}
			if (value.compareTo(BigDecimal.valueOf(min)) < 0 || value.compareTo(BigDecimal.valueOf(max)) > 0) {
				error(p, "must be between " + min + " and " + max + " (was " + show(value) + ")");
				return def;
			}
			return value.longValueExact();
		}

		private double decimal(JsonObject o, String path, String key, double def, String min, String max) {
			JsonElement e = o.get(key);
			if (e == null) {
				return def;
			}
			String p = join(path, key);
			BigDecimal value = number(e, p);
			if (value == null) {
				return def;
			}
			if (value.compareTo(new BigDecimal(min)) < 0 || value.compareTo(new BigDecimal(max)) > 0) {
				error(p, "must be between " + min + " and " + max + " (was " + show(value) + ")");
				return def;
			}
			return value.doubleValue();
		}

		private BigDecimal number(JsonElement e, String path) {
			if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
				error(path, "must be a number");
				return null;
			}
			try {
				return new BigDecimal(e.getAsString());
			} catch (NumberFormatException ex) {
				error(path, "is not a valid number");
				return null;
			}
		}

		private static String show(BigDecimal value) {
			String s = value.toString();
			return s.length() > 40 ? s.substring(0, 40) + "..." : s;
		}

		private static String join(String path, String key) {
			return path.isEmpty() ? key : path + "." + key;
		}

		private static String quoteKey(String key) {
			return key.length() <= 64 && key.chars().allMatch(c -> c > 0x20 && c < 0x7F) ? key : quote(key);
		}

		private static String quote(String value) {
			StringBuilder sb = new StringBuilder("'");
			int limit = Math.min(value.length(), 64);
			for (int i = 0; i < limit; i++) {
				char c = value.charAt(i);
				sb.append(c < 0x20 || c == 0x7F ? '?' : c);
			}
			if (value.length() > limit) {
				sb.append("...");
			}
			return sb.append('\'').toString();
		}

		private void error(String path, String message) {
			add(errors, path.isEmpty() ? message : path + ": " + message);
		}

		private void warning(String path, String message) {
			add(warnings, path.isEmpty() ? message : path + ": " + message);
		}

		private static void add(List<String> list, String message) {
			if (list.size() < MAX_MESSAGES) {
				list.add(message);
			} else if (list.size() == MAX_MESSAGES) {
				list.add("(further messages suppressed)");
			}
		}
	}
}
