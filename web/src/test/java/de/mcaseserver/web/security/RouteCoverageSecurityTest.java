package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.PUBLIC_ORIGIN;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.PanelWeb;
import de.mcaseserver.web.config.NetworkConfig;
import de.mcaseserver.web.config.PanelConfig;
import de.mcaseserver.web.http.Dispatcher;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Rq;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Policy checks over the route table of the real {@link PanelWeb} (every API class registered exactly as in
 * production). The routes are found by reflection on the live router, so a route added later is covered without
 * touching this test; the only hard-coded list is the expected PUBLIC surface, which a new public route must change
 * consciously. Failure messages name the offending route.
 */
class RouteCoverageSecurityTest {
	/** The explicit public surface (docs/security.md section 8): SPA entry points and the three login-type POSTs. */
	private static final Set<String> EXPECTED_PUBLIC = Set.of("GET /", "GET /login", "GET /setup",
			"POST /api/auth/login", "POST /api/auth/setup", "POST /api/auth/token-login");

	private static final String[] FOREIGN_ORIGINS = {
			"https://evil.example.com",
			"http://panel.example.com", // right host, wrong scheme for a TLS request
			"https://panel.example.com.evil.com",
			"https://evil.example.com:443",
			"https://panel.example.com/path",
			"https://panel.example.com:8443",
			"null",
			"",
			"not a url",
	};

	private record Route(String method, String path, Router.Access access) {
		String key() {
			return method + " " + path;
		}
	}

	@TempDir
	Path dir;
	SecurityHarness.FakeBridge bridge;
	PanelWeb web;
	Dispatcher dispatcher;
	List<Route> routes;

	@BeforeEach
	void setUp() throws Exception {
		bridge = new SecurityHarness.FakeBridge();
		bridge.ops = de.mcaseserver.web.auth.OpSnapshot.of(
				List.of(new de.mcaseserver.web.auth.OpSnapshot.Op(ALICE, "Alice", 4)));
		bridge.journalDir = dir.resolve("mcase-journal");
		PanelConfig defaults = PanelConfig.defaults();
		NetworkConfig network = new NetworkConfig("127.0.0.1", 8124, PUBLIC_ORIGIN, List.of(), List.of(), List.of(),
				false);
		PanelConfig config = new PanelConfig(true, network, defaults.tls(), defaults.auth(), defaults.sessions(),
				defaults.rateLimits(), defaults.limits(), defaults.write(), defaults.features(), defaults.jobs(),
				defaults.paths(), defaults.audit());
		web = new PanelWeb(config, bridge, dir.resolve("server"), dir.resolve("data"), dir.resolve("logs"),
				new SecurityHarness.TestClock(Instant.parse("2026-10-26T12:00:10Z")));
		// Test-only access: the production classes expose neither the dispatcher nor the route table.
		Object server = field(web, "server");
		dispatcher = (Dispatcher) field(server, "dispatcher");
		Object router = field(dispatcher, "router");
		routes = reflectRoutes((Router) router);
	}

	@AfterEach
	void tearDown() {
		web.close();
	}

	// ------------------------------------------------------------------ reflection

	private static Object field(Object target, String name) throws Exception {
		Field f = target.getClass().getDeclaredField(name);
		f.setAccessible(true);
		return f.get(target);
	}

	private static List<Route> reflectRoutes(Router router) throws Exception {
		Map<?, ?> map = (Map<?, ?>) field(router, "routes");
		List<Route> result = new ArrayList<>();
		for (Object route : map.values()) {
			result.add(new Route((String) call(route, "method"), (String) call(route, "path"),
					(Router.Access) call(route, "access")));
		}
		result.sort((a, b) -> a.key().compareTo(b.key()));
		return result;
	}

	private static Object call(Object target, String name) throws Exception {
		Method method = target.getClass().getDeclaredMethod(name);
		method.setAccessible(true);
		return method.invoke(target);
	}

	// ------------------------------------------------------------------ helpers

	private Result send(Rq rq) {
		var request = rq.build();
		return new Result(request, dispatcher.dispatch(request));
	}

	/** A logged-in browser: a login token turned into a session over the dispatcher (no password hashing). */
	private Sess login() {
		String token = web.auth().issueLoginToken(ALICE);
		Result r = send(remote("POST", "/api/auth/token-login").body(SecurityHarness.json("token", token)));
		Sess session = r.session();
		assertNotNull(session, "token login must work in the PanelWeb fixture: " + r);
		return session;
	}

	/** Valid request for a route over the standard secure remote transport; POST bodies are an empty JSON object. */
	private static Rq baseline(Route route) {
		Rq rq = remote(route.method(), route.path());
		if (route.method().equals("POST")) {
			rq.body("{}");
		}
		return rq;
	}

	private static Rq withSession(Rq rq, Sess session) {
		return rq.cookie(session.cookieName() + "=" + session.rawId());
	}

