package de.mcaseserver.core.image;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class StreamingPngWriterTest {
	@SuppressWarnings("ArrayRecordComponent")
	private record Chunk(String type, byte[] data) {
	}

	/** Walks the chunks of a PNG and checks signature, length fields and CRCs by hand (ImageIO may skip the CRC). */
	private static List<Chunk> chunks(byte[] png) throws IOException {
		DataInputStream in = new DataInputStream(new ByteArrayInputStream(png));
		byte[] signature = new byte[8];
		in.readFully(signature);
		assertArrayEquals(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}, signature);
		List<Chunk> result = new ArrayList<>();
		while (in.available() > 0) {
			int length = in.readInt();
			assertTrue(length >= 0 && length <= in.available() - 8, "chunk length " + length);
			byte[] type = new byte[4];
			in.readFully(type);
			byte[] data = new byte[length];
			in.readFully(data);
			int crc = in.readInt();
			CRC32 check = new CRC32();
			check.update(type);
			check.update(data);
			assertEquals((int) check.getValue(), crc, "CRC of " + new String(type, java.nio.charset.StandardCharsets.US_ASCII));
			result.add(new Chunk(new String(type, java.nio.charset.StandardCharsets.US_ASCII), data));
		}
		return result;
	}

	private static byte[] write(int[] pixels, int width, int height) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (StreamingPngWriter writer = new StreamingPngWriter(out, width, height, Deflater.DEFAULT_COMPRESSION)) {
			writer.writeRows(pixels, 0, height);
			writer.finish();
		}
		return out.toByteArray();
	}

	private static int[] randomPixels(int width, int height, long seed, boolean opaque) {
		Random random = new Random(seed);
		int[] pixels = new int[width * height];
		for (int i = 0; i < pixels.length; i++) {
			pixels[i] = random.nextInt();
			if (opaque) {
				pixels[i] |= 0xFF000000;
			}
		}
		return pixels;
	}

	private static int[] decode(byte[] png) throws IOException {
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
		return image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
	}

	/** What a pixel looks like after writing: fully transparent pixels lose their colour. */
	private static int[] normalized(int[] pixels) {
		int[] result = pixels.clone();
		for (int i = 0; i < result.length; i++) {
			if (result[i] >>> 24 == 0) {
				result[i] = 0;
			}
		}
		return result;
	}

	@Test
	void smallImagesDecodeWithImageIo() throws IOException {
		for (int[] size : new int[][] {{1, 1}, {1, 7}, {7, 1}, {5, 3}, {32, 32}, {100, 17}}) {
			int[] pixels = randomPixels(size[0], size[1], size[0] * 31L + size[1], false);
			byte[] png = write(pixels, size[0], size[1]);
			BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
			assertEquals(size[0], image.getWidth());
			assertEquals(size[1], image.getHeight());
			assertEquals(BufferedImage.TYPE_4BYTE_ABGR, image.getType());
			assertArrayEquals(normalized(pixels), decode(png), size[0] + "x" + size[1]);
		}
	}

	@Test
	void sameImageAsThePngEncoder() throws IOException {
		int[] pixels = randomPixels(64, 48, 5, false);
		assertArrayEquals(decode(PngEncoder.encode(pixels, 64, 48)), decode(write(pixels, 64, 48)));
	}

	@Test
	void chunkStructureAndCrcs() throws IOException {
		// incompressible data of about 480 KiB so that the compressed stream needs many IDAT chunks
		int width = 400;
		int height = 300;
		byte[] png = write(randomPixels(width, height, 99, false), width, height);
		List<Chunk> chunks = chunks(png);
		assertEquals("IHDR", chunks.getFirst().type());
		assertEquals("IEND", chunks.getLast().type());
		assertEquals(0, chunks.getLast().data().length);
		byte[] ihdr = chunks.getFirst().data();
		assertEquals(13, ihdr.length);
		assertEquals(width, java.nio.ByteBuffer.wrap(ihdr).getInt(0));
		assertEquals(height, java.nio.ByteBuffer.wrap(ihdr).getInt(4));
		assertEquals(8, ihdr[8]);
		assertEquals(6, ihdr[9]);
		assertEquals(0, ihdr[10] | ihdr[11] | ihdr[12]);

		ByteArrayOutputStream zlib = new ByteArrayOutputStream();
		int idatCount = 0;
		for (int i = 1; i < chunks.size() - 1; i++) {
			assertEquals("IDAT", chunks.get(i).type(), "only IDAT between IHDR and IEND");
			assertTrue(chunks.get(i).data().length <= StreamingPngWriter.IDAT_BYTES);
			assertTrue(chunks.get(i).data().length > 0);
			zlib.writeBytes(chunks.get(i).data());
			idatCount++;
		}
		assertTrue(idatCount > 5, "idat chunks: " + idatCount);
		assertEquals((1 + 4 * width) * height, inflatedLength(zlib.toByteArray()));
		assertEquals(width * height, decode(png).length);
	}

	private static int inflatedLength(byte[] zlib) {
		Inflater inflater = new Inflater();
		try {
			inflater.setInput(zlib);
			byte[] buffer = new byte[65536];
			int total = 0;
			while (!inflater.finished()) {
				int n = inflater.inflate(buffer);
				if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
					throw new AssertionError("zlib stream is incomplete");
				}
				total += n;
			}
			assertEquals(0, inflater.getRemaining(), "no data after the zlib stream");
			return total;
		} catch (DataFormatException e) {
			throw new AssertionError(e);
		} finally {
			inflater.end();
		}
	}

	@Test
	void largeImageStreamsRowByRow() throws IOException {
		int width = 1500;
		int height = 1200;
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		int[] row = new int[width];
		try (StreamingPngWriter writer = new StreamingPngWriter(out, width, height, 1)) {
			for (int y = 0; y < height; y++) {
				for (int x = 0; x < width; x++) {
					row[x] = 0xFF000000 | ((x & 0xFF) << 16) | ((y & 0xFF) << 8) | ((x + y) & 0xFF);
				}
				writer.writeRow(row, 0);
				assertEquals(y + 1, writer.rowsWritten());
			}
			writer.finish();
		}
		byte[] png = out.toByteArray();
		chunks(png);
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
		assertEquals(width, image.getWidth());
		assertEquals(height, image.getHeight());
		for (int[] p : new int[][] {{0, 0}, {1499, 0}, {0, 1199}, {1499, 1199}, {777, 555}}) {
			int expected = 0xFF000000 | ((p[0] & 0xFF) << 16) | ((p[1] & 0xFF) << 8) | ((p[0] + p[1]) & 0xFF);
			assertEquals(expected, image.getRGB(p[0], p[1]), p[0] + "," + p[1]);
		}
	}

	@Test
	void transparentPixelsLoseTheirColour() throws IOException {
		int[] pixels = {0x00FF0000, 0x80123456, 0xFF00FF00, 0x01FFFFFF};
		assertArrayEquals(new int[] {0, 0x80123456, 0xFF00FF00, 0x01FFFFFF}, decode(write(pixels, 4, 1)));
	}

	@Test
	void rowsCanComeFromAnOffset() throws IOException {
		int[] pixels = randomPixels(3, 6, 1, true);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (StreamingPngWriter writer = new StreamingPngWriter(out, 3, 2, 6)) {
			writer.writeRow(pixels, 9);
			writer.writeRow(pixels, 3);
			writer.finish();
		}
		int[] expected = new int[6];
		System.arraycopy(pixels, 9, expected, 0, 3);
		System.arraycopy(pixels, 3, expected, 3, 3);
		assertArrayEquals(expected, decode(out.toByteArray()));
	}

	@Test
	void enforcesDimensionLimits() {
		OutputStream sink = OutputStream.nullOutputStream();
		for (int[] size : new int[][] {{0, 1}, {1, 0}, {-1, 5}, {5, -1}, {(1 << 20) + 1, 1}, {1, (1 << 20) + 1},
			{Integer.MAX_VALUE, Integer.MAX_VALUE}}) {
			assertThrows(IllegalArgumentException.class,
					() -> new StreamingPngWriter(sink, size[0], size[1], Deflater.DEFAULT_COMPRESSION),
					size[0] + "x" + size[1]);
		}
		assertThrows(IllegalArgumentException.class, () -> new StreamingPngWriter(sink, 10, 10, 10));
		assertThrows(IllegalArgumentException.class, () -> new StreamingPngWriter(sink, 10, 10, -2));
	}

	@Test
	void pixelLimitIsCheckedWithoutOverflow() throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		// 2^20 * 2^20 = 2^40 pixels does not fit into an int; the product must be computed as a long
		assertThrows(IllegalArgumentException.class, () -> new StreamingPngWriter(out, 1 << 20, 1 << 20,
				Deflater.DEFAULT_COMPRESSION, 1L << 31));
		assertThrows(IllegalArgumentException.class, () -> new StreamingPngWriter(out, 65536, 32769,
				Deflater.DEFAULT_COMPRESSION, 1L << 31));
		assertEquals(0, out.size(), "nothing written for a refused image");
		new StreamingPngWriter(out, 65536, 32768, Deflater.DEFAULT_COMPRESSION, 1L << 31).close();
		assertThrows(IllegalArgumentException.class, () -> StreamingPngWriter.checkSize(3, 3, 8));
		StreamingPngWriter.checkSize(3, 3, 9);
		StreamingPngWriter.checkSize(1 << 20, 1 << 20, Long.MAX_VALUE);
	}

	@Test
	void enforcesTheRowCount() throws IOException {
		int[] row = new int[4];
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		StreamingPngWriter writer = new StreamingPngWriter(out, 4, 2, 6);
		assertThrows(IllegalStateException.class, writer::finish);
		writer.writeRow(row, 0);
		assertThrows(IllegalStateException.class, writer::finish);
		writer.writeRow(row, 0);
		assertThrows(IllegalStateException.class, () -> writer.writeRow(row, 0));
		writer.finish();
		assertThrows(IllegalStateException.class, () -> writer.writeRow(row, 0));
		assertThrows(IllegalStateException.class, writer::finish);
		writer.close();
		chunks(out.toByteArray());
	}

	@Test
	void rejectsShortArrays() throws IOException {
		try (StreamingPngWriter writer = new StreamingPngWriter(OutputStream.nullOutputStream(), 4, 4, 6)) {
			assertThrows(IllegalArgumentException.class, () -> writer.writeRow(new int[3], 0));
			assertThrows(IllegalArgumentException.class, () -> writer.writeRow(new int[8], 5));
			assertThrows(IllegalArgumentException.class, () -> writer.writeRow(new int[8], -1));
			assertThrows(IllegalArgumentException.class, () -> writer.writeRows(new int[8], 0, 3));
			assertEquals(0, writer.rowsWritten());
		}
	}

	@Test
	void doesNotCloseTheTargetAndAnUnfinishedImageIsIncomplete() throws IOException {
		boolean[] closed = new boolean[1];
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		OutputStream out = new OutputStream() {
			@Override
			public void write(int b) {
				bytes.write(b);
			}

			@Override
			public void write(byte[] b, int off, int len) {
				bytes.write(b, off, len);
			}

			@Override
			public void close() {
				closed[0] = true;
			}
		};
		try (StreamingPngWriter writer = new StreamingPngWriter(out, 2, 2, 6)) {
			writer.writeRow(new int[2], 0);
		}
		assertFalse(closed[0]);
		List<Chunk> written = chunks(bytes.toByteArray());
		assertEquals(List.of("IHDR"), written.stream().map(Chunk::type).toList().subList(0, 1));
		assertFalse(written.stream().anyMatch(c -> c.type().equals("IEND")));
		boolean unreadable;
		try {
			unreadable = ImageIO.read(new ByteArrayInputStream(bytes.toByteArray())) == null;
		} catch (IOException | RuntimeException e) {
			unreadable = true;
		}
		assertTrue(unreadable);
	}

	@Test
	void propagatesWriteErrors() {
		OutputStream broken = new OutputStream() {
			@Override
			public void write(int b) throws IOException {
				throw new IOException("disk full");
			}
		};
		assertThrows(IOException.class, () -> new StreamingPngWriter(broken, 2, 2, 6));
	}
}
