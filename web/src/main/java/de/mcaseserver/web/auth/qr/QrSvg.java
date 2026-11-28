package de.mcaseserver.web.auth.qr;

/**
 * Renders QR codes as minimal, self-contained SVG documents (used for TOTP setup {@code otpauth://} URIs).
 *
 * <p>The output contains no scripts, no external references and no {@code style} attributes, so it is safe to
 * inline into a page that enforces a strict Content-Security-Policy. All colors are set via {@code fill}
 * attributes (black modules on a white background).</p>
 */
public final class QrSvg {
	/** Largest accepted quiet-zone width in modules; the QR standard asks for 4. */
	public static final int MAX_BORDER = 32;

	private QrSvg() {
	}

	/**
	 * Encodes {@code text} with error correction level MEDIUM and renders it as SVG.
	 *
	 * @param text   payload, encoded as UTF-8 (or a denser mode if possible)
	 * @param border quiet-zone width in modules, 0 to {@value #MAX_BORDER}
	 * @return SVG markup without XML declaration
	 * @throws IllegalArgumentException if {@code border} is out of range, or the text does not fit into
	 *                                  the largest QR code version
	 */
	public static String toSvg(String text, int border) {
		if (text == null) {
			throw new IllegalArgumentException("text must not be null");
		}
		if (border < 0 || border > MAX_BORDER) {
			throw new IllegalArgumentException("border out of range: " + border);
		}
		QrCode qr = QrCode.encodeText(text, QrCode.Ecc.MEDIUM);
		int dim = qr.size + border * 2;
		StringBuilder path = new StringBuilder();
		for (int y = 0; y < qr.size; y++) {
			int x = 0;
			while (x < qr.size) {
				if (!qr.getModule(x, y)) {
					x++;
					continue;
				}
				int start = x;
				while (x < qr.size && qr.getModule(x, y)) {
					x++;
				}
				// One horizontal run of dark modules as a closed rectangle.
				path.append('M').append(start + border).append(' ').append(y + border)
					.append('h').append(x - start).append("v1h-").append(x - start).append('z');
			}
		}
		return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " + dim + ' ' + dim
			+ "\" shape-rendering=\"crispEdges\">"
			+ "<rect width=\"" + dim + "\" height=\"" + dim + "\" fill=\"#ffffff\"/>"
			+ "<path fill=\"#000000\" d=\"" + path + "\"/></svg>";
	}
}
