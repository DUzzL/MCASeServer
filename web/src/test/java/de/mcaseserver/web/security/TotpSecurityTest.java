package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static de.mcaseserver.web.security.SecurityHarness.BOB_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.web.auth.Totp;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** TOTP enrollment, login second factor, replay protection, forced enrollment and corrupt stored data. */
class TotpSecurityTest {
	@TempDir
	Path dir;
	SecurityHarness h;
	private final AtomicInteger ips = new AtomicInteger();

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
	}

	private String ip() {
		int n = ips.incrementAndGet();
		return "198.18." + (n / 250) + "." + (n % 250 + 1);
	}

	private Result loginWith(String name, String password, String code) {
		return h.login(ip(), name, password, code);
	}

	/** Runs begin + confirm for a logged-in session; returns the secret and the new session. */
	private static final class Enrolled {
		private final byte[] secret;
		private final String base32;
		private final Sess session;

		Enrolled(byte[] secret, String base32, Sess session) {
			this.secret = secret.clone();
			this.base32 = base32;
			this.session = session;
		}

		byte[] secret() {
			return secret.clone();
		}

		String base32() {
			return base32;
		}

		Sess session() {
			return session;
		}
	}

	private Enrolled enroll(SecurityHarness harness, Sess session) {
		Result begin = harness.send(harness.authed(session, "POST", "/api/me/totp/begin"));
		assertEquals(200, begin.status(), begin.toString());
		String base32 = begin.json().get("secret").getAsString();
		byte[] secret = Totp.fromBase32(base32);
		assertNotNull(secret);
		Result confirm = harness.post(session, "/api/me/totp/confirm", json("code", harness.totpCode(secret, 0)));
		assertEquals(200, confirm.status(), confirm.toString());
		return new Enrolled(secret, base32, confirm.session());
	}

	// ------------------------------------------------------------------ enrollment

	@Test
	void enrollmentFlowBeginThenConfirm() {
		Sess s = h.aliceSession();
		Sess other = h.aliceSession();
		Result begin = h.send(h.authed(s, "POST", "/api/me/totp/begin"));
		assertEquals(200, begin.status(), begin.toString());
		JsonObject json = begin.json();
		String base32 = json.get("secret").getAsString();
		assertEquals(32, base32.length(), "160-bit secret in base32");
		assertTrue(json.get("uri").getAsString().startsWith("otpauth://totp/MCASeServer%3AAlice?secret=" + base32));
		assertTrue(json.get("qrSvg").getAsString().contains("<svg"));
		assertFalse(h.accounts.get(ALICE).totpEnabled(), "TOTP is not active before a valid code was confirmed");

		byte[] secret = Totp.fromBase32(base32);
		Result confirm = h.post(s, "/api/me/totp/confirm", json("code", h.totpCode(secret, 0)));
		assertEquals(200, confirm.status(), confirm.toString());
		assertTrue(h.accounts.get(ALICE).totpEnabled());
		assertEquals(base32, h.accounts.get(ALICE).totpSecret());
		assertFalse(confirm.json().get("totpEnrollmentRequired").getAsBoolean());

		// The credential change revokes every session including the one that confirmed; a fresh one is issued.
		assertEquals(401, h.get(s, "/api/me").status());
		assertEquals(401, h.get(other, "/api/me").status());
		Sess fresh = confirm.session();
		Result me = h.get(fresh, "/api/me");
		assertEquals(200, me.status());
		assertTrue(me.json().get("totpEnabled").getAsBoolean());
		assertFalse(me.bodyText().contains(base32), "the secret is never shown again");
		assertEquals(1, h.events.ofType("totp.enabled").size());
	}

	@Test
	void notActiveWhenTheConfirmationCodeIsWrongMissingOrMalformed() {
		Sess s = h.aliceSession();
		assertEquals("totp_not_started", h.post(s, "/api/me/totp/confirm", json("code", "123456")).error());
		Result begin = h.send(h.authed(s, "POST", "/api/me/totp/begin"));
		byte[] secret = Totp.fromBase32(begin.json().get("secret").getAsString());
		String right = h.totpCode(secret, 0);
		String wrong = right.equals("000000") ? "000001" : "000000";
		for (String code : new String[] {wrong, "", "12345", "1234567", " " + right, right + " ", "12345a", "１２３４５６",
				"-12345", "1e5000", right + right}) {
			Result r = h.post(s, "/api/me/totp/confirm", json("code", code));
			assertEquals(400, r.status(), "code '" + code + "': " + r);
			assertEquals("totp_invalid", r.error());
		}
		assertEquals(400, h.post(s, "/api/me/totp/confirm", "{}").status());
		assertFalse(h.accounts.get(ALICE).totpEnabled());
		assertEquals(200, h.get(s, "/api/me").status(), "failed confirmations do not end the session");
	}

	@Test
	void beginningAgainReplacesThePendingSecret() {
		Sess s = h.aliceSession();
		byte[] first = Totp.fromBase32(h.send(h.authed(s, "POST", "/api/me/totp/begin")).json().get("secret").getAsString());
		byte[] second = Totp.fromBase32(h.send(h.authed(s, "POST", "/api/me/totp/begin")).json().get("secret").getAsString());
		String firstCode = h.totpCode(first, 0);
		String secondCode = h.totpCode(second, 0);
		assertNotEquals(firstCode, secondCode);
		assertEquals(400, h.post(s, "/api/me/totp/confirm", json("code", firstCode)).status());
		assertEquals(200, h.post(s, "/api/me/totp/confirm", json("code", secondCode)).status());
	}

	@Test
	void beginIsRefusedWhenTotpIsAlreadyEnabled() {
		Enrolled e = enroll(h, h.aliceSession());
		Result r = h.send(h.authed(e.session(), "POST", "/api/me/totp/begin"));
		assertEquals(409, r.status());
		assertEquals("totp_already_enabled", r.error());
		assertEquals(base32Of(ALICE), e.base32(), "the stored secret was not replaced");
	}

	private String base32Of(java.util.UUID id) {
		return h.accounts.get(id).totpSecret();
	}

	// ------------------------------------------------------------------ login with TOTP

	@Test
	void loginRequiresAValidCodeOnceTotpIsEnabled() {
		Enrolled e = enroll(h, h.aliceSession());
		h.clock.advance(Duration.ofSeconds(30));
		String code = h.totpCode(e.secret(), 0);
		String wrong = code.equals("000000") ? "000001" : "000000";
		for (String bad : new String[] {null, "", wrong, "12345", "abcdef", code + "0"}) {
			Result r = loginWith("Alice", ALICE_PASSWORD, bad);
			assertEquals(401, r.status(), "code '" + bad + "': " + r);
			assertEquals("{\"error\":\"login_failed\"}", r.bodyText());
		}
		assertEquals(200, loginWith("Alice", ALICE_PASSWORD, code).status());
	}

	@Test
	void aCorrectCodeWithAWrongPasswordIsStillRefused() {
		Enrolled e = enroll(h, h.aliceSession());
		h.clock.advance(Duration.ofSeconds(30));
		Result r = loginWith("Alice", "wrong-password-12345", h.totpCode(e.secret(), 0));
		assertEquals(401, r.status());
		assertEquals("{\"error\":\"login_failed\"}", r.bodyText());
	}

	@Test
	void aCodeCannotBeReplayedNeitherTheEnrollmentCodeNorALoginCode() {
		Enrolled e = enroll(h, h.aliceSession());
		// The code used to confirm enrollment is spent.
		Result enrollmentReplay = loginWith("Alice", ALICE_PASSWORD, h.totpCode(e.secret(), 0));
		assertEquals(401, enrollmentReplay.status());

		h.clock.advance(Duration.ofSeconds(30));
		String code = h.totpCode(e.secret(), 0);
		assertEquals(200, loginWith("Alice", ALICE_PASSWORD, code).status());
		assertEquals(401, loginWith("Alice", ALICE_PASSWORD, code).status(), "second use of the same code");
		// Even from another address and after other activity.
		assertEquals(401, h.login("203.0.113.99", "Alice", ALICE_PASSWORD, code).status());
		assertEquals("bad_totp", lastFailureReason());
	}

	private Sess loginSession(String name, String password, String code) {
		Result r = loginWith(name, password, code);
		assertEquals(200, r.status(), r.toString());
		return r.session();
	}

	private String lastFailureReason() {
		var failures = h.events.ofType("login.failure");
		return failures.get(failures.size() - 1).details().get("reason");
	}

	@Test
	void theAcceptanceWindowIsPlusMinusOneStepAndMonotonic() {
		Enrolled e = enroll(h, h.aliceSession());
		h.clock.advance(Duration.ofSeconds(150));
		// Five steps later: now-2 and now+2 are outside the window.
		assertEquals(401, loginWith("Alice", ALICE_PASSWORD, h.totpCode(e.secret(), -2)).status());
		assertEquals(401, loginWith("Alice", ALICE_PASSWORD, h.totpCode(e.secret(), 2)).status());
		// now-1 (clock skew into the past) is accepted ...
		assertEquals(200, loginWith("Alice", ALICE_PASSWORD, h.totpCode(e.secret(), -1)).status());
		// ... and so is now+1 (it is newer than the last accepted step) ...
		assertEquals(200, loginWith("Alice", ALICE_PASSWORD, h.totpCode(e.secret(), 1)).status());
		// ... but afterwards nothing at or before that step works any more.
		assertEquals(401, loginWith("Alice", ALICE_PASSWORD, h.totpCode(e.secret(), 0)).status());
		assertEquals(401, loginWith("Alice", ALICE_PASSWORD, h.totpCode(e.secret(), -1)).status());
		assertEquals(401, loginWith("Alice", ALICE_PASSWORD, h.totpCode(e.secret(), 1)).status());
	}

	@Test
	void anOldCodeWithinTheWindowIsRefusedAfterANewerOneWasUsed() {
		Enrolled e = enroll(h, h.aliceSession());
		h.clock.advance(Duration.ofSeconds(60));
		String newer = h.totpCode(e.secret(), 0);
		String older = h.totpCode(e.secret(), -1);
		assertEquals(200, loginWith("Alice", ALICE_PASSWORD, newer).status());
		assertEquals(401, loginWith("Alice", ALICE_PASSWORD, older).status());
	}

	@Test
	void totpIsCheckedInTheSameRequestSoThePasswordResultIsNotRevealed() {
		enroll(h, h.aliceSession());
		h.clock.advance(Duration.ofSeconds(30));
		Result wrongBoth = loginWith("Alice", "wrong-password-12345", "000000");
		Result wrongTotpOnly = loginWith("Alice", ALICE_PASSWORD, "000000");
		assertEquals(wrongBoth.bodyText(), wrongTotpOnly.bodyText());
		assertEquals(wrongBoth.status(), wrongTotpOnly.status());
	}

	// ------------------------------------------------------------------ mandatory TOTP

	@Test
	void requireTotpBlocksPasswordLoginForAccountsWithoutTotp() throws IOException {
		SecurityHarness strict = new SecurityHarness(dir.resolve("strict"), new SecurityHarness.Config().requireTotp(true));
		strict.seedStandardAccounts();
		Result r = strict.login("203.0.113.7", "Alice", ALICE_PASSWORD, null);
		assertEquals(401, r.status());
		assertEquals("{\"error\":\"login_failed\"}", r.bodyText(), "same answer as any other login failure");
		assertNull(r.setCookie());
		assertEquals("totp_required_not_enrolled", strict.events.ofType("login.failure").get(0).details().get("reason"));
		assertEquals(0, strict.sessions.count());
	}

	@Test
	void requireTotpSetupYieldsARestrictedSessionUntilEnrollmentIsConfirmed() throws IOException {
		SecurityHarness strict = new SecurityHarness(dir.resolve("strict2"), new SecurityHarness.Config().requireTotp(true));
		strict.seedStandardAccounts();
		String password = "alice-new-long-password";
		Result setup = strict.setup(ALICE, password);
		assertEquals(200, setup.status(), setup.toString());
		assertTrue(setup.json().get("totpEnrollmentRequired").getAsBoolean());
		Sess restricted = setup.session();

		Result me = strict.get(restricted, "/api/me");
		assertEquals(200, me.status());
		assertTrue(me.json().get("restricted").getAsBoolean());
		assertTrue(me.json().get("totpRequired").getAsBoolean());
		Result stepUp = strict.post(restricted, "/api/auth/step-up", json("password", password));
		assertEquals(403, stepUp.status());
		assertEquals("totp_enrollment_required", stepUp.error());
		Result changePassword = strict.post(restricted, "/api/me/password",
				json("currentPassword", password, "newPassword", "another-long-password-1"));
		assertEquals("totp_enrollment_required", changePassword.error());

		Enrolled e = enroll(strict, restricted);
		assertEquals(401, strict.get(restricted, "/api/me").status());
		Result after = strict.get(e.session(), "/api/me");
		assertFalse(after.json().get("restricted").getAsBoolean());
		assertEquals(403, strict.post(e.session(), "/api/auth/step-up", json("password", "wrong-password-12345")).status());
		assertEquals("step_up_failed", strict.post(e.session(), "/api/auth/step-up", json("password", "wrong-password-12345")).error());

		// Password login now works, but only with a fresh code.
		strict.clock.advance(Duration.ofSeconds(30));
		assertEquals(401, strict.login("198.18.7.1", "Alice", password, null).status());
		assertEquals(200, strict.login("198.18.7.2", "Alice", password, strict.totpCode(e.secret(), 0)).status());
	}

	// ------------------------------------------------------------------ step-up with TOTP

	@Test
	void stepUpAndPasswordChangeRequireTheCodeWhenTotpIsEnabled() {
		Enrolled e = enroll(h, h.aliceSession());
		h.clock.advance(Duration.ofSeconds(30));
		Sess s = loginSession("Alice", ALICE_PASSWORD, h.totpCode(e.secret(), 0));
		h.clock.advance(Duration.ofSeconds(30));

		Result noCode = h.post(s, "/api/auth/step-up", json("password", ALICE_PASSWORD));
		assertEquals(403, noCode.status());
		assertEquals("step_up_failed", noCode.error());
		Result wrongCode = h.post(s, "/api/auth/step-up", json("password", ALICE_PASSWORD, "totp", "000000"));
		assertEquals(403, wrongCode.status());
		Result noCodeChange = h.post(s, "/api/me/password",
				json("currentPassword", ALICE_PASSWORD, "newPassword", "alice-brand-new-password"));
		assertEquals(403, noCodeChange.status());
		assertEquals(200, h.get(s, "/api/me").status(), "nothing changed");

		String code = h.totpCode(e.secret(), 0);
		Result ok = h.post(s, "/api/auth/step-up", json("password", ALICE_PASSWORD, "totp", code));
		assertEquals(200, ok.status(), ok.toString());
		// The code was spent by the step-up: replay is refused.
		Result replay = h.post(s, "/api/auth/step-up", json("password", ALICE_PASSWORD, "totp", code));
		assertEquals(403, replay.status());
	}

	// ------------------------------------------------------------------ corrupt stored data

	@Test
	void corruptStoredTotpSecretFailsLoginClosedWithout500() {
		String[] corrupt = {"not-base32!", "", "abcdefgh", "AAAA====", "A".repeat(129), "1", "\u0000", "AB CD"};
		int i = 0;
		for (String secret : corrupt) {
			h.seedTotpSecret(ALICE, secret);
			for (String code : new String[] {"123456", "000000", null}) {
				Result r = loginWith("Alice", ALICE_PASSWORD, code);
				assertEquals(401, r.status(), "secret #" + i + " '" + secret + "': " + r);
				assertEquals("{\"error\":\"login_failed\"}", r.bodyText());
			}
			assertEquals("bad_totp", lastFailureReason());
			i++;
		}
	}

	@Test
	void corruptStoredTotpSecretFailsStepUpClosedWithout500() {
		String[] secrets = {"not-base32!", "", "abcdefgh", "A".repeat(129)};
		String[] codes = {"123456", "000000", null, "654321"};
		for (int i = 0; i < secrets.length; i++) {
			h.seedTotpSecret(ALICE, secrets[i]);
			// A login token needs no second factor, so this session exists although the stored secret is unusable.
			Sess s = h.tokenSession(ALICE);
			String body = codes[i] == null ? json("password", ALICE_PASSWORD) : json("password", ALICE_PASSWORD, "totp", codes[i]);
			Result r = h.post(s, "/api/auth/step-up", body);
			assertEquals(403, r.status(), "secret '" + secrets[i] + "': " + r);
			assertEquals("step_up_failed", r.error());
			assertEquals(200, h.get(s, "/api/me").status());
		}
		// Login with the correct password fails closed as well.
		assertEquals(401, loginWith("Alice", ALICE_PASSWORD, "123456").status());
	}

	@Test
	void corruptStoredPasswordHashFailsLoginClosedWithout500() throws IOException {
		String[] corrupt = {"garbage", "", "$argon2id$v=19$m=8192,t=1,p=1$short$short",
				"$argon2id$v=19$m=999999999,t=1,p=1$" + "A".repeat(22) + "$" + "B".repeat(43),
				"$argon2id$v=19$m=8192,t=99,p=1$" + "A".repeat(22) + "$" + "B".repeat(43),
				"$argon2id$v=19$m=8192,t=1,p=9$" + "A".repeat(22) + "$" + "B".repeat(43),
				"$argon2i$v=19$m=8192,t=1,p=1$" + "A".repeat(22) + "$" + "B".repeat(43), "x".repeat(5000)};
		long now = h.nowEpoch();
		for (String hash : corrupt) {
			h.accounts.update(ALICE, a -> a.withPassword(hash, "Alice", now));
			Result r = loginWith("Alice", ALICE_PASSWORD, null);
			assertEquals(401, r.status(), "hash '" + (hash.length() > 60 ? hash.substring(0, 60) : hash) + "': " + r);
			assertEquals("{\"error\":\"login_failed\"}", r.bodyText());
		}
	}
}
