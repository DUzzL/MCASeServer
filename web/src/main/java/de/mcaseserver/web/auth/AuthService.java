package de.mcaseserver.web.auth;

import de.mcaseserver.web.ServerBridge;
import de.mcaseserver.web.auth.OpSnapshot.Op;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Authentication and authorization decisions for the panel. Every method is safe to call from web worker threads;
 * methods that hash passwords block for the duration of an Argon2id computation.
 *
 * <p>Uniformity: all login failures return the same public error code and cost one full password hash, whether the
 * name is unknown, not an operator, has no password, the password is wrong or the TOTP code is wrong.
 */
public final class AuthService {
	/** Public error codes (sent to the browser). */
	public static final String LOGIN_FAILED = "login_failed";
	public static final String RATE_LIMITED = "rate_limited";
	public static final String BUSY = "busy";
	public static final String TOKEN_INVALID = "token_invalid";
	public static final String STEP_UP_FAILED = "step_up_failed";

	private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_]{1,16}$");
	private static final String TOTP_ISSUER = "MCASeServer";

	/** Behaviour switches from the configuration. */
	public record Settings(int minPermissionLevel, boolean requireTotp, boolean allowIngameTokenLogin,
			Duration stepUpDuration, Duration setupTokenTtl, Duration loginTokenTtl) {
	}

	/** Result of an operation that may create a session. */
	public sealed interface Outcome {
		record Success(SessionManager.Issued issued, boolean totpEnrollmentRequired) implements Outcome {
		}

		record Failure(String code, int httpStatus, Duration retryAfter) implements Outcome {
		}
	}

	/** TOTP enrollment data shown once to the user. */
	public record TotpEnrollment(String secretBase32, String otpauthUri) {
	}

	private final Clock clock;
	private final Settings settings;
	private final AccountStore accounts;
	private final SessionManager sessions;
	private final OneTimeTokens tokens;
	private final PasswordHasher hasher;
	private final RateLimiter limiter;
	private final ServerBridge bridge;
	private final AuthEventSink events;

	public AuthService(Clock clock, Settings settings, AccountStore accounts, SessionManager sessions,
			OneTimeTokens tokens, PasswordHasher hasher, RateLimiter limiter, ServerBridge bridge,
			AuthEventSink events) {
		this.clock = clock;
		this.settings = settings;
		this.accounts = accounts;
		this.sessions = sessions;
		this.tokens = tokens;
		this.hasher = hasher;
		this.limiter = limiter;
		this.bridge = bridge;
		this.events = events;
	}

	public Settings settings() {
		return settings;
	}

	// ------------------------------------------------------------------ login

	public Outcome login(String name, String password, String totpCode, ClientInfo client) {
		String submitted = name != null && NAME.matcher(name).matches() ? name : null;
		Duration wait = limiter.tryAcquire(client.ip(), submitted);
		if (!wait.isZero()) {
			events.emit("login.rate_limited", null, submitted, client, null, Map.of());
			return new Outcome.Failure(RATE_LIMITED, 429, wait);
		}
		Op op = submitted == null ? null : bridge.ops().byName(submitted);
		Account account = op == null ? null : accounts.get(op.id());
		String reason = null;
		try {
			if (op == null || op.level() < settings.minPermissionLevel()) {
				reason = op == null ? "unknown_or_not_op" : "permission_level";
				hasher.verifyDummy(password);
			} else if (account == null || !account.hasPassword()) {
				reason = "no_password";
				hasher.verifyDummy(password);
			} else if (password == null || password.length() > PasswordHasher.MAX_PASSWORD_LENGTH * 2) {
				reason = "bad_password";
				hasher.verifyDummy("");
			} else if (!hasher.verify(password, account.passwordHash())) {
				reason = "bad_password";
			}
		} catch (PasswordHasher.BusyException e) {
			events.emit("login.busy", null, submitted, client, null, Map.of());
			return new Outcome.Failure(BUSY, 503, Duration.ofSeconds(5));
		}
		long matchedStep = -1;
		if (reason == null) {
			if (account.totpEnabled()) {
				matchedStep = Totp.verify(Totp.fromBase32(account.totpSecret()), totpCode, nowStep(),
						account.totpLastStep());
				if (matchedStep < 0) {
					reason = "bad_totp";
				}
			} else if (settings.requireTotp()) {
				reason = "totp_required_not_enrolled";
			}
		}
		if (reason != null) {
			limiter.recordFailure(client.ip(), submitted);
			events.emit("login.failure", op == null ? null : op.id(), submitted, client, null, Map.of("reason", reason));
			return new Outcome.Failure(LOGIN_FAILED, 401, Duration.ZERO);
		}
		limiter.recordSuccess(client.ip(), submitted);
		try {
			if (matchedStep >= 0) {
				long step = matchedStep;
				account = accounts.update(op.id(), a -> a.withTotpStep(step, now()));
			}
			if (hasher.needsRehash(account.passwordHash())) {
				String rehash = hasher.hash(password);
				account = accounts.update(op.id(), a -> a.withRehashedPassword(rehash, now()));
			}
		} catch (IOException e) {
			events.emit("login.store_error", op.id(), op.name(), client, null, Map.of("error", e.getClass().getSimpleName()));
			return new Outcome.Failure(BUSY, 503, Duration.ofSeconds(5));
		} catch (PasswordHasher.BusyException e) {
			// Rehash is opportunistic; continue with the old hash.
		}
		SessionManager.Issued issued = sessions.create(op.id(), account.credentialVersion(), Session.Method.PASSWORD,
				client.ip(), client.userAgent(), false);
		events.emit("login.success", op.id(), op.name(), client, issued.session().logTag(), Map.of("method", "password"));
		notifyOwner(op.id(), "Neue Anmeldung im MCASeServer-Panel von " + client.ip() + ".");
		return new Outcome.Success(issued, false);
	}

	// ------------------------------------------------------------------ setup and token login

	/** Sets a password with a setup token from {@code /mcaseserver setup}. */
	public Outcome setup(String token, String newPassword, ClientInfo client) {
		Duration wait = limiter.tryAcquire(client.ip(), null);
		if (!wait.isZero()) {
			return new Outcome.Failure(RATE_LIMITED, 429, wait);
		}
		UUID player = tokens.peek(token, OneTimeTokens.Kind.SETUP);
		Op op = player == null ? null : bridge.ops().get(player);
		if (op == null || op.level() < settings.minPermissionLevel()) {
			events.emit("setup.failure", player, null, client, null, Map.of("reason", player == null ? "token" : "not_op"));
			return new Outcome.Failure(TOKEN_INVALID, 400, Duration.ZERO);
		}
		String policy = PasswordHasher.checkPolicy(newPassword, op.name());
		if (policy != null) {
			// Token is not consumed, the user can retry with a better password.
			return new Outcome.Failure(policy, 400, Duration.ZERO);
		}
		if (tokens.consume(token, OneTimeTokens.Kind.SETUP) == null) {
			return new Outcome.Failure(TOKEN_INVALID, 400, Duration.ZERO);
		}
		Account account;
		try {
			String hash = hasher.hash(newPassword);
			long now = now();
			account = accounts.update(player, a -> (a == null ? Account.create(player, op.name(), now) : a)
					.withPassword(hash, op.name(), now));
		} catch (PasswordHasher.BusyException e) {
			return new Outcome.Failure(BUSY, 503, Duration.ofSeconds(5));
		} catch (IOException e) {
			events.emit("setup.store_error", player, op.name(), client, null, Map.of("error", e.getClass().getSimpleName()));
			return new Outcome.Failure(BUSY, 503, Duration.ofSeconds(5));
		}
		int revoked = sessions.revokeAccount(player);
		boolean enroll = settings.requireTotp() && !account.totpEnabled();
		SessionManager.Issued issued = sessions.create(player, account.credentialVersion(), Session.Method.SETUP,
				client.ip(), client.userAgent(), enroll);
		events.emit("setup.success", player, op.name(), client, issued.session().logTag(),
				Map.of("revokedSessions", Integer.toString(revoked)));
		notifyOwner(player, "Für dein Konto wurde soeben ein Panel-Passwort gesetzt (von " + client.ip()
				+ "). Warst du das nicht, sofort einen Admin informieren.");
		return new Outcome.Success(issued, enroll);
	}

	/** Logs in with a one-time token from {@code /mcaseserver login}. */
	public Outcome tokenLogin(String token, ClientInfo client) {
		if (!settings.allowIngameTokenLogin()) {
			return new Outcome.Failure(TOKEN_INVALID, 400, Duration.ZERO);
		}
		Duration wait = limiter.tryAcquire(client.ip(), null);
		if (!wait.isZero()) {
			return new Outcome.Failure(RATE_LIMITED, 429, wait);
		}
		UUID player = tokens.consume(token, OneTimeTokens.Kind.LOGIN);
		Op op = player == null ? null : bridge.ops().get(player);
		if (op == null || op.level() < settings.minPermissionLevel()) {
			events.emit("token_login.failure", player, null, client, null, Map.of());
			return new Outcome.Failure(TOKEN_INVALID, 400, Duration.ZERO);
		}
		Account account = accounts.get(player);
		if (account == null) {
			try {
				account = accounts.update(player, a -> a == null ? Account.create(player, op.name(), now()) : a);
			} catch (IOException e) {
				return new Outcome.Failure(BUSY, 503, Duration.ofSeconds(5));
			}
		}
		boolean enroll = settings.requireTotp() && !account.totpEnabled();
		SessionManager.Issued issued = sessions.create(player, account.credentialVersion(),
				Session.Method.INGAME_TOKEN, client.ip(), client.userAgent(), enroll);
		events.emit("login.success", player, op.name(), client, issued.session().logTag(), Map.of("method", "ingame_token"));
		notifyOwner(player, "Einmal-Login im MCASeServer-Panel eingelöst von " + client.ip() + ".");
		return new Outcome.Success(issued, enroll);
	}

	// ------------------------------------------------------------------ per-request authorization

	/**
	 * Checks that a session still belongs to a current operator with sufficient level and unchanged credentials.
	 * Revokes the session and returns false otherwise.
	 */
	public boolean authorize(Session session, ClientInfo client) {
		Account account = accounts.get(session.account());
		boolean ok = account != null && account.credentialVersion() == session.credentialVersion()
				&& bridge.ops().isAuthorized(session.account(), settings.minPermissionLevel());
		if (ok && client != null && session.clientChanged(client.ip(), client.userAgent())) {
			// Sessions are not bound to an IP (mobile networks), but every change of address or browser is audited.
			events.emit("session.client_changed", session.account(), null, client, session.logTag(), Map.of());
		}
		if (!ok) {
			sessions.revoke(session);
			events.emit("session.revoked", session.account(), null, client, session.logTag(),
					Map.of("reason", account == null ? "account_removed"
							: account.credentialVersion() != session.credentialVersion() ? "credentials_changed" : "op_lost"));
		}
		return ok;
	}

	/** Revokes sessions and tokens of accounts that are no longer authorized. Call whenever the OP list changes. */
	public void onOpsChanged(OpSnapshot snapshot) {
		for (Session session : sessions.list()) {
			if (!snapshot.isAuthorized(session.account(), settings.minPermissionLevel())) {
				sessions.revoke(session);
				tokens.revoke(session.account());
				events.emit("session.revoked", session.account(), null, null, session.logTag(), Map.of("reason", "op_lost"));
			}
		}
	}

	// ------------------------------------------------------------------ step-up and account management

	/** Re-authenticates for a destructive action. Requires a password (and TOTP if enabled). */
	public Outcome stepUp(Session session, String password, String totpCode, ClientInfo client) {
		Op op = bridge.ops().get(session.account());
		String name = op == null ? null : op.name();
		// Separate key and no global name block: strangers must not lock out an operator's confirmations.
		String key = "step-up:" + session.account();
		Duration wait = limiter.tryAcquire(client.ip(), key, false);
		if (!wait.isZero()) {
			return new Outcome.Failure(RATE_LIMITED, 429, wait);
		}
		Account account = accounts.get(session.account());
		boolean ok;
		try {
			if (account == null || !account.hasPassword()) {
				hasher.verifyDummy(password);
				ok = false;
			} else {
				ok = password != null && password.length() <= PasswordHasher.MAX_PASSWORD_LENGTH * 2
						&& hasher.verify(password, account.passwordHash());
			}
		} catch (PasswordHasher.BusyException e) {
			return new Outcome.Failure(BUSY, 503, Duration.ofSeconds(5));
		}
		long step = -1;
		if (ok && account.totpEnabled()) {
			step = Totp.verify(Totp.fromBase32(account.totpSecret()), totpCode, nowStep(), account.totpLastStep());
			ok = step >= 0;
		}
		if (!ok) {
			limiter.recordFailure(client.ip(), key, false);
			events.emit("stepup.failure", session.account(), name, client, session.logTag(), Map.of());
			return new Outcome.Failure(STEP_UP_FAILED, 403, Duration.ZERO);
		}
		if (step >= 0) {
			long matched = step;
			try {
				accounts.update(session.account(), a -> a.withTotpStep(matched, now()));
			} catch (IOException e) {
				return new Outcome.Failure(BUSY, 503, Duration.ofSeconds(5));
			}
		}
		limiter.recordSuccess(client.ip(), key);
		sessions.stepUp(session, settings.stepUpDuration());
		events.emit("stepup.success", session.account(), name, client, session.logTag(), Map.of());
		return new Outcome.Success(null, false);
	}

	/** Changes the password; all sessions of the account are revoked and a fresh session is returned. */
	public Outcome changePassword(Session session, String currentPassword, String newPassword, String totpCode,
			ClientInfo client) {
		Op op = bridge.ops().get(session.account());
		if (op == null) {
			return new Outcome.Failure(LOGIN_FAILED, 401, Duration.ZERO);
		}
		Account account = accounts.get(session.account());
		if (account != null && account.hasPassword()) {
			Outcome verified = stepUp(session, currentPassword, totpCode, client);
			if (verified instanceof Outcome.Failure f) {
				return f;
			}
		} else if (session.method() != Session.Method.INGAME_TOKEN) {
			return new Outcome.Failure(STEP_UP_FAILED, 403, Duration.ZERO);
		}
		String policy = PasswordHasher.checkPolicy(newPassword, op.name());
		if (policy != null) {
			return new Outcome.Failure(policy, 400, Duration.ZERO);
		}
		Account updated;
		try {
			String hash = hasher.hash(newPassword);
			long now = now();
			updated = accounts.update(session.account(), a -> (a == null ? Account.create(op.id(), op.name(), now) : a)
					.withPassword(hash, op.name(), now));
		} catch (PasswordHasher.BusyException | IOException e) {
			return new Outcome.Failure(BUSY, 503, Duration.ofSeconds(5));
		}
		sessions.revokeAccount(session.account());
		SessionManager.Issued issued = sessions.create(session.account(), updated.credentialVersion(),
				Session.Method.PASSWORD, client.ip(), client.userAgent(), false);
		events.emit("password.changed", session.account(), op.name(), client, issued.session().logTag(), Map.of());
		notifyOwner(session.account(), "Dein Panel-Passwort wurde geändert (von " + client.ip()
				+ "). Alle anderen Sessions wurden beendet.");
		return new Outcome.Success(issued, false);
	}

	/** Starts TOTP enrollment; the secret is kept in the session until confirmed. */
	public TotpEnrollment beginTotp(Session session) {
		Account account = accounts.get(session.account());
		Op op = bridge.ops().get(session.account());
		if (account == null || account.totpEnabled() || op == null) {
			return null;
		}
		byte[] secret = Totp.newSecret();
		session.pendingTotpSecret(secret);
		return new TotpEnrollment(Totp.base32(secret), Totp.uri(TOTP_ISSUER, op.name(), secret));
	}

	/**
	 * Confirms TOTP enrollment with a code. On success all other sessions are revoked and a fresh, unrestricted
	 * session is returned (credentials changed).
	 */
	public Outcome confirmTotp(Session session, String code, ClientInfo client) {
		byte[] secret = session.pendingTotpSecret();
		if (secret == null) {
			return new Outcome.Failure("totp_not_started", 400, Duration.ZERO);
		}
		Duration wait = limiter.tryAcquire(client.ip(), null);
		if (!wait.isZero()) {
			return new Outcome.Failure(RATE_LIMITED, 429, wait);
		}
		long step = Totp.verify(secret, code, nowStep(), -1);
		if (step < 0) {
			return new Outcome.Failure("totp_invalid", 400, Duration.ZERO);
		}
		Account updated;
		try {
			updated = accounts.update(session.account(), a -> a == null ? null : a.withTotp(Totp.base32(secret), step, now()));
		} catch (IOException e) {
			return new Outcome.Failure(BUSY, 503, Duration.ofSeconds(5));
		}
		if (updated == null) {
			return new Outcome.Failure(LOGIN_FAILED, 401, Duration.ZERO);
		}
		session.pendingTotpSecret(null);
		sessions.revokeAccount(session.account());
		SessionManager.Issued issued = sessions.create(session.account(), updated.credentialVersion(), session.method(),
				client.ip(), client.userAgent(), false);
		events.emit("totp.enabled", session.account(), updated.lastKnownName(), client, issued.session().logTag(), Map.of());
		notifyOwner(session.account(), "Zwei-Faktor-Anmeldung (TOTP) für dein Panel-Konto wurde aktiviert.");
		return new Outcome.Success(issued, false);
	}

	public void logout(Session session, ClientInfo client) {
		sessions.revoke(session);
		events.emit("logout", session.account(), null, client, session.logTag(), Map.of());
	}

	// ------------------------------------------------------------------ console / in-game administration

	public String issueSetupToken(UUID player, String issuedBy) {
		String token = tokens.issue(player, OneTimeTokens.Kind.SETUP, settings.setupTokenTtl());
		events.emit("setup.token_issued", player, null, null, null, Map.of("issuedBy", issuedBy));
		return token;
	}

	public String issueLoginToken(UUID player) {
		String token = tokens.issue(player, OneTimeTokens.Kind.LOGIN, settings.loginTokenTtl());
		events.emit("login.token_issued", player, null, null, null, Map.of());
		return token;
	}

	public int revokeSessions(UUID player, String by) {
		int count = sessions.revokeAccount(player);
		events.emit("sessions.revoked_by_admin", player, null, null, null, Map.of("by", by, "count", Integer.toString(count)));
		return count;
	}

	public int revokeAllSessions(String by) {
		int count = sessions.revokeAll();
		events.emit("sessions.revoked_all", null, null, null, null, Map.of("by", by, "count", Integer.toString(count)));
		return count;
	}

	public boolean resetTotp(UUID player, String by) throws IOException {
		Account updated = accounts.update(player, a -> a == null ? null : a.withoutTotp(now()));
		sessions.revokeAccount(player);
		events.emit("totp.reset", player, null, null, null, Map.of("by", by));
		notifyOwner(player, "Die Zwei-Faktor-Anmeldung deines Panel-Kontos wurde von " + by + " zurückgesetzt.");
		return updated != null;
	}

	public boolean removeAccount(UUID player, String by) throws IOException {
		boolean existed = accounts.get(player) != null;
		accounts.update(player, a -> null);
		sessions.revokeAccount(player);
		tokens.revoke(player);
		events.emit("account.removed", player, null, null, null, Map.of("by", by));
		return existed;
	}

	public Account account(UUID player) {
		return accounts.get(player);
	}

	public SessionManager sessions() {
		return sessions;
	}

	/** Private in-game notice to the account owner if online; never throws. */
	private void notifyOwner(UUID player, String message) {
		try {
			bridge.notifyPlayer(player, "[MCASeServer] " + message);
		} catch (RuntimeException e) {
			events.emit("notify.failed", player, null, null, null, Map.of("error", e.getClass().getSimpleName()));
		}
	}

	private long now() {
		return clock.instant().getEpochSecond();
	}

	private long nowStep() {
		return Totp.stepAt(now());
	}
}
