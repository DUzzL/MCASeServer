package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.auth.SecureTokens;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Login throttling: per IP, per (name, IP), per name, and its uniformity for existing and unknown names. */
class RateLimitSecurityTest {
	private static final String WRONG = "wrong-password-12345";

	@TempDir
	Path dir;

	private SecurityHarness harness(int perIpPerMinute) throws Exception {
		SecurityHarness h = new SecurityHarness(dir, new SecurityHarness.Config().perIpPerMinute(perIpPerMinute));
		h.seedStandardAccounts();
		return h;
	}

	private static int retryAfter(Result r) {
		String value = r.header("Retry-After");
		assertNotNull(value, "429 must carry Retry-After: " + r);
		return Integer.parseInt(value);
	}

	// ------------------------------------------------------------------ per IP

	@Test
	void perIpBucketBlocksWith429AndRetryAfterAndRecoversAfterAMinute() throws Exception {
		SecurityHarness h = harness(5);
		for (int i = 0; i < 5; i++) {
			assertEquals(401, h.login("203.0.113.7", "User" + i, WRONG, null).status(), "attempt " + (i + 1));
		}
		Result blocked = h.login("203.0.113.7", "User9", WRONG, null);
		assertEquals(429, blocked.status(), blocked.toString());
		assertEquals("rate_limited", blocked.error());
		int first = retryAfter(blocked);
		assertTrue(first >= 1 && first <= 900, "Retry-After " + first);
		assertTrue(blocked.setCookie() == null);

		// While blocked even the right credentials are refused (no oracle, no bypass).
		Result correct = h.login("203.0.113.7", "Alice", ALICE_PASSWORD, null);
		assertEquals(429, correct.status());
		// Other clients are unaffected.
		assertEquals(200, h.login("203.0.113.8", "Alice", ALICE_PASSWORD, null).status());

		// Waiting just the Retry-After is not enough as the bucket has not refilled: the delay escalates.
		h.clock.advance(Duration.ofSeconds(first));
		Result again = h.login("203.0.113.7", "Alice", ALICE_PASSWORD, null);
		assertEquals(429, again.status(), again.toString());
		assertTrue(retryAfter(again) >= first * 2, "block must escalate: " + first + " -> " + retryAfter(again));

		h.clock.advance(Duration.ofMinutes(2));
		assertEquals(200, h.login("203.0.113.7", "Alice", ALICE_PASSWORD, null).status());
	}

	@Test
	void setupAndTokenLoginShareThePerIpBucket() throws Exception {
		SecurityHarness h = harness(5);
		for (int i = 0; i < 5; i++) {
			SecurityHarness.Rq rq = remote("POST", i % 2 == 0 ? "/api/auth/setup" : "/api/auth/token-login")
					.body(json("token", SecureTokens.newToken(), "password", "some-long-password-1"));
			Result r = h.send(rq);
			assertEquals(400, r.status(), r.toString());
			assertEquals("token_invalid", r.error());
		}
		for (String path : new String[] {"/api/auth/setup", "/api/auth/token-login", "/api/auth/login"}) {
			Result r = h.send(remote("POST", path).body(json("token", SecureTokens.newToken(), "password", "x")));
			assertEquals(429, r.status(), path + ": " + r);
			assertTrue(retryAfter(r) >= 1);
		}
	}

	@Test
	void tokenGuessingFloodIsCutOffEvenWhenAllGuessesAreWellFormed() throws Exception {
		SecurityHarness h = harness(10);
		int accepted = 0;
		for (int i = 0; i < 40; i++) {
			Result r = h.send(remote("POST", "/api/auth/token-login").body(json("token", SecureTokens.newToken())));
			if (r.status() == 400) {
				accepted++;
			} else {
				assertEquals(429, r.status());
			}
		}
		assertEquals(10, accepted, "only the bucket size of guesses may be evaluated per minute");
	}

	// ------------------------------------------------------------------ per (name, IP)

	@Test
	void progressiveDelayAfterFiveFailuresDoublesUpToTheCap() throws Exception {
		SecurityHarness h = harness(100_000);
		for (int i = 0; i < 5; i++) {
			assertEquals(401, h.login("203.0.113.7", "Alice", WRONG, null).status(), "free attempt " + (i + 1));
		}
		List<Integer> delays = new ArrayList<>();
		for (int round = 0; round < 14; round++) {
			Result blocked = h.login("203.0.113.7", "Alice", ALICE_PASSWORD, null);
			assertEquals(429, blocked.status(), "round " + round + ": " + blocked);
			assertEquals("rate_limited", blocked.error());
			int delay = retryAfter(blocked);
			delays.add(delay);
			assertTrue(delay <= 900, "delay is capped at 15 minutes: " + delay);
			// While waiting, the correct password does not get through either.
			h.clock.advance(Duration.ofSeconds(delay - 1));
			assertEquals(429, h.login("203.0.113.7", "Alice", ALICE_PASSWORD, null).status());
			h.clock.advance(Duration.ofSeconds(1));
			// The next wrong guess is evaluated again and extends the delay.
			assertEquals(401, h.login("203.0.113.7", "Alice", WRONG, null).status(), "round " + round);
		}
		assertEquals(delays.get(0) * 2, delays.get(1), delays.toString());
		assertEquals(delays.get(1) * 2, delays.get(2), delays.toString());
		for (int i = 1; i < delays.size(); i++) {
			assertTrue(delays.get(i) >= delays.get(i - 1), "delays never shrink: " + delays);
		}
		assertEquals(900, delays.get(delays.size() - 1), "delay must reach the 15 minute cap: " + delays);
	}

