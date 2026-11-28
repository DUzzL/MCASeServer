package de.mcaseserver.web.ops;

/** The safe state for a world write could not be established; nothing was written. The message is user-facing. */
public final class MaintenanceException extends Exception {
	private static final long serialVersionUID = 1L;

	public MaintenanceException(String message) {
		super(message);
	}
}