	private List<Route> nonPublic() {
		return routes.stream().filter(r -> r.access() != Router.Access.PUBLIC).toList();
	}

	private static void expect(Route route, String what, int status, String error, Result r) {
		assertEquals(status, r.status(), route.key() + " " + what + ": " + r);
		if (error != null) {
			assertEquals(error, r.error(), route.key() + " " + what + ": " + r);
		}
	}

	// ------------------------------------------------------------------ the route table

	@Test
	void theRealRouterIsSeenInFullAndThePublicSurfaceIsPinned() {
		// Routes of every API class must be visible, not just the auth routes.
		Set<String> keys = new TreeSet<>();
		routes.forEach(r -> keys.add(r.key()));
		assertTrue(routes.size() >= 30, "reflection must see the routes of all API classes, saw " + keys);
		assertTrue(keys.stream().anyMatch(k -> k.contains("/api/ops/")), "ops routes missing: " + keys);
		assertTrue(keys.stream().anyMatch(k -> k.contains("/api/uploads")), "upload routes missing: " + keys);
		assertTrue(keys.stream().anyMatch(k -> k.contains("/api/filter/")), "filter routes missing: " + keys);
		assertTrue(keys.stream().anyMatch(k -> k.contains("/api/chunk")), "chunk routes missing: " + keys);

		Set<String> actualPublic = new TreeSet<>();
		for (Route route : routes) {
			if (route.access() == Router.Access.PUBLIC) {
				actualPublic.add(route.key());
			}
		}
		assertEquals(new TreeSet<>(EXPECTED_PUBLIC), actualPublic,
				"the set of PUBLIC routes changed; review it against docs/security.md and update EXPECTED_PUBLIC");
	}

	@Test
	void everyApiRouteThatIsNotInThePublicSetRequiresASession() {
		for (Route route : routes) {
			if (route.path().startsWith("/api/") && !EXPECTED_PUBLIC.contains(route.key())) {
				assertNotEquals(Router.Access.PUBLIC, route.access(),
						route.key() + " is public but not in the expected public set");
			}
		}
	}

	// ------------------------------------------------------------------ authentication

	@Test
	void everyNonPublicRouteAnswers401WithoutASession() {
		int checked = 0;
		for (Route route : nonPublic()) {
			expect(route, "without a session", 401, "unauthenticated", send(baseline(route)));
			checked++;
		}
		assertTrue(checked >= 25, "expected to check the authenticated routes, checked " + checked);
	}

	@Test
	void everyNonPublicRouteAnswers401WithAnUnknownSessionCookie() {
		for (Route route : nonPublic()) {
			Rq rq = baseline(route).cookie(SecurityHarness.COOKIE_SECURE + "=" + "A".repeat(43))
					.header("x-csrf-token", "irrelevant");
			expect(route, "with an unknown session cookie", 401, "unauthenticated", send(rq));
		}
	}

	// ------------------------------------------------------------------ CSRF

	@Test
	void everyNonPublicPostAnswers403WithoutOrWithAWrongCsrfToken() {
		Sess session = login();
		int checked = 0;
		for (Route route : nonPublic()) {
			if (!route.method().equals("POST")) {
				continue;
			}
			Result missing = send(withSession(baseline(route), session));
			expect(route, "with a session but without the CSRF header", 403, "csrf_rejected", missing);
			for (String wrong : new String[] {"", "x", session.csrf() + "x", session.csrf().substring(1)}) {
				Result r = send(withSession(baseline(route), session).header("x-csrf-token", wrong));
				expect(route, "with the wrong CSRF token '" + wrong + "'", 403, "csrf_rejected", r);
			}
			checked++;
		}
		assertTrue(checked >= 15, "expected to check the authenticated POST routes, checked " + checked);
		assertEquals(200, send(withSession(remote("GET", "/api/me"), session)).status(),
				"rejected requests must not burn the session");
	}

	// ------------------------------------------------------------------ Origin

	@Test
	void everyPostAnswers403WithAForeignOrWithoutAnOrigin() {
		Sess session = login();
		int checked = 0;
		for (Route route : routes) {
			if (!route.method().equals("POST")) {
				continue;
			}
			boolean authed = route.access() != Router.Access.PUBLIC;
			for (String origin : FOREIGN_ORIGINS) {
				Rq rq = baseline(route).set("origin", origin);
				if (authed) {
					rq.session(session); // a valid session and CSRF token: only the origin is wrong
				}
				expect(route, "with Origin '" + origin + "'", 403, "origin_rejected", send(rq));
			}
			// Neither Origin nor Referer.
			Rq none = baseline(route).without("origin");
			if (authed) {
				none.session(session);
			}
			expect(route, "without Origin and Referer", 403, "origin_rejected", send(none));
			// A foreign Referer is judged like a foreign Origin.
			Rq referer = baseline(route).without("origin").header("referer", "https://evil.example.com/page");
			if (authed) {
				referer.session(session);
			}
			expect(route, "with a foreign Referer only", 403, "origin_rejected", send(referer));
			checked++;
		}
		assertTrue(checked >= 15, "expected to check all POST routes, checked " + checked);
		assertEquals(200, send(withSession(remote("GET", "/api/me"), session)).status(),
				"rejected requests must not burn the session");
	}

