package de.mcaseserver.web.api;

import de.mcaseserver.core.script.ScriptEngine;
import de.mcaseserver.core.script.ScriptPolicy;
import de.mcaseserver.web.auth.AuthEventSink;
import de.mcaseserver.web.auth.ClientInfo;
import de.mcaseserver.web.auth.Session;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Map;

/**
 * Gate for Groovy scripts (filters and field changes). Scripts are arbitrary code on the server, so they need
 * {@code features.unsafeScripts: true} in the configuration AND a password confirmation of this session within the
 * step-up window ({@code POST /api/auth/step-up}). Every use is audited with the SHA-256 of the text, and the text is
 * kept under {@code mcaseserver/scripts/<sha256>.txt}.
 */
public final class ScriptAccess {
	/** Error codes for requests that contain scripts but may not run them. */
	static final String DISABLED = "scripts_disabled";
	static final String STEP_UP = "scripts_require_step_up";

	private final ScriptEngine engine;
	private final Clock clock;
	private final Path archive;
	private final AuthEventSink events;

	/**
	 * Creates the gate.
	 *
	 * @param enabled value of {@code features.unsafeScripts}
	 */
	public ScriptAccess(boolean enabled, Clock clock, Path archive, AuthEventSink events) {
		this.engine = enabled ? new ScriptEngine(ScriptPolicy.on()) : null;
		this.clock = clock;
		this.archive = archive;
		this.events = events;
	}

	/** Disabled gate (tests, or scripts off). */
	public static ScriptAccess off() {
		return new ScriptAccess(false, Clock.systemUTC(), null, AuthEventSink.NONE);
	}

	boolean enabled() {
		return engine != null;
	}

	/** The engine for this session, or null if scripts are off or the session did not confirm its password recently. */
	ScriptEngine forSession(Session session) {
		return engine != null && session != null && session.isSteppedUp(clock.instant()) ? engine : null;
	}

	/** The error code for a request whose text contains a script that was refused. */
	String refusal() {
		return engine == null ? DISABLED : STEP_UP;
	}

	/** True if a parser error was caused by a refused script. */
	static boolean isScriptRefusal(String detail) {
		return detail != null && detail.contains("scripts disabled");
	}

	/** Records a script use: audit event with hash, and a copy of the text for later review. */
	void audit(Session session, String name, ClientInfo client, String kind, String text) {
		String hash = sha256(text);
		if (archive != null) {
			try {
				Files.createDirectories(archive);
				Path file = archive.resolve(hash + ".txt");
				if (!Files.exists(file)) {
					Files.writeString(file, text, StandardCharsets.UTF_8);
				}
			} catch (IOException e) {
				// The audit line still carries the hash.
			}
		}
		events.emit("script.used", session.account(), name, client, session.logTag(),
				Map.of("kind", kind, "sha256", hash, "length", Integer.toString(text.length())));
	}

	private static String sha256(String text) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
					.digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
