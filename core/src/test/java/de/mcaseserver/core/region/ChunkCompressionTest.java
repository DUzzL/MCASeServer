package de.mcaseserver.core.region;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Random;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ChunkCompressionTest {
	private static final int[] EDGE_SIZES = {0, 1, 2, 3, 100, 4095, 4096, 65_535, 65_536, 65_537, 131_072, 131_073};

	/** Deterministic mixtures of incompressible, repetitive and low-entropy data of edge-case sizes. */
	static byte[] payload(long seed) {
		Random r = new Random(seed);
		int size = r.nextInt(3) == 0 ? EDGE_SIZES[r.nextInt(EDGE_SIZES.length)] : r.nextInt(200_000);
		byte[] data = new byte[size];
		switch (r.nextInt(5)) {
			case 0 -> r.nextBytes(data);
			case 1 -> {
				// all zeros
			}
			case 2 -> {
				byte[] pattern = new byte[1 + r.nextInt(40)];
				r.nextBytes(pattern);
				for (int i = 0; i < size; i++) {
					data[i] = pattern[i % pattern.length];
				}
			}
			case 3 -> {
				for (int i = 0; i < size; i++) {
					data[i] = (byte) r.nextInt(4);
				}
			}
			default -> {
				// alternating compressible and incompressible runs
				int pos = 0;
				while (pos < size) {
					int run = Math.min(size - pos, 1 + r.nextInt(5000));
					if (r.nextBoolean()) {
						byte[] noise = new byte[run];
						r.nextBytes(noise);
						System.arraycopy(noise, 0, data, pos, run);
					}
					pos += run;
				}
			}
		}
		return data;
	}

	@Provide
	Arbitrary<byte[]> payloads() {
		return Arbitraries.longs().map(ChunkCompressionTest::payload);
	}

	@Provide
	Arbitrary<CompressionType> writableTypes() {
		return Arbitraries.of(RegionTestSupport.WRITABLE);
	}

	@Property(tries = 300, seed = "7001")
	void compressDecompressRoundTrips(@ForAll("writableTypes") CompressionType type,
			@ForAll("payloads") byte[] data) throws IOException {
		byte[] compressed = ChunkCompression.compress(type, data);
		assertArrayEquals(data, ChunkCompression.decompress(type, compressed, 0, compressed.length, data.length + 1));
		// A limit of exactly the output size is allowed.
		assertArrayEquals(data, ChunkCompression.decompress(type, compressed, 0, compressed.length,
				Math.max(1, data.length)));
		if (data.length > 0) {
			assertThrows(ChunkCompression.TooLargeException.class,
					() -> ChunkCompression.decompress(type, compressed, 0, compressed.length, data.length - 1));
		}
	}

	@Property(tries = 150, seed = "7002")
	void decompressHonoursOffsetAndLength(@ForAll("writableTypes") CompressionType type,
			@ForAll("payloads") byte[] data) throws IOException {
		byte[] compressed = ChunkCompression.compress(type, data);
		byte[] padded = new byte[compressed.length + 37 + 11];
		Arrays.fill(padded, (byte) 0x5A);
		System.arraycopy(compressed, 0, padded, 37, compressed.length);
		assertArrayEquals(data, ChunkCompression.decompress(type, padded, 37, compressed.length, data.length + 1));
	}

	@Property(tries = 100, seed = "7003")
	void noneCompressionIsIdentity(@ForAll("payloads") byte[] data) {
		assertArrayEquals(data, ChunkCompression.compress(CompressionType.NONE, data));
	}

	@Test
	void zlibAndGzipFramesAreDistinguishable() {
		byte[] data = new byte[1000];
		byte[] gzip = ChunkCompression.compress(CompressionType.GZIP, data);
		byte[] zlib = ChunkCompression.compress(CompressionType.ZLIB, data);
		assertEquals(0x1f, gzip[0] & 0xFF);
		assertEquals(0x8b, gzip[1] & 0xFF);
		assertEquals(0x78, zlib[0] & 0xFF);
		byte[] lz4 = ChunkCompression.compress(CompressionType.LZ4, data);
		assertEquals("LZ4Block", new String(lz4, 0, 8, java.nio.charset.StandardCharsets.US_ASCII));
	}

	@ParameterizedTest
	@EnumSource(value = CompressionType.class, names = {"GZIP", "ZLIB"})
	void everyTruncationOfAStrictStreamThrowsIoException(CompressionType type) {
		byte[] data = payload(42);
		byte[] mixed = Arrays.copyOf(data, Math.min(data.length, 6000));
		byte[] compressed = ChunkCompression.compress(type, mixed);
		for (int cut = 0; cut < compressed.length; cut++) {
			int length = cut;
			assertThrows(IOException.class,
					() -> ChunkCompression.decompress(type, compressed, 0, length, 1 << 20), "cut at " + cut);
		}
	}

	@Test
	void everyTruncationOfAnLz4StreamIsIoExceptionOrAPrefix() throws IOException {
		byte[] data = payload(43);
		byte[] compressed = ChunkCompression.compress(CompressionType.LZ4, data);
		int cuts = Math.min(compressed.length, 3000);
		for (int cut = 0; cut < cuts; cut++) {
			try {
				byte[] out = ChunkCompression.decompress(CompressionType.LZ4, compressed, 0, cut, data.length + 1);
				// A cut exactly at a block boundary decodes to the preceding whole blocks, never to different data.
				assertTrue(out.length <= data.length, "cut " + cut);
				assertArrayEquals(Arrays.copyOf(data, out.length), out, "cut " + cut);
			} catch (IOException expected) {
				// corrupt or incomplete stream
			}
		}
		// Larger multi-block data cut in the middle of the second block must fail.
		byte[] big = new byte[200_000];
		new Random(3).nextBytes(big);
		byte[] bigCompressed = ChunkCompression.compress(CompressionType.LZ4, big);
		int mid = bigCompressed.length / 2;
		assertThrows(IOException.class,
				() -> ChunkCompression.decompress(CompressionType.LZ4, bigCompressed, 0, mid, 1 << 20));
	}

	@Property(tries = 400, seed = "7004")
	void corruptedStreamsOnlyEverThrowIoException(@ForAll("writableTypes") CompressionType type,
			@ForAll long seed) {
		Random r = new Random(seed);
		byte[] data = Arrays.copyOf(payload(seed ^ 0x5DEECE66DL), 20_000);
		byte[] compressed = ChunkCompression.compress(type, data);
		int flips = 1 + r.nextInt(8);
		for (int i = 0; i < flips && compressed.length > 0; i++) {
			compressed[r.nextInt(compressed.length)] ^= (byte) (1 << r.nextInt(8));
		}
		int length = r.nextBoolean() ? compressed.length : r.nextInt(compressed.length + 1);
		try {
			byte[] out = ChunkCompression.decompress(type, compressed, 0, length, 1 << 20);
			assertTrue(out.length <= 1 << 20);
		} catch (IOException expected) {
			// the only allowed failure
		}
	}

	@ParameterizedTest
	@EnumSource(value = CompressionType.class, names = {"GZIP", "ZLIB", "LZ4"})
	void bombIsRejectedQuicklyAtTheLimit(CompressionType type) {
		byte[] zeros = new byte[16 << 20];
		byte[] compressed = ChunkCompression.compress(type, zeros);
		assertThrows(ChunkCompression.TooLargeException.class, () -> assertTimeoutPreemptively(Duration.ofSeconds(5),
				() -> ChunkCompression.decompress(type, compressed, 0, compressed.length, 1 << 20)));
	}

	@Test
	void customCompressionIsRejected() {
		assertThrows(IOException.class,
				() -> ChunkCompression.decompress(CompressionType.CUSTOM, new byte[10], 0, 10, 100));
		assertThrows(IllegalArgumentException.class, () -> ChunkCompression.compress(CompressionType.CUSTOM, new byte[3]));
	}

	@Test
	void emptyAndSingleByteInputsWork() throws IOException {
		for (CompressionType type : RegionTestSupport.WRITABLE) {
			for (int size = 0; size <= 2; size++) {
				byte[] data = new byte[size];
				Arrays.fill(data, (byte) 7);
				byte[] compressed = ChunkCompression.compress(type, data);
				assertArrayEquals(data, ChunkCompression.decompress(type, compressed, 0, compressed.length, 10));
			}
		}
	}
}
