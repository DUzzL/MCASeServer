package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.CSP;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.loopback;
import static de.mcaseserver.web.security.SecurityHarness.proxied;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.http.BadRequestException;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Rq;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Security headers on every kind of response (docs/security.md section 7). */
class SecurityHeadersTest {
	@TempDir
	Path dir;
	SecurityHarness h;

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
	}

	private static void assertHardened(String what, Result r) {
		assertEquals(CSP, r.header("Content-Security-Policy"), what + ": CSP");
		assertEquals("nosniff", r.header("X-Content-Type-Options"), what);
		assertEquals("DENY", r.header("X-Frame-Options"), what);
		assertEquals("no-referrer", r.header("Referrer-Policy"), what);
		assertEquals("same-origin", r.header("Cross-Origin-Opener-Policy"), what);
		assertEquals("same-origin", r.header("Cross-Origin-Resource-Policy"), what);
		String permissions = r.header("Permissions-Policy");
		assertNotNull(permissions, what);
		for (String feature : new String[] {"camera=()", "microphone=()", "geolocation=()", "payment=()", "usb=()"}) {
			assertTrue(permissions.contains(feature), what + ": " + permissions);
		}
		assertEquals("no-store", r.header("Cache-Control"), what + ": responses are never cached");
		for (String forbidden : new String[] {"Server", "X-Powered-By", "Access-Control-Allow-Origin",
				"Access-Control-Allow-Credentials", "X-AspNet-Version"}) {
			assertNull(r.header(forbidden), what + ": must not send " + forbidden);
		}
		for (String name : r.response.headers().keySet()) {
			assertFalse(name.contains("\n") || name.contains("\r"), what);
		}
	}

	private Map<String, Result> responsesOfEveryKind() throws Exception {
		Map<String, Result> all = new LinkedHashMap<>();
		Sess s = h.aliceSession();
		all.put("200 api", h.get(s, "/api/me"));
		all.put("200 login", h.login("Alice", SecurityHarness.ALICE_PASSWORD));
		all.put("204 logout", h.post(h.aliceSession(), "/api/auth/logout", "{}"));
		all.put("503 spa index without assets", h.send(remote("GET", "/")));
		all.put("400 bad path", h.send(remote("GET", "/../x")));
		all.put("400 bad json", h.send(remote("POST", "/api/auth/login").body("{")));
		all.put("400 token invalid", h.send(remote("POST", "/api/auth/token-login").body("{}")));
		all.put("401", h.send(remote("GET", "/api/me")));
		all.put("401 login failed", h.login("Nobody", "x"));
		all.put("403 csrf", h.send(remote("POST", "/api/auth/step-up").body("{}")
				.cookie(s.cookieName() + "=" + s.rawId())));
		all.put("403 origin", h.send(remote("POST", "/api/auth/login").body("{}").set("origin", "https://evil.example")));
		all.put("403 https_required api", h.send(remote("GET", "/api/me").tls(false)));
		all.put("403 https_required html", h.send(remote("GET", "/").tls(false)));
		all.put("403 step up", h.post(s, "/api/auth/step-up", json("password", "wrong-password-12345")));
		all.put("404", h.send(remote("GET", "/nothing")));
		all.put("405 method", h.send(remote("PUT", "/api/me")));
		all.put("405 wrong method on route", h.send(remote("GET", "/api/auth/login")));
		all.put("415", h.send(remote("POST", "/api/auth/login").body("{}").set("content-type", "text/plain")));
		all.put("421", h.send(remote("GET", "/api/me").set("host", "evil.example")));
		all.put("421 missing host", h.send(remote("GET", "/api/me").without("host")));

		SecurityHarness listed = new SecurityHarness(dir.resolve("allow"), new SecurityHarness.Config().ipAllowlist("198.51.100.0/24"));
		all.put("403 forbidden", listed.send(remote("GET", "/api/me")));

		SecurityHarness limited = new SecurityHarness(dir.resolve("limited"), new SecurityHarness.Config().perIpPerMinute(1));
		limited.login("Nobody", "x");
		all.put("429", limited.login("Nobody", "x"));
		return all;
	}

	@Test
	void everyResponseKindCarriesAllSecurityHeaders() throws Exception {
		Map<String, Result> all = responsesOfEveryKind();
		assertTrue(all.size() >= 20);
		for (Map.Entry<String, Result> e : all.entrySet()) {
			assertHardened(e.getKey() + " [" + e.getValue().status() + "]", e.getValue());
		}
		// Make sure the table really covers the status codes the brief lists.
		java.util.Set<Integer> statuses = new java.util.TreeSet<>();
		all.values().forEach(r -> statuses.add(r.status()));
		for (int status : new int[] {200, 204, 400, 401, 403, 404, 405, 415, 421, 429, 503}) {
			assertTrue(statuses.contains(status), "no response with status " + status + " in " + statuses);
		}
	}

	@Test
	void internalErrorsAreAnsweredWithAGenericBodyAndStillCarryAllHeaders() {
		Router router = new Router();
		router.get("/boom", Router.Access.PUBLIC, r -> {
			throw new IllegalStateException("secret-internal-detail /etc/passwd");
		});
		router.get("/checked", Router.Access.PUBLIC, r -> {
			throw new IOException("secret-io-detail C:\\\\Users\\\\admin");
		});
		router.get("/npe", Router.Access.PUBLIC, r -> {
			throw new NullPointerException("secret-npe-detail");
		});
		router.post("/bad", Router.Access.PUBLIC, r -> {
			throw new BadRequestException("secret-bad-detail");
		});
		router.get("/session", Router.Access.SESSION, r -> {
			throw new IllegalStateException("secret-after-auth");
		});
		de.mcaseserver.web.http.Dispatcher dispatcher = h.dispatcherWith(router);
		for (String path : new String[] {"/boom", "/checked", "/npe"}) {
			Result r = new Result(null, dispatcher.dispatch(remote("GET", path).build()));
			assertEquals(500, r.status(), path);
			assertEquals("{\"error\":\"internal_error\"}", r.bodyText());
			assertFalse(r.bodyText().contains("secret"));
			assertHardened("500 " + path, r);
			assertEquals("max-age=31536000", r.header("Strict-Transport-Security"));
		}
		Result bad = new Result(null, dispatcher.dispatch(remote("POST", "/bad").body("{}").build()));
		assertEquals(400, bad.status());
		assertEquals("{\"error\":\"bad_request\"}", bad.bodyText());
		assertHardened("400 from handler", bad);

		// The policy gate still applies in front of throwing handlers.
		Result unauth = new Result(null, dispatcher.dispatch(remote("GET", "/session").build()));
		assertEquals(401, unauth.status());
	}

	@Test
	void hstsIsSentOnlyOnSecureResponsesWhenEnabled() throws IOException {
		for (Rq secure : new Rq[] {remote("GET", "/api/me"), remote("GET", "/nothing"), remote("GET", "/api/me")
				.set("host", "evil.example"), remote("POST", "/api/auth/login").body("{}"),
				remote("POST", "/api/auth/login").body("{").set("origin", "https://evil.example"), proxied("GET", "/api/me"),
				proxied("GET", "/nothing")}) {
			Result r = h.send(secure);
			assertEquals("max-age=31536000", r.header("Strict-Transport-Security"), r.toString());
			assertFalse(r.header("Strict-Transport-Security").contains("includeSubDomains"));
			assertFalse(r.header("Strict-Transport-Security").contains("preload"));
		}

		SecurityHarness off = new SecurityHarness(dir.resolve("hstsoff"), new SecurityHarness.Config().hsts(false));
		assertNull(off.send(remote("GET", "/api/me")).header("Strict-Transport-Security"));
		assertNull(off.send(proxied("GET", "/api/me")).header("Strict-Transport-Security"));

		// Never on responses to insecure transports, even with HSTS enabled.
		assertNull(h.send(remote("GET", "/api/me").tls(false)).header("Strict-Transport-Security"));
		assertNull(h.send(loopback("GET", "/api/me")).header("Strict-Transport-Security"));
		assertNull(h.send(loopback("GET", "/nothing")).header("Strict-Transport-Security"));
		assertNull(h.send(proxied("GET", "/api/me").set("x-forwarded-proto", "http")).header("Strict-Transport-Security"));
		assertNull(h.send(remote("GET", "/api/me").tls(false).header("x-forwarded-proto", "https"))
				.header("Strict-Transport-Security"), "an untrusted peer cannot make the server claim HTTPS");

		SecurityHarness insecure = new SecurityHarness(dir.resolve("insecure"), new SecurityHarness.Config().allowInsecureHttp(true));
		assertNull(insecure.send(remote("GET", "/api/me").tls(false)).header("Strict-Transport-Security"));
	}

	@Test
	void sensitiveJsonResponsesAreNeverCacheable() {
		Sess s = h.aliceSession();
		for (Result r : new Result[] {h.get(s, "/api/me"), h.login("Alice", SecurityHarness.ALICE_PASSWORD),
				h.send(remote("GET", "/api/me")), h.post(s, "/api/auth/step-up", json("password", "x"))}) {
			assertEquals("no-store", r.header("Cache-Control"));
			assertTrue(r.response.contentType().startsWith("application/json"));
		}
	}
}
