package de.mcaseserver.web.security;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.mcaseserver.web.ServerBridge;
import de.mcaseserver.web.api.AuthApi;
import de.mcaseserver.web.auth.Account;
import de.mcaseserver.web.auth.AccountStore;
import de.mcaseserver.web.auth.AuthEventSink;
import de.mcaseserver.web.auth.AuthService;
import de.mcaseserver.web.auth.ClientInfo;
import de.mcaseserver.web.auth.OneTimeTokens;
import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.auth.PasswordHasher;
import de.mcaseserver.web.auth.RateLimiter;
import de.mcaseserver.web.auth.SessionManager;
import de.mcaseserver.web.auth.Totp;
import de.mcaseserver.web.config.Cidr;
import de.mcaseserver.web.http.Dispatcher;
import de.mcaseserver.web.http.HttpSettings;
import de.mcaseserver.web.http.Request;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.http.StaticAssets;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wires the complete panel policy stack (auth, router, dispatcher) with a fake server bridge, a mutable clock, fast
 * password hashing and a recording audit sink. One instance per test.
 */
final class SecurityHarness {
	static final InetAddress REMOTE = InetAddress.ofLiteral("203.0.113.7");
	static final InetAddress LOOPBACK = InetAddress.ofLiteral("127.0.0.1");
	static final InetAddress LOOPBACK_V6 = InetAddress.ofLiteral("::1");
	static final InetAddress PROXY = InetAddress.ofLiteral("10.0.0.1");

	static final int PORT = 8124;
	static final String PUBLIC_HOST = "panel.example.com";
	static final String PUBLIC_ORIGIN = "https://panel.example.com";
	static final String LOOPBACK_HOST = "127.0.0.1:" + PORT;
	static final String LOOPBACK_ORIGIN = "http://127.0.0.1:" + PORT;
	static final String JSON = "application/json";
	static final String COOKIE_SECURE = "__Host-mcase_session";
	static final String COOKIE_INSECURE = "mcase_session";
	static final String CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; "
			+ "font-src 'self'; connect-src 'self'; worker-src 'self'; frame-ancestors 'none'; base-uri 'none'; "
			+ "form-action 'self'";

	static final UUID ALICE = new UUID(0xA11CEL, 1);
	static final UUID BOB = new UUID(0xB0BL, 2);
	static final UUID CAROL = new UUID(0xCA401L, 3);
	static final UUID DAVE = new UUID(0xDA7EL, 4);
	static final UUID EVE = new UUID(0xE7EL, 5);
	static final UUID LONG = new UUID(0x10C6L, 6);

	static final String ALICE_PASSWORD = "alice-correct-horse-battery";
	static final String BOB_PASSWORD = "bob-correct-horse-battery";
	static final String DAVE_PASSWORD = "dave-correct-horse-battery";
	static final String EVE_PASSWORD = "eve-correct-horse-battery";

	private static final Pattern SESSION_COOKIE = Pattern.compile("^(__Host-mcase_session|mcase_session)=([^;]*)(;.*)?$");

	/** Settable UTC clock. */
	static final class TestClock extends Clock {
		private volatile Instant now;

		TestClock(Instant now) {
			this.now = now;
		}

		void advance(Duration duration) {
			now = now.plus(duration);
		}

		void set(Instant instant) {
			now = instant;
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}

	/** Server bridge with a swappable operator snapshot. */
	static final class FakeBridge implements ServerBridge {
		volatile OpSnapshot ops = OpSnapshot.EMPTY;
		volatile java.util.List<de.mcaseserver.web.world.DimensionInfo> dimensions = java.util.List.of();
		volatile double tickMillis = 1.0;
		final List<String> notifications = new CopyOnWriteArrayList<>();

		@Override
		public OpSnapshot ops() {
			return ops;
		}

		@Override
		public boolean onlineMode() {
			return true;
		}

		@Override
		public boolean notifyPlayer(UUID player, String message) {
			notifications.add(player + ":" + message);
			return true;
		}

		@Override
		public java.util.List<de.mcaseserver.web.world.DimensionInfo> dimensions() {
			return dimensions;
		}

		/** Dimensions passed to {@link #flushForRead}, in call order. */
		final List<String> flushes = new CopyOnWriteArrayList<>();
		/** If set, thrown by {@link #flushForRead} (after the call was recorded). */
		volatile Exception flushFailure;
		/** If set, run inside {@link #flushForRead} (e.g. to write files the way a world save would). */
		volatile Runnable onFlush;

