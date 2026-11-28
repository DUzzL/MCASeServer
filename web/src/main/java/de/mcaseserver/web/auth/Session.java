package de.mcaseserver.web.auth;

import java.time.Instant;
import java.util.UUID;

/**
 * Server-side session state. The session id itself is never stored, only its hash (the map key in
 * {@link SessionManager}). Mutable fields are guarded by the session manager's lock.
 */
public final class Session {
	public enum Method {
		PASSWORD, INGAME_TOKEN, SETUP
	}

	private final String key;
	private final UUID account;
	private final long credentialVersion;
	private final Method method;
	private final String csrfToken;
	private final Instant created;
	private final String clientIp;
	private final String userAgent;
	private volatile Instant lastSeen;
	private volatile Instant stepUpUntil;
	private volatile boolean restricted;
	private volatile byte[] pendingTotpSecret;
	private String lastIp;
	private String lastUserAgent;

	Session(String key, UUID account, long credentialVersion, Method method, Instant created, String clientIp,
			String userAgent, boolean restricted) {
		this.key = key;
		this.account = account;
		this.credentialVersion = credentialVersion;
		this.method = method;
		this.csrfToken = SecureTokens.newToken();
		this.created = created;
		this.lastSeen = created;
		this.clientIp = clientIp;
		this.userAgent = userAgent;
		this.stepUpUntil = Instant.EPOCH;
		this.restricted = restricted;
		this.lastIp = clientIp;
		this.lastUserAgent = userAgent;
	}

	/** Records the client of a request; returns true if address or user agent differ from the previous request. */
	synchronized boolean clientChanged(String ip, String userAgent) {
		boolean changed = !java.util.Objects.equals(ip, lastIp) || !java.util.Objects.equals(userAgent, lastUserAgent);
		lastIp = ip;
		lastUserAgent = userAgent;
		return changed;
	}

	/** Hash of the session id; safe to log in shortened form. */
	String key() {
		return key;
	}

	public String logTag() {
		return key.substring(0, 8);
	}

	public UUID account() {
		return account;
	}

	public long credentialVersion() {
		return credentialVersion;
	}

	public Method method() {
		return method;
	}

	public String csrfToken() {
		return csrfToken;
	}

	public Instant created() {
		return created;
	}

	public Instant lastSeen() {
		return lastSeen;
	}

	void touch(Instant now) {
		lastSeen = now;
	}

	public String clientIp() {
		return clientIp;
	}

	public String userAgent() {
		return userAgent;
	}

	public boolean isSteppedUp(Instant now) {
		return now.isBefore(stepUpUntil);
	}

	void stepUpUntil(Instant until) {
		stepUpUntil = until;
	}

	/** A restricted session may only finish mandatory setup (e.g. TOTP enrollment). */
	public boolean restricted() {
		return restricted;
	}

	void unrestrict() {
		restricted = false;
	}

	byte[] pendingTotpSecret() {
		return pendingTotpSecret;
	}

	void pendingTotpSecret(byte[] secret) {
		pendingTotpSecret = secret;
	}
}
