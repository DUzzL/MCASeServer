package de.mcaseserver.core.region;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.zip.Checksum;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;
import net.jpountz.lz4.LZ4BlockInputStream;
import net.jpountz.lz4.LZ4BlockOutputStream;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.xxhash.XXHashFactory;

/** Bounded (de)compression of chunk streams, matching vanilla {@code RegionFileVersion} framing. */
public final class ChunkCompression {
	/** Thrown when decompressed output would exceed the limit. */
	public static final class TooLargeException extends IOException {
		private static final long serialVersionUID = 1L;

		TooLargeException(int limit) {
			super("decompressed data exceeds " + limit + " bytes");
		}
	}

	/** Block size and checksum seed of lz4-java's default block stream format, which vanilla uses. */
	private static final int LZ4_BLOCK_SIZE = 1 << 16;
	private static final int LZ4_CHECKSUM_SEED = 0x9747b28c;

	private ChunkCompression() {
	}

	// Pure-Java implementations only: no JNI, no Unsafe.
	private static Checksum lz4Checksum() {
		return XXHashFactory.safeInstance().newStreamingHash32(LZ4_CHECKSUM_SEED).asChecksum();
	}

	/**
	 * Decompresses {@code length} bytes at {@code offset}. Never produces more than {@code maxBytes} bytes of output.
	 *
	 * @throws TooLargeException if the output limit is exceeded
	 * @throws IOException       for malformed compressed data (including runtime errors of the codec)
	 */
	public static byte[] decompress(CompressionType type, byte[] data, int offset, int length, int maxBytes)
			throws IOException {
		if (type == CompressionType.CUSTOM) {
			throw new IOException("custom compression is not supported");
		}
		ByteArrayInputStream raw = new ByteArrayInputStream(data, offset, length);
		try (InputStream in = switch (type) {
			case GZIP -> new GZIPInputStream(raw);
			case ZLIB -> new InflaterInputStream(raw);
			case NONE -> raw;
			// Pure-Java safe decompressor: input is untrusted, and the JNI/unsafe "fast" decompressors of lz4-java
			// had out-of-bounds read issues with malformed input.
			case LZ4 -> LZ4BlockInputStream.newBuilder()
					.withDecompressor(LZ4Factory.safeInstance().safeDecompressor())
					.withChecksum(lz4Checksum())
					.build(raw);
			case CUSTOM -> throw new IOException("custom compression is not supported");
		}) {
			return readBounded(in, maxBytes);
		} catch (RuntimeException e) {
			// Codecs (notably LZ4) signal corrupt input with unchecked exceptions.
			throw new IOException("corrupt " + type + " stream: " + e.getClass().getSimpleName(), e);
		}
	}

	public static byte[] compress(CompressionType type, byte[] data) {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.max(64, data.length / 4));
		try (OutputStream out = switch (type) {
			case GZIP -> new GZIPOutputStream(buffer);
			case ZLIB -> new DeflaterOutputStream(buffer);
			case NONE -> buffer;
			case LZ4 -> new LZ4BlockOutputStream(buffer, LZ4_BLOCK_SIZE, LZ4Factory.safeInstance().fastCompressor(),
					lz4Checksum(), false);
			case CUSTOM -> throw new IllegalArgumentException("custom compression cannot be written");
		}) {
			out.write(data);
		} catch (IOException e) {
			throw new IllegalStateException("in-memory compression failed", e);
		}
		return buffer.toByteArray();
	}

	private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
		byte[] buffer = new byte[Math.min(maxBytes, 64 * 1024) + 1];
		int count = 0;
		while (true) {
			if (count == buffer.length) {
				if (count > maxBytes) {
					throw new TooLargeException(maxBytes);
				}
				buffer = Arrays.copyOf(buffer, (int) Math.min((long) maxBytes + 1, (long) buffer.length * 2));
			}
			int read = in.read(buffer, count, buffer.length - count);
			if (read < 0) {
				break;
			}
			count += read;
			if (count > maxBytes) {
				throw new TooLargeException(maxBytes);
			}
		}
		return Arrays.copyOf(buffer, count);
	}
}
