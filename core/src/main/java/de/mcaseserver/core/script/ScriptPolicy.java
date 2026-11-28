package de.mcaseserver.core.script;

import java.time.Duration;
import java.util.Objects;

/**
 * Whether scripts may be compiled and run, and the limits that apply to them. Immutable. The switch is always passed
 * explicitly (there is no static or global state); a {@link ScriptEngine} is created from one policy and keeps it for
 * its whole life.
 *
 * <p><b>This is not a sandbox.</b> Enabling scripts allows arbitrary code execution with all rights of the server
 * process by design. The limits below only keep honest mistakes (endless loops, huge texts) from hanging a job.
 *
 * @param enabled       true if scripts may be compiled and run; the default is {@link #off()}
 * @param timeoutPerCall most wall-clock time one script call (one chunk, one hook) may run before it is interrupted
 *                      cooperatively, see {@link ScriptEngine}
 */
public record ScriptPolicy(boolean enabled, Duration timeoutPerCall) {
	/** Longest accepted script text in bytes of UTF-8 (64 KiB). */
	public static final int MAX_SCRIPT_BYTES = 64 * 1024;

	/** Default time limit of one script call. */
	public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(2);

	private static final Duration MIN_TIMEOUT = Duration.ofMillis(1);
	private static final Duration MAX_TIMEOUT = Duration.ofMinutes(10);

	public ScriptPolicy {
		Objects.requireNonNull(timeoutPerCall, "timeoutPerCall");
		if (timeoutPerCall.compareTo(MIN_TIMEOUT) < 0 || timeoutPerCall.compareTo(MAX_TIMEOUT) > 0) {
			throw new IllegalArgumentException("timeout must be between 1 ms and 10 minutes: " + timeoutPerCall);
		}
	}

	/** Scripts are refused everywhere. */
	public static ScriptPolicy off() {
		return new ScriptPolicy(false, DEFAULT_TIMEOUT);
	}

	/** Scripts are allowed, with the default time limit. */
	public static ScriptPolicy on() {
		return new ScriptPolicy(true, DEFAULT_TIMEOUT);
	}

	/** A copy with another time limit per call. */
	public ScriptPolicy withTimeout(Duration timeout) {
		return new ScriptPolicy(enabled, timeout);
	}
}
