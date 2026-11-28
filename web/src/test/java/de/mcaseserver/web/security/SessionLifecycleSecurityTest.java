package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static de.mcaseserver.web.security.SecurityHarness.COOKIE_SECURE;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.auth.OpSnapshot.Op;
import de.mcaseserver.web.security.SecurityHarness.Event;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Session lifetime, revocation and operator-status handling (docs/security.md sections 5.1 and 5.7). */
class SessionLifecycleSecurityTest {
	@TempDir
	Path dir;
	SecurityHarness h;

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
	}

	private int meStatus(Sess s) {
		return h.get(s, "/api/me").status();
	}

	// ------------------------------------------------------------------ timeouts

	@Test
	void idleTimeoutExpiresTheSessionAndActivityRenewsIt() {
		Sess s = h.aliceSession();
		h.clock.advance(Duration.ofMinutes(29));
		assertEquals(200, meStatus(s));
		h.clock.advance(Duration.ofMinutes(29));
		assertEquals(200, meStatus(s), "each request must renew the idle timer");
		h.clock.advance(Duration.ofMinutes(30));
		assertEquals(401, meStatus(s), "idle for exactly 30 minutes is expired");
		h.clock.advance(Duration.ofSeconds(-1));
		assertEquals(401, meStatus(s), "an expired session is gone for good");
	}

	@Test
	void idleTimeoutBoundaryJustBeforeExpiryStillWorks() {
		Sess s = h.aliceSession();
		h.clock.advance(Duration.ofMinutes(30).minusSeconds(1));
		assertEquals(200, meStatus(s));
	}

	@Test
	void absoluteLifetimeEndsTheSessionDespiteContinuousActivity() {
		Sess s = h.aliceSession();
		for (int minutes = 20; minutes < 480; minutes += 20) {
			h.clock.advance(Duration.ofMinutes(20));
			assertEquals(200, meStatus(s), "still within the lifetime after " + minutes + " minutes");
		}
		h.clock.advance(Duration.ofMinutes(19));
		assertEquals(200, meStatus(s), "479 minutes");
		h.clock.advance(Duration.ofMinutes(1));
		assertEquals(401, meStatus(s), "480 minutes reached: absolute lifetime over, although the session was active");
	}

	@Test
	void expiredSessionReceivesCookieClearingResponse() {
		Sess s = h.aliceSession();
		h.clock.advance(Duration.ofHours(1));
		Result r = h.get(s, "/api/me");
		assertEquals(401, r.status());
		assertEquals(SecurityHarness.COOKIE_SECURE + "=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0",
				r.setCookie());
	}

	// ------------------------------------------------------------------ logout, password change, limits

	@Test
	void logoutInvalidatesTheSession() {
		Sess s = h.aliceSession();
		Result r = h.post(s, "/api/auth/logout", "{}");
		assertEquals(204, r.status());
		assertTrue(r.setCookie().contains("Max-Age=0"));
		assertEquals(401, meStatus(s));
		assertEquals(1, h.events.ofType("logout").size());
		// A second logout with the dead session is just unauthenticated.
		assertEquals(401, h.post(s, "/api/auth/logout", "{}").status());
	}

	@Test
	void logoutOnlyEndsTheCallingSession() {
		Sess a = h.aliceSession();
		Sess b = h.aliceSession();
		h.post(a, "/api/auth/logout", "{}");
		assertEquals(401, meStatus(a));
		assertEquals(200, meStatus(b));
	}

	@Test
	void passwordChangeRevokesAllOtherSessionsAndTheOldPassword() {
		Sess one = h.aliceSession();
		Sess two = h.aliceSession();
		Sess other = h.loginOk("Bob", SecurityHarness.BOB_PASSWORD);
		String newPassword = "alice-brand-new-password";

		Result changed = h.post(one, "/api/me/password", json("currentPassword", ALICE_PASSWORD, "newPassword", newPassword));
		assertEquals(200, changed.status(), changed.toString());
		Sess fresh = changed.session();
		assertNotNull(fresh);

		assertEquals(401, meStatus(one), "the session that changed the password is replaced");
		assertEquals(401, meStatus(two), "other sessions of the account are revoked");
		assertEquals(200, meStatus(fresh));
		assertEquals(200, meStatus(other), "sessions of other accounts are unaffected");
		assertEquals(401, h.login("Alice", ALICE_PASSWORD).status());
		assertEquals(200, h.login("Alice", newPassword).status());
	}

	@Test
	void maxSessionsPerAccountEvictsTheOldest() {
		Sess s1 = h.aliceSession();
		h.clock.advance(Duration.ofSeconds(1));
		Sess s2 = h.aliceSession();
		h.clock.advance(Duration.ofSeconds(1));
		Sess s3 = h.aliceSession();
		h.clock.advance(Duration.ofSeconds(1));
		assertEquals(200, meStatus(s1));
		h.clock.advance(Duration.ofSeconds(1));
		Sess s4 = h.aliceSession();

		assertEquals(401, meStatus(s1), "oldest session must be evicted when the limit of 3 is exceeded");
		assertEquals(200, meStatus(s2));
		assertEquals(200, meStatus(s3));
		assertEquals(200, meStatus(s4));
		h.clock.advance(Duration.ofSeconds(1));
		Sess s5 = h.aliceSession();
		assertEquals(401, meStatus(s2));
		assertEquals(200, meStatus(s5));
	}

	@Test
	void sessionLimitIsPerAccount() {
		Sess bob = h.loginOk("Bob", SecurityHarness.BOB_PASSWORD);
		for (int i = 0; i < 6; i++) {
			h.clock.advance(Duration.ofSeconds(1));
			h.aliceSession();
		}
		assertEquals(200, meStatus(bob));
	}

	// ------------------------------------------------------------------ operator status

	@Test
	void deopRevokesTheSessionImmediatelyAndRecordsAnEvent() {
		Sess s = h.aliceSession();
		Sess bob = h.loginOk("Bob", SecurityHarness.BOB_PASSWORD);
		h.events.clear();

		OpSnapshot without = OpSnapshot.of(List.of(new Op(BOB, "Bob", 4)));
		h.bridge.ops = without;
		h.auth.onOpsChanged(without);

		List<Event> revoked = h.events.ofType("session.revoked");
		assertEquals(1, revoked.size(), revoked.toString());
		assertEquals(ALICE, revoked.get(0).account());
		assertEquals("op_lost", revoked.get(0).details().get("reason"));
		assertEquals(401, meStatus(s));
		assertEquals(200, meStatus(bob), "other operators keep their sessions");
	}

	@Test
	void reOppingDoesNotResurrectARevokedSession() {
		Sess s = h.aliceSession();
		OpSnapshot without = OpSnapshot.of(List.of(new Op(BOB, "Bob", 4)));
		h.bridge.ops = without;
		h.auth.onOpsChanged(without);
		h.setOps(new Op(ALICE, "Alice", 4), new Op(BOB, "Bob", 4));
		assertEquals(401, meStatus(s));
		assertEquals(200, h.login("Alice", ALICE_PASSWORD).status(), "a new login works again");
	}

	@Test
	void deopIsEnforcedPerRequestEvenWithoutAChangeNotification() {
		Sess s = h.aliceSession();
		h.events.clear();
		h.setOps(new Op(BOB, "Bob", 4));
		Result r = h.get(s, "/api/me");
		assertEquals(401, r.status());
		Event e = h.events.ofType("session.revoked").get(0);
		assertEquals("op_lost", e.details().get("reason"));
		// And the session is dead for good, not just hidden.
		h.setOps(new Op(ALICE, "Alice", 4), new Op(BOB, "Bob", 4));
		assertEquals(401, meStatus(s));
	}

	@Test
	void loweringTheLevelBelowTheMinimumRevokesTheSession() {
		Sess viaNotification = h.aliceSession();
		Sess viaRequest = h.loginOk("Bob", SecurityHarness.BOB_PASSWORD);

		// Bob: lowered without notification (per-request check).
		h.setOps(new Op(ALICE, "Alice", 4), new Op(BOB, "Bob", 3));
		assertEquals(401, meStatus(viaRequest));

		// Alice: lowered with the change notification.
		OpSnapshot lowered = OpSnapshot.of(List.of(new Op(ALICE, "Alice", 2), new Op(BOB, "Bob", 3)));
		h.bridge.ops = lowered;
		h.auth.onOpsChanged(lowered);
		assertEquals(401, meStatus(viaNotification));
		assertEquals(0, h.sessions.count());
	}

	@Test
	void sessionsOfAnAccountWithExactlyTheMinimumLevelStayValid() {
		Sess s = h.aliceSession();
		h.setOps(new Op(ALICE, "Alice", 4));
		assertEquals(200, meStatus(s));
	}

	@Test
	void raisedMinimumLevelInvalidatesLowerOperators() throws IOException {
		SecurityHarness strict = new SecurityHarness(dir.resolve("min"), new SecurityHarness.Config().minPermissionLevel(3));
		strict.seedStandardAccounts();
		strict.setOps(new Op(ALICE, "Alice", 3), new Op(BOB, "Bob", 2));
		assertEquals(200, strict.login("Alice", ALICE_PASSWORD).status());
		assertEquals(401, strict.login("Bob", SecurityHarness.BOB_PASSWORD).status());
	}

	@Test
	void accountRemovedFromTheStoreInvalidatesTheSessionOnTheNextRequest() throws IOException {
		Sess s = h.aliceSession();
		h.events.clear();
		h.accounts.update(ALICE, a -> null);
		assertEquals(401, meStatus(s));
		assertEquals("account_removed", h.events.ofType("session.revoked").get(0).details().get("reason"));
	}

	@Test
	void removingAnAccountThroughTheServiceRevokesItsSessionsAndLogin() throws IOException {
		Sess s = h.aliceSession();
		assertTrue(h.auth.removeAccount(ALICE, "console"));
		assertEquals(401, meStatus(s));
		assertEquals(401, h.login("Alice", ALICE_PASSWORD).status());
	}

	@Test
	void credentialChangeByAdministratorInvalidatesSessionsThroughTheVersionCheck() throws IOException {
		Sess s = h.aliceSession();
		h.events.clear();
		long now = h.nowEpoch();
		// Bumps credentialVersion without going through the session manager (as a console reset would).
		h.accounts.update(ALICE, a -> a.withoutTotp(now));
		assertEquals(401, meStatus(s));
		assertEquals("credentials_changed", h.events.ofType("session.revoked").get(0).details().get("reason"));
	}

	@Test
	void adminRevocationEndsSessions() {
		Sess a = h.aliceSession();
		Sess b = h.loginOk("Bob", SecurityHarness.BOB_PASSWORD);
		assertEquals(1, h.auth.revokeSessions(ALICE, "console"));
		assertEquals(401, meStatus(a));
		assertEquals(200, meStatus(b));
		assertEquals(1, h.auth.revokeAllSessions("console"));
		assertEquals(401, meStatus(b));
	}

	@Test
	void sessionsAreBoundToAccountNotToTheNameInTheCookie() {
		// An id issued to Alice never authenticates as another account, whatever the name header claims.
		Sess alice = h.aliceSession();
		Result r = h.send(remote("GET", "/api/me").cookie(COOKIE_SECURE + "=" + alice.rawId())
				.header("x-forwarded-user", "Bob"));
		assertEquals(200, r.status());
		assertEquals("Alice", r.json().get("name").getAsString());
		assertEquals(ALICE.toString(), r.json().get("uuid").getAsString());
	}
}
