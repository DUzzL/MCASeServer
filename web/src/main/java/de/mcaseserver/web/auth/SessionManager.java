package de.mcaseserver.web.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * In-memory session store. Session ids are 256-bit random tokens handed to the browser once; only their SHA-256 is
 * kept. Restarting the server therefore invalidates every session. Thread-safe.
 */
public final class SessionManager {
	/** Result of issuing a session: the raw id for the cookie and the session state. */
	public record Issued(String rawId, Session session) {
	}

	private static final int MAX_SESSIONS_TOTAL = 1_000;

	private final Clock clock;
	private final Duration idleTimeout;
	private final Duration maxLifetime;
	private final int maxPerAccount;
	private final Map<String, Session> sessions = new HashMap<>();

	public SessionManager(Clock clock, Duration idleTimeout, Duration maxLifetime, int maxPerAccount) {
		this.clock = clock;
		this.idleTimeout = idleTimeout;
		this.maxLifetime = maxLifetime;
		this.maxPerAccount = maxPerAccount;
	}

	/** Creates a session with a fresh id. Evicts the account's oldest sessions beyond the per-account limit. */
	public synchronized Issued create(UUID account, long credentialVersion, Session.Method method, String clientIp,
			String userAgent, boolean restricted) {
		purgeExpired();
		List<Session> own = new ArrayList<>();
		for (Session s : sessions.values()) {
			if (s.account().equals(account)) {
				own.add(s);
			}
		}
		own.sort(Comparator.comparing(Session::created));
		for (int i = 0; i <= own.size() - maxPerAccount; i++) {
			sessions.remove(own.get(i).key());
		}
		if (sessions.size() >= MAX_SESSIONS_TOTAL) {
			// Global cap against memory exhaustion; evict the least recently used session.
			sessions.values().stream().min(Comparator.comparing(Session::lastSeen))
					.ifPresent(s -> sessions.remove(s.key()));
		}
		String rawId = SecureTokens.newToken();
		String key = SecureTokens.hashKey(rawId);
		Session session = new Session(key, account, credentialVersion, method, clock.instant(), clientIp, userAgent,
				restricted);
		sessions.put(key, session);
		return new Issued(rawId, session);
	}

	/**
	 * Looks up a session by raw id and refreshes its idle timer. Returns {@code null} for unknown, malformed, idle or
	 * expired ids (expired sessions are removed).
	 */
	public synchronized Session lookup(String rawId) {
		return lookup(rawId, true);
	}

	/**
	 * Looks up a session; {@code touch = false} validates without extending the idle timer (background polling).
	 */
	public synchronized Session lookup(String rawId, boolean touch) {
		if (!SecureTokens.isWellFormedToken(rawId)) {
			return null;
		}
		String key = SecureTokens.hashKey(rawId);
		Session session = sessions.get(key);
		if (session == null) {
			return null;
		}
		Instant now = clock.instant();
		if (isExpired(session, now)) {
			sessions.remove(key);
			return null;
		}
		if (touch) {
			session.touch(now);
		}
		return session;
	}

	public synchronized void revoke(Session session) {
		sessions.remove(session.key());
	}

	/** Revokes all sessions of an account; returns how many were removed. */
	public synchronized int revokeAccount(UUID account) {
		int before = sessions.size();
		sessions.values().removeIf(s -> s.account().equals(account));
		return before - sessions.size();
	}

	public synchronized int revokeAll() {
		int count = sessions.size();
		sessions.clear();
		return count;
	}

	/** Marks the session as stepped up until now + duration. */
	public synchronized void stepUp(Session session, Duration duration) {
		session.stepUpUntil(clock.instant().plus(duration));
	}

	public synchronized void unrestrict(Session session) {
		session.unrestrict();
	}

	public synchronized List<Session> list() {
		purgeExpired();
		return List.copyOf(sessions.values());
	}

	public synchronized int count() {
		return sessions.size();
	}

	private boolean isExpired(Session session, Instant now) {
		return !now.isBefore(session.lastSeen().plus(idleTimeout)) || !now.isBefore(session.created().plus(maxLifetime));
	}

	private void purgeExpired() {
		Instant now = clock.instant();
		sessions.values().removeIf(s -> isExpired(s, now));
	}
}
