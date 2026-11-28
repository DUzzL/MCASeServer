package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.CAROL;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.net.InetAddress;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Mitigations that docs/security.md promises besides authentication itself: the in-game notice to the account owner
 * (sections 5.2 and 16) and auditing of address / User-Agent changes within a session (section 5.7).
 */
class OwnerNotificationSecurityTest {
	@TempDir
	Path dir;
	SecurityHarness h;

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
	}

	private boolean notified(java.util.UUID player) {
		return h.bridge.notifications.stream().anyMatch(n -> n.startsWith(player + ":"));
	}

	// Regression (fixed in phase 3): nothing in the web module (or the fabric module) ever calls ServerBridge.notifyPlayer. docs/security.md 5.2
	// and 16 name "redemption is reported to the account owner in game" as the countermeasure against someone who
	// reads a setup link from the console log. Reproduction: issueSetupToken(CAROL), POST /api/auth/setup with a valid
	// password, then ServerBridge.notifyPlayer was never invoked (FakeBridge.notifications is empty).
	@Test
	void redeemingASetupTokenNotifiesTheAccountOwnerInGame() {
		Result r = h.setup(CAROL, "carol-new-long-password");
		assertEquals(200, r.status(), r.toString());
		assertTrue(notified(CAROL), "no in-game notification was sent to the owner; notifications=" + h.bridge.notifications);
	}

	// Regression (fixed in phase 3): same defect for password changes (the ServerBridge javadoc names "your password was changed" as the use case).
	@Test
	void changingThePasswordNotifiesTheAccountOwnerInGame() {
		Sess s = h.aliceSession();
		Result r = h.post(s, "/api/me/password",
				json("currentPassword", ALICE_PASSWORD, "newPassword", "alice-brand-new-password"));
		assertEquals(200, r.status(), r.toString());
		assertTrue(notified(ALICE), "no in-game notification was sent to the owner; notifications=" + h.bridge.notifications);
	}

	@Test
	void notificationsNeverContainSecrets() {
		String token = h.auth.issueSetupToken(CAROL, "console");
		String password = "carol-secret-marker-password";
		Result r = h.send(remote("POST", "/api/auth/setup").body(json("token", token, "password", password)));
		assertEquals(200, r.status(), r.toString());
		Sess s = r.session();
		for (String notification : h.bridge.notifications) {
			assertFalse(notification.contains(token) || notification.contains(password) || notification.contains(s.rawId())
					|| notification.contains(s.csrf()), notification);
		}
	}

	// Regression (fixed in phase 3, was low): docs/security.md 5.7: "IP- und User-Agent-Wechsel werden im Audit-Log vermerkt". Session.clientIp() and
	// Session.userAgent() are stored but never compared, so a session used from another address or browser leaves no
	// audit trace. Reproduction: log in from 203.0.113.7, then call GET /api/me with the same cookie from 198.51.100.77
	// with a different User-Agent; no event is recorded.
	@Test
	void usingASessionFromAnotherAddressOrBrowserIsAudited() {
		Result login = h.send(remote("POST", "/api/auth/login").header("user-agent", "Browser/1.0")
				.body(json("name", "Alice", "password", ALICE_PASSWORD)));
		Sess s = login.session();
		int before = h.events.all().size();
		Result r = h.send(h.authed(s, "GET", "/api/me").peer(InetAddress.ofLiteral("198.51.100.77"))
				.header("user-agent", "Other/9.9"));
		assertEquals(200, r.status(), "sessions are not bound to an address: " + r);
		assertTrue(h.events.all().size() > before, "address and User-Agent change were not recorded in the audit log");
	}
}
