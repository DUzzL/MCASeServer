package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static de.mcaseserver.web.security.SecurityHarness.BOB_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.CAROL;
import static de.mcaseserver.web.security.SecurityHarness.DAVE;
import static de.mcaseserver.web.security.SecurityHarness.DAVE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.EVE;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.proxied;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.auth.OpSnapshot.Op;
import de.mcaseserver.web.auth.Totp;
import de.mcaseserver.web.security.SecurityHarness.Event;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The audit event stream: required events, and never a secret in any field (docs/security.md section 12). */
class AuditSecurityTest {
	private static final Pattern TOKEN_LIKE = Pattern.compile("[A-Za-z0-9_-]{32,}");
	private static final Pattern UUID_TEXT = Pattern.compile(
			"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
	private static final String WRONG_PASSWORD = "SecretWrongPassword-Marker-7731";
	private static final String NEW_PASSWORD = "SecretNewPassword-Marker-9124";
	private static final String CAROL_PASSWORD = "SecretCarolPassword-Marker-5521";
	private static final String PASSWORD_IN_NAME_FIELD = "Sup3rSecretPassw0rdInNameField";

	@TempDir
	Path dir;
	SecurityHarness h;
	private final Set<String> secrets = new LinkedHashSet<>();

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
		secrets.addAll(List.of(WRONG_PASSWORD, NEW_PASSWORD, CAROL_PASSWORD, PASSWORD_IN_NAME_FIELD,
				SecurityHarness.ALICE_PASSWORD, BOB_PASSWORD, DAVE_PASSWORD, SecurityHarness.EVE_PASSWORD));
	}

	private Sess remember(Sess s) {
		secrets.add(s.rawId());
		secrets.add(s.csrf());
		return s;
	}

	private String rememberToken(String token) {
		secrets.add(token);
		return token;
	}

	/** Exercises every audited flow once. */
	private void exerciseEverything() {
		// setup
		String setupToken = rememberToken(h.auth.issueSetupToken(CAROL, "console"));
		Result setup = h.send(remote("POST", "/api/auth/setup").header("user-agent", "TestAgent/1.0")
				.body(json("token", setupToken, "password", CAROL_PASSWORD)));
		assertEquals(200, setup.status(), setup.toString());
		remember(setup.session());

		// logins: success and every failure reason
		Sess alice = remember(h.loginOk("Alice", ALICE_PASSWORD));
		byte[] daveSecret = h.seedTotp(DAVE);
		secrets.add(Totp.base32(daveSecret));
		h.setOps(new Op(ALICE, "Alice", 4), new Op(BOB, "Bob", 2), new Op(CAROL, "Carol", 4), new Op(DAVE, "Dave", 4),
				new Op(new java.util.UUID(9, 9), "Passwordless", 4));
		h.login("203.0.113.21", "Nobody", WRONG_PASSWORD, null);
		h.login("203.0.113.22", "Eve", WRONG_PASSWORD, null);
		h.login("203.0.113.23", "Bob", WRONG_PASSWORD, null);
		h.login("203.0.113.24", "Passwordless", WRONG_PASSWORD, null);
		h.login("203.0.113.25", "Alice", WRONG_PASSWORD, null);
		h.login("203.0.113.26", "Dave", DAVE_PASSWORD, "000000");
		h.login("203.0.113.27", PASSWORD_IN_NAME_FIELD, WRONG_PASSWORD, null);
		h.send(remote("POST", "/api/auth/login").peer(java.net.InetAddress.ofLiteral("203.0.113.28"))
				.body("{\"name\":\"" + WRONG_PASSWORD + "\",\"password\":\"" + WRONG_PASSWORD + "\"}"));

		// proxied request: audit records the chain, not secrets
		h.send(proxied("POST", "/api/auth/login").set("x-forwarded-for", "6.6.6.6, 198.51.100.9")
				.header("user-agent", "ProxyAgent/2.0")
				.body(json("name", "Alice", "password", WRONG_PASSWORD)));

		// token login
		String loginToken = rememberToken(h.auth.issueLoginToken(ALICE));
		Result token = h.send(remote("POST", "/api/auth/token-login").body(json("token", loginToken)));
		remember(token.session());
		h.send(remote("POST", "/api/auth/token-login").body(json("token", rememberToken("B".repeat(43)))));
		h.send(remote("POST", "/api/auth/setup").body(json("token", rememberToken("C".repeat(43)), "password", NEW_PASSWORD)));

		// step-up, password change, totp enrollment
		h.post(alice, "/api/auth/step-up", json("password", WRONG_PASSWORD));
		h.post(alice, "/api/auth/step-up", json("password", ALICE_PASSWORD));
		Result changed = h.post(alice, "/api/me/password", json("currentPassword", ALICE_PASSWORD, "newPassword", NEW_PASSWORD));
		assertEquals(200, changed.status(), changed.toString());
		Sess aliceNew = remember(changed.session());
		Result begin = h.send(h.authed(aliceNew, "POST", "/api/me/totp/begin"));
		String secretBase32 = begin.json().get("secret").getAsString();
		secrets.add(secretBase32);
		secrets.add(begin.json().get("uri").getAsString());
		Result confirm = h.post(aliceNew, "/api/me/totp/confirm",
				json("code", h.totpCode(Totp.fromBase32(secretBase32), 0)));
		assertEquals(200, confirm.status(), confirm.toString());
		Sess aliceTotp = remember(confirm.session());
		h.post(aliceTotp, "/api/auth/logout", "{}");

		// administrative actions
		h.auth.revokeSessions(CAROL, "console");
		h.auth.revokeAllSessions("console");
		h.auth.issueSetupToken(BOB, "console");

		// operator status lost
		h.setOps(new Op(ALICE, "Alice", 4), new Op(BOB, "Bob", 4), new Op(CAROL, "Carol", 4));
		Sess bob = remember(h.loginOk("Bob", BOB_PASSWORD));
		h.setOps(new Op(BOB, "Bob", 4));
		OpSnapshot without = OpSnapshot.of(List.of(new Op(CAROL, "Carol", 4)));
		h.bridge.ops = without;
		h.auth.onOpsChanged(without);
		h.get(bob, "/api/me");
	}

