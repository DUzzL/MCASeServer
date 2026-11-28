package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.LOOPBACK;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.loopback;
import static de.mcaseserver.web.security.SecurityHarness.proxied;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Rq;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Client IP resolution behind reverse proxies and what depends on it (allowlist, rate limits). */
class ProxyResolutionSecurityTest {
	private static final String PEER = "10.0.0.1";
	private static final String REAL = "198.51.100.9";

	@TempDir
	Path dir;
	SecurityHarness h;

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
	}

	private static String clientIp(SecurityHarness harness, Rq rq) {
		Result r = harness.send(rq);
		assertTrue(r.request.client() != null, "request was rejected before client resolution: " + r);
		return r.request.client().ip();
	}

	private String clientIp(Rq rq) {
		return clientIp(h, rq);
	}

	// ------------------------------------------------------------------ untrusted peers

	@Test
	void untrustedPeerCannotSpoofItsAddressViaForwardedFor() {
		for (String xff : new String[] {"1.2.3.4", "1.2.3.4, 5.6.7.8", "127.0.0.1", "10.0.0.1", REAL, "::1", "garbage"}) {
			Result r = h.send(remote("GET", "/api/me").header("x-forwarded-for", xff));
			assertEquals("203.0.113.7", r.request.client().ip(), "X-Forwarded-For: " + xff);
			assertEquals("", r.request.client().proxyChain(), "the chain of an untrusted peer is not recorded as trusted");
			assertTrue(r.request.forwarded(), "the presence of the header is still reported");
		}
		assertEquals("203.0.113.7", clientIp(remote("GET", "/api/me").header("forwarded", "for=1.2.3.4")));
		assertEquals("203.0.113.7", clientIp(remote("GET", "/api/me").header("x-forwarded-host", "1.2.3.4")));
	}

	@Test
	void untrustedPeerCannotDowngradeItsOwnTlsEitherWay() {
		// Direct TLS stays secure whatever the (ignored) header says.
		Result r = h.send(remote("GET", "/api/me").header("x-forwarded-proto", "http"));
		assertTrue(r.request.secure());
		assertEquals(401, r.status());
	}

	// ------------------------------------------------------------------ trusted proxies

	@Test
	void trustedProxyChainPicksTheRightmostUntrustedAddress() {
		String[][] cases = {
				{REAL, REAL},
				{"203.0.113.99, " + REAL, REAL},
				{"6.6.6.6, 7.7.7.7, " + REAL, REAL},
				{"2001:db8::5", "2001:db8:0:0:0:0:0:5"},
				{"[2001:db8::5]", "2001:db8:0:0:0:0:0:5"},
				{"::ffff:198.51.100.9", REAL},
		};
		for (String[] c : cases) {
			assertEquals(c[1], clientIp(proxied("GET", "/api/me").set("x-forwarded-for", c[0])), "XFF: " + c[0]);
		}
	}

	@Test
	void trustedProxyWithoutForwardedForUsesThePeerAddress() {
		assertEquals(PEER, clientIp(proxied("GET", "/api/me").without("x-forwarded-for")));
	}

	@Test
	void trustedHopsAreSkippedFromTheRight() throws Exception {
		SecurityHarness net = new SecurityHarness(dir.resolve("net"), new SecurityHarness.Config().trustedProxies("10.0.0.0/24"));
		assertEquals(REAL, clientIp(net, proxied("GET", "/api/me").set("x-forwarded-for", REAL + ", 10.0.0.2")));
		assertEquals(REAL, clientIp(net, proxied("GET", "/api/me").set("x-forwarded-for", REAL + ", 10.0.0.2, 10.0.0.3")));
		// An address that merely looks like a proxy but is outside the trusted range ends the walk.
		assertEquals("10.0.1.2",
				clientIp(net, proxied("GET", "/api/me").set("x-forwarded-for", "6.6.6.6, 10.0.1.2, 10.0.0.3")));
		assertEquals("203.0.113.7",
				clientIp(net, proxied("GET", "/api/me").set("x-forwarded-for", "6.6.6.6, 203.0.113.7, 10.0.0.3")));
	}

	@Test
	void multipleForwardedForHeaderLinesAreReadInOrder() {
		Rq rq = proxied("GET", "/api/me").set("x-forwarded-for", "6.6.6.6").header("x-forwarded-for", REAL);
		assertEquals(REAL, clientIp(rq));
	}

	@Test
	void garbageEntriesNeverProduceExceptionsOrAttackerChosenAddresses() {
		String[] garbage = {"not-an-ip", "evil.example", "localhost", "unknown", "for=1.2.3.4", "1.2.3.4:5678", "1.2.3",
				"999.1.1.1", "1.2.3.4.5", "0x7f.0.0.1", "[::1", "fe80::1%eth0", "a".repeat(10_000), ",,,", " , ,", "\t", ""};
		for (String entry : garbage) {
			// Garbage as the right-most (proxy appended) entry: the request is attributed to the proxy hop.
			Result r = h.send(proxied("GET", "/api/me").set("x-forwarded-for", REAL + ", " + entry));
			assertTrue(r.status() == 401 || r.status() == 403, "no 5xx for XFF entry '" + abbreviate(entry) + "': " + r);
			String ip = r.request.client().ip();
			assertFalse(ip.equals("1.2.3.4") || ip.equals("127.0.0.1"), "XFF entry '" + abbreviate(entry) + "' -> " + ip);
		}
		for (String entry : new String[] {"not-an-ip", "evil.example", "unknown", "[::1", "a".repeat(10_000)}) {
			assertEquals(PEER, clientIp(proxied("GET", "/api/me").set("x-forwarded-for", REAL + ", " + entry)),
					"unparseable right-most entry '" + abbreviate(entry) + "' must fail closed to the proxy address");
		}
		// Garbage further left is irrelevant once a valid untrusted address was found.
		assertEquals(REAL, clientIp(proxied("GET", "/api/me").set("x-forwarded-for", "garbage, evil.example, " + REAL)));
	}

	@Test
	void hostNamesInForwardedForAreNeverResolved() {
		long start = System.nanoTime();
		// A DNS lookup of this name would take far longer than the budget (and would fail in a sandbox anyway).
		clientIp(proxied("GET", "/api/me").set("x-forwarded-for", REAL + ", something.that.does.not.exist.invalid"));
		assertTrue(System.nanoTime() - start < 2_000_000_000L);
	}

	// Regression (fixed in phase 3): ProxyResolver keeps the FIRST 16 X-Forwarded-For entries (the client-controlled left side) and ignores the
	// rest, which are exactly the entries appended by the trusted proxies. With 16 or more spoofed prefix entries the
	// "right-most untrusted address" is therefore an attacker-chosen one.
	@Test
	void forwardedForWithMoreThanSixteenEntriesCannotSpoofTheClientAddress() {
		for (int spoofed : new int[] {16, 17, 40}) {
			List<String> chain = new ArrayList<>();
			for (int i = 0; i < spoofed; i++) {
				chain.add("192.0.2." + (i + 1));
			}
			chain.add(REAL);
			String ip = clientIp(proxied("GET", "/api/me").set("x-forwarded-for", String.join(", ", chain)));
			Set<String> acceptable = Set.of(REAL, PEER);
			assertTrue(acceptable.contains(ip), spoofed + " spoofed prefix entries: client resolved to attacker-chosen " + ip
					+ ", expected the real client " + REAL + " (or fail-closed to the proxy)");
		}
	}

	// Regression (fixed in phase 3): same defect, impact on the IP allowlist: a client outside the allowlist chooses an allowlisted address.
	@Test
	void forwardedForPrefixCannotBypassTheIpAllowlist() throws Exception {
		SecurityHarness listed = new SecurityHarness(dir.resolve("allow"), new SecurityHarness.Config().ipAllowlist("192.0.2.0/24"));
		List<String> chain = new ArrayList<>();
		for (int i = 0; i < 16; i++) {
			chain.add("192.0.2." + (i + 1));
		}
		chain.add(REAL);
		Result r = listed.send(proxied("GET", "/api/me").set("x-forwarded-for", String.join(", ", chain)));
		assertEquals(403, r.status(), "client " + REAL + " is not on the allowlist but passed: " + r);
		assertEquals("forbidden", r.error());
	}

	// ------------------------------------------------------------------ IP allowlist

	@Test
	void ipAllowlistAppliesToTheResolvedClientNotToTheProxy() throws Exception {
		SecurityHarness listed = new SecurityHarness(dir.resolve("allow2"),
				new SecurityHarness.Config().ipAllowlist("198.51.100.0/24", "2001:db8::/32"));
		// Allowed client behind the (not itself allowlisted) proxy.
		assertEquals(401, listed.send(proxied("GET", "/api/me").set("x-forwarded-for", REAL)).status());
		assertEquals(401, listed.send(proxied("GET", "/api/me").set("x-forwarded-for", "2001:db8::77")).status());
		// Other client behind the same proxy.
		Result denied = listed.send(proxied("GET", "/api/me").set("x-forwarded-for", "203.0.113.50"));
		assertEquals(403, denied.status());
		assertEquals("forbidden", denied.error());
		assertTrue(denied.response.close());
		// Proxy without a forwarded address: the proxy itself is the client, and it is not allowlisted.
		assertEquals(403, listed.send(proxied("GET", "/api/me").without("x-forwarded-for")).status());
	}

	@Test
	void forgedForwardedForFromAnUntrustedPeerDoesNotGainAllowlistAccess() throws Exception {
		SecurityHarness listed = new SecurityHarness(dir.resolve("allow3"),
				new SecurityHarness.Config().ipAllowlist("198.51.100.0/24"));
		for (String xff : new String[] {REAL, "198.51.100.1, 198.51.100.2", "203.0.113.7, " + REAL}) {
			Result r = listed.send(remote("GET", "/api/me").header("x-forwarded-for", xff));
			assertEquals(403, r.status(), xff + ": " + r);
			assertEquals("forbidden", r.error());
		}
		// An allowlisted direct peer works.
		assertEquals(401, listed.send(remote("GET", "/api/me").peer(InetAddress.ofLiteral(REAL))).status());
	}

	@Test
	void allowlistAlsoCoversLoopbackAndEveryMethodAndPath() throws Exception {
		SecurityHarness listed = new SecurityHarness(dir.resolve("allow4"),
				new SecurityHarness.Config().ipAllowlist("198.51.100.0/24"));
		assertEquals(403, listed.send(loopback("GET", "/api/me").peer(LOOPBACK)).status());
		assertEquals(403, listed.send(remote("GET", "/")).status());
		assertEquals(403, listed.send(remote("GET", "/assets/x.js")).status());
		assertEquals(403, listed.send(remote("POST", "/api/auth/login").body("{}")).status());
	}

	// ------------------------------------------------------------------ rate limiting keyed on the resolved client

	@Test
	void forwardedForRotationDoesNotEvadeThePerIpRateLimit() throws Exception {
		SecurityHarness limited = new SecurityHarness(dir.resolve("rl"), new SecurityHarness.Config().perIpPerMinute(5));
		limited.seedStandardAccounts();
		List<Integer> statuses = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			Result r = limited.send(remote("POST", "/api/auth/login").header("x-forwarded-for", "9.9.9." + (i + 1))
					.body(json("name", "Nobody" + i, "password", "x")));
			statuses.add(r.status());
		}
		assertEquals(List.of(401, 401, 401, 401, 401, 429, 429, 429), statuses);
	}

	@Test
	void clientsBehindOneTrustedProxyHaveSeparateBuckets() throws Exception {
		SecurityHarness limited = new SecurityHarness(dir.resolve("rl2"), new SecurityHarness.Config().perIpPerMinute(3));
		limited.seedStandardAccounts();
		for (int i = 0; i < 3; i++) {
			assertEquals(401, limited.send(proxied("POST", "/api/auth/login").set("x-forwarded-for", "198.51.100.1")
					.body(json("name", "N" + i, "password", "x"))).status());
		}
		assertEquals(429, limited.send(proxied("POST", "/api/auth/login").set("x-forwarded-for", "198.51.100.1")
				.body(json("name", "N9", "password", "x"))).status());
		Result other = limited.send(proxied("POST", "/api/auth/login").set("x-forwarded-for", "198.51.100.2")
				.body(json("name", "Alice", "password", ALICE_PASSWORD)));
		assertEquals(200, other.status(), "another client behind the proxy must not be locked out: " + other);
	}

	private static String abbreviate(String s) {
		return s.length() > 40 ? s.substring(0, 40) + "..." : s;
	}
}
