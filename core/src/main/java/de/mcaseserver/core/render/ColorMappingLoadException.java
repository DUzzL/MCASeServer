package de.mcaseserver.core.render;

/**
 * A bundled colour table could not be loaded (missing, unreadable or invalid resource). This is an installation or
 * build error, not a chunk problem: the region renderer never turns it into a corrupted-chunk marker.
 */
public final class ColorMappingLoadException extends RuntimeException {
	private static final long serialVersionUID = 1L;

	public ColorMappingLoadException(String message) {
		super(message);
	}

	public ColorMappingLoadException(String message, Throwable cause) {
		super(message, cause);
	}
}
