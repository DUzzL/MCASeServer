package de.mcaseserver.web.testsupport;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.imageio.ImageIO;

/**
 * Builders for temporary worlds used by the web tests: real Minecraft 26.3 region fixtures, hand-made corrupted
 * regions and an independent oracle that derives expected statistics from the raw bytes without using the core reader.
 */
public final class WorldFixtures {
	public static final int SECTOR = 4096;
	public static final int HEADER = 2 * SECTOR;

	private WorldFixtures() {
	}

	/** Settable UTC clock. */
	public static final class MutableClock extends Clock {
		private volatile Instant now;

		public MutableClock(Instant now) {
			this.now = now;
		}

		public void advance(Duration duration) {
			now = now.plus(duration);
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}

	// ------------------------------------------------------------------ fixtures

	private static byte[] resource(String name) {
		try (InputStream in = WorldFixtures.class.getResourceAsStream("/fixtures/world26_3/" + name)) {
			if (in == null) {
				throw new IllegalStateException("missing fixture " + name);
			}
			return in.readAllBytes();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** {@code r.-1.0.mca}: zlib compressed, partially generated. */
	public static byte[] deflateRegion() {
		return resource("deflate/r.-1.0.mca");
	}

	/** {@code r.-1.-1.mca}: lz4 compressed. */
	public static byte[] lz4Region() {
		return resource("lz4/r.-1.-1.mca");
	}

	/**
	 * Creates a directory link: a symbolic link, or on Windows without the privilege a junction. Returns false if neither
	 * works (callers skip the test then).
	 */
	public static boolean linkDirectory(Path link, Path target) {
		try {
			Files.createSymbolicLink(link, target);
			return true;
		} catch (UnsupportedOperationException | IOException | SecurityException e) {
			if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
				return false;
			}
		}
		try {
			Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
					.redirectErrorStream(true).start();
			process.getInputStream().readAllBytes();
			return process.waitFor() == 0 && Files.isDirectory(link);
		} catch (IOException e) {
			return false;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	public static void write(Path file, byte[] bytes) {
		try {
			Files.createDirectories(file.getParent());
			Files.write(file, bytes);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** A region file with only an all-zero header: renders to a fully transparent image in a few milliseconds. */
	public static byte[] emptyRegion() {
		return new byte[HEADER];
	}

	/**
	 * Dimension folder containing the two real fixtures as {@code region/r.-1.0.mca} (zlib) and
	 * {@code region/r.-1.-1.mca} (lz4).
	 */
	public static Path standardDimension(Path dimensionDir) {
		write(dimensionDir.resolve("region").resolve("r.-1.0.mca"), deflateRegion());
		write(dimensionDir.resolve("region").resolve("r.-1.-1.mca"), lz4Region());
		return dimensionDir;
	}

	/**
	 * Region with every kind of header problem and two chunks that fail only when decoded. Layout (6 sectors):
	 * slot 0 points into the header, slot 1 has sector count 0, slot 2 has a declared length beyond its sector, slot 3
	 * holds garbage instead of a zlib stream, slots 4 and 5 overlap, slot 6 lies beyond the end of the file.
	 */
	public static byte[] corruptedRegion() {
		byte[] file = new byte[6 * SECTOR];
		ByteBuffer buffer = ByteBuffer.wrap(file);
		buffer.putInt(0, (1 << 8) | 1);
		buffer.putInt(4, (5 << 8));
		buffer.putInt(8, (2 << 8) | 1);
		buffer.putInt(12, (3 << 8) | 1);
		buffer.putInt(16, (4 << 8) | 2);
		buffer.putInt(20, (5 << 8) | 1);
		buffer.putInt(24, (100 << 8) | 1);
		// slot 2: declared length is far larger than the sector
		buffer.putInt(2 * SECTOR, 100_000);
		file[2 * SECTOR + 4] = 2;
		// slot 3: 10 bytes of garbage declared as zlib
		buffer.putInt(3 * SECTOR, 11);
		file[3 * SECTOR + 4] = 2;
		Arrays.fill(file, 3 * SECTOR + 5, 3 * SECTOR + 15, (byte) 0xFF);
		return file;
	}

	/** The first {@code keep} bytes of a region file. */
	public static byte[] truncated(byte[] region, int keep) {
		return Arrays.copyOf(region, keep);
	}

	public static BufferedImage decodePng(byte[] png) {
		try {
			BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
			if (image == null) {
				throw new IllegalArgumentException("not a decodable image");
			}
			return image;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	public static boolean isPng(byte[] bytes) {
		return bytes.length > 8 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
	}

	// ------------------------------------------------------------------ independent oracle

	/** Number of non-zero location entries. */
	public static long allocated(byte[] region) {
		ByteBuffer b = ByteBuffer.wrap(region);
		long count = 0;
		for (int i = 0; i < 1024 && i * 4 + 4 <= region.length; i++) {
			if (b.getInt(i * 4) != 0) {
				count++;
			}
		}
		return count;
	}

	/** True if the slot has a location entry at all. */
	public static boolean isAllocated(byte[] region, int index) {
		return ByteBuffer.wrap(region).getInt(index * 4) != 0;
	}

	/** Expected statistics of one region file, derived from its raw bytes. */
	public record Expected(long allocated, long problemChunks, Map<String, Long> problems, long decoded,
			Map<String, Long> compression) {
	}

	/**
	 * Computes what a shallow ({@code deep == false}) or deep scan must report. Assumes that every chunk that passes the
	 * checks below decodes successfully (true for the real fixtures and their truncations).
	 */
	public static Expected expect(byte[] region, boolean deep) {
		ByteBuffer b = ByteBuffer.wrap(region);
		long fileSectors = ((long) region.length + SECTOR - 1) / SECTOR;
		Map<String, Long> problems = new TreeMap<>();
		Map<String, Long> compression = new TreeMap<>();
		long allocated = 0;
		long failed = 0;
		long decoded = 0;
		boolean[] headerOk = new boolean[1024];
		int[] start = new int[1024];
		int[] end = new int[1024];
		for (int i = 0; i < 1024; i++) {
			int loc = b.getInt(i * 4);
			if (loc == 0) {
				continue;
			}
			allocated++;
			int sector = loc >>> 8;
			int count = loc & 0xFF;
			if (sector < 2) {
				problems.merge("SECTOR_IN_HEADER", 1L, Long::sum);
				failed++;
			} else if (count == 0) {
				problems.merge("ZERO_SECTORS", 1L, Long::sum);
				failed++;
			} else if ((long) sector + count > fileSectors) {
				problems.merge("OUT_OF_BOUNDS", 1L, Long::sum);
				failed++;
			} else {
				headerOk[i] = true;
				start[i] = sector;
				end[i] = sector + count;
			}
		}
		boolean[] usable = headerOk.clone();
		for (int i = 0; i < 1024; i++) {
			if (!headerOk[i]) {
				continue;
			}
			for (int j = 0; j < 1024; j++) {
				if (j != i && headerOk[j] && start[i] < end[j] && start[j] < end[i]) {
					usable[i] = false;
					problems.merge("OVERLAP", 1L, Long::sum);
					failed++;
					break;
				}
			}
		}
		if (deep) {
			for (int i = 0; i < 1024; i++) {
				if (!usable[i]) {
					continue;
				}
				long position = (long) start[i] * SECTOR;
				long available = Math.min((long) (end[i] - start[i]) * SECTOR, region.length - position);
				int length = b.getInt((int) position);
				if (available < 5 || length <= 0 || length - 1 > available - 5) {
					problems.merge("BAD_LENGTH", 1L, Long::sum);
					failed++;
					continue;
				}
				int id = region[(int) position + 4] & 0x7F;
				String name = switch (id) {
					case 1 -> "GZIP";
					case 2 -> "ZLIB";
					case 3 -> "NONE";
					case 4 -> "LZ4";
					default -> throw new IllegalStateException("unexpected compression " + id);
				};
				compression.merge(name, 1L, Long::sum);
				decoded++;
			}
		}
		return new Expected(allocated, failed, problems, decoded, compression);
	}
}
