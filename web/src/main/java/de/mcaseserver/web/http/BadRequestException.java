package de.mcaseserver.web.http;

/** Thrown by handlers for malformed client input; answered with 400 and not logged as a server error. */
public class BadRequestException extends Exception {
	private static final long serialVersionUID = 1L;

	public BadRequestException(String message) {
		super(message, null, false, false);
	}
}
