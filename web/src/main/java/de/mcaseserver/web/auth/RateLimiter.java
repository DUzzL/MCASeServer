package de.mcaseserver.web.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Brute-force protection for authentication endpoints.
 *
 * <ul>
 *   <li>Per client IP: token bucket of {@code perIpPerMinute} attempts; once empty, the IP is blocked with an
 *       exponentially growing delay (up to 15 minutes).</li>
 *   <li>IPv6 clients are keyed by their /64 prefix, since a single host can trivially rotate inside it.</li>
 *   <li>Per (name, IP): after 5 failures, progressive delay 1, 2, 4 ... s up to 15 minutes; reset on success. Keyed by the
 *       submitted name, so it behaves identically for existing and non-existing accounts.</li>
 *   <li>Per name across all IPs: after 50 failures per hour, a 1-minute delay for everyone (slows distributed guessing
 *       without allowing an attacker to lock the owner out permanently).</li>
 * </ul>
 * Maps are bounded (LRU) so that many distinct IPs or names cannot exhaust memory. Thread-safe.
 */
public final class RateLimiter {
	private static final Duration MAX_BLOCK = Duration.ofMinutes(15);
	private static final int FREE_FAILURES = 5;
	private static final int NAME_FAILURES_PER_HOUR = 50;
	private static final int MAX_ENTRIES = 50_000;

	private static final class IpState {
		double tokens;
		Instant refilled;
		int strikes;
		Instant blockedUntil = Instant.EPOCH;
	}

	private static final class FailureState {
		int failures;
		Instant blockedUntil = Instant.EPOCH;
		Instant windowStart;
	}

	private final Clock clock;
	private final int perIpPerMinute;
	private final Map<String, IpState> ips = lru();
	private final Map<String, FailureState> nameIp = lru();
	private final Map<String, FailureState> names = lru();

	public RateLimiter(Clock clock, int perIpPerMinute) {
		this.clock = clock;
		this.perIpPerMinute = perIpPerMinute;
	}

	private static <V> Map<String, V> lru() {
		return new LinkedHashMap<>(256, 0.75f, true) {
			private static final long serialVersionUID = 1L;

			@Override
			protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
				return size() > MAX_ENTRIES;
			}
		};
	}

	/**
	 * Called before an attempt. Returns {@link Duration#ZERO} if allowed (and consumes one IP token), otherwise how long
	 * the caller must wait.
	 */
	public synchronized Duration tryAcquire(String clientIp, String name) {
		return tryAcquire(clientIp, name, true);
	}

	/**
	 * Like {@link #tryAcquire(String, String)}; with {@code globalName = false} the per-name block over all IPs is not
	 * applied (step-up of an authenticated operator must not be blockable by strangers guessing that name).
	 */
	public synchronized Duration tryAcquire(String clientIp, String name, boolean globalName) {
		clientIp = ipKey(clientIp);
		Instant now = clock.instant();
		IpState ip = ips.computeIfAbsent(clientIp, k -> {
			IpState s = new IpState();
			s.tokens = perIpPerMinute;
			s.refilled = now;
			return s;
		});
		Duration wait = remaining(ip.blockedUntil, now);
		String normalizedName = normalize(name);
		if (normalizedName != null) {
			wait = max(wait, remaining(stateBlockedUntil(nameIp.get(normalizedName + "|" + clientIp)), now));
			if (globalName) {
				wait = max(wait, remaining(stateBlockedUntil(names.get(normalizedName)), now));
			}
		}
		if (!wait.isZero()) {
			return wait;
		}
		double elapsedMinutes = Duration.between(ip.refilled, now).toMillis() / 60_000.0;
		ip.tokens = Math.min(perIpPerMinute, ip.tokens + elapsedMinutes * perIpPerMinute);
		ip.refilled = now;
		if (ip.tokens < 1) {
			ip.strikes++;
			Duration block = backoff(ip.strikes);
			ip.blockedUntil = now.plus(block);
			return block;
		}
		ip.tokens -= 1;
		return Duration.ZERO;
	}

	/** Records a failed attempt for a submitted name from an IP. */
	public synchronized void recordFailure(String clientIp, String name) {
		recordFailure(clientIp, name, true);
	}

	/** Like {@link #recordFailure(String, String)}; {@code globalName = false} leaves the per-name counter alone. */
	public synchronized void recordFailure(String clientIp, String name, boolean globalName) {
		clientIp = ipKey(clientIp);
		String normalizedName = normalize(name);
		if (normalizedName == null) {
			return;
		}
		Instant now = clock.instant();
		FailureState pair = nameIp.computeIfAbsent(normalizedName + "|" + clientIp, k -> new FailureState());
		pair.failures++;
		if (pair.failures >= FREE_FAILURES) {
			pair.blockedUntil = now.plus(backoff(pair.failures - FREE_FAILURES + 1));
		}
		if (!globalName) {
			return;
		}
		FailureState global = names.computeIfAbsent(normalizedName, k -> new FailureState());
		if (global.windowStart == null || !now.isBefore(global.windowStart.plus(Duration.ofHours(1)))) {
			global.windowStart = now;
			global.failures = 0;
		}
		global.failures++;
		if (global.failures >= NAME_FAILURES_PER_HOUR) {
			global.blockedUntil = now.plus(Duration.ofMinutes(1));
		}
	}

	/** Resets the per (name, IP) failure counter after a successful login. */
	public synchronized void recordSuccess(String clientIp, String name) {
		clientIp = ipKey(clientIp);
		String normalizedName = normalize(name);
		if (normalizedName != null) {
			nameIp.remove(normalizedName + "|" + clientIp);
		}
		IpState ip = ips.get(clientIp);
		if (ip != null) {
			ip.strikes = 0;
		}
	}

	/** 1, 2, 4, ... seconds, capped at 15 minutes. */
	private static Duration backoff(int strikes) {
		long seconds = 1L << Math.min(Math.max(strikes - 1, 0), 20);
		return seconds >= MAX_BLOCK.toSeconds() ? MAX_BLOCK : Duration.ofSeconds(seconds);
	}

	/** IPv4 as is; IPv6 reduced to its /64 prefix. */
	static String ipKey(String ip) {
		if (ip == null || ip.indexOf(':') < 0) {
			return ip;
		}
		try {
			byte[] bytes = java.net.InetAddress.ofLiteral(ip).getAddress();
			if (bytes.length != 16) {
				return ip;
			}
			return java.util.HexFormat.of().formatHex(bytes, 0, 8) + "::/64";
		} catch (IllegalArgumentException e) {
			return ip;
		}
	}

	private static String normalize(String name) {
		return name == null || name.isEmpty() ? null : name.toLowerCase(Locale.ROOT);
	}

	private static Instant stateBlockedUntil(FailureState state) {
		return state == null ? Instant.EPOCH : state.blockedUntil;
	}

	private static Duration remaining(Instant until, Instant now) {
		return now.isBefore(until) ? Duration.between(now, until) : Duration.ZERO;
	}

	private static Duration max(Duration a, Duration b) {
		return a.compareTo(b) >= 0 ? a : b;
	}
}
