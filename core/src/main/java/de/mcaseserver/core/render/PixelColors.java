package de.mcaseserver.core.render;

/**
 * ARGB colour arithmetic of the map renderer.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.ui.Color), MIT License.
 */
final class PixelColors {
	private PixelColors() {
	}

	/** Adds {@code amount} to each colour channel, clamped to 0..255; alpha is kept. */
	static int shade(int color, int amount) {
		int a = (color >> 24) & 0xFF;
		int r = (color >> 16) & 0xFF;
		int g = (color >> 8) & 0xFF;
		int b = color & 0xFF;

		int r2 = clampByte(r + amount) << 16;
		int g2 = clampByte(g + amount) << 8;
		int b2 = clampByte(b + amount);
		return a << 24 | r2 | g2 | b2;
	}

	private static int clampByte(int b) {
		if (b < 0) {
			return 0;
		}
		return Math.min(b, 255);
	}

	/** Linear blend of two colours; {@code ratio} 0 yields {@code color}, 1 yields {@code other}. */
	static int blend(int color, int other, float ratio) {
		float r = ratio;
		if (r > 1) {
			r = 1;
		} else if (r < 0) {
			r = 0;
		}

		float iRatio = 1.0f - r;

		int aA = color >> 24 & 0xFF;
		int aR = color >> 16 & 0xFF;
		int aG = color >> 8 & 0xFF;
		int aB = color & 0xFF;

		int bA = other >> 24 & 0xFF;
		int bR = other >> 16 & 0xFF;
		int bG = other >> 8 & 0xFF;
		int bB = other & 0xFF;

		int a = (int) (aA * iRatio + bA * r);
		int red = (int) (aR * iRatio + bR * r);
		int g = (int) (aG * iRatio + bG * r);
		int b = (int) (aB * iRatio + bB * r);

		return a << 24 | red << 16 | g << 8 | b;
	}
}
