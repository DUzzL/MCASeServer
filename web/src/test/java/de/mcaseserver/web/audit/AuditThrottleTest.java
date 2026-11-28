package de.mcaseserver.web.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import de.mcaseserver.web.testsupport.WorldFixtures.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** At most one audit line per type and client address per minute for events that anonymous clients can trigger. */
class AuditThrottleTest {
	private static final String[] THROTTLED = {"login.rate_limited", "login.busy", "login.failure", "setup.failure",
			"token_login.failure"};

	private final MutableClock clock = new MutableClock(Instant.parse("2026-10-26T12:00:00Z"));
	private final AuditThrottle throttle = new AuditThrottle(clock);

	@Test
	void theFirstEventOfEachThrottledTypePasses() {
		for (String type : THROTTLED) {
			Map<String, String> details = Map.of("reason", "x");
			assertSame(details, throttle.admit(type, "203.0.113.7", details), type);
		}
	}

	@Test
	void furtherEventsOfTheSameTypeAndClientWithinAMinuteAreDropped() {
		for (String type : THROTTLED) {
			assertNotNull(throttle.admit(type, "203.0.113.7", Map.of()), type);
			clock.advance(Duration.ofSeconds(1));
			assertNull(throttle.admit(type, "203.0.113.7", Map.of()), type);
			clock.advance(Duration.ofSeconds(58));
			assertNull(throttle.admit(type, "203.0.113.7", Map.of()), type + " at 59 s");
			// A fresh window for the next type (the clients are separate per type anyway).
			clock.advance(Duration.ofMinutes(5));
		}
	}

	@Test
	void theWindowIsExactlySixtySeconds() {
		assertNotNull(throttle.admit("login.failure", "203.0.113.7", Map.of()));
		clock.advance(Duration.ofMillis(59_999));
		assertNull(throttle.admit("login.failure", "203.0.113.7", Map.of()));
		// The dropped event does not extend the window: it started with the logged one.
		clock.advance(Duration.ofMillis(1));
		Map<String, String> next = throttle.admit("login.failure", "203.0.113.7", Map.of("reason", "bad_password"));
		assertNotNull(next, "the window of 60 s has passed");
		assertEquals("1", next.get("suppressed"));
		assertEquals("bad_password", next.get("reason"), "the original details are kept");
	}

	@Test
	void theNextLineCarriesTheNumberOfSuppressedEventsAndResetsIt() {
		assertNotNull(throttle.admit("login.rate_limited", "198.51.100.1", Map.of()));
		for (int i = 0; i < 25; i++) {
			assertNull(throttle.admit("login.rate_limited", "198.51.100.1", Map.of()));
			clock.advance(Duration.ofSeconds(1));
		}
		clock.advance(Duration.ofMinutes(1));
		Map<String, String> next = throttle.admit("login.rate_limited", "198.51.100.1", Map.of("a", "b"));
		assertEquals("25", next.get("suppressed"));
		assertEquals("b", next.get("a"));

		clock.advance(Duration.ofMinutes(2));
		Map<String, String> clean = throttle.admit("login.rate_limited", "198.51.100.1", Map.of());
		assertNotNull(clean);
		assertNull(clean.get("suppressed"), "the counter starts again");
	}

	@Test
	void theOriginalDetailsMapIsNotModified() {
		throttle.admit("login.failure", "203.0.113.7", Map.of());
		throttle.admit("login.failure", "203.0.113.7", Map.of());
		clock.advance(Duration.ofMinutes(2));
		Map<String, String> original = new HashMap<>(Map.of("reason", "bad_totp"));
		Map<String, String> logged = throttle.admit("login.failure", "203.0.113.7", original);
		assertEquals("1", logged.get("suppressed"));
		assertEquals(Map.of("reason", "bad_totp"), original);
	}

	@Test
	void differentTypesAndDifferentClientsAreCountedSeparately() {
		assertNotNull(throttle.admit("login.failure", "203.0.113.7", Map.of()));
		assertNotNull(throttle.admit("login.busy", "203.0.113.7", Map.of()), "other type, same client");
		assertNotNull(throttle.admit("login.failure", "203.0.113.8", Map.of()), "same type, other client");
		assertNull(throttle.admit("login.failure", "203.0.113.7", Map.of()));
		assertNull(throttle.admit("login.busy", "203.0.113.7", Map.of()));
		assertNull(throttle.admit("login.failure", "203.0.113.8", Map.of()));
	}

	@Test
	void otherEventTypesAreNeverThrottled() {
		for (String type : new String[] {"login.success", "logout", "stepup.failure", "ops.execute", "script.used",
				"session.revoked", "ops.scheduled"}) {
			for (int i = 0; i < 5; i++) {
				Map<String, String> details = Map.of("i", Integer.toString(i));
				assertSame(details, throttle.admit(type, "203.0.113.7", details), type);
			}
		}
	}

	@Test
	void anEventWithoutAClientAddressIsNeverThrottled() {
		for (int i = 0; i < 5; i++) {
			assertNotNull(throttle.admit("login.failure", null, Map.of()));
		}
	}

	@Test
	void theTableOfKnownClientsIsBounded() {
		// At most 10 000 keys are remembered: a flood of distinct addresses cannot grow memory without limit, and
		// the oldest clients are simply admitted again.
		assertNotNull(throttle.admit("login.failure", "10.0.0.1", Map.of()));
		for (int i = 0; i < 20_000; i++) {
			throttle.admit("login.failure", "172.16." + (i / 250) + "." + (i % 250), Map.of());
		}
		assertNotNull(throttle.admit("login.failure", "10.0.0.1", Map.of()), "the oldest entry was evicted");
	}
}