	private List<Event> events() {
		return h.events.all();
	}

	@Test
	void theRequiredSecurityEventsAreRecorded() {
		exerciseEverything();
		Set<String> types = new LinkedHashSet<>();
		events().forEach(e -> types.add(e.type()));
		for (String required : new String[] {"login.success", "login.failure", "setup.success", "session.revoked",
				"setup.token_issued", "login.token_issued", "password.changed", "totp.enabled", "logout", "stepup.failure",
				"stepup.success", "token_login.failure", "setup.failure", "sessions.revoked_by_admin",
				"sessions.revoked_all"}) {
			assertTrue(types.contains(required), "missing event " + required + " in " + types);
		}
	}

	@Test
	void loginSuccessEventsCarryMethodAndClientButNoSecrets() {
		Sess alice = h.send(remote("POST", "/api/auth/login").header("user-agent", "TestAgent/1.0")
				.body(json("name", "Alice", "password", ALICE_PASSWORD))).session();
		Event success = h.events.ofType("login.success").get(0);
		assertEquals(ALICE, success.account());
		assertEquals("Alice", success.name());
		assertEquals("password", success.details().get("method"));
		assertEquals("203.0.113.7", success.client().ip());
		assertEquals("TestAgent/1.0", success.client().userAgent());
		assertEquals(8, success.sessionTag().length());
		assertFalse(alice.rawId().startsWith(success.sessionTag()), "the tag must not be a prefix of the session id");
		assertFalse(success.sessionTag().equals(alice.rawId().substring(0, 8)));
	}

	@Test
	void loginFailureEventsCarryTheInternalReasonForEveryCause() {
		h.setOps(new Op(ALICE, "Alice", 4), new Op(BOB, "Bob", 2), new Op(CAROL, "Carol", 4), new Op(DAVE, "Dave", 4));
		h.seedTotp(DAVE);
		h.login("203.0.113.21", "Nobody", WRONG_PASSWORD, null);
		h.login("203.0.113.23", "Bob", BOB_PASSWORD, null);
		h.login("203.0.113.24", "Carol", WRONG_PASSWORD, null);
		h.login("203.0.113.25", "Alice", WRONG_PASSWORD, null);
		h.login("203.0.113.26", "Dave", DAVE_PASSWORD, "000000");
		List<String> reasons = new ArrayList<>();
		for (Event e : h.events.ofType("login.failure")) {
			reasons.add(e.details().get("reason"));
		}
		assertEquals(List.of("unknown_or_not_op", "permission_level", "no_password", "bad_password", "bad_totp"), reasons);
		Event unknown = h.events.ofType("login.failure").get(0);
		assertEquals("Nobody", unknown.name());
		assertNull(unknown.account(), "an unknown name has no account");
		assertEquals("203.0.113.21", unknown.client().ip());
	}

