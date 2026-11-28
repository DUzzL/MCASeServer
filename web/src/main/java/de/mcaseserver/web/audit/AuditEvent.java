package de.mcaseserver.web.audit;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * One audit log entry. All strings are untrusted and are sanitized by {@link AuditLog} when written; {@code null}
 * fields are omitted from the output line.
 *
 * @param type        event type such as {@code login.success} or {@code session.revoked}
 * @param account     account UUID, or {@code null} if unknown (for example a failed login for an unknown name)
 * @param accountName last known Minecraft name or the name that was submitted
 * @param clientIp    effective client address
 * @param proxyChain  forwarded chain as received from a trusted proxy (joined by the caller), may be {@code null}
 * @param userAgent   {@code User-Agent} header (capped at {@link AuditLog#MAX_USER_AGENT_CHARS} characters)
 * @param sessionTag  shortened hash of the session id, never the id itself
 * @param details     additional fields (dimension, region count, reason, ...); values of keys that look like
 *                    secrets are replaced by {@link AuditLog#REDACTED}
 * @param result      outcome such as {@code ok}, {@code denied} or {@code failed}
 */
public record AuditEvent(String type, UUID account, String accountName, String clientIp, String proxyChain,
		String userAgent, String sessionTag, Map<String, String> details, String result) {

	public AuditEvent {
		if (type == null || type.isEmpty()) {
			throw new IllegalArgumentException("type must not be empty");
		}
		details = details == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(details));
	}

	/** Creates an event with only a type, an account and a result. */
	public static AuditEvent of(String type, UUID account, String accountName, String result) {
		return new AuditEvent(type, account, accountName, null, null, null, null, Map.of(), result);
	}
}
