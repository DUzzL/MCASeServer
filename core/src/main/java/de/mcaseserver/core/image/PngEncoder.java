package de.mcaseserver.core.image;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Minimal PNG encoder for 8-bit RGBA images, without AWT/ImageIO so it works identically on headless servers. Rows use
 * the "Sub" filter, which compresses map tiles well.
 */
public final class PngEncoder {
	private static final byte[] SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
	private static final int FILTER_SUB = 1;

	private PngEncoder() {
	}

	/** Encodes ARGB pixels (row-major) to PNG bytes. */
	public static byte[] encode(int[] argb, int width, int height) {
		ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, argb.length));
		try {
			encode(argb, width, height, out, Deflater.DEFAULT_COMPRESSION);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return out.toByteArray();
	}

	public static void encode(int[] argb, int width, int height, OutputStream target, int compressionLevel)
			throws IOException {
		if (width <= 0 || height <= 0 || (long) width * height != argb.length) {
			throw new IllegalArgumentException("pixel count does not match " + width + "x" + height);
		}
		DataOutputStream out = new DataOutputStream(target);
		out.write(SIGNATURE);

		ByteArrayOutputStream ihdr = new ByteArrayOutputStream(13);
		DataOutputStream h = new DataOutputStream(ihdr);
		h.writeInt(width);
		h.writeInt(height);
		h.writeByte(8); // bit depth
		h.writeByte(6); // colour type RGBA
		h.writeByte(0); // compression
		h.writeByte(0); // filter method
		h.writeByte(0); // no interlace
		writeChunk(out, "IHDR", ihdr.toByteArray());

		ByteArrayOutputStream idat = new ByteArrayOutputStream(argb.length);
		Deflater deflater = new Deflater(compressionLevel);
		try (DeflaterOutputStream z = new DeflaterOutputStream(idat, deflater, 64 * 1024)) {
			byte[] row = new byte[1 + width * 4];
			row[0] = FILTER_SUB;
			for (int y = 0; y < height; y++) {
				int prevR = 0;
				int prevG = 0;
				int prevB = 0;
				int prevA = 0;
				for (int x = 0; x < width; x++) {
					int p = argb[y * width + x];
					int a = p >>> 24;
					// Fully transparent pixels are normalised so that hidden colour data never leaks into tiles.
					int r = a == 0 ? 0 : (p >>> 16) & 0xFF;
					int g = a == 0 ? 0 : (p >>> 8) & 0xFF;
					int b = a == 0 ? 0 : p & 0xFF;
					int o = 1 + x * 4;
					row[o] = (byte) (r - prevR);
					row[o + 1] = (byte) (g - prevG);
					row[o + 2] = (byte) (b - prevB);
					row[o + 3] = (byte) (a - prevA);
					prevR = r;
					prevG = g;
					prevB = b;
					prevA = a;
				}
				z.write(row);
			}
		} finally {
			deflater.end();
		}
		writeChunk(out, "IDAT", idat.toByteArray());
		writeChunk(out, "IEND", new byte[0]);
		out.flush();
	}

	private static void writeChunk(DataOutputStream out, String type, byte[] data) throws IOException {
		byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
		CRC32 crc = new CRC32();
		crc.update(typeBytes);
		crc.update(data);
		out.writeInt(data.length);
		out.write(typeBytes);
		out.write(data);
		out.writeInt((int) crc.getValue());
	}
}
