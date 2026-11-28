package de.mcaseserver.core.image;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Writes a large 8-bit RGBA PNG row by row, so that the whole pixel buffer never has to exist. The header is written
 * on construction, every {@link #writeRow} compresses one row (filter "Sub", like {@link PngEncoder}) into a single
 * zlib stream that is cut into {@code IDAT} chunks of at most {@value #IDAT_BYTES} bytes, and {@link #finish()} writes
 * {@code IEND}. Like {@link PngEncoder}, fully transparent pixels are written as {@code 0,0,0,0}.
 *
 * <p>Memory use is one row of bytes plus the compressor state, independent of the image height. The writer neither
 * flushes nor closes the target stream. Not thread-safe.
 */
public final class StreamingPngWriter implements AutoCloseable {
	/** Largest accepted width and height. */
	public static final int MAX_DIMENSION = 1 << 20;
	/** Size of the data in one {@code IDAT} chunk (the last one may be shorter). */
	public static final int IDAT_BYTES = 32 * 1024;

	private static final byte[] SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
	private static final int FILTER_SUB = 1;
	private static final byte[] IDAT = "IDAT".getBytes(StandardCharsets.US_ASCII);

	private final OutputStream out;
	private final int width;
	private final int height;
	private final Deflater deflater;
	private final byte[] rowBytes;
	private final byte[] deflated = new byte[IDAT_BYTES];
	private int deflatedLength;
	private int rowsWritten;
	private boolean finished;
	private boolean closed;

	/**
	 * Starts an image and writes the signature and the {@code IHDR} chunk.
	 *
	 * @param compressionLevel {@link Deflater#DEFAULT_COMPRESSION} or 0 to 9
	 * @throws IllegalArgumentException if a dimension is not in {@code 1..MAX_DIMENSION}
	 */
	public StreamingPngWriter(OutputStream out, int width, int height, int compressionLevel) throws IOException {
		this(out, width, height, compressionLevel, (long) MAX_DIMENSION * MAX_DIMENSION);
	}

	/**
	 * Like {@link #StreamingPngWriter(OutputStream, int, int, int)} with an upper limit for the number of pixels.
	 *
	 * @param maxPixels most pixels ({@code width * height}, computed without overflow) the image may have
	 */
	public StreamingPngWriter(OutputStream out, int width, int height, int compressionLevel, long maxPixels)
			throws IOException {
		this.out = Objects.requireNonNull(out, "out");
		checkSize(width, height, maxPixels);
		if (compressionLevel != Deflater.DEFAULT_COMPRESSION && (compressionLevel < 0 || compressionLevel > 9)) {
			throw new IllegalArgumentException("compression level: " + compressionLevel);
		}
		this.width = width;
		this.height = height;
		this.rowBytes = new byte[1 + width * 4];
		this.rowBytes[0] = FILTER_SUB;
		this.deflater = new Deflater(compressionLevel);
		try {
			out.write(SIGNATURE);
			byte[] ihdr = new byte[13];
			putInt(ihdr, 0, width);
			putInt(ihdr, 4, height);
			ihdr[8] = 8; // bit depth
			ihdr[9] = 6; // colour type RGBA
			// compression, filter method and interlace stay 0
			writeChunk("IHDR".getBytes(StandardCharsets.US_ASCII), ihdr, ihdr.length);
		} catch (IOException | RuntimeException e) {
			deflater.end();
			throw e;
		}
	}

	/**
	 * Checks image dimensions against the limits of the writer.
	 *
	 * @throws IllegalArgumentException if a dimension is not in {@code 1..MAX_DIMENSION} or {@code width * height}
	 *                                  exceeds {@code maxPixels}
	 */
	public static void checkSize(int width, int height, long maxPixels) {
		if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
			throw new IllegalArgumentException("image size " + width + "x" + height + " is outside 1.." + MAX_DIMENSION);
		}
		// both factors are at most 2^20, so the product fits into a long
		if ((long) width * height > maxPixels) {
			throw new IllegalArgumentException(
					"image of " + ((long) width * height) + " pixels exceeds the limit of " + maxPixels);
		}
	}

	public int width() {
		return width;
	}

	public int height() {
		return height;
	}

	/** Number of rows written so far. */
	public int rowsWritten() {
		return rowsWritten;
	}

	/**
	 * Writes the next row.
	 *
	 * @param argb   pixels as {@code 0xAARRGGBB}
	 * @param offset index of the first pixel of the row in {@code argb}; {@code width} pixels are read
	 * @throws IllegalStateException    if all rows are already written or the writer is finished or closed
	 * @throws IllegalArgumentException if the array is too short
	 */
	public void writeRow(int[] argb, int offset) throws IOException {
		if (closed || finished || rowsWritten >= height) {
			throw new IllegalStateException("no more rows can be written");
		}
		if (offset < 0 || offset > argb.length - width) {
			throw new IllegalArgumentException("row at " + offset + " does not fit into " + argb.length + " pixels");
		}
		int prevR = 0;
		int prevG = 0;
		int prevB = 0;
		int prevA = 0;
		for (int x = 0; x < width; x++) {
			int p = argb[offset + x];
			int a = p >>> 24;
			int r = a == 0 ? 0 : (p >>> 16) & 0xFF;
			int g = a == 0 ? 0 : (p >>> 8) & 0xFF;
			int b = a == 0 ? 0 : p & 0xFF;
			int o = 1 + x * 4;
			rowBytes[o] = (byte) (r - prevR);
			rowBytes[o + 1] = (byte) (g - prevG);
			rowBytes[o + 2] = (byte) (b - prevB);
			rowBytes[o + 3] = (byte) (a - prevA);
			prevR = r;
			prevG = g;
			prevB = b;
			prevA = a;
		}
		deflater.setInput(rowBytes);
		while (!deflater.needsInput()) {
			deflateStep();
		}
		rowsWritten++;
	}

	/** Writes {@code count} consecutive rows from {@code argb}, starting at pixel {@code offset}. */
	public void writeRows(int[] argb, int offset, int count) throws IOException {
		if (count < 0 || (long) count * width > argb.length - (long) offset || offset < 0) {
			throw new IllegalArgumentException("rows do not fit into the array");
		}
		for (int i = 0; i < count; i++) {
			writeRow(argb, offset + i * width);
		}
	}

	private void deflateStep() throws IOException {
		int n = deflater.deflate(deflated, deflatedLength, deflated.length - deflatedLength);
		deflatedLength += n;
		if (deflatedLength == deflated.length) {
			flushIdat();
		}
	}

	private void flushIdat() throws IOException {
		if (deflatedLength > 0) {
			writeChunk(IDAT, deflated, deflatedLength);
			deflatedLength = 0;
		}
	}

	/**
	 * Ends the image: completes the compressed stream and writes {@code IEND}. Does not close the target stream.
	 *
	 * @throws IllegalStateException if not all rows were written
	 */
	public void finish() throws IOException {
		if (closed || finished) {
			throw new IllegalStateException("already finished");
		}
		if (rowsWritten != height) {
			throw new IllegalStateException("only " + rowsWritten + " of " + height + " rows written");
		}
		deflater.finish();
		while (!deflater.finished()) {
			deflateStep();
		}
		flushIdat();
		writeChunk("IEND".getBytes(StandardCharsets.US_ASCII), new byte[0], 0);
		finished = true;
		deflater.end();
		closed = true;
	}

	/** Releases the compressor. An image that was not finished stays incomplete. Does not close the target stream. */
	@Override
	public void close() {
		if (!closed) {
			closed = true;
			deflater.end();
		}
	}

	private void writeChunk(byte[] type, byte[] data, int length) throws IOException {
		byte[] header = new byte[4];
		putInt(header, 0, length);
		CRC32 crc = new CRC32();
		crc.update(type, 0, type.length);
		crc.update(data, 0, length);
		out.write(header);
		out.write(type);
		out.write(data, 0, length);
		putInt(header, 0, (int) crc.getValue());
		out.write(header);
	}

	private static void putInt(byte[] target, int offset, int value) {
		target[offset] = (byte) (value >>> 24);
		target[offset + 1] = (byte) (value >>> 16);
		target[offset + 2] = (byte) (value >>> 8);
		target[offset + 3] = (byte) value;
	}
}
