package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.BOB_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Step-up (password confirmation of a logged-in operator) has its own rate-limit key per account and is not subject
 * to the per-name block over all addresses: strangers guessing an operator name cannot block that operator's
 * confirmations, and failed confirmations do not lock the name for logins.
 */
class StepUpRateLimitTest {
	private static final String STEP_UP = "/api/auth/step-up";
	private static final String HOME = "203.0.113.7";

	@TempDir
	Path dir;
	SecurityHarness h;
	Sess alice;

	@BeforeEach
	void setUp() throws IOException {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
		alice = h.loginOk("Alice", ALICE_PASSWORD);
	}

	private Result stepUp(Sess session, String ip, String password) {
		return h.send(h.authed(session, "POST", STEP_UP).peer(InetAddress.ofLiteral(ip))
				.body(json("password", password)));
	}

	private static String ip(int index) {
		return "198.51." + (index / 250) + "." + (index % 250 + 1);
	}

	private void failedLoginsFromManyAddresses(String name, int count) {
		for (int i = 0; i < count; i++) {
			Result r = h.login(ip(i), name, "wrong-password-" + i + "-xyz", null);
			assertEquals(401, r.status(), "attempt " + i);
		}
	}

	// ------------------------------------------------------------------ the name block does not reach step-up

	@Test
	void aGlobalBlockOfTheOperatorNameDoesNotBlockHisStepUp() {
		failedLoginsFromManyAddresses("Alice", 50);

		Result login = h.login("192.0.2.99", "Alice", ALICE_PASSWORD, null);
		assertEquals(429, login.status(), "50 failures per hour block the name for everybody");
		assertEquals("rate_limited", login.error());
		assertNotNull(login.header("Retry-After"));

		Result confirm = stepUp(alice, HOME, ALICE_PASSWORD);
		assertEquals(200, confirm.status(), "the confirmation of the logged-in operator is not blocked: " + confirm);
		assertTrue(confirm.json().get("ok").getAsBoolean());
		assertEquals(1, h.events.ofType("stepup.success").size());
	}

	@Test
	void theGlobalBlockEndsAfterAMinuteForLoginsAsBefore() {
		failedLoginsFromManyAddresses("Alice", 50);
		assertEquals(429, h.login("192.0.2.99", "Alice", ALICE_PASSWORD, null).status());
		h.clock.advance(Duration.ofSeconds(61));
		assertEquals(200, h.login("192.0.2.99", "Alice", ALICE_PASSWORD, null).status());
	}

	@Test
	void aBlockOfThePairNameAndAddressDoesNotBlockStepUpFromThatAddress() {
		for (int i = 0; i < 6; i++) {
			h.login(HOME, "Alice", "wrong-password-" + i + "-xyz", null);
		}
		Result blocked = h.login(HOME, "Alice", ALICE_PASSWORD, null);
		assertEquals(429, blocked.status(), "five failures block this name from this address");

		assertEquals(200, stepUp(alice, HOME, ALICE_PASSWORD).status());
	}

	// ------------------------------------------------------------------ failed step-ups do not lock the name

	@Test
	void manyFailedStepUpsDoNotBlockLoginsOfTheName() {
		for (int i = 0; i < 5; i++) {
			assertEquals(403, stepUp(alice, HOME, "wrong-password-" + i + "-xyz").status());
		}
		assertEquals(429, stepUp(alice, HOME, ALICE_PASSWORD).status(), "this address is blocked for step-up");

		Result login = h.login(HOME, "Alice", ALICE_PASSWORD, null);
		assertEquals(200, login.status(), "but the same address can still log in: " + login);
		assertNotNull(login.session());
	}

	@Test
	void failedStepUpsFromManyAddressesNeverCreateAGlobalNameBlock() {
		for (int i = 0; i < 60; i++) {
			Result r = stepUp(alice, ip(i), "wrong-password-" + i + "-xyz");
			assertEquals(403, r.status(), "attempt " + i);
			assertEquals("step_up_failed", r.error());
		}
		Result login = h.login("192.0.2.99", "Alice", ALICE_PASSWORD, null);
		assertEquals(200, login.status(), "no per-name block came out of the failed confirmations: " + login);
		assertEquals(60, h.events.ofType("stepup.failure").size());
		assertTrue(h.events.ofType("login.rate_limited").isEmpty());
	}

