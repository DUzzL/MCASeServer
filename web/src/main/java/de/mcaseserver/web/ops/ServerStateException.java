package de.mcaseserver.web.ops;

/**
 * Normal server operation could not be restored after a world write (e.g. autosave stayed off). The message is
 * user-facing and tells the operator what to do.
 */
public final class ServerStateException extends Exception {
	private static final long serialVersionUID = 1L;

	public ServerStateException(String message, Throwable cause) {
		super(message, cause);
	}
}
