package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static de.mcaseserver.web.security.SecurityHarness.BOB_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.CAROL;
import static de.mcaseserver.web.security.SecurityHarness.LONG;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.auth.OpSnapshot.Op;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Rq;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** One-time setup and in-game login tokens (docs/security.md sections 5.2 and 5.6). */
class TokenSecurityTest {
	private static final String GOOD_PASSWORD = "a-brand-new-long-password";

	@TempDir
	Path dir;
	SecurityHarness h;

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
	}

	private Result setupWith(String token, String password) {
		return h.send(remote("POST", "/api/auth/setup").body(json("token", token, "password", password)));
	}

	private Result tokenLoginWith(String token) {
		return h.send(remote("POST", "/api/auth/token-login").body(json("token", token)));
	}

	private static void assertTokenInvalid(Result r) {
		assertEquals(400, r.status(), r.toString());
		assertEquals("token_invalid", r.error());
		assertNull(r.setCookie());
	}

	// ------------------------------------------------------------------ setup token

	@Test
	void setupTokenWorksExactlyOnce() {
		String token = h.auth.issueSetupToken(CAROL, "console");
		Result first = setupWith(token, GOOD_PASSWORD);
		assertEquals(200, first.status(), first.toString());
		assertNotNull(first.session());
		assertTokenInvalid(setupWith(token, "another-long-password-1"));
		// The first password is the effective one.
		assertEquals(200, h.login("Carol", GOOD_PASSWORD).status());
		assertEquals(401, h.login("Carol", "another-long-password-1").status());
	}

	@Test
	void setupTokenIsBoundToItsPlayerAndOnlyChangesThatAccount() {
		String token = h.auth.issueSetupToken(CAROL, "console");
		assertEquals(200, setupWith(token, GOOD_PASSWORD).status());
		assertEquals(200, h.login("Bob", BOB_PASSWORD).status());
		assertEquals(200, h.login("Alice", ALICE_PASSWORD).status());
	}

	@Test
	void setupTokenExpiresAfterFifteenMinutes() {
		String expired = h.auth.issueSetupToken(ALICE, "console");
		String almost = h.auth.issueSetupToken(BOB, "console");
		h.clock.advance(Duration.ofMinutes(14).plusSeconds(59));
		Result ok = setupWith(almost, GOOD_PASSWORD);
		assertEquals(200, ok.status(), ok.toString());
		h.clock.advance(Duration.ofSeconds(1));
		assertTokenInvalid(setupWith(expired, GOOD_PASSWORD));
		// The old password of the player with the expired token is untouched.
		assertEquals(200, h.login("Alice", ALICE_PASSWORD).status());
	}

	@Test
	void policyFailuresDoNotConsumeTheSetupToken() {
		String token = h.auth.issueSetupToken(LONG, "console");
		String[][] bad = {
				{"short", "password_too_short"},
				{"", "password_too_short"},
				{"a".repeat(11), "password_too_short"},
				{"x".repeat(129), "password_too_long"},
				{"long_player_name", "password_equals_name"},
				{"LONG_PLAYER_NAME", "password_equals_name"},
		};
		for (String[] c : bad) {
			Result r = setupWith(token, c[0]);
			assertEquals(400, r.status(), c[1] + ": " + r);
			assertEquals(c[1], r.error());
			assertNull(r.setCookie());
		}
		Result missing = h.send(remote("POST", "/api/auth/setup").body(json("token", token)));
		assertEquals(400, missing.status());
		assertEquals("password_missing", missing.error());

		Result ok = setupWith(token, GOOD_PASSWORD);
		assertEquals(200, ok.status(), "the token must still be valid after policy failures: " + ok);
		assertTokenInvalid(setupWith(token, GOOD_PASSWORD));
	}

	@Test
	void issuingANewSetupTokenInvalidatesThePreviousOne() {
		String old = h.auth.issueSetupToken(CAROL, "console");
		String fresh = h.auth.issueSetupToken(CAROL, "console");
		assertTokenInvalid(setupWith(old, GOOD_PASSWORD));
		assertEquals(200, setupWith(fresh, GOOD_PASSWORD).status());
	}

	@Test
	void issuingATokenForAnotherPlayerDoesNotInvalidateIt() {
		String carol = h.auth.issueSetupToken(CAROL, "console");
		h.auth.issueSetupToken(BOB, "console");
		assertEquals(200, setupWith(carol, GOOD_PASSWORD).status());
	}

	@Test
	void setupRevokesAllExistingSessionsOfTheAccount() {
		Sess old1 = h.aliceSession();
		Sess old2 = h.aliceSession();
		Sess bob = h.loginOk("Bob", BOB_PASSWORD);
		Result r = setupWith(h.auth.issueSetupToken(ALICE, "console"), GOOD_PASSWORD);
		assertEquals(200, r.status(), r.toString());
		assertEquals(401, h.get(old1, "/api/me").status());
		assertEquals(401, h.get(old2, "/api/me").status());
		assertEquals(200, h.get(bob, "/api/me").status());
		assertEquals(200, h.get(r.session(), "/api/me").status());
		assertEquals(401, h.login("Alice", ALICE_PASSWORD).status(), "the previous password is gone");
	}

	@Test
	void setupTokenOfAPlayerWhoIsNoLongerAnOperatorIsRefusedWithoutConsumingIt() {
		String token = h.auth.issueSetupToken(CAROL, "console");
		h.setOps(new Op(ALICE, "Alice", 4));
		assertTokenInvalid(setupWith(token, GOOD_PASSWORD));
		h.setOps(new Op(CAROL, "Carol", 3));
		assertTokenInvalid(setupWith(token, GOOD_PASSWORD));
		assertEquals(0, h.sessions.count());
		assertNull(h.accounts.get(CAROL).passwordHash());
	}

	// ------------------------------------------------------------------ login token

	@Test
	void loginTokenWorksOnceAndCreatesAnInGameTokenSession() {
		String token = h.auth.issueLoginToken(ALICE);
		Result r = tokenLoginWith(token);
		assertEquals(200, r.status(), r.toString());
		Sess s = r.session();
		assertEquals("ingame_token", h.get(s, "/api/me").json().get("loginMethod").getAsString());
		assertTokenInvalid(tokenLoginWith(token));
		assertEquals(1, h.events.ofType("login.success").stream()
				.filter(e -> "ingame_token".equals(e.details().get("method"))).count());
	}

	@Test
	void loginTokenExpiresAfterTwoMinutes() {
		String expired = h.auth.issueLoginToken(ALICE);
		String almost = h.auth.issueLoginToken(BOB);
		h.clock.advance(Duration.ofMinutes(1).plusSeconds(59));
		assertEquals(200, tokenLoginWith(almost).status());
		h.clock.advance(Duration.ofSeconds(1));
		assertTokenInvalid(tokenLoginWith(expired));
	}

	@Test
	void loginTokenOfAPlayerWhoLostOperatorStatusIsRefused() {
		String token = h.auth.issueLoginToken(ALICE);
		h.setOps(new Op(BOB, "Bob", 4));
		assertTokenInvalid(tokenLoginWith(token));
		assertEquals(0, h.sessions.count());
	}

	@Test
	void tokenLoginCanBeDisabled() throws IOException {
		SecurityHarness off = new SecurityHarness(dir.resolve("off"),
				new SecurityHarness.Config().allowIngameTokenLogin(false));
		off.seedStandardAccounts();
		String token = off.auth.issueLoginToken(ALICE);
		Result r = off.send(remote("POST", "/api/auth/token-login").body(json("token", token)));
		assertTokenInvalid(r);
		assertEquals(0, off.sessions.count());
	}

	@Test
	void anAccountCreatedByTokenLoginHasNoPasswordAndCannotStepUp() {
		h.setOps(new Op(ALICE, "Alice", 4), new Op(new java.util.UUID(7, 7), "Newbie", 4));
		Sess s = h.tokenSession(new java.util.UUID(7, 7));
		Result me = h.get(s, "/api/me");
		assertFalse(me.json().get("hasPassword").getAsBoolean());
		assertEquals(403, h.post(s, "/api/auth/step-up", json("password", "anything-long-12345")).status());
	}

	// ------------------------------------------------------------------ token kinds and malformed input

	@Test
	void aLoginTokenIsNotAcceptedForSetupAndViceVersa() {
		String login = h.auth.issueLoginToken(CAROL);
		Result asSetup = setupWith(login, GOOD_PASSWORD);
		assertTokenInvalid(asSetup);
		assertEquals(0, h.sessions.count());

		String setup = h.auth.issueSetupToken(CAROL, "console");
		assertTokenInvalid(tokenLoginWith(setup));
		assertEquals(0, h.sessions.count());
		assertNull(h.accounts.get(CAROL).passwordHash(), "no password may have been set by the refused attempts");
	}

	@Test
	void malformedTokensAreRejectedWithoutExceptions() {
		String valid = h.auth.issueSetupToken(CAROL, "console");
		List<String> tokens = new ArrayList<>(List.of("", " ", "null", "0", "a", "A".repeat(42), "A".repeat(44),
				"A".repeat(43), valid + " ", valid + "\n", " " + valid, valid.substring(1), valid + "A",
				valid.substring(0, 42) + "+", valid.substring(0, 42) + "/", valid.substring(0, 42) + "=",
				valid.substring(0, 42) + "ä", valid.substring(0, 42) + "\u0000", "../../etc/passwd", "' OR '1'='1",
				"%00".repeat(15), "a".repeat(10_000), "😀".repeat(20)));
		// Case variation of a real token is a different token.
		char c = valid.charAt(0);
		char flipped = Character.isUpperCase(c) ? Character.toLowerCase(c)
				: Character.isLowerCase(c) ? Character.toUpperCase(c) : 'A';
		if (flipped != c) {
			tokens.add(flipped + valid.substring(1));
		}
		for (String token : tokens) {
			assertTokenInvalid(setupWith(token, GOOD_PASSWORD));
			assertTokenInvalid(tokenLoginWith(token));
		}
		for (String body : new String[] {"{}", "{\"token\":null}", "{\"token\":1}", "{\"token\":[\"x\"]}",
				"{\"token\":{\"a\":1}}", "{\"token\":true}"}) {
			assertTokenInvalid(h.send(remote("POST", "/api/auth/token-login").body(body)));
			Result setup = h.send(remote("POST", "/api/auth/setup").body(body));
			assertEquals(400, setup.status(), body + ": " + setup);
			assertEquals("token_invalid", setup.error());
		}
		// None of that burned the real token.
		assertEquals(200, setupWith(valid, GOOD_PASSWORD).status());
	}

	@Test
	void unknownWellFormedTokensLookLikeAnyOtherInvalidToken() {
		Rq unknown = remote("POST", "/api/auth/token-login").body(json("token", "A".repeat(43)));
		Result r = h.send(unknown);
		assertEquals("{\"error\":\"token_invalid\"}", r.bodyText());
		Result expired = tokenLoginAfterExpiry();
		assertEquals(r.bodyText(), expired.bodyText());
		assertEquals(r.status(), expired.status());
	}

	private Result tokenLoginAfterExpiry() {
		String token = h.auth.issueLoginToken(ALICE);
		h.clock.advance(Duration.ofMinutes(5));
		return tokenLoginWith(token);
	}

	@Test
	void tokensIssuedForRevokedAccountsDieWithTheAccount() throws IOException {
		String setup = h.auth.issueSetupToken(ALICE, "console");
		String login = h.auth.issueLoginToken(ALICE);
		assertTrue(h.auth.removeAccount(ALICE, "console"));
		assertTokenInvalid(setupWith(setup, GOOD_PASSWORD));
		assertTokenInvalid(tokenLoginWith(login));
	}
}
