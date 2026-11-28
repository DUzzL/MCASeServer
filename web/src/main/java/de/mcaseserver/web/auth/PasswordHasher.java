package de.mcaseserver.web.auth;

import de.mcaseserver.web.crypto.argon2.Argon2id;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Argon2id password hashing in PHC string format ({@code $argon2id$v=19$m=..,t=..,p=..$salt$hash}).
 *
 * <p>Hashing is memory-hard by design, so concurrent computations are limited by a semaphore; callers that cannot get
 * a permit in time fail closed. Stored parameters are bounded on parse so a tampered accounts file cannot trigger
 * unbounded memory or CPU use.
 */
public final class PasswordHasher {
	public static final int MIN_PASSWORD_LENGTH = 12;
	public static final int MAX_PASSWORD_LENGTH = 128;

	private static final int SALT_BYTES = 16;
	private static final int HASH_BYTES = 32;
	private static final Base64.Encoder B64 = Base64.getEncoder().withoutPadding();
	private static final Base64.Decoder B64D = Base64.getDecoder();
	private static final Pattern PHC = Pattern.compile(
			"^\\$argon2id\\$v=19\\$m=(\\d{4,7}),t=(\\d{1,2}),p=(\\d)\\$([A-Za-z0-9+/]{22,86})\\$([A-Za-z0-9+/]{43})$");

	/** Thrown when no hashing permit is available in time (overload). */
	public static final class BusyException extends Exception {
		private static final long serialVersionUID = 1L;

		BusyException() {
			super("password hashing is overloaded");
		}
	}

	private final int memoryKiB;
	private final int iterations;
	private final int parallelism;
	private final Semaphore permits;
	private final String dummyHash;

	public PasswordHasher(int memoryKiB, int iterations, int parallelism, int maxConcurrent) {
		this.memoryKiB = memoryKiB;
		this.iterations = iterations;
		this.parallelism = parallelism;
		this.permits = new Semaphore(maxConcurrent, true);
		this.dummyHash = format(memoryKiB, iterations, parallelism, SecureTokens.randomBytes(SALT_BYTES),
				SecureTokens.randomBytes(HASH_BYTES));
	}

	/** Password policy (NIST SP 800-63B): length only, and not equal to the player name. Returns an error key or null. */
	public static String checkPolicy(String password, String playerName) {
		if (password == null) {
			return "password_missing";
		}
		int length = password.codePointCount(0, password.length());
		if (length < MIN_PASSWORD_LENGTH) {
			return "password_too_short";
		}
		if (length > MAX_PASSWORD_LENGTH) {
			return "password_too_long";
		}
		if (playerName != null && password.equalsIgnoreCase(playerName)) {
			return "password_equals_name";
		}
		return null;
	}

	public String hash(String password) throws BusyException {
		byte[] salt = SecureTokens.randomBytes(SALT_BYTES);
		byte[] hash = compute(password, salt, memoryKiB, iterations, parallelism);
		return format(memoryKiB, iterations, parallelism, salt, hash);
	}

	/**
	 * Verifies a password against a stored PHC string in constant time with respect to the comparison. A malformed or
	 * missing stored hash is verified against a dummy hash (same cost) and returns false, so callers can use this for
	 * unknown accounts too.
	 */
	public boolean verify(String password, String storedPhc) throws BusyException {
		Parsed parsed = parse(storedPhc);
		boolean real = parsed != null;
		if (!real) {
			parsed = parse(dummyHash);
		}
		byte[] candidate = compute(password == null ? "" : password, parsed.salt, parsed.m, parsed.t, parsed.p);
		boolean equal = SecureTokens.constantTimeEquals(candidate, parsed.hash);
		Arrays.fill(candidate, (byte) 0);
		return real && equal;
	}

	/** Runs a full-cost verification that always fails; used for unknown accounts to equalise timing. */
	public void verifyDummy(String password) throws BusyException {
		verify(password, null);
	}

	/** True if the stored hash uses weaker parameters than configured. */
	public boolean needsRehash(String storedPhc) {
		Parsed parsed = parse(storedPhc);
		return parsed == null || parsed.m < memoryKiB || parsed.t < iterations || parsed.p != parallelism;
	}

	private byte[] compute(String password, byte[] salt, int m, int t, int p) throws BusyException {
		boolean acquired;
		try {
			// Fail fast: a waiting login would hold a request handler and let floods starve the panel.
			acquired = permits.tryAcquire(500, TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new BusyException();
		}
		if (!acquired) {
			throw new BusyException();
		}
		byte[] pw = utf8(Normalizer.normalize(password, Normalizer.Form.NFC));
		try {
			return Argon2id.hash(pw, salt, m, t, p, HASH_BYTES);
		} finally {
			Arrays.fill(pw, (byte) 0);
			permits.release();
		}
	}

	private static byte[] utf8(String s) {
		return s.getBytes(StandardCharsets.UTF_8);
	}

	private static String format(int m, int t, int p, byte[] salt, byte[] hash) {
		return "$argon2id$v=19$m=" + m + ",t=" + t + ",p=" + p + "$" + B64.encodeToString(salt) + "$"
				+ B64.encodeToString(hash);
	}

	@SuppressWarnings("ArrayRecordComponent")
	private record Parsed(int m, int t, int p, byte[] salt, byte[] hash) {
	}

	/** Parses and bounds-checks a PHC string; returns null if malformed or outside safe parameter bounds. */
	private static Parsed parse(String phc) {
		if (phc == null || phc.length() > 200) {
			return null;
		}
		Matcher matcher = PHC.matcher(phc);
		if (!matcher.matches()) {
			return null;
		}
		try {
			int m = Integer.parseInt(matcher.group(1));
			int t = Integer.parseInt(matcher.group(2));
			int p = Integer.parseInt(matcher.group(3));
			if (m < 8192 || m > 1_048_576 || t < 1 || t > 10 || p < 1 || p > 4) {
				return null;
			}
			byte[] salt = B64D.decode(matcher.group(4));
			byte[] hash = B64D.decode(matcher.group(5));
			if (salt.length < 16 || hash.length != HASH_BYTES) {
				return null;
			}
			return new Parsed(m, t, p, salt, hash);
		} catch (IllegalArgumentException e) {
			return null;
		}
	}
}
