package de.mcaseserver.web.auth;

import java.util.Map;
import java.util.UUID;

/** Receives security events for the audit log. Implementations must not throw and must not block for long. */
@FunctionalInterface
public interface AuthEventSink {
	/**
	 * Records one event.
	 *
	 * @param type       event type, e.g. {@code login.failure}
	 * @param account    affected account or {@code null}
	 * @param name       submitted or known player name, may be {@code null}
	 * @param client     requesting client or {@code null} for console/in-game actions
	 * @param sessionTag short session tag or {@code null}
	 * @param details    additional non-secret details
	 */
	void emit(String type, UUID account, String name, ClientInfo client, String sessionTag, Map<String, String> details);

	AuthEventSink NONE = (type, account, name, client, sessionTag, details) -> {
	};
}
