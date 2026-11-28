package de.mcaseserver.web.auth;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** RFC 6238 TOTP (HMAC-SHA1, 6 digits, 30 s steps) with a window of one step in each direction. */
public final class Totp {
	public static final int SECRET_BYTES = 20;
	public static final int STEP_SECONDS = 30;
	private static final int DIGITS = 6;
	private static final int MODULO = 1_000_000;
	private static final char[] BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();

	private Totp() {
	}

	public static byte[] newSecret() {
		return SecureTokens.randomBytes(SECRET_BYTES);
	}

	public static long stepAt(long epochSeconds) {
		return Math.floorDiv(epochSeconds, STEP_SECONDS);
	}

	/** True if the input has the exact shape of a code (6 ASCII digits). */
	public static boolean isWellFormedCode(String code) {
		if (code == null || code.length() != DIGITS) {
			return false;
		}
		for (int i = 0; i < DIGITS; i++) {
			char c = code.charAt(i);
			if (c < '0' || c > '9') {
				return false;
			}
		}
		return true;
	}

	/**
	 * Verifies a code for the current step ±1, rejecting any step at or before {@code lastUsedStep} (replay).
	 *
	 * @return the matched step, or -1 if the code is invalid or replayed
	 */
	public static long verify(byte[] secret, String code, long nowStep, long lastUsedStep) {
		// A missing or corrupt stored secret is a failed verification, never an exception.
		if (secret == null || secret.length == 0 || !isWellFormedCode(code)) {
			return -1;
		}
		byte[] given = code.getBytes(StandardCharsets.US_ASCII);
		long matched = -1;
		// Check all candidate steps without early exit to keep timing independent of which step matched.
		for (long step = nowStep - 1; step <= nowStep + 1; step++) {
			byte[] expected = code(secret, step).getBytes(StandardCharsets.US_ASCII);
			if (MessageDigest.isEqual(expected, given) && step > lastUsedStep && matched < 0) {
				matched = step;
			}
		}
		return matched;
	}

	/** The code for a step, zero-padded to 6 digits. */
	public static String code(byte[] secret, long step) {
		try {
			Mac mac = Mac.getInstance("HmacSHA1");
			mac.init(new SecretKeySpec(secret, "HmacSHA1"));
			byte[] counter = new byte[8];
			for (int i = 7; i >= 0; i--) {
				counter[i] = (byte) (step >>> (8 * (7 - i)));
			}
			byte[] h = mac.doFinal(counter);
			int offset = h[h.length - 1] & 0x0F;
			int binary = ((h[offset] & 0x7F) << 24) | ((h[offset + 1] & 0xFF) << 16) | ((h[offset + 2] & 0xFF) << 8)
					| (h[offset + 3] & 0xFF);
			String digits = Integer.toString(binary % MODULO);
			return "0".repeat(DIGITS - digits.length()) + digits;
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException("HmacSHA1 not available", e);
		}
	}

	public static String base32(byte[] data) {
		StringBuilder out = new StringBuilder((data.length * 8 + 4) / 5);
		int buffer = 0;
		int bits = 0;
		for (byte b : data) {
			buffer = (buffer << 8) | (b & 0xFF);
			bits += 8;
			while (bits >= 5) {
				out.append(BASE32[(buffer >>> (bits - 5)) & 31]);
				bits -= 5;
			}
		}
		if (bits > 0) {
			out.append(BASE32[(buffer << (5 - bits)) & 31]);
		}
		return out.toString();
	}

	/** Decodes unpadded upper-case base32; returns null for invalid input. */
	public static byte[] fromBase32(String text) {
		if (text == null || text.isEmpty() || text.length() > 128) {
			return null;
		}
		byte[] out = new byte[text.length() * 5 / 8];
		int buffer = 0;
		int bits = 0;
		int index = 0;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			int value;
			if (c >= 'A' && c <= 'Z') {
				value = c - 'A';
			} else if (c >= '2' && c <= '7') {
				value = c - '2' + 26;
			} else {
				return null;
			}
			buffer = (buffer << 5) | value;
			bits += 5;
			if (bits >= 8) {
				out[index++] = (byte) (buffer >>> (bits - 8));
				bits -= 8;
			}
		}
		return out;
	}

	/** otpauth:// URI for authenticator apps. */
	public static String uri(String issuer, String accountName, byte[] secret) {
		String label = URLEncoder.encode(issuer + ":" + accountName, StandardCharsets.UTF_8).replace("+", "%20");
		return "otpauth://totp/" + label + "?secret=" + base32(secret) + "&issuer="
				+ URLEncoder.encode(issuer, StandardCharsets.UTF_8).replace("+", "%20")
				+ "&algorithm=SHA1&digits=6&period=30";
	}
}
