package de.mcaseserver.web.audit;

import java.time.Clock;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Limits repetitive audit events that unauthenticated clients can trigger at will (rate-limited or refused logins):
 * at most one line per event type and client per minute; the next line carries how many were suppressed.
 */
public final class AuditThrottle {
	private static final Set<String> THROTTLED = Set.of("login.rate_limited", "login.busy", "login.failure",
			"setup.failure", "token_login.failure");
	private static final long WINDOW_MILLIS = 60_000;
	private static final int MAX_KEYS = 10_000;

	private static final class Slot {
		long lastMillis;
		int suppressed;
	}

	private final Clock clock;
	private final Map<String, Slot> entries = new LinkedHashMap<>(16, 0.75f, true) {
		private static final long serialVersionUID = 1L;

		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Slot> eldest) {
			return size() > MAX_KEYS;
		}
	};

	public AuditThrottle(Clock clock) {
		this.clock = clock;
	}

	/** Returns the details to log (possibly with a {@code suppressed} count), or null to drop the event. */
	public synchronized Map<String, String> admit(String type, String ip, Map<String, String> details) {
		if (!THROTTLED.contains(type) || ip == null) {
			return details;
		}
		long now = clock.millis();
		Slot entry = entries.computeIfAbsent(type + "|" + ip, k -> new Slot());
		if (entry.lastMillis != 0 && now - entry.lastMillis < WINDOW_MILLIS) {
			entry.suppressed++;
			return null;
		}
		entry.lastMillis = now;
		if (entry.suppressed == 0) {
			return details;
		}
		Map<String, String> withCount = new HashMap<>(details);
		withCount.put("suppressed", Integer.toString(entry.suppressed));
		entry.suppressed = 0;
		return withCount;
	}
}
