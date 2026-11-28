package de.mcaseserver.core.overlay;

/** An overlay definition, its bounds, its data text or an {@code overlays.json} document is invalid. */
public final class OverlayFormatException extends IllegalArgumentException {
	private static final long serialVersionUID = 1L;

	public OverlayFormatException(String message) {
		super(message);
	}
}
