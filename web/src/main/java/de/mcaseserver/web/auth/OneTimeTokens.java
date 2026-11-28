package de.mcaseserver.web.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Short-lived, single-use tokens for account setup and in-game login. Only the SHA-256 of a token is kept. Creating a
 * token invalidates earlier tokens of the same kind for the same player. Thread-safe.
 */
public final class OneTimeTokens {
	public enum Kind {
		SETUP, LOGIN
	}

	private record Entry(UUID player, Kind kind, Instant expires) {
	}

	private static final int MAX_ENTRIES = 10_000;

	private final Clock clock;
	private final Map<String, Entry> byHash = new HashMap<>();

	public OneTimeTokens(Clock clock) {
		this.clock = clock;
	}

	/** Issues a new token and returns it in clear text (the only time it exists outside the requester). */
	public synchronized String issue(UUID player, Kind kind, Duration ttl) {
		purge();
		byHash.values().removeIf(e -> e.player().equals(player) && e.kind() == kind);
		if (byHash.size() >= MAX_ENTRIES) {
			throw new IllegalStateException("too many outstanding tokens");
		}
		String token = SecureTokens.newToken();
		byHash.put(SecureTokens.hashKey(token), new Entry(player, kind, clock.instant().plus(ttl)));
		return token;
	}

	/** Consumes a token of the given kind. Returns the player, or {@code null} if unknown, expired or of another kind. */
	public synchronized UUID consume(String token, Kind kind) {
		if (!SecureTokens.isWellFormedToken(token)) {
			return null;
		}
		String key = SecureTokens.hashKey(token);
		Entry entry = byHash.get(key);
		if (entry == null || entry.kind() != kind) {
			return null;
		}
		byHash.remove(key);
		if (!clock.instant().isBefore(entry.expires())) {
			return null;
		}
		return entry.player();
	}

	/**
	 * Returns the player of a valid token without consuming it, so input can be validated before the token is spent.
	 */
	public synchronized UUID peek(String token, Kind kind) {
		if (!SecureTokens.isWellFormedToken(token)) {
			return null;
		}
		Entry entry = byHash.get(SecureTokens.hashKey(token));
		if (entry == null || entry.kind() != kind || !clock.instant().isBefore(entry.expires())) {
			return null;
		}
		return entry.player();
	}

	/** Invalidates all tokens of a player (e.g. account removed, OP revoked). */
	public synchronized void revoke(UUID player) {
		byHash.values().removeIf(e -> e.player().equals(player));
	}

	private void purge() {
		Instant now = clock.instant();
		for (Iterator<Entry> it = byHash.values().iterator(); it.hasNext();) {
			if (!now.isBefore(it.next().expires())) {
				it.remove();
			}
		}
	}
}