	@Test
	void failedStepUpsFromManyAddressesDoNotBlockTheNextStepUpFromANewAddress() {
		for (int i = 0; i < 60; i++) {
			assertEquals(403, stepUp(alice, ip(i), "wrong-password-" + i + "-xyz").status());
		}
		assertEquals(200, stepUp(alice, "192.0.2.50", ALICE_PASSWORD).status(),
				"the block is per account and address, not per account");
	}

	// ------------------------------------------------------------------ the block itself

	@Test
	void fiveFailuresBlockFurtherStepUpsFromThatAddressWithRetryAfter() {
		for (int i = 0; i < 4; i++) {
			assertEquals(403, stepUp(alice, HOME, "wrong-password-" + i + "-xyz").status());
		}
		assertEquals(403, stepUp(alice, HOME, "wrong-password-4-xyz").status(), "the fifth failure is still answered");

		Result blocked = stepUp(alice, HOME, ALICE_PASSWORD);
		assertEquals(429, blocked.status());
		assertEquals("rate_limited", blocked.error());
		assertNotNull(blocked.header("Retry-After"));
		assertTrue(Integer.parseInt(blocked.header("Retry-After")) >= 1);
		assertEquals(5, h.events.ofType("stepup.failure").size(), "a blocked attempt is not a password failure");
		assertTrue(h.events.ofType("stepup.success").isEmpty());
	}

	@Test
	void theBlockEndsAfterItsDelayAndItGrows() {
		for (int i = 0; i < 5; i++) {
			stepUp(alice, HOME, "wrong-password-" + i + "-xyz");
		}
		assertEquals(429, stepUp(alice, HOME, ALICE_PASSWORD).status());
		h.clock.advance(Duration.ofSeconds(2));
		assertEquals(403, stepUp(alice, HOME, "wrong-password-5-xyz").status(), "the block was over; this fails again");
		Result second = stepUp(alice, HOME, ALICE_PASSWORD);
		assertEquals(429, second.status(), "the next block is longer");
		assertTrue(Integer.parseInt(second.header("Retry-After")) >= 2, second.header("Retry-After"));
		h.clock.advance(Duration.ofSeconds(3));
		assertEquals(200, stepUp(alice, HOME, ALICE_PASSWORD).status());
	}

	@Test
	void aSuccessfulStepUpResetsTheFailureCounter() {
		for (int round = 0; round < 3; round++) {
			for (int i = 0; i < 4; i++) {
				assertEquals(403, stepUp(alice, HOME, "wrong-password-" + i + "-xyz").status(), "round " + round);
			}
			assertEquals(200, stepUp(alice, HOME, ALICE_PASSWORD).status(), "round " + round);
		}
	}

	@Test
	void theBlockIsPerAccountAndNotShared() {
		Sess bob = h.loginOk("Bob", BOB_PASSWORD);
		for (int i = 0; i < 5; i++) {
			stepUp(alice, HOME, "wrong-password-" + i + "-xyz");
		}
		assertEquals(429, stepUp(alice, HOME, ALICE_PASSWORD).status());
		assertEquals(200, stepUp(bob, HOME, BOB_PASSWORD).status(), "Bob uses another key, from the same address");
	}

	@Test
	void aLoginNameCannotCollideWithTheStepUpKey() {
		// Names are limited to [A-Za-z0-9_]; the key "step-up:<uuid>" can never be a submitted name.
		for (int i = 0; i < 6; i++) {
			assertEquals(401, h.login(HOME, "step-up:" + ALICE, "wrong-password-" + i + "-xyz", null).status());
		}
		assertEquals(200, stepUp(alice, HOME, ALICE_PASSWORD).status());
	}

	// ------------------------------------------------------------------ interplay with the address budget

	@Test
	void stepUpStillCountsAgainstTheAddressBudget() throws IOException {
		SecurityHarness limited = new SecurityHarness(dir.resolve("limited"), new SecurityHarness.Config().perIpPerMinute(10));
		limited.seedStandardAccounts();
		Sess session = limited.tokenSession(ALICE);
		int ok = 0;
		Result last = null;
		for (int i = 0; i < 30; i++) {
			last = limited.send(limited.authed(session, "POST", STEP_UP).peer(InetAddress.ofLiteral(HOME))
					.body(json("password", ALICE_PASSWORD)));
			if (last.status() != 200) {
				break;
			}
			ok++;
		}
		assertTrue(ok >= 1 && ok < 30, "the budget of ten attempts per minute and address still applies: " + ok);
		assertEquals(429, last.status());
		assertEquals("rate_limited", last.error());
		assertEquals(ok, limited.events.ofType("stepup.success").size());
		assertFalse(limited.events.ofType("stepup.success").isEmpty());
	}
}
