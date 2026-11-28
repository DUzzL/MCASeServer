package de.mcaseserver.web.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/** Random tokens, hashing and constant-time comparison. All randomness comes from {@link SecureRandom}. */
public final class SecureTokens {
	/** 256-bit tokens, encoded as 43 base64url characters without padding. */
	public static final int TOKEN_BYTES = 32;
	public static final int TOKEN_CHARS = 43;

	private static final SecureRandom RANDOM = new SecureRandom();
	private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

	private SecureTokens() {
	}

	public static String newToken() {
		return B64.encodeToString(randomBytes(TOKEN_BYTES));
	}

	public static byte[] randomBytes(int length) {
		byte[] bytes = new byte[length];
		RANDOM.nextBytes(bytes);
		return bytes;
	}

	/** True if the value has the exact shape of a token produced by {@link #newToken()}. */
	public static boolean isWellFormedToken(String value) {
		if (value == null || value.length() != TOKEN_CHARS) {
			return false;
		}
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
			if (!ok) {
				return false;
			}
		}
		return true;
	}

	/** SHA-256 of the UTF-8 bytes. Tokens are stored only as this hash. */
	public static byte[] sha256(String value) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 not available", e);
		}
	}

	/** Hex form of the SHA-256 hash, used as map key; equality on it is not timing-sensitive. */
	public static String hashKey(String value) {
		return java.util.HexFormat.of().formatHex(sha256(value));
	}

	public static boolean constantTimeEquals(byte[] a, byte[] b) {
		return MessageDigest.isEqual(a, b);
	}

	public static boolean constantTimeEquals(String a, String b) {
		if (a == null || b == null) {
			return false;
		}
		return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
	}

	/** Short, non-reversible tag of a secret for logs (first 8 hex chars of its SHA-256). */
	public static String logTag(String secret) {
		return hashKey(secret).substring(0, 8);
	}
}