	// ------------------------------------------------------------------ GET routes are safe

	/** Relative path to size of every file under the temp tree except the audit log (which records requests). */
	private Map<String, Long> snapshot() throws IOException {
		Map<String, Long> files = new TreeMap<>();
		try (Stream<Path> walk = Files.walk(dir)) {
			for (Path p : (Iterable<Path>) walk::iterator) {
				String rel = dir.relativize(p).toString().replace('\\', '/');
				if (Files.isRegularFile(p) && !rel.startsWith("logs/")) {
					files.put(rel, Files.size(p) * 31 + java.util.Arrays.hashCode(Files.readAllBytes(p)));
				}
			}
		}
		return files;
	}

	@Test
	void getRoutesWithASessionNeverChangeState() throws Exception {
		Sess session = login();
		Map<String, Long> before = snapshot();
		int writes = bridge.writes.size();
		int notifications = bridge.notifications.size();
		int checked = 0;
		for (Route route : routes) {
			if (!route.method().equals("GET")) {
				continue;
			}
			// A GET needs no CSRF token: cookie only.
			Result r = send(withSession(baseline(route), session));
			if (route.access() != Router.Access.PUBLIC) {
				assertNotEquals(401, r.status(), route.key() + " must accept the session: " + r);
				assertNotEquals(403, r.status(), route.key() + " must not demand CSRF or anything else for a GET: " + r);
			}
			if (route.access() != Router.Access.PUBLIC) {
				// (The public SPA entry points answer 503 here: the unit-test class path carries no bundled assets.)
				assertTrue(r.status() < 500, route.key() + " answered with a server error on a bare GET: " + r);
			}
			assertEquals(before, snapshot(), route.key() + " (GET) changed files");
			assertEquals(writes, bridge.writes.size(), route.key() + " (GET) started a world write");
			assertEquals(notifications, bridge.notifications.size(), route.key() + " (GET) notified a player");
			checked++;
		}
		assertTrue(checked >= 8, "expected to check the GET routes, checked " + checked);
		assertEquals(200, send(withSession(remote("GET", "/api/me"), session)).status(), "the session survives GETs");
	}

	@Test
	void postOnlyRoutesDoNotRespondToGetAndGetOnlyRoutesNotToPost() throws Exception {
		Sess session = login();
		Set<String> keys = new TreeSet<>();
		routes.forEach(r -> keys.add(r.key()));
		Map<String, Long> before = snapshot();
		int writes = bridge.writes.size();
		int checked = 0;
		for (Route route : routes) {
			String other = route.method().equals("GET") ? "POST" : "GET";
			if (keys.contains(other + " " + route.path())) {
				continue; // both methods are registered for this path
			}
			if (route.path().equals("/")) {
				continue;
			}
			Rq rq = withSession(remote(other, route.path()), session);
			if (other.equals("POST")) {
				rq.body("{}").session(session);
			}
			Result r = send(rq);
			expect(route, "with the other method (" + other + ")", 405, "method_not_allowed", r);
			checked++;
		}
		assertTrue(checked >= 15, "expected to check single-method routes, checked " + checked);
		assertEquals(before, snapshot(), "a wrong-method request changed files");
		assertEquals(writes, bridge.writes.size(), "a wrong-method request started a world write");
	}

	@Test
	void headIsServedByGetRoutesOnlyAndNeverReachesPostRoutes() {
		Sess session = login();
		for (Route route : routes) {
			if (route.method().equals("POST") && routes.stream().noneMatch(
					r -> r.method().equals("GET") && r.path().equals(route.path()))) {
				Result r = send(withSession(remote("HEAD", route.path()), session));
				expect(route, "HEAD on a POST-only path", 405, "method_not_allowed", r);
			}
		}
	}

	@Test
	void responsesOfAllRoutesCarryTheBaseSecurityHeaders() {
		Sess session = login();
		for (Route route : routes) {
			Result r = send(route.method().equals("GET") ? withSession(baseline(route), session)
					: baseline(route));
			assertNotNull(r.header("Content-Security-Policy"), route.key() + " lacks a CSP: " + r);
			assertEquals("nosniff", r.header("X-Content-Type-Options"), route.key());
			assertEquals("DENY", r.header("X-Frame-Options"), route.key());
			assertNotNull(r.header("Cache-Control"), route.key() + " lacks Cache-Control");
		}
	}
}