		@Override
		public void flushForRead(String dimension) throws Exception {
			flushes.add(dimension);
			Runnable hook = onFlush;
			if (hook != null) {
				hook.run();
			}
			if (flushFailure != null) {
				throw flushFailure;
			}
		}

		/** Every write handed to {@link #runWorldWrite}, in order. */
		final List<de.mcaseserver.web.ops.WorldWrite> writes = new CopyOnWriteArrayList<>();
		/** Journal directory of the fake maintenance context; set by the harness (inside the test's temp directory). */
		volatile java.nio.file.Path journalDir;
		/** If set, thrown instead of running the write (a failed maintenance attempt). */
		volatile Exception writeFailure;
		/** If false, writes are only recorded and never run. */
		volatile boolean executeWrites = true;
		/** Player positions and respawn points served to the player filters. */
		volatile java.util.List<de.mcaseserver.core.filter.FilterContext.PlayerPoint> locations = java.util.List.of();
		volatile java.util.List<de.mcaseserver.core.filter.FilterContext.PlayerPoint> spawns = java.util.List.of();

		@Override
		public java.util.List<de.mcaseserver.core.filter.FilterContext.PlayerPoint> playerLocations() {
			return locations;
		}

		@Override
		public java.util.List<de.mcaseserver.core.filter.FilterContext.PlayerPoint> playerSpawns() {
			return spawns;
		}

		/** Hooks handed to the transactions of a write (crash or race injection in tests). */
		volatile de.mcaseserver.core.txn.Transaction.Hooks hooks = de.mcaseserver.core.txn.Transaction.Hooks.NONE;

		@Override
		public void runWorldWrite(de.mcaseserver.web.ops.WorldWrite write) throws Exception {
			writes.add(write);
			if (writeFailure != null) {
				throw writeFailure;
			}
			if (!executeWrites) {
				return;
			}
			java.nio.file.Path journal = journalDir;
			write.run(new de.mcaseserver.web.ops.WorldWrite.Context() {
				@Override
				public de.mcaseserver.core.txn.Transaction.Hooks hooks() {
					return hooks;
				}

				@Override
				public java.nio.file.Path journalDir() {
					return journal;
				}

				@Override
				public void progress(long done, long total, String message) {
				}

				@Override
				public boolean cancelled() {
					return false;
				}
			});
		}

		@Override
		public double averageTickMillis() {
			return tickMillis;
		}
	}

	/** One recorded audit event. */
	record Event(String type, UUID account, String name, ClientInfo client, String sessionTag,
			Map<String, String> details) {
		/** Every string carried by the event, for secret scanning. */
		List<String> strings() {
			List<String> all = new ArrayList<>();
			all.add(type);
			all.add(name);
			all.add(sessionTag);
			if (client != null) {
				all.add(client.ip());
				all.add(client.proxyChain());
				all.add(client.userAgent());
			}
			if (account != null) {
				all.add(account.toString());
			}
			details.forEach((k, v) -> {
				all.add(k);
				all.add(v);
			});
			return all;
		}
	}

	/** Records all audit events. */
	static final class RecordingSink implements AuthEventSink {
		private final List<Event> events = Collections.synchronizedList(new ArrayList<>());

		@Override
		public void emit(String type, UUID account, String name, ClientInfo client, String sessionTag,
				Map<String, String> details) {
			events.add(new Event(type, account, name, client, sessionTag, Map.copyOf(details)));
		}

		List<Event> all() {
			synchronized (events) {
				return List.copyOf(events);
			}
		}

		List<Event> ofType(String type) {
			return all().stream().filter(e -> e.type().equals(type)).toList();
		}

		void clear() {
			events.clear();
		}
	}

	/** Tunable parts of the harness. */
	static final class Config {
		int minPermissionLevel = 4;
		boolean requireTotp;
		boolean allowIngameTokenLogin = true;
		int perIpPerMinute = 100_000;
		int maxSessionsPerAccount = 3;
		Duration idleTimeout = Duration.ofMinutes(30);
		Duration maxLifetime = Duration.ofHours(8);
		String publicBaseUrl = PUBLIC_ORIGIN;
		List<String> allowedHosts = List.of();
		List<Cidr> trustedProxies = List.of(Cidr.parse("10.0.0.1"));
		List<Cidr> ipAllowlist = List.of();
		boolean allowInsecureHttp;
		boolean tlsEnabled = true;
		boolean hsts = true;

		Config requireTotp(boolean value) {
			requireTotp = value;
			return this;
		}

		Config publicBaseUrl(String value) {
			publicBaseUrl = value;
			return this;
		}

