package de.mcaseserver.core.image;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

class PngEncoderTest {

	@Property(tries = 60, seed = "7")
	void decodesWithImageIo(@ForAll @IntRange(min = 1, max = 40) int width, @ForAll @IntRange(min = 1, max = 40) int height,
			@ForAll long seed) throws IOException {
		java.util.Random random = new java.util.Random(seed);
		int[] argb = new int[width * height];
		for (int i = 0; i < argb.length; i++) {
			int alpha = random.nextInt(3) == 0 ? 0 : 0xFF;
			argb[i] = alpha == 0 ? 0 : (alpha << 24) | random.nextInt(0x1000000);
		}
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(PngEncoder.encode(argb, width, height)));
		assertEquals(width, image.getWidth());
		assertEquals(height, image.getHeight());
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				int expected = argb[y * width + x];
				int actual = image.getRGB(x, y);
				if ((expected >>> 24) == 0) {
					assertEquals(0, actual >>> 24, "alpha at " + x + "," + y);
				} else {
					assertEquals(expected, actual, "pixel at " + x + "," + y);
				}
			}
		}
	}

	@Test
	void rejectsMismatchedDimensions() {
		assertThrows(IllegalArgumentException.class, () -> PngEncoder.encode(new int[10], 3, 3));
		assertThrows(IllegalArgumentException.class, () -> PngEncoder.encode(new int[0], 0, 0));
	}

	@Test
	void transparentPixelsCarryNoColour() throws IOException {
		int[] argb = {0x00FF0000, 0xFF00FF00};
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(PngEncoder.encode(argb, 2, 1)));
		assertEquals(0, image.getRGB(0, 0));
		assertEquals(0xFF00FF00, image.getRGB(1, 0));
	}
}