	@Test
	void unknownNamesAreThrottledExactlyLikeExistingOnes() throws Exception {
		SecurityHarness h = harness(100_000);
		List<String> known = throttleScript(h, "Alice", "203.0.113.10");
		List<String> unknown = throttleScript(h, "Nobody", "203.0.113.11");
		assertEquals(known, unknown);
		assertTrue(known.stream().anyMatch(s -> s.startsWith("429")), known.toString());
		// Names that cannot exist at all are throttled per IP only and never produce a different answer.
		List<String> invalidName = throttleScript(h, "not a valid name!", "203.0.113.12");
		assertTrue(invalidName.stream().allMatch(s -> s.equals("401 -")), invalidName.toString());
	}

	private static List<String> throttleScript(SecurityHarness h, String name, String ip) {
		List<String> outcomes = new ArrayList<>();
		for (int i = 0; i < 11; i++) {
			Result r = h.login(ip, name, WRONG, null);
			String retry = r.header("Retry-After");
			outcomes.add(r.status() + " " + (retry == null ? "-" : retry));
			if (r.status() == 429) {
				h.clock.advance(Duration.ofSeconds(Integer.parseInt(retry)));
			}
		}
		return outcomes;
	}

	@Test
	void nameThrottlingIgnoresCase() throws Exception {
		SecurityHarness h = harness(100_000);
		for (String name : new String[] {"Alice", "Alice", "Alice", "alice", "alice"}) {
			assertEquals(401, h.login("203.0.113.7", name, WRONG, null).status());
		}
		Result r = h.login("203.0.113.7", "ALICE", ALICE_PASSWORD, null);
		assertEquals(429, r.status(), "case variants must share one failure counter: " + r);
	}

	@Test
	void successResetsThePerNameAndIpCounter() throws Exception {
		SecurityHarness h = harness(100_000);
		for (int i = 0; i < 4; i++) {
			assertEquals(401, h.login("203.0.113.7", "Alice", WRONG, null).status());
		}
		assertEquals(200, h.login("203.0.113.7", "Alice", ALICE_PASSWORD, null).status());
		for (int i = 0; i < 5; i++) {
			assertEquals(401, h.login("203.0.113.7", "Alice", WRONG, null).status(), "free attempt " + (i + 1) + " after reset");
		}
		assertEquals(429, h.login("203.0.113.7", "Alice", WRONG, null).status());
	}

	@Test
	void anAttackerCannotLockTheOwnerOutFromAnotherAddress() throws Exception {
		SecurityHarness h = harness(100_000);
		for (int i = 0; i < 8; i++) {
			h.login("203.0.113.66", "Alice", WRONG, null);
		}
		assertEquals(429, h.login("203.0.113.66", "Alice", ALICE_PASSWORD, null).status());
		Result owner = h.login("198.51.100.20", "Alice", ALICE_PASSWORD, null);
		assertEquals(200, owner.status(), "failures from one address must not lock out other addresses: " + owner);
	}

	// ------------------------------------------------------------------ per name

	@Test
	void distributedGuessingIsSlowedPerNameButNeverLocksTheOwnerOutPermanently() throws Exception {
		SecurityHarness h = harness(100_000);
		for (int i = 0; i < 50; i++) {
			assertEquals(401, h.login("198.18.1." + (i + 1), "Alice", WRONG, null).status());
		}
		Result slowed = h.login("198.18.2.1", "Alice", ALICE_PASSWORD, null);
		assertEquals(429, slowed.status(), "50 failures per hour across addresses must trigger the name-wide delay");
		assertTrue(retryAfter(slowed) <= 60, "name-wide delay is short: " + retryAfter(slowed));
		// Other names are not affected.
		assertEquals(200, h.login("198.18.2.2", "Bob", SecurityHarness.BOB_PASSWORD, null).status());
		h.clock.advance(Duration.ofSeconds(61));
		assertEquals(200, h.login("198.18.2.1", "Alice", ALICE_PASSWORD, null).status());
	}

	// ------------------------------------------------------------------ step-up and TOTP confirmation

	@Test
	void stepUpPasswordGuessingIsThrottled() throws Exception {
		SecurityHarness h = harness(100_000);
		Sess s = h.aliceSession();
		for (int i = 0; i < 5; i++) {
			Result r = h.post(s, "/api/auth/step-up", json("password", WRONG));
			assertEquals(403, r.status(), "attempt " + (i + 1));
			assertEquals("step_up_failed", r.error());
		}
		Result blocked = h.post(s, "/api/auth/step-up", json("password", ALICE_PASSWORD));
		assertEquals(429, blocked.status(), blocked.toString());
		assertTrue(retryAfter(blocked) >= 1);
		// The same budget protects the password change endpoint (it re-verifies the current password).
		Result change = h.post(s, "/api/me/password", json("currentPassword", ALICE_PASSWORD, "newPassword",
				"alice-brand-new-password"));
		assertEquals(429, change.status(), change.toString());
	}

	@Test
	void totpEnrollmentCodeGuessingIsThrottledPerIp() throws Exception {
		SecurityHarness h = harness(5);
		// Different peer for the session so the guessing client's own bucket is untouched.
		String token = h.auth.issueLoginToken(ALICE);
		Result login = h.send(remote("POST", "/api/auth/token-login").peer(InetAddress.ofLiteral("198.18.9.9"))
				.body(json("token", token)));
		Sess s = login.session();
		assertEquals(200, h.send(h.authed(s, "POST", "/api/me/totp/begin")).status());
		List<Integer> statuses = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			statuses.add(h.post(s, "/api/me/totp/confirm", json("code", "000000")).status());
		}
		assertEquals(List.of(400, 400, 400, 400, 400, 429, 429, 429), statuses);
	}
}
