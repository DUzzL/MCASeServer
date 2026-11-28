package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.COOKIE_INSECURE;
import static de.mcaseserver.web.security.SecurityHarness.COOKIE_SECURE;
import static de.mcaseserver.web.security.SecurityHarness.LOOPBACK;
import static de.mcaseserver.web.security.SecurityHarness.LOOPBACK_V6;
import static de.mcaseserver.web.security.SecurityHarness.PUBLIC_ORIGIN;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.loopback;
import static de.mcaseserver.web.security.SecurityHarness.proxied;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Rq;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** HTTPS requirement, the loopback exception, proxy transport detection and the session cookie flags. */
class TransportPolicySecurityTest {
	private static final String SECURE_COOKIE_FORMAT = "^__Host-mcase_session=[A-Za-z0-9_-]{43}; Path=/; Secure; HttpOnly; SameSite=Strict$";
	private static final String INSECURE_COOKIE_FORMAT = "^mcase_session=[A-Za-z0-9_-]{43}; Path=/; HttpOnly; SameSite=Strict$";

	@TempDir
	Path dir;
	SecurityHarness h;

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
	}

	private static String creds() {
		return json("name", "Alice", "password", ALICE_PASSWORD);
	}

	private static Rq insecureRemote(String method, String path) {
		Rq rq = remote(method, path).tls(false);
		if (method.equals("POST")) {
			rq.set("origin", "http://panel.example.com");
		}
		return rq;
	}

	// ------------------------------------------------------------------ remote plain HTTP

	@Test
	void remotePeerOverPlainHttpIsRefusedForApiAndShowsAnHtmlNoticeForPages() {
		Result post = h.send(insecureRemote("POST", "/api/auth/login").set("origin", PUBLIC_ORIGIN).body(creds()));
		assertEquals(403, post.status(), post.toString());
		assertEquals("https_required", post.error());
		assertNotNull(post.request.client());
		assertFalse(post.request.secure());

		Result api = h.send(insecureRemote("GET", "/api/me"));
		assertEquals(403, api.status());
		assertEquals("https_required", api.error());

		for (String page : new String[] {"/", "/login", "/setup"}) {
			Result html = h.send(insecureRemote("GET", page));
			assertEquals(403, html.status(), page);
			assertTrue(html.response.contentType().startsWith("text/html"), page);
			assertTrue(html.bodyText().contains("HTTPS"), page);
			assertFalse(html.bodyText().contains("<script"), "the notice must be static, script-free HTML");
		}
		assertTrue(h.events.ofType("login.success").isEmpty());
		assertEquals(0, h.sessions.count());
	}

	@Test
	void credentialsSentOverPlainHttpAreNeverEvaluated() {
		// Even correct credentials must not produce a session or any login event over plain HTTP.
		Result r = h.send(insecureRemote("POST", "/api/auth/login").set("origin", PUBLIC_ORIGIN).body(creds()));
		assertEquals(403, r.status());
		assertEquals(0, h.sessions.count());
		assertTrue(h.events.all().isEmpty(), h.events.all().toString());
		assertEquals(403, h.send(insecureRemote("POST", "/api/auth/setup").body("{}")).status());
		assertEquals(403, h.send(insecureRemote("POST", "/api/auth/token-login").body("{}")).status());
	}

	@Test
	void authenticatedEndpointsAreRefusedOverPlainHttpEvenWithAValidSession() {
		Sess s = h.aliceSession();
		Result r = h.send(insecureRemote("GET", "/api/me").cookie(COOKIE_SECURE + "=" + s.rawId()));
		assertEquals(403, r.status());
		assertEquals("https_required", r.error());
	}

	@Test
	void trustedProxyReportingHttpsIsAccepted() {
		Result r = h.send(proxied("POST", "/api/auth/login").body(creds()));
		assertEquals(200, r.status(), r.toString());
		assertTrue(r.request.secure());
		assertEquals(200, h.send(proxied("GET", "/api/me").cookie(COOKIE_SECURE + "=" + r.session().rawId())).status());
	}

	@Test
	void trustedProxyReportingHttpIsRefused() {
		for (String proto : new String[] {"http", "https, http", "", "HTTP", "wss", "https;http"}) {
			Result r = h.send(proxied("GET", "/api/me").set("x-forwarded-proto", proto));
			assertEquals(403, r.status(), "X-Forwarded-Proto '" + proto + "': " + r);
			assertEquals("https_required", r.error());
		}
		// A trusted proxy that forwards but omits the protocol is treated as plain HTTP.
		Result missing = h.send(proxied("GET", "/api/me").without("x-forwarded-proto"));
		assertEquals(403, missing.status());
	}

	@Test
	void theRightmostForwardedProtoDecides() {
		assertEquals(401, h.send(proxied("GET", "/api/me").set("x-forwarded-proto", "http, https")).status());
		assertEquals(403, h.send(proxied("GET", "/api/me").set("x-forwarded-proto", "https, http")).status());
		assertEquals(403, h.send(proxied("GET", "/api/me").set("x-forwarded-proto", "https").header("x-forwarded-proto", "http"))
				.status());
	}

	@Test
	void untrustedPeerCannotClaimHttpsViaForwardedProto() {
		Result r = h.send(insecureRemote("GET", "/api/me").header("x-forwarded-proto", "https"));
		assertEquals(403, r.status(), r.toString());
		assertEquals("https_required", r.error());
		assertFalse(r.request.secure());

		Result post = h.send(insecureRemote("POST", "/api/auth/login").set("origin", PUBLIC_ORIGIN)
				.header("x-forwarded-proto", "https").header("x-forwarded-for", "198.51.100.9").body(creds()));
		assertEquals(403, post.status());
		assertEquals("https_required", post.error());
		assertEquals(0, h.sessions.count());
	}

	@Test
	void untrustedPeerCannotClaimHttpsViaRfc7239ForwardedHeader() {
		Result r = h.send(insecureRemote("GET", "/api/me").header("forwarded", "for=198.51.100.9;proto=https"));
		assertEquals(403, r.status());
		assertEquals("https_required", r.error());
	}

	@Test
	void nearbyUntrustedPeerThatLooksLikeAProxyIsNotTrusted() {
		// 10.0.0.2 is not in the configured trusted proxy list (10.0.0.1/32).
		Result r = h.send(proxied("GET", "/api/me").peer(java.net.InetAddress.ofLiteral("10.0.0.2")));
		assertEquals(403, r.status());
		assertEquals("https_required", r.error());
	}

	// ------------------------------------------------------------------ loopback exception

	@Test
	void directLoopbackGetIsAllowedOverPlainHttp() {
		Result r = h.send(loopback("GET", "/api/me"));
		assertEquals(401, r.status());
		assertEquals("unauthenticated", r.error());
		Result v6 = h.send(loopback("GET", "/api/me").peer(LOOPBACK_V6).set("host", "[::1]:8124"));
		assertEquals(401, v6.status());
	}

	@Test
	void directLoopbackPostRequiresALoopbackOrigin() {
		for (String origin : new String[] {"http://127.0.0.1:8124", "http://localhost:8124", "http://[::1]:8124"}) {
			Result r = h.send(loopback("POST", "/api/auth/login").set("origin", origin).body("{}"));
			assertEquals(401, r.status(), origin + ": " + r);
			assertEquals("login_failed", r.error());
		}
		String[] refused = {"https://panel.example.com", "http://panel.example.com", "http://evil.example",
				"http://127.0.0.1:9999", "http://127.0.0.1", "http://localhost.evil.example:8124", "null", ""};
		for (String origin : refused) {
			Result r = h.send(loopback("POST", "/api/auth/login").set("origin", origin).body(creds()));
			assertEquals(403, r.status(), "Origin '" + origin + "': " + r);
			assertEquals("https_required", r.error());
		}
		Result none = h.send(loopback("POST", "/api/auth/login").without("origin").body(creds()));
		assertEquals(403, none.status());
		assertEquals("https_required", none.error());
		assertEquals(0, h.sessions.count());
	}

	@Test
	void reverseProxyOnTheSameHostWithoutForwardingHeadersCannotLogInOverHttp() {
		// nginx without proxy_set_header: peer is loopback, Host is rewritten to the loopback address, and the
		// browser's Origin is the public one. Docs section 6.3.
		Result r = h.send(loopback("POST", "/api/auth/login").set("origin", PUBLIC_ORIGIN).body(creds()));
		assertEquals(403, r.status());
		assertEquals("https_required", r.error());
		assertEquals(0, h.sessions.count());
	}

	@Test
	void loopbackPeerWithAnyForwardingHeaderIsTreatedAsRemote() {
		String[][] headers = {{"x-forwarded-for", "198.51.100.9"}, {"x-forwarded-proto", "http"},
				{"x-forwarded-proto", "https"}, {"x-forwarded-host", "panel.example.com"},
				{"forwarded", "for=198.51.100.9"}};
		for (String[] header : headers) {
			// The loopback Host is no longer acceptable ...
			Result hostCheck = h.send(loopback("GET", "/api/me").header(header[0], header[1]));
			assertEquals(421, hostCheck.status(), header[0] + ": " + hostCheck);
			// ... and with the public Host the transport counts as plain HTTP from a remote client.
			Result r = h.send(loopback("GET", "/api/me").set("host", "panel.example.com").header(header[0], header[1]));
			assertEquals(403, r.status(), header[0] + "=" + header[1] + ": " + r);
			assertEquals("https_required", r.error());
			assertTrue(r.request.forwarded());
			assertFalse(r.request.secure());
		}
	}

	@Test
	void loopbackPeerInTrustedProxiesWithHttpsIsSecure() throws IOException {
		SecurityHarness local = new SecurityHarness(dir.resolve("localproxy"),
				new SecurityHarness.Config().trustedProxies("127.0.0.1/32"));
		local.seedStandardAccounts();
		Result r = local.send(proxied("POST", "/api/auth/login").peer(LOOPBACK).body(creds()));
		assertEquals(200, r.status(), r.toString());
		assertTrue(r.request.secure());
		assertTrue(r.setCookie().matches(SECURE_COOKIE_FORMAT), r.setCookie());
		Result http = local.send(proxied("GET", "/api/me").peer(LOOPBACK).set("x-forwarded-proto", "http"));
		assertEquals(403, http.status());
	}

	// ------------------------------------------------------------------ allowInsecureHttp

	@Test
	void allowInsecureHttpPermitsRemotePlainHttpWithAnInsecureCookie() throws IOException {
		SecurityHarness insecure = new SecurityHarness(dir.resolve("insecure"),
				new SecurityHarness.Config().allowInsecureHttp(true));
		insecure.seedStandardAccounts();
		Result page = insecure.send(insecureRemote("GET", "/"));
		assertTrue(page.status() != 403, "page must be served: " + page);

		Result login = insecure.send(insecureRemote("POST", "/api/auth/login").body(creds()));
		assertEquals(200, login.status(), login.toString());
		assertTrue(login.setCookie().matches(INSECURE_COOKIE_FORMAT), login.setCookie());
		assertFalse(login.setCookie().contains("Secure"));
		assertFalse(login.request.secure());

		Sess s = login.session();
		assertEquals(COOKIE_INSECURE, s.cookieName());
		assertEquals(200, insecure.send(insecureRemote("GET", "/api/me").session(s)).status());
		// The host-prefixed cookie name is not honoured on this transport.
		Result wrongName = insecure.send(insecureRemote("GET", "/api/me").cookie(COOKIE_SECURE + "=" + s.rawId()));
		assertEquals(401, wrongName.status());
		// The warning is surfaced to the UI.
		assertTrue(insecure.send(insecureRemote("GET", "/api/me").session(s)).json().get("warnings").getAsJsonArray()
				.toString().contains("insecure_http"));
	}

	@Test
	void allowInsecureHttpDoesNotWeakenHostOrOriginChecks() throws IOException {
		SecurityHarness insecure = new SecurityHarness(dir.resolve("insecure2"),
				new SecurityHarness.Config().allowInsecureHttp(true));
		assertEquals(421, insecure.send(insecureRemote("GET", "/api/me").set("host", "evil.example")).status());
		assertEquals(403, insecure.send(insecureRemote("POST", "/api/auth/login").set("origin", "http://evil.example")
				.body("{}")).status());
	}

	@Test
	void loopbackWithForwardingHeaderUsesTheInsecureCookieWhenInsecureHttpIsAllowed() throws IOException {
		SecurityHarness insecure = new SecurityHarness(dir.resolve("insecure3"),
				new SecurityHarness.Config().allowInsecureHttp(true));
		insecure.seedStandardAccounts();
		Result r = insecure.send(insecureRemote("POST", "/api/auth/login").peer(LOOPBACK)
				.header("x-forwarded-for", "198.51.100.9").body(creds()));
		assertEquals(200, r.status(), r.toString());
		assertTrue(r.setCookie().matches(INSECURE_COOKIE_FORMAT), r.setCookie());
	}

	// ------------------------------------------------------------------ cookie flags per mode

	@Test
	void secureRemoteCookieHasAllFlags() {
		Result r = h.send(remote("POST", "/api/auth/login").body(creds()));
		assertEquals(200, r.status(), r.toString());
		assertTrue(r.setCookie().matches(SECURE_COOKIE_FORMAT), r.setCookie());
		assertFalse(r.setCookie().contains("Domain"));
		assertFalse(r.setCookie().contains("Max-Age"));
		assertFalse(r.setCookie().contains("Expires"));
	}

	@Test
	void proxiedHttpsCookieHasAllFlags() {
		Result r = h.send(proxied("POST", "/api/auth/login").body(creds()));
		assertTrue(r.setCookie().matches(SECURE_COOKIE_FORMAT), r.setCookie());
	}

	@Test
	void directLoopbackCookieIsHostPrefixedAndSecure() {
		Result r = h.send(loopback("POST", "/api/auth/login").body(creds()));
		assertEquals(200, r.status(), r.toString());
		assertTrue(r.setCookie().matches(SECURE_COOKIE_FORMAT), r.setCookie());
		Sess s = r.session();
		assertEquals(200, h.send(loopback("GET", "/api/me").session(s)).status());
	}

	@Test
	void insecureCookieNameIsNotAcceptedOnSecureRequests() throws IOException {
		SecurityHarness insecure = new SecurityHarness(dir.resolve("insecure4"),
				new SecurityHarness.Config().allowInsecureHttp(true));
		insecure.seedStandardAccounts();
		Sess s = insecure.send(insecureRemote("POST", "/api/auth/login").body(creds())).session();
		assertEquals(COOKIE_INSECURE, s.cookieName());
		for (Rq secure : new Rq[] {remote("GET", "/api/me"), proxied("GET", "/api/me"), loopback("GET", "/api/me")}) {
			Result r = insecure.send(secure.cookie(COOKIE_INSECURE + "=" + s.rawId()));
			assertEquals(401, r.status(), r.toString());
		}
	}

	@Test
	void cookieParsingIsExactAboutTheName() {
		Sess s = h.aliceSession();
		String id = s.rawId();
		String[] notCookies = {"x" + COOKIE_SECURE + "=" + id, COOKIE_SECURE + "x=" + id, COOKIE_SECURE + " " + id,
				"a=b; " + COOKIE_INSECURE + "=" + id, "__host-mcase_session=" + id};
		for (String cookie : notCookies) {
			assertEquals(401, h.send(remote("GET", "/api/me").cookie(cookie)).status(), cookie);
		}
		// Surrounding cookies, whitespace and several Cookie headers are fine.
		assertEquals(200, h.send(remote("GET", "/api/me").cookie("a=b; " + COOKIE_SECURE + "=" + id + "; c=d")).status());
		assertEquals(200, h.send(remote("GET", "/api/me").cookie("a=b").cookie(COOKIE_SECURE + "=" + id)).status());
	}

	@Test
	void clearingCookiesUseTheSameFlagsAsTheSessionCookie() throws IOException {
		Result secure = h.send(remote("GET", "/api/me"));
		assertEquals(COOKIE_SECURE + "=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0", secure.setCookie());
		Result loop = h.send(loopback("GET", "/api/me"));
		assertEquals(COOKIE_SECURE + "=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0", loop.setCookie());

		SecurityHarness insecure = new SecurityHarness(dir.resolve("insecure5"),
				new SecurityHarness.Config().allowInsecureHttp(true));
		Result plain = insecure.send(insecureRemote("GET", "/api/me"));
		assertEquals(COOKIE_INSECURE + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0", plain.setCookie());

		Result logout = h.post(h.aliceSession(), "/api/auth/logout", "{}");
		assertEquals(COOKIE_SECURE + "=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0", logout.setCookie());
	}

	@Test
	void uiIsToldAboutNonHttpsTransports() throws IOException {
		Sess s = h.aliceSession();
		assertEquals("[]", h.get(s, "/api/me").json().get("warnings").toString());
		Result loop = h.send(loopback("POST", "/api/auth/login").body(creds()));
		Result me = h.send(loopback("GET", "/api/me").session(loop.session()));
		assertEquals("[\"loopback_http\"]", me.json().get("warnings").toString());
	}
}
