package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.JSON;
import static de.mcaseserver.web.security.SecurityHarness.LOOPBACK;
import static de.mcaseserver.web.security.SecurityHarness.LOOPBACK_V6;
import static de.mcaseserver.web.security.SecurityHarness.PUBLIC_ORIGIN;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.loopback;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Rq;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** CSRF defences (Origin/Referer, content type) and Host allowlisting (DNS rebinding). */
class HostAndOriginSecurityTest {
	@TempDir
	Path dir;
	SecurityHarness h;

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
	}

	/** Valid login POST over the secure remote baseline; with empty credentials it ends in 401 login_failed. */
	private Rq loginPost() {
		return remote("POST", "/api/auth/login").body("{}");
	}

	private static void assertPassesGates(Result r) {
		assertEquals(401, r.status(), r.toString());
		assertEquals("login_failed", r.error());
	}

	private static void assertRejected(String code, int status, Result r, String what) {
		assertEquals(status, r.status(), what + ": " + r);
		assertEquals(code, r.error(), what);
	}

	// ------------------------------------------------------------------ Origin

	@Test
	void baselinePostPassesAllGates() {
		assertPassesGates(h.send(loginPost()));
	}

	@Test
	void foreignOriginsAreRejected() {
		String[] origins = {
				"https://evil.example",
				"https://panel.example.com.evil.example",
				"https://evilpanel.example.com",
				"https://sub.panel.example.com",
				"https://panel.example.com:8443",
				"https://panel.example.com:444",
				"http://panel.example.com",
				"https://panel.example.com@evil.example",
				"https://panel.example.com\\@evil.example",
				"null ",
				"",
				" ",
				"*",
				"https://",
				"javascript:alert(1)",
				"file:///etc/passwd",
				"https://" + "a".repeat(400) + ".example",
		};
		for (String origin : origins) {
			assertRejected("origin_rejected", 403, h.send(loginPost().set("origin", origin)), "Origin '" + origin + "'");
		}
	}

	@Test
	void originWithPathIsRejected() {
		for (String origin : new String[] {"https://panel.example.com/", "https://panel.example.com/x",
				"https://panel.example.com/login"}) {
			assertRejected("origin_rejected", 403, h.send(loginPost().set("origin", origin)), origin);
		}
	}

	@Test
	void missingOriginAndRefererIsRejected() {
		assertRejected("origin_rejected", 403, h.send(loginPost().without("origin")), "no Origin, no Referer");
	}

	@Test
	void nullOriginFallsBackToReferer() {
		assertPassesGates(h.send(loginPost().set("origin", "null").header("referer", PUBLIC_ORIGIN + "/login")));
		assertPassesGates(h.send(loginPost().set("origin", "null").header("referer", PUBLIC_ORIGIN + "/a/b?c=d")));
		assertRejected("origin_rejected", 403, h.send(loginPost().set("origin", "null")), "null Origin, no Referer");
		assertRejected("origin_rejected", 403,
				h.send(loginPost().set("origin", "null").header("referer", "https://evil.example/login")),
				"null Origin, foreign Referer");
		assertRejected("origin_rejected", 403,
				h.send(loginPost().set("origin", "null").header("referer", "http://panel.example.com/login")),
				"null Origin, downgraded Referer");
	}

	@Test
	void refererIsUsedWhenOriginIsAbsentButMustMatchExactly() {
		assertPassesGates(h.send(loginPost().without("origin").header("referer", PUBLIC_ORIGIN + "/setup")));
		for (String referer : new String[] {"https://evil.example/", "https://panel.example.com.evil.example/",
				"https://panel.example.com:8443/", "http://panel.example.com/", "not a url", "/login", "",
				"https://evil.example/https://panel.example.com/"}) {
			assertRejected("origin_rejected", 403, h.send(loginPost().without("origin").header("referer", referer)),
					"Referer '" + referer + "'");
		}
	}

	@Test
	void originSchemeMustMatchTheTransportInBothDirections() throws IOException {
		assertRejected("origin_rejected", 403, h.send(loginPost().set("origin", "http://panel.example.com")),
				"http Origin on a secure request");

		SecurityHarness insecure = new SecurityHarness(dir.resolve("insecure"),
				new SecurityHarness.Config().allowInsecureHttp(true));
		Rq plain = remote("POST", "/api/auth/login").tls(false).body("{}").set("origin", "http://panel.example.com");
		assertPassesGates(insecure.send(plain));
		assertRejected("origin_rejected", 403,
				insecure.send(remote("POST", "/api/auth/login").tls(false).body("{}").set("origin", PUBLIC_ORIGIN)),
				"https Origin on a plain-HTTP request");
	}

	@Test
	void safeMethodsAreNotSubjectToTheOriginCheckButStillToAuthentication() {
		Result r = h.send(remote("GET", "/api/me").header("origin", "https://evil.example"));
		assertEquals(401, r.status());
		assertEquals("unauthenticated", r.error());
	}

	@Test
	void authenticatedPostsAreOriginCheckedBeforeTheSessionIsConsulted() {
		Sess s = h.aliceSession();
		Result r = h.send(h.authed(s, "POST", "/api/auth/step-up").set("origin", "https://evil.example")
				.body(json("password", ALICE_PASSWORD)));
		assertRejected("origin_rejected", 403, r, "step-up from a foreign origin with a valid session and token");
		assertEquals(0, h.events.ofType("stepup.success").size());
	}

	// ------------------------------------------------------------------ content type

	@Test
	void apiPostRequiresJsonContentType() {
		String[] rejected = {"text/plain", "text/plain; charset=utf-8", "application/x-www-form-urlencoded",
				"multipart/form-data; boundary=x", "text/json", "application/xml", "", " application/json", "json"};
		for (String type : rejected) {
			assertRejected("json_required", 415, h.send(loginPost().set("content-type", type)),
					"content type '" + type + "'");
		}
		assertRejected("json_required", 415, h.send(loginPost().without("content-type")), "no content type");
		for (String type : new String[] {JSON, "application/json; charset=utf-8", "APPLICATION/JSON"}) {
			assertPassesGates(h.send(loginPost().set("content-type", type)));
		}
	}

	@Test
	void formPostToAuthenticatedEndpointIsRefusedEvenWithSessionCookie() {
		Sess s = h.aliceSession();
		Result r = h.send(remote("POST", "/api/auth/step-up").cookie(s.cookieName() + "=" + s.rawId())
				.set("content-type", "application/x-www-form-urlencoded").body("password=" + ALICE_PASSWORD));
		assertRejected("json_required", 415, r, "classic cross-site form post");
	}

	// ------------------------------------------------------------------ Host (DNS rebinding)

	@Test
	void unknownAndMissingHostsAreMisdirected() {
		String[] hosts = {"evil.example", "evil.example:8124", "panel.example.com.", "panel.example.com.evil.example",
				"evil.panel.example.com", "panel.example.com:80", "panel.example.com:8124", "panel.example.com@evil.example",
				"", " ", "a".repeat(300), "127.0.0.1:8124", "localhost:8124", "[::1]:8124", "0.0.0.0:8124",
				"192.168.1.1", "[::ffff:127.0.0.1]:8124"};
		for (String host : hosts) {
			Result r = h.send(remote("GET", "/api/me").set("host", host));
			assertRejected("misdirected_request", 421, r, "Host '" + host + "' from a remote peer");
			assertTrue(r.response.close(), "misdirected requests close the connection");
		}
		Result missing = h.send(remote("GET", "/api/me").without("host"));
		assertRejected("misdirected_request", 421, missing, "missing Host");
	}

	@Test
	void hostCheckComesBeforeAuthentication() {
		Sess s = h.aliceSession();
		Result r = h.send(h.authed(s, "GET", "/api/me").set("host", "evil.example"));
		assertEquals(421, r.status());
		// The session is not damaged by the rebinding attempt.
		assertEquals(200, h.get(s, "/api/me").status());
	}

	@Test
	void hostIsMatchedCaseInsensitively() {
		assertEquals(401, h.send(remote("GET", "/api/me").set("host", "PANEL.Example.COM")).status());
	}

	@Test
	void loopbackHostsAreOnlyAcceptedFromADirectLoopbackPeer() {
		for (String host : new String[] {"127.0.0.1:8124", "localhost:8124", "[::1]:8124", "LOCALHOST:8124"}) {
			Result r = h.send(loopback("GET", "/api/me").set("host", host));
			assertEquals(401, r.status(), "direct loopback peer with Host " + host + ": " + r);
		}
		Result v6 = h.send(loopback("GET", "/api/me").peer(LOOPBACK_V6).set("host", "[::1]:8124"));
		assertEquals(401, v6.status(), v6.toString());

		for (String host : new String[] {"127.0.0.1:8124", "localhost:8124", "[::1]:8124"}) {
			assertEquals(421, h.send(remote("GET", "/api/me").set("host", host)).status(),
					"remote peer must not use loopback Host " + host);
		}
	}

	@Test
	void loopbackHostWithAWrongPortOrAForeignNameIsRejectedFromLoopback() {
		for (String host : new String[] {"127.0.0.1:9999", "localhost:80", "evil.example",
				"evil.example:8124", "127.0.0.1.evil.example:8124", "127.0.0.2:8124"}) {
			Result r = h.send(loopback("GET", "/api/me").set("host", host));
			assertEquals(421, r.status(), "loopback peer with Host '" + host + "': " + r);
		}
	}

	@Test
	void loopbackHostIsNotAcceptedWhenAnyForwardingHeaderIsPresent() {
		String[][] forwarding = {{"x-forwarded-for", "198.51.100.9"}, {"x-forwarded-proto", "https"},
				{"x-forwarded-host", "panel.example.com"}, {"forwarded", "for=198.51.100.9"}};
		for (String[] header : forwarding) {
			Result r = h.send(loopback("GET", "/api/me").header(header[0], header[1]));
			assertEquals(421, r.status(), "loopback Host with " + header[0] + ": " + r);
		}
	}

	@Test
	void forwardedHostHeadersNeverReplaceTheHostHeader() {
		Result untrusted = h.send(remote("GET", "/api/me").set("host", "evil.example")
				.header("x-forwarded-host", "panel.example.com"));
		assertEquals(421, untrusted.status());
		Result trusted = h.send(SecurityHarness.proxied("GET", "/api/me").set("host", "evil.example")
				.header("x-forwarded-host", "panel.example.com"));
		assertEquals(421, trusted.status());
	}

	@Test
	void publicBaseUrlHostIsAcceptedWithAndWithoutExplicitDefaultPort() throws IOException {
		String[][] cases = {
				{"https://panel.example.com", "panel.example.com"},
				{"https://panel.example.com:443", "panel.example.com"},
				{"https://panel.example.com:8443", "panel.example.com:8443"},
				{"http://panel.example.com:80", "panel.example.com"},
				{"http://panel.example.com:8080", "panel.example.com:8080"},
				{"https://PANEL.example.com", "panel.example.com"},
		};
		int i = 0;
		for (String[] c : cases) {
			SecurityHarness sh = new SecurityHarness(dir.resolve("base" + i++), new SecurityHarness.Config().publicBaseUrl(c[0]));
			assertEquals(401, sh.send(remote("GET", "/api/me").set("host", c[1])).status(), c[0] + " with Host " + c[1]);
			assertEquals(421, sh.send(remote("GET", "/api/me").set("host", "other.example")).status(), c[0]);
		}
		// A non-default port in the public URL means the bare host name is a different origin.
		SecurityHarness custom = new SecurityHarness(dir.resolve("custom"),
				new SecurityHarness.Config().publicBaseUrl("https://panel.example.com:8443"));
		assertEquals(421, custom.send(remote("GET", "/api/me").set("host", "panel.example.com")).status());
	}

	@Test
	void additionalAllowedHostsAreAcceptedAndNothingElse() throws IOException {
		SecurityHarness sh = new SecurityHarness(dir.resolve("extra"),
				new SecurityHarness.Config().allowedHosts("alt.example.com", "alt2.example.com:9000"));
		assertEquals(401, sh.send(remote("GET", "/api/me").set("host", "alt.example.com")).status());
		assertEquals(401, sh.send(remote("GET", "/api/me").set("host", "alt2.example.com:9000")).status());
		assertEquals(401, sh.send(remote("GET", "/api/me").set("host", "panel.example.com")).status());
		assertEquals(421, sh.send(remote("GET", "/api/me").set("host", "alt2.example.com")).status());
		assertEquals(421, sh.send(remote("GET", "/api/me").set("host", "alt.example.com:9000")).status());
	}

	@Test
	void unusablePublicBaseUrlFailsClosedForRemoteHosts() throws IOException {
		int i = 0;
		for (String bad : new String[] {"", "https://", "::::", "not a url", "https://[bad", "ftp://x"}) {
			SecurityHarness sh = new SecurityHarness(dir.resolve("bad" + i++),
					new SecurityHarness.Config().publicBaseUrl(bad));
			assertEquals(421, sh.send(remote("GET", "/api/me")).status(), "publicBaseUrl '" + bad + "'");
			// Local administration over loopback keeps working.
			assertEquals(401, sh.send(loopback("GET", "/api/me")).status(), "publicBaseUrl '" + bad + "'");
		}
	}

	@Test
	void loopbackPeerHelperUsesTheExpectedAddresses() {
		// Guards the harness itself: the tests above rely on these peers being loopback.
		assertTrue(LOOPBACK.isLoopbackAddress());
		assertTrue(LOOPBACK_V6.isLoopbackAddress());
		assertFalse(SecurityHarness.REMOTE.isLoopbackAddress());
	}
}
