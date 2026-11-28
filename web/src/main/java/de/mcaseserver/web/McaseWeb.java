package de.mcaseserver.web;

/**
 * Marker for the web module (HTTP server, auth, jobs). Implementation follows in phase 3.
 */
public final class McaseWeb {
	/** Default panel port; chosen to avoid BlueMap (8100), Dynmap (8123) and squaremap (8080). */
	public static final int DEFAULT_PORT = 8124;

	private McaseWeb() {
	}
}