		Config allowedHosts(String... values) {
			allowedHosts = List.of(values);
			return this;
		}

		Config trustedProxies(String... cidrs) {
			trustedProxies = java.util.Arrays.stream(cidrs).map(Cidr::parse).toList();
			return this;
		}

		Config ipAllowlist(String... cidrs) {
			ipAllowlist = java.util.Arrays.stream(cidrs).map(Cidr::parse).toList();
			return this;
		}

		Config allowInsecureHttp(boolean value) {
			allowInsecureHttp = value;
			return this;
		}

		Config hsts(boolean value) {
			hsts = value;
			return this;
		}

		Config perIpPerMinute(int value) {
			perIpPerMinute = value;
			return this;
		}

		Config minPermissionLevel(int value) {
			minPermissionLevel = value;
			return this;
		}

		Config allowIngameTokenLogin(boolean value) {
			allowIngameTokenLogin = value;
			return this;
		}

		Config maxSessionsPerAccount(int value) {
			maxSessionsPerAccount = value;
			return this;
		}
	}

	final TestClock clock = new TestClock(Instant.parse("2026-10-26T12:00:10Z"));
	final FakeBridge bridge = new FakeBridge();
	final RecordingSink events = new RecordingSink();
	final Config config;
	final AccountStore accounts;
	final PasswordHasher hasher = new PasswordHasher(8192, 1, 1, 2);
	final SessionManager sessions;
	final OneTimeTokens tokens;
	final RateLimiter limiter;
	final AuthService auth;
	final Router router = new Router();
	final AuthApi api;
	final HttpSettings settings;
	final Dispatcher dispatcher;

	SecurityHarness(Path dir) throws IOException {
		this(dir, new Config());
	}

	SecurityHarness(Path dir, Config config) throws IOException {
		this.config = config;
		bridge.journalDir = dir.resolve("mcase-journal");
		accounts = AccountStore.load(dir.resolve("accounts.json"));
		sessions = new SessionManager(clock, config.idleTimeout, config.maxLifetime, config.maxSessionsPerAccount);
		tokens = new OneTimeTokens(clock);
		limiter = new RateLimiter(clock, config.perIpPerMinute);
		auth = new AuthService(clock,
				new AuthService.Settings(config.minPermissionLevel, config.requireTotp, config.allowIngameTokenLogin,
						Duration.ofMinutes(2), Duration.ofMinutes(15), Duration.ofMinutes(2)),
				accounts, sessions, tokens, hasher, limiter, bridge, events);
		api = new AuthApi(auth, bridge, StaticAssets.empty());
		api.register(router);
		settings = new HttpSettings("127.0.0.1", PORT, config.publicBaseUrl, config.allowedHosts, config.trustedProxies,
				config.ipAllowlist, config.allowInsecureHttp, config.tlsEnabled, config.hsts, 128, 16, 256 * 1024, 2,
				32);
		dispatcher = new Dispatcher(settings, router, StaticAssets.empty(), auth);
		api.bind(dispatcher);
		bridge.ops = OpSnapshot.of(List.of(new OpSnapshot.Op(ALICE, "Alice", 4), new OpSnapshot.Op(BOB, "Bob", 4),
				new OpSnapshot.Op(CAROL, "Carol", 4), new OpSnapshot.Op(DAVE, "Dave", 4),
				new OpSnapshot.Op(LONG, "Long_Player_Name", 4)));
	}

	/** A dispatcher over the same auth stack with a different router (used for failure injection). */
	Dispatcher dispatcherWith(Router other) {
		return new Dispatcher(settings, other, StaticAssets.empty(), auth);
	}

	// ------------------------------------------------------------------ state seeding

