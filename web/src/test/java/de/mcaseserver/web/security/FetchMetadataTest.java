package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.CSP;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.loopback;
import static de.mcaseserver.web.security.SecurityHarness.proxied;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Rq;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** {@code Sec-Fetch-Site: cross-site|same-site} on an API request is refused; same-origin and none are fine. */
class FetchMetadataTest {
	@TempDir
	Path dir;
	SecurityHarness h;
	Sess alice;

	@BeforeEach
	void setUp() throws IOException {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
		alice = h.loginOk("Alice", ALICE_PASSWORD);
		h.events.clear();
	}

	private Result get(String path, String fetchSite) {
		Rq rq = h.authed(alice, "GET", path);
		return h.send(fetchSite == null ? rq : rq.header("sec-fetch-site", fetchSite));
	}

	@ParameterizedTest
	@ValueSource(strings = {"cross-site", "same-site"})
	void anApiReadFromAnotherSiteIsRefusedEvenWithAValidSession(String site) {
		Result r = get("/api/me", site);
		assertEquals(403, r.status(), r.toString());
		assertEquals("cross_site_request", r.error());
		assertNull(r.setCookie(), "the session is not touched");
		assertEquals(CSP, r.header("Content-Security-Policy"));
		assertEquals("nosniff", r.header("X-Content-Type-Options"));
		assertEquals("no-store", r.header("Cache-Control"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"same-origin", "none"})
	void sameOriginAndUserInitiatedRequestsPass(String site) {
		Result r = get("/api/me", site);
		assertEquals(200, r.status(), r.toString());
		assertEquals("Alice", r.json().get("name").getAsString());
	}

	@Test
	void aRequestWithoutTheHeaderPasses() {
		assertEquals(200, get("/api/me", null).status());
	}

	@Test
	void theSessionStaysValidAfterARefusedCrossSiteRequest() {
		assertEquals(403, get("/api/me", "cross-site").status());
		assertEquals(200, get("/api/me", "same-origin").status());
	}

	@ParameterizedTest
	@ValueSource(strings = {"cross-site", "same-site"})
	void aPostFromAnotherSiteIsRefusedBeforeAnyOtherCheck(String site) {
		// A valid session, CSRF token and origin: only the fetch metadata gives it away.
		Result post = h.send(h.authed(alice, "POST", "/api/auth/step-up").header("sec-fetch-site", site)
				.body(json("password", ALICE_PASSWORD)));
		assertEquals(403, post.status());
		assertEquals("cross_site_request", post.error());
		assertTrue(h.events.ofType("stepup.success").isEmpty(), "the handler never ran");
	}

	@ParameterizedTest
	@ValueSource(strings = {"cross-site", "same-site"})
	void aPublicLoginRouteIsRefusedToo(String site) {
		Result r = h.send(remote("POST", "/api/auth/login").header("sec-fetch-site", site)
				.body(json("name", "Alice", "password", ALICE_PASSWORD)));
		assertEquals(403, r.status());
		assertEquals("cross_site_request", r.error());
		assertNull(r.setCookie(), "no session is created");
		assertTrue(h.events.ofType("login.success").isEmpty());
		assertTrue(h.events.ofType("login.failure").isEmpty(), "and nothing is counted against the client");
	}

	@Test
	void sameOriginLoginStillWorks() {
		Result r = h.send(remote("POST", "/api/auth/login").header("sec-fetch-site", "same-origin")
				.body(json("name", "Alice", "password", ALICE_PASSWORD)));
		assertEquals(200, r.status(), r.toString());
		assertNotNull(r.session());
	}

	@ParameterizedTest
	@ValueSource(strings = {"cross-site", "same-site"})
	void aRequestWithoutASessionIsRefusedAsCrossSiteNotAsUnauthenticated(String site) {
		Result r = h.send(remote("GET", "/api/me").header("sec-fetch-site", site));
		assertEquals(403, r.status());
		assertEquals("cross_site_request", r.error());
		assertNull(r.setCookie());
	}

	@ParameterizedTest
	@ValueSource(strings = {"cross-site", "same-site"})
	void loopbackAndProxiedRequestsAreRefusedLikeAnyOther(String site) {
		Result direct = h.send(loopback("GET", "/api/me").header("sec-fetch-site", site));
		assertEquals(403, direct.status(), direct.toString());
		assertEquals("cross_site_request", direct.error());
		Result viaProxy = h.send(proxied("GET", "/api/me").header("sec-fetch-site", site));
		assertEquals(403, viaProxy.status(), viaProxy.toString());
		assertEquals("cross_site_request", viaProxy.error());
	}

	@Test
	void everyRegisteredApiRouteChecksTheHeader() {
		List<String> gets = List.of("/api/me");
		for (String path : gets) {
			assertEquals("cross_site_request", get(path, "cross-site").error(), path);
		}
		for (String path : List.of("/api/auth/login", "/api/auth/setup", "/api/auth/token-login", "/api/auth/logout",
				"/api/auth/step-up", "/api/me/password", "/api/me/totp/begin", "/api/me/totp/confirm")) {
			Result r = h.send(h.authed(alice, "POST", path).header("sec-fetch-site", "cross-site"));
			assertEquals(403, r.status(), path);
			assertEquals("cross_site_request", r.error(), path);
		}
		assertEquals(200, get("/api/me", null).status(), "and the session survived all of it");
	}

	@Test
	void theSinglePageEntryRoutesAreNotAffected() {
		// Navigations from other sites to the panel page itself are ordinary links; only the API refuses them.
		for (String path : List.of("/", "/login", "/setup")) {
			Result r = h.send(remote("GET", path).header("sec-fetch-site", "cross-site"));
			assertEquals(503, r.status(), path + " is served (the test harness has no panel assets)");
		}
	}
}
