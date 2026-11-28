package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static de.mcaseserver.web.security.SecurityHarness.CAROL;
import static de.mcaseserver.web.security.SecurityHarness.COOKIE_SECURE;
import static de.mcaseserver.web.security.SecurityHarness.DAVE;
import static de.mcaseserver.web.security.SecurityHarness.DAVE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.EVE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.auth.OpSnapshot.Op;
import de.mcaseserver.web.auth.SecureTokens;
import de.mcaseserver.web.security.SecurityHarness.Event;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Login uniformity (no enumeration), session fixation and step-up. */
class LoginSecurityTest {
	@TempDir
	Path dir;
	SecurityHarness h;
	private final AtomicInteger ipCounter = new AtomicInteger(10);

	/** A fresh client address for every attempt so that per-(name, IP) throttling never interferes. */
	private String ip() {
		int n = ipCounter.incrementAndGet();
		return "198.18." + (n / 250) + "." + (n % 250 + 1);
	}

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
		h.seedTotp(DAVE);
		// Eve is no operator any more, Bob dropped below the required level.
		h.setOps(new Op(ALICE, "Alice", 4), new Op(BOB, "Bob", 2), new Op(CAROL, "Carol", 4), new Op(DAVE, "Dave", 4));
	}

	// ------------------------------------------------------------------ uniformity

	@Test
	void everyFailureCauseYieldsTheSameStatusBodyAndHeaders() {
		Map<String, Result> results = new LinkedHashMap<>();
		results.put("unknown name", h.login(ip(), "Nobody", "some-password-12345", null));
		results.put("not an op", h.login(ip(), "Eve", EVE_PASSWORD, null));
		results.put("op below minPermissionLevel", h.login(ip(), "Bob", SecurityHarness.BOB_PASSWORD, null));
		results.put("op without password", h.login(ip(), "Carol", "some-password-12345", null));
		results.put("wrong password", h.login(ip(), "Alice", "wrong-password-12345", null));
		results.put("wrong totp", h.login(ip(), "Dave", DAVE_PASSWORD, "000000"));
		results.put("missing totp", h.login(ip(), "Dave", DAVE_PASSWORD, null));

		Map<String, String> baselineHeaders = null;
		for (Map.Entry<String, Result> e : results.entrySet()) {
			Result r = e.getValue();
			assertEquals(401, r.status(), e.getKey());
			assertEquals("{\"error\":\"login_failed\"}", r.bodyText(), e.getKey());
			assertNull(r.setCookie(), e.getKey() + " must not set a cookie");
			assertNull(r.header("Retry-After"), e.getKey());
			Map<String, String> headers = new TreeMap<>(r.response.headers());
			if (baselineHeaders == null) {
				baselineHeaders = headers;
			}
			assertEquals(baselineHeaders, headers, e.getKey() + " differs in response headers");
			assertEquals(results.get("unknown name").response.contentType(), r.response.contentType());
		}
	}

	@Test
	void auditLogRecordsTheSpecificReasonOnlyInternally() {
		h.login(ip(), "Nobody", "some-password-12345", null);
		h.login(ip(), "Eve", EVE_PASSWORD, null);
		h.login(ip(), "Bob", SecurityHarness.BOB_PASSWORD, null);
		h.login(ip(), "Carol", "some-password-12345", null);
		h.login(ip(), "Alice", "wrong-password-12345", null);
		h.login(ip(), "Dave", DAVE_PASSWORD, "000000");
		List<String> reasons = new ArrayList<>();
		for (Event e : h.events.ofType("login.failure")) {
			reasons.add(e.details().get("reason"));
		}
		assertEquals(List.of("unknown_or_not_op", "unknown_or_not_op", "permission_level", "no_password", "bad_password",
				"bad_totp"), reasons);
	}

	@Test
	void malformedCredentialFieldsAreIndistinguishableFromWrongPasswords() {
		String[] bodies = {
				json("name", "Alice"),
				json("password", ALICE_PASSWORD),
				"{}",
				"{\"name\":null,\"password\":null}",
				"{\"name\":1,\"password\":2}",
				"{\"name\":[\"Alice\"],\"password\":{\"x\":1}}",
				json("name", "A".repeat(17), "password", ALICE_PASSWORD),
				json("name", "Alice", "password", "p".repeat(257)),
				json("name", "Alice", "password", "p".repeat(100_000)),
				json("name", "Alice\n", "password", ALICE_PASSWORD),
				json("name", "Alice ", "password", ALICE_PASSWORD),
				json("name", "Ali\u0000ce", "password", ALICE_PASSWORD),
				json("name", "Аlice", "password", ALICE_PASSWORD),
				json("name", "Alice", "password", ALICE_PASSWORD + "\u0000"),
				json("name", "Alice", "password", ""),
		};
		for (String body : bodies) {
			Result r = h.send(remote("POST", "/api/auth/login").peer(java.net.InetAddress.ofLiteral(ip())).body(body));
			assertEquals(401, r.status(), abbreviate(body) + " -> " + r);
			assertEquals("{\"error\":\"login_failed\"}", r.bodyText(), abbreviate(body));
		}
	}

	@Test
	void successfulLoginIsCaseInsensitiveOnTheNameLikeMinecraftNames() {
		Result r = h.login(ip(), "aLiCe", ALICE_PASSWORD, null);
		assertEquals(200, r.status(), r.toString());
		assertNotNull(r.session());
	}

	@Test
	void everyFailureCostsAPasswordHashTiming() {
		// Warm up JIT and the hasher, then interleave: a path that skipped hashing would be orders of magnitude faster.
		String[] names = {"Nobody", "Eve", "Bob", "Carol", "Alice"};
		String[] passwords = {"some-password-12345", EVE_PASSWORD, SecurityHarness.BOB_PASSWORD, "some-password-12345",
				"wrong-password-12345"};
		for (int round = 0; round < 3; round++) {
			for (int i = 0; i < names.length; i++) {
				h.login(ip(), names[i], passwords[i], null);
			}
		}
		int rounds = 8;
		long[][] nanos = new long[names.length][rounds];
		for (int round = 0; round < rounds; round++) {
			for (int i = 0; i < names.length; i++) {
				String address = ip();
				long start = System.nanoTime();
				Result r = h.login(address, names[i], passwords[i], null);
				nanos[i][round] = System.nanoTime() - start;
				assertEquals(401, r.status());
			}
		}
		long wrongPassword = median(nanos[4]);
		assertTrue(wrongPassword > 500_000L, "hash cost too low to discriminate in this test: " + wrongPassword + " ns");
		for (int i = 0; i < 4; i++) {
			long m = median(nanos[i]);
			assertTrue(m * 3 >= wrongPassword,
					names[i] + " path is more than 3x faster than the wrong-password path (median " + m + " ns vs "
							+ wrongPassword + " ns): password hash is skipped, timing oracle");
		}
	}

	private static long median(long[] values) {
		long[] sorted = values.clone();
		Arrays.sort(sorted);
		return sorted[sorted.length / 2];
	}

	private static String abbreviate(String s) {
		return s.length() > 80 ? s.substring(0, 80) + "..(" + s.length() + ")" : s;
	}

	// ------------------------------------------------------------------ fixation

	@Test
	void loginNeverAdoptsAClientSuppliedSessionId() {
		String planted = SecureTokens.newToken();
		assertEquals(401, h.send(remote("GET", "/api/me").cookie(COOKIE_SECURE + "=" + planted)).status());

		Result r = h.send(remote("POST", "/api/auth/login").cookie(COOKIE_SECURE + "=" + planted)
				.body(json("name", "Alice", "password", ALICE_PASSWORD)));
		assertEquals(200, r.status(), r.toString());
		Sess s = r.session();
		assertNotNull(s);
		assertNotEquals(planted, s.rawId());
		assertFalse(r.setCookie().contains(planted));

		// The planted id is still worthless, the new one works.
		assertEquals(401, h.send(remote("GET", "/api/me").cookie(COOKIE_SECURE + "=" + planted)).status());
		assertEquals(200, h.get(s, "/api/me").status());
	}

	@Test
	void everySessionIssuingPathCreatesAFreshId() {
		String planted = SecureTokens.newToken();
		String plantedCookie = COOKIE_SECURE + "=" + planted;

		String setupToken = h.auth.issueSetupToken(CAROL, "test");
		Result setup = h.send(remote("POST", "/api/auth/setup").cookie(plantedCookie)
				.body(json("token", setupToken, "password", "carol-new-long-password")));
		assertEquals(200, setup.status(), setup.toString());
		assertNotEquals(planted, setup.session().rawId());

		String loginToken = h.auth.issueLoginToken(ALICE);
		Result token = h.send(remote("POST", "/api/auth/token-login").cookie(plantedCookie)
				.body(json("token", loginToken)));
		assertEquals(200, token.status(), token.toString());
		assertNotEquals(planted, token.session().rawId());

		Sess alice = h.aliceSession();
		Result changed = h.post(alice, "/api/me/password",
				json("currentPassword", ALICE_PASSWORD, "newPassword", "alice-brand-new-password"));
		assertEquals(200, changed.status(), changed.toString());
		assertNotEquals(alice.rawId(), changed.session().rawId(), "password change must rotate the session id");

		assertEquals(401, h.send(remote("GET", "/api/me").cookie(plantedCookie)).status());
	}

	@Test
	void twoLoginsGetDifferentIdsAndCsrfTokens() {
		Sess a = h.aliceSession();
		Sess b = h.aliceSession();
		assertNotEquals(a.rawId(), b.rawId());
		assertNotEquals(a.csrf(), b.csrf());
		assertTrue(SecureTokens.isWellFormedToken(a.rawId()));
		assertTrue(SecureTokens.isWellFormedToken(a.csrf()));
	}

	// ------------------------------------------------------------------ step-up

	@Test
	void stepUpWithWrongPasswordIsRefused() {
		Sess s = h.aliceSession();
		for (String body : new String[] {json("password", "wrong-password-12345"), "{}", json("password", ""),
				json("password", "p".repeat(257)), "{\"password\":1}"}) {
			Result r = h.post(s, "/api/auth/step-up", body);
			assertEquals(403, r.status(), r.toString());
			assertEquals("step_up_failed", r.error());
		}
		assertFalse(h.events.ofType("stepup.failure").isEmpty());
		assertTrue(h.events.ofType("stepup.success").isEmpty());
		// The session itself stays valid after a failed step-up.
		assertEquals(200, h.get(s, "/api/me").status());
	}

	@Test
	void stepUpWithCorrectPasswordSucceeds() {
		Sess s = h.aliceSession();
		Result r = h.post(s, "/api/auth/step-up", json("password", ALICE_PASSWORD));
		assertEquals(200, r.status(), r.toString());
		assertTrue(r.json().get("ok").getAsBoolean());
		assertEquals(120, r.json().get("validSeconds").getAsInt());
		assertEquals(1, h.events.ofType("stepup.success").size());
	}

	@Test
	void tokenLoginAccountWithoutPasswordCannotStepUp() {
		Sess s = h.tokenSession(CAROL);
		assertEquals(200, h.get(s, "/api/me").status());
		assertFalse(h.get(s, "/api/me").json().get("hasPassword").getAsBoolean());
		for (String password : new String[] {"", "any-password-123456", ALICE_PASSWORD}) {
			Result r = h.post(s, "/api/auth/step-up", json("password", password));
			assertEquals(403, r.status(), r.toString());
			assertEquals("step_up_failed", r.error());
		}
		assertTrue(h.events.ofType("stepup.success").isEmpty());
	}

	@Test
	void changingPasswordRequiresTheCurrentPasswordUnlessTheAccountHasNone() {
		Sess s = h.aliceSession();
		Result wrong = h.post(s, "/api/me/password",
				json("currentPassword", "wrong-password-12345", "newPassword", "alice-brand-new-password"));
		assertEquals(403, wrong.status(), wrong.toString());
		assertEquals("step_up_failed", wrong.error());
		// Old session and old password still work.
		assertEquals(200, h.get(s, "/api/me").status());
		assertEquals(200, h.login(ip(), "Alice", ALICE_PASSWORD, null).status());
		assertEquals(401, h.login(ip(), "Alice", "alice-brand-new-password", null).status());
	}
}
