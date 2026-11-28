package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Default-deny over every registered route (found by reflection, so new routes are covered automatically). */
class RouteEnumerationSecurityTest {
	/** The explicit public surface (docs/security.md section 8). Adding a public route must be a conscious change. */
	private static final Set<String> EXPECTED_PUBLIC = Set.of("GET /", "GET /login", "GET /setup",
			"POST /api/auth/login", "POST /api/auth/setup", "POST /api/auth/token-login");

	private record Route(String method, String path, Router.Access access) {
		String key() {
			return method + " " + path;
		}
	}

	@TempDir
	Path dir;
	SecurityHarness h;
	List<Route> routes;

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
		routes = reflectRoutes(h.router);
	}

	private static List<Route> reflectRoutes(Router router) throws Exception {
		Field field = Router.class.getDeclaredField("routes");
		field.setAccessible(true);
		Map<?, ?> map = (Map<?, ?>) field.get(router);
		List<Route> result = new ArrayList<>();
		for (Object route : map.values()) {
			Class<?> type = route.getClass();
			result.add(new Route((String) call(type, route, "method"), (String) call(type, route, "path"),
					(Router.Access) call(type, route, "access")));
		}
		return result;
	}

	private static Object call(Class<?> type, Object target, String name) throws Exception {
		Method method = type.getDeclaredMethod(name);
		method.setAccessible(true);
		return method.invoke(target);
	}

	/** Valid baseline request for a route over the standard secure remote transport. */
	private SecurityHarness.Rq baseline(Route route) {
		SecurityHarness.Rq rq = remote(route.method(), route.path());
		if (route.method().equals("POST")) {
			rq.body("{}");
		}
		return rq;
	}

	@Test
	void reflectionFindsAllRoutesAndPinsThePublicSet() {
		assertTrue(routes.size() >= 12, "reflection must see at least the AuthApi routes, saw " + routes);
		Set<String> actualPublic = new TreeSet<>();
		for (Route route : routes) {
			if (route.access() == Router.Access.PUBLIC) {
				actualPublic.add(route.key());
			}
		}
		assertEquals(new TreeSet<>(EXPECTED_PUBLIC), actualPublic,
				"the set of PUBLIC routes changed; review it against docs/security.md and update this list");
	}

	@Test
	void everyNonPublicRouteReturns401WithoutSession() {
		int checked = 0;
		for (Route route : routes) {
			if (route.access() == Router.Access.PUBLIC) {
				continue;
			}
			Result r = h.send(baseline(route));
			assertEquals(401, r.status(), route.key() + " without a session: " + r);
			assertEquals("unauthenticated", r.error(), route.key());
			checked++;
		}
		assertTrue(checked >= 6, "expected to check the authenticated routes, checked " + checked);
	}

	@Test
	void everyNonPublicRouteReturns401WithGarbageOrForeignSessionCookies() {
		Sess real = h.aliceSession();
		String[] cookies = {
				SecurityHarness.COOKIE_SECURE + "=",
				SecurityHarness.COOKIE_SECURE + "=garbage",
				SecurityHarness.COOKIE_SECURE + "=" + "A".repeat(43),
				SecurityHarness.COOKIE_SECURE + "=" + real.rawId() + "x",
				SecurityHarness.COOKIE_SECURE + "=" + real.rawId().substring(1),
				// Right id, but under the cookie name that is only valid on insecure transport.
				SecurityHarness.COOKIE_INSECURE + "=" + real.rawId(),
				"x" + SecurityHarness.COOKIE_SECURE + "=" + real.rawId(),
				"unrelated=" + real.rawId(),
		};
		for (Route route : routes) {
			if (route.access() == Router.Access.PUBLIC) {
				continue;
			}
			for (String cookie : cookies) {
				Result r = h.send(baseline(route).cookie(cookie));
				assertEquals(401, r.status(), route.key() + " with cookie " + cookie + ": " + r);
			}
		}
		// The real session is untouched by all of this.
		assertEquals(200, h.get(real, "/api/me").status());
	}

	@Test
	void everyNonPublicPostReturns403CsrfRejectedWithoutOrWithWrongToken() {
		Sess s = h.aliceSession();
		Sess other = h.tokenSession(ALICE);
		int checked = 0;
		for (Route route : routes) {
			if (route.access() == Router.Access.PUBLIC || !route.method().equals("POST")) {
				continue;
			}
			// A session cookie alone (what a cross-site request would carry) is not enough.
			Result missing = h.send(baseline(route).cookie(s.cookieName() + "=" + s.rawId()));
			assertEquals(403, missing.status(), route.key() + " without CSRF header: " + missing);
			assertEquals("csrf_rejected", missing.error(), route.key());

			for (String wrong : new String[] {"", "x", s.csrf() + "x", s.csrf().substring(1), s.csrf().toLowerCase(Locale.ROOT),
					other.csrf(), "null"}) {
				if (wrong.equals(s.csrf())) {
					continue;
				}
				Result r = h.send(baseline(route).cookie(s.cookieName() + "=" + s.rawId())
						.header("x-csrf-token", wrong));
				assertEquals(403, r.status(), route.key() + " with wrong CSRF '" + wrong + "': " + r);
				assertEquals("csrf_rejected", r.error(), route.key());
			}
			checked++;
		}
		assertTrue(checked >= 5, "expected to check the authenticated POST routes, checked " + checked);
		// None of the rejected requests burned the session.
		assertEquals(200, h.get(s, "/api/me").status());
	}

	@Test
	void validCsrfTokenPassesTheCsrfGateOnEveryNonPublicPost() {
		for (Route route : routes) {
			if (route.access() == Router.Access.PUBLIC || !route.method().equals("POST")) {
				continue;
			}
			// A fresh session per route: logout and password change end sessions.
			Sess s = h.tokenSession(ALICE);
			Result r = h.send(baseline(route).session(s));
			assertNotEquals("csrf_rejected", r.error(), route.key() + ": " + r);
			assertNotEquals(401, r.status(), route.key() + ": " + r);
		}
	}

	@Test
	void restrictedSessionsOnlyReachRoutesThatAllowThem() throws Exception {
		SecurityHarness strict = new SecurityHarness(dir.resolve("strict"), new SecurityHarness.Config().requireTotp(true));
		strict.seedStandardAccounts();
		int allowed = 0;
		int denied = 0;
		for (Route route : reflectRoutes(strict.router)) {
			if (route.access() == Router.Access.PUBLIC) {
				continue;
			}
			// requireTotp=true: a login token yields a restricted session without any password hashing.
			Sess s = strict.tokenSession(ALICE);
			assertTrue(strict.get(s, "/api/me").json().get("restricted").getAsBoolean(), "session must be restricted");
			Result r = strict.send(baseline(route).session(s));
			if (route.access() == Router.Access.SESSION_ALLOW_RESTRICTED) {
				assertNotEquals("totp_enrollment_required", r.error(), route.key() + ": " + r);
				assertNotEquals(401, r.status(), route.key() + ": " + r);
				allowed++;
			} else {
				assertEquals(403, r.status(), route.key() + ": " + r);
				assertEquals("totp_enrollment_required", r.error(), route.key());
				denied++;
			}
		}
		assertTrue(allowed >= 4, "allowed routes checked: " + allowed);
		assertTrue(denied >= 2, "denied routes checked: " + denied);
	}

	@Test
	void restrictedSessionCannotUseSessionRoutesEvenWithoutCsrfHeader() throws Exception {
		SecurityHarness strict = new SecurityHarness(dir.resolve("strict2"), new SecurityHarness.Config().requireTotp(true));
		strict.seedStandardAccounts();
		Sess s = strict.tokenSession(ALICE);
		Result r = strict.send(remote("POST", "/api/auth/step-up").body("{\"password\":\"x\"}")
				.cookie(s.cookieName() + "=" + s.rawId()));
		assertEquals(403, r.status());
		assertTrue("totp_enrollment_required".equals(r.error()) || "csrf_rejected".equals(r.error()), r.toString());
	}

	@Test
	void sessionsOnNonSecureCookieNameNeverAuthenticateOnSecureTransport() {
		Sess s = h.aliceSession();
		assertEquals(SecurityHarness.COOKIE_SECURE, s.cookieName());
		Result r = h.send(remote("GET", "/api/me").cookie(SecurityHarness.COOKIE_INSECURE + "=" + s.rawId()));
		assertEquals(401, r.status());
	}
}