	/** Gives an account a password directly in the store (no HTTP flow). */
	void seedPassword(UUID id, String name, String password) {
		try {
			String hash = hasher.hash(password);
			long now = clock.instant().getEpochSecond();
			accounts.update(id, a -> (a == null ? Account.create(id, name, now) : a).withPassword(hash, name, now));
		} catch (IOException | PasswordHasher.BusyException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Creates an account without any password. */
	void seedPasswordless(UUID id, String name) {
		try {
			long now = clock.instant().getEpochSecond();
			accounts.update(id, a -> a == null ? Account.create(id, name, now) : a);
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Enables TOTP on an account directly; returns the secret. */
	byte[] seedTotp(UUID id) {
		byte[] secret = Totp.newSecret();
		seedTotpSecret(id, Totp.base32(secret));
		return secret;
	}

	void seedTotpSecret(UUID id, String base32OrGarbage) {
		try {
			long now = clock.instant().getEpochSecond();
			accounts.update(id, a -> a.withTotp(base32OrGarbage, -1, now));
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Alice, Bob, Dave and Eve get passwords; Carol has an account without a password. */
	void seedStandardAccounts() {
		seedPassword(ALICE, "Alice", ALICE_PASSWORD);
		seedPassword(BOB, "Bob", BOB_PASSWORD);
		seedPassword(DAVE, "Dave", DAVE_PASSWORD);
		seedPassword(EVE, "Eve", EVE_PASSWORD);
		seedPasswordless(CAROL, "Carol");
	}

	void setOps(OpSnapshot.Op... ops) {
		bridge.ops = OpSnapshot.of(List.of(ops));
	}

	long nowEpoch() {
		return clock.instant().getEpochSecond();
	}

	// ------------------------------------------------------------------ requests

	/** A fully valid request (all gates pass) that is varied one property at a time by the tests. */
	static Rq remote(String method, String path) {
		Rq rq = new Rq(method, path, REMOTE, true).header("host", PUBLIC_HOST);
		return rq.baselinePost();
	}

	static Rq loopback(String method, String path) {
		Rq rq = new Rq(method, path, LOOPBACK, false).header("host", LOOPBACK_HOST);
		if (method.equals("POST")) {
			rq.header("origin", LOOPBACK_ORIGIN).header("content-type", JSON);
		}
		return rq;
	}

	/** Request arriving through the trusted reverse proxy that terminated TLS. */
	static Rq proxied(String method, String path) {
		Rq rq = new Rq(method, path, PROXY, false).header("host", PUBLIC_HOST).header("x-forwarded-for", "198.51.100.9")
				.header("x-forwarded-proto", "https");
		return rq.baselinePost();
	}

	/** Fluent request builder; build() returns a fresh Request every time. */
	static final class Rq {
		private final String method;
		private final String path;
		private final Map<String, List<String>> headers = new LinkedHashMap<>();
		private byte[] body = new byte[0];
		private InetAddress peer;
		private boolean tls;
		private String rawQuery = "";

		Rq(String method, String path, InetAddress peer, boolean tls) {
			this.method = method;
			this.path = path;
			this.peer = peer;
			this.tls = tls;
		}

		Rq baselinePost() {
			if (method.equals("POST")) {
				header("origin", PUBLIC_ORIGIN).header("content-type", JSON);
			}
			return this;
		}

		Rq header(String name, String value) {
			headers.computeIfAbsent(name.toLowerCase(java.util.Locale.ROOT), k -> new ArrayList<>()).add(value);
			return this;
		}

		Rq set(String name, String value) {
			headers.remove(name.toLowerCase(java.util.Locale.ROOT));
			return value == null ? this : header(name, value);
		}

		Rq without(String name) {
			headers.remove(name.toLowerCase(java.util.Locale.ROOT));
			return this;
		}

		/** Raw (still percent-encoded) query string without the leading question mark. */
		Rq query(String raw) {
			rawQuery = raw;
			return this;
		}

		Rq peer(InetAddress value) {
			peer = value;
			return this;
		}

		Rq tls(boolean value) {
			tls = value;
			return this;
		}

		Rq body(String json) {
			body = json.getBytes(StandardCharsets.UTF_8);
			return this;
		}

		Rq body(byte[] raw) {
			body = raw.clone();
			return this;
		}

		Rq cookie(String value) {
			return header("cookie", value);
		}

		Rq session(Sess session) {
			return cookie(session.cookieName + "=" + session.rawId).header("x-csrf-token", session.csrf);
		}

		Request build() {
			return new Request(method, path, rawQuery, copyHeaders(), body, peer, tls);
		}

		private Map<String, List<String>> copyHeaders() {
			Map<String, List<String>> copy = new LinkedHashMap<>();
			headers.forEach((k, v) -> copy.put(k, List.copyOf(v)));
			return copy;
		}
	}

	/** Dispatches a request and returns the response; the dispatched Request is kept for inspection. */
	static final class Result {
		final Request request;
		final Response response;
		private JsonObject json;

		Result(Request request, Response response) {
			this.request = request;
			this.response = response;
		}

		int status() {
			return response.status();
		}

		String bodyText() {
			return new String(response.body(), StandardCharsets.UTF_8);
		}

		JsonObject json() {
			if (json == null) {
				json = response.body().length == 0 ? new JsonObject() : JsonParser.parseString(bodyText()).getAsJsonObject();
			}
			return json;
		}

		String error() {
			return json().has("error") ? json().get("error").getAsString() : null;
		}

		String header(String name) {
			for (Map.Entry<String, String> e : response.headers().entrySet()) {
				if (e.getKey().equalsIgnoreCase(name)) {
					return e.getValue();
				}
			}
			return null;
		}

		String setCookie() {
			return header("Set-Cookie");
		}

		/** Session created by this response, or null if it has no session cookie with a value. */
		Sess session() {
			String cookie = setCookie();
			if (cookie == null) {
				return null;
			}
			Matcher m = SESSION_COOKIE.matcher(cookie);
			if (!m.matches() || m.group(2).isEmpty() || !json().has("csrf")) {
				return null;
			}
			return new Sess(m.group(1), m.group(2), json().get("csrf").getAsString(), this);
		}

		@Override
		public String toString() {
			return status() + " " + bodyText();
		}
	}

	/** Cookie name, raw session id and CSRF token of a logged-in browser. */
	record Sess(String cookieName, String rawId, String csrf, Result origin) {
	}

	Result send(Rq rq) {
		Request request = rq.build();
		Response response = dispatcher.dispatch(request);
		return new Result(request, response);
	}

	static String json(String... keyValues) {
		JsonObject o = new JsonObject();
		for (int i = 0; i < keyValues.length; i += 2) {
			o.addProperty(keyValues[i], keyValues[i + 1]);
		}
		return o.toString();
	}

	/** Standard remote login from a given client address (the peer, so the client IP is that address). */
	Result login(String ip, String name, String password, String totp) {
		Rq rq = remote("POST", "/api/auth/login").peer(InetAddress.ofLiteral(ip));
		rq.body(totp == null ? json("name", name, "password", password)
				: json("name", name, "password", password, "totp", totp));
		return send(rq);
	}

	Result login(String name, String password) {
		return login("203.0.113.7", name, password, null);
	}

	/** Logs in over the standard secure remote path and returns the session, failing the test setup otherwise. */
	Sess loginOk(String name, String password) {
		Result r = login(name, password);
		Sess s = r.session();
		if (r.status() != 200 || s == null) {
			throw new AssertionError("login for " + name + " failed: " + r);
		}
		return s;
	}

	/** Seeds standard accounts and returns a logged-in Alice. */
	Sess aliceSession() {
		return loginOk("Alice", ALICE_PASSWORD);
	}

	/** A session of an arbitrary account without a password via a login token (cheap: no password hashing). */
	Sess tokenSession(UUID id) {
		String token = auth.issueLoginToken(id);
		Result r = send(remote("POST", "/api/auth/token-login").body(json("token", token)));
		Sess s = r.session();
		if (r.status() != 200 || s == null) {
			throw new AssertionError("token login failed: " + r);
		}
		return s;
	}

	/** Authenticated secure remote request for a session (adds cookie and CSRF header). */
	Rq authed(Sess s, String method, String path) {
		Rq rq = remote(method, path).session(s);
		if (method.equals("POST")) {
			rq.body("{}");
		}
		return rq;
	}

	Result get(Sess s, String path) {
		return send(authed(s, "GET", path));
	}

	/** Authenticated GET of a path that may carry a query string (split at the first question mark). */
	Result getQ(Sess s, String pathAndQuery) {
		return send(withQuery(authed(s, "GET", pathOf(pathAndQuery)), pathAndQuery));
	}

	static String pathOf(String pathAndQuery) {
		int q = pathAndQuery.indexOf('?');
		return q < 0 ? pathAndQuery : pathAndQuery.substring(0, q);
	}

	static Rq withQuery(Rq rq, String pathAndQuery) {
		int q = pathAndQuery.indexOf('?');
		return q < 0 ? rq : rq.query(pathAndQuery.substring(q + 1));
	}

	Result post(Sess s, String path, String body) {
		return send(authed(s, "POST", path).body(body));
	}

	/** Setup via token for a player (policy: sets password, returns the resulting Result). */
	Result setup(UUID id, String password) {
		String token = auth.issueSetupToken(id, "test");
		return send(remote("POST", "/api/auth/setup").body(json("token", token, "password", password)));
	}

	static String rawIdOf(String setCookieHeader) {
		Matcher m = SESSION_COOKIE.matcher(setCookieHeader);
		if (!m.matches()) {
			throw new AssertionError("not a session cookie: " + setCookieHeader);
		}
		return m.group(2);
	}

	/** Code of the current TOTP step plus an offset. */
	String totpCode(byte[] secret, int stepOffset) {
		return Totp.code(secret, Totp.stepAt(nowEpoch()) + stepOffset);
	}
}
