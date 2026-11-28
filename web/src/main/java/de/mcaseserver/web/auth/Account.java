package de.mcaseserver.web.auth;

import java.util.Objects;
import java.util.UUID;

/**
 * Panel credentials of one operator. Immutable; changes produce a new instance.
 *
 * @param id                 player UUID
 * @param lastKnownName      name at the time of the last change (display only; authorization uses the UUID)
 * @param passwordHash       Argon2id PHC string, or {@code null} if no password is set
 * @param totpSecret         base32 TOTP secret, or {@code null} if TOTP is not enabled
 * @param totpLastStep       last accepted TOTP step (replay protection)
 * @param credentialVersion  incremented on every password or TOTP change; sessions of older versions are invalid
 * @param createdAt          epoch seconds
 * @param updatedAt          epoch seconds
 */
public record Account(UUID id, String lastKnownName, String passwordHash, String totpSecret, long totpLastStep,
		long credentialVersion, long createdAt, long updatedAt) {

	public Account {
		Objects.requireNonNull(id, "id");
		Objects.requireNonNull(lastKnownName, "lastKnownName");
	}

	public static Account create(UUID id, String name, long now) {
		return new Account(id, name, null, null, -1, 1, now, now);
	}

	public boolean hasPassword() {
		return passwordHash != null;
	}

	public boolean totpEnabled() {
		return totpSecret != null;
	}

	public Account withPassword(String hash, String name, long now) {
		return new Account(id, name, hash, totpSecret, totpLastStep, credentialVersion + 1, createdAt, now);
	}

	/** Rehash with stronger parameters; does not invalidate sessions. */
	public Account withRehashedPassword(String hash, long now) {
		return new Account(id, lastKnownName, hash, totpSecret, totpLastStep, credentialVersion, createdAt, now);
	}

	public Account withTotp(String secret, long lastStep, long now) {
		return new Account(id, lastKnownName, passwordHash, secret, lastStep, credentialVersion + 1, createdAt, now);
	}

	public Account withoutTotp(long now) {
		return new Account(id, lastKnownName, passwordHash, null, -1, credentialVersion + 1, createdAt, now);
	}

	public Account withTotpStep(long step, long now) {
		return new Account(id, lastKnownName, passwordHash, totpSecret, step, credentialVersion, createdAt, now);
	}
}