	@Test
	void setupAndSessionRevocationEventsHaveTheirDetails() {
		Sess alice = h.aliceSession();
		h.setup(ALICE, "alice-setup-new-long-password");
		Event setup = h.events.ofType("setup.success").get(0);
		assertEquals(ALICE, setup.account());
		assertEquals("1", setup.details().get("revokedSessions"));

		h.events.clear();
		Sess again = h.loginOk("Alice", "alice-setup-new-long-password");
		h.setOps(new Op(BOB, "Bob", 4));
		h.auth.onOpsChanged(OpSnapshot.of(List.of(new Op(BOB, "Bob", 4))));
		Event revoked = h.events.ofType("session.revoked").get(0);
		assertEquals("op_lost", revoked.details().get("reason"));
		assertEquals(ALICE, revoked.account());
		assertEquals(8, revoked.sessionTag().length());
		assertNull(revoked.client(), "operator-list driven revocation has no request");
		assertEquals(401, h.get(alice, "/api/me").status());
		assertEquals(401, h.get(again, "/api/me").status());
	}

	@Test
	void proxyChainIsRecordedForAuditButNeverTrustedBlindly() {
		h.send(proxied("POST", "/api/auth/login").set("x-forwarded-for", "6.6.6.6, 198.51.100.9")
				.header("user-agent", "ProxyAgent/2.0").body(json("name", "Alice", "password", WRONG_PASSWORD)));
		Event failure = h.events.ofType("login.failure").get(0);
		assertEquals("198.51.100.9", failure.client().ip());
		assertEquals("6.6.6.6, 198.51.100.9", failure.client().proxyChain());
		assertEquals("ProxyAgent/2.0", failure.client().userAgent());
	}

	@Test
	void noEventFieldEverContainsASecret() {
		exerciseEverything();
		List<Event> all = events();
		assertTrue(all.size() > 25, "scenario must produce many events, got " + all.size());
		assertTrue(secrets.size() > 20, "scenario must have collected the secrets: " + secrets.size());
		for (Event event : all) {
			for (String value : event.strings()) {
				if (value == null) {
					continue;
				}
				for (String secret : secrets) {
					assertFalse(value.contains(secret), "event " + event.type() + " leaks a secret in field '" + value + "'");
				}
				assertFalse(TOKEN_LIKE.matcher(UUID_TEXT.matcher(value).replaceAll("")).find(),
						"event " + event.type() + " contains a token-like string: '" + value + "'");
			}
		}
	}

	@Test
	void aPasswordTypedIntoTheNameFieldIsNotRecordedAsAName() {
		h.login("203.0.113.30", PASSWORD_IN_NAME_FIELD, WRONG_PASSWORD, null);
		h.send(remote("POST", "/api/auth/login").peer(java.net.InetAddress.ofLiteral("203.0.113.31"))
				.body(json("name", "Alice\nlogin.success\tforged", "password", WRONG_PASSWORD)));
		for (Event e : h.events.ofType("login.failure")) {
			assertNull(e.name(), "names that cannot be player names are not logged: " + e);
			for (String value : e.strings()) {
				assertTrue(value == null || !value.contains(PASSWORD_IN_NAME_FIELD));
				assertTrue(value == null || (!value.contains("\n") && !value.contains("\t")), "no control characters from input");
			}
		}
		assertEquals(2, h.events.ofType("login.failure").size());
	}

	@Test
	void rateLimitedAndBusyAttemptsAreRecordedWithoutSecrets() throws Exception {
		SecurityHarness limited = new SecurityHarness(dir.resolve("rl"), new SecurityHarness.Config().perIpPerMinute(1));
		limited.login("Alice", WRONG_PASSWORD);
		limited.login("Alice", WRONG_PASSWORD);
		assertEquals(1, limited.events.ofType("login.rate_limited").size());
		for (Event e : limited.events.all()) {
			for (String value : e.strings()) {
				assertTrue(value == null || !value.contains(WRONG_PASSWORD), e.toString());
			}
		}
	}

	@Test
	void everyAdministrativeEventNamesTheActor() {
		h.auth.issueSetupToken(EVE, "Console");
		h.auth.revokeSessions(ALICE, "Console");
		h.auth.revokeAllSessions("Console");
		assertEquals("Console", h.events.ofType("setup.token_issued").get(0).details().get("issuedBy"));
		assertEquals("Console", h.events.ofType("sessions.revoked_by_admin").get(0).details().get("by"));
		assertEquals("Console", h.events.ofType("sessions.revoked_all").get(0).details().get("by"));
	}
}
