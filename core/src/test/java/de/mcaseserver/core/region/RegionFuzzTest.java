package de.mcaseserver.core.region;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import de.mcaseserver.core.region.ChunkReadResult.Absent;
import de.mcaseserver.core.region.ChunkReadResult.Decoded;
import de.mcaseserver.core.region.ChunkReadResult.Failed;
import de.mcaseserver.core.region.ChunkReadResult.Raw;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.Size;
import net.jqwik.api.lifecycle.AfterContainer;
import net.jqwik.api.lifecycle.BeforeContainer;

/**
 * Reader contract for arbitrary file content: {@code open} may throw {@link IOException}, everything after that must
 * return Absent, Decoded or Failed for every slot and never throw.
 *
 * <p>jqwik properties cannot receive JUnit's {@code @TempDir}, so the container owns one temporary directory that is
 * created before and deleted after all properties of this class.
 */
class RegionFuzzTest {
	private static Path dir;
	private static byte[] deflateFixture;
	private static byte[] lz4Fixture;
	private static byte[] synthetic;
	/** Outcome statistics, printed once to show which paths the fuzzing reached. */
	private static final Map<String, AtomicInteger> OUTCOMES = new java.util.concurrent.ConcurrentHashMap<>();

	private static final int[] INTERESTING_INTS = {
		0, 1, -1, 2, 0x100, 0x1FF, 0x2FF, 0x7FFFFFFF, 0x80000000, 0xFFFFFFFF, 0x00FFFFFF, 0xFFFFFF00, 0xFFFFFFFF,
		0x00000201, 0x00000101, 0x00000301, 0x00001000
	};

	@BeforeContainer
	static void setUp() throws IOException {
		dir = Files.createTempDirectory("mcase-region-fuzz");
		deflateFixture = RegionTestSupport.resource("/fixtures/world26_3/deflate/r.-1.0.mca");
		lz4Fixture = RegionTestSupport.resource("/fixtures/world26_3/lz4/r.-1.-1.mca");
		Slot[] slots = RegionTestSupport.emptySlots();
		for (int i = 0; i < 40; i++) {
			int index = i * 25;
			CompressionType type = RegionTestSupport.WRITABLE[i % 4];
			slots[index] = i % 3 == 0
					? RegionTestSupport.tinySlot(index & 31, index >> 5, type, 1000 + i)
					: RegionTestSupport.slotAt(0, 0, index, type, 1000 + i);
		}
		synthetic = RegionTestSupport.regionBytes(slots, null);
	}

	@AfterContainer
	static void tearDown() throws IOException {
		System.out.println("region fuzz outcomes: " + new java.util.TreeMap<>(OUTCOMES));
		if (dir == null) {
			return;
		}
		try (Stream<Path> walk = Files.walk(dir)) {
			walk.sorted(Comparator.reverseOrder()).forEach(p -> {
				try {
					Files.delete(p);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			});
		}
	}

	// ---- properties --------------------------------------------------------------------------------------------

	@Property(tries = 600, seed = "6001")
	void mutatedDeflateFixture(@ForAll long seed) throws IOException {
		fuzz("r.-1.0.mca", mutate(new Random(seed), deflateFixture));
	}

	@Property(tries = 600, seed = "6002")
	void mutatedLz4Fixture(@ForAll long seed) throws IOException {
		fuzz("r.-1.-1.mca", mutate(new Random(seed), lz4Fixture));
	}

	@Property(tries = 500, seed = "6003")
	void mutatedSyntheticRegion(@ForAll long seed) throws IOException {
		fuzz("r.0.0.mca", mutate(new Random(seed), synthetic));
	}

	@Property(tries = 300, seed = "6004")
	void pureRandomFiles(@ForAll @Size(max = 20 * 1024) byte[] data) throws IOException {
		fuzz("r.0.0.mca", data);
	}

	/** Random files whose header looks plausible, so that chunk-level parsing is reached more often. */
	@Property(tries = 400, seed = "6005")
	void randomFilesWithPlausibleHeader(@ForAll long seed) throws IOException {
		Random r = new Random(seed);
		int sectors = 2 + r.nextInt(12);
		byte[] file = new byte[Math.max(RegionFormat.HEADER_BYTES,
				sectors * RegionFormat.SECTOR_BYTES - r.nextInt(RegionFormat.SECTOR_BYTES))];
		r.nextBytes(file);
		Arrays.fill(file, 0, RegionFormat.HEADER_BYTES, (byte) 0);
		int entries = 1 + r.nextInt(12);
		for (int i = 0; i < entries; i++) {
			RegionTestSupport.setLocation(file, r.nextInt(1024), 2 + r.nextInt(sectors), r.nextInt(4));
		}
		byte[] stream = RegionTestSupport.tinySlot(1, 2, RegionTestSupport.WRITABLE[r.nextInt(4)], 5).data();
		for (int sector = 2; sector < sectors; sector++) {
			if (r.nextInt(3) == 0 && (sector + 1) * RegionFormat.SECTOR_BYTES <= file.length) {
				RegionTestSupport.putChunk(file, sector, 1 + r.nextInt(5), stream);
			}
		}
		fuzz("r.0.0.mca", file);
	}

	// ---- mutation ----------------------------------------------------------------------------------------------

	static byte[] mutate(Random r, byte[] input) {
		byte[] data = input.clone();
		int rounds = 1 + r.nextInt(5);
		for (int round = 0; round < rounds; round++) {
			switch (r.nextInt(8)) {
				case 0 -> {
					// bit flips anywhere
					int flips = 1 + r.nextInt(16);
					for (int i = 0; i < flips && data.length > 0; i++) {
						data[r.nextInt(data.length)] ^= (byte) (1 << r.nextInt(8));
					}
				}
				case 1 -> {
					// random bytes in the header
					int count = 1 + r.nextInt(24);
					for (int i = 0; i < count && data.length > 0; i++) {
						data[r.nextInt(Math.min(data.length, RegionFormat.HEADER_BYTES))] = (byte) r.nextInt();
					}
				}
				case 2 -> {
					// interesting values in a location entry or timestamp
					if (data.length >= RegionFormat.HEADER_BYTES) {
						RegionTestSupport.putInt(data, r.nextInt(2048) * 4, INTERESTING_INTS[r.nextInt(INTERESTING_INTS.length)]);
					}
				}
				case 3 -> data = Arrays.copyOf(data, r.nextInt(data.length + 1));
				case 4 -> {
					byte[] extra = new byte[1 + r.nextInt(5000)];
					r.nextBytes(extra);
					byte[] longer = Arrays.copyOf(data, data.length + extra.length);
					System.arraycopy(extra, 0, longer, data.length, extra.length);
					data = longer;
				}
				case 5 -> {
					// corrupt the chunk header (length and compression id) of an allocated slot
					if (data.length >= RegionFormat.HEADER_BYTES) {
						int index = pickAllocated(r, data);
						if (index >= 0) {
							int pos = RegionTestSupport.chunkPosition(data, index);
							if (pos >= RegionFormat.HEADER_BYTES && pos + 5 <= data.length) {
								if (r.nextBoolean()) {
									RegionTestSupport.putInt(data, pos,
											INTERESTING_INTS[r.nextInt(INTERESTING_INTS.length)] & (r.nextBoolean() ? -1 : 0xFFFF));
								} else {
									data[pos + 4] = (byte) (r.nextBoolean() ? r.nextInt(256) : (1 + r.nextInt(4)) | (r.nextBoolean() ? 128 : 0));
								}
							}
						}
					}
				}
				case 6 -> {
					// overwrite a random range with random bytes
					if (data.length > 0) {
						int from = r.nextInt(data.length);
						int to = Math.min(data.length, from + 1 + r.nextInt(64));
						for (int i = from; i < to; i++) {
							data[i] = (byte) r.nextInt();
						}
					}
				}
				default -> {
					// zero a range (zeroed slots and sectors)
					if (data.length > 0) {
						int from = r.nextInt(data.length);
						Arrays.fill(data, from, Math.min(data.length, from + 1 + r.nextInt(2048)), (byte) 0);
					}
				}
			}
		}
		return data;
	}

	private static int pickAllocated(Random r, byte[] data) {
		int start = r.nextInt(RegionFormat.CHUNKS_PER_REGION);
		for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
			int index = (start + i) % RegionFormat.CHUNKS_PER_REGION;
			if (RegionTestSupport.getInt(data, index * 4) != 0) {
				return index;
			}
		}
		return -1;
	}

	// ---- contract check ----------------------------------------------------------------------------------------

	private static void fuzz(String name, byte[] content) throws IOException {
		Path file = dir.resolve(name);
		Files.write(file, content);
		RegionFileReader reader;
		try {
			reader = RegionFileReader.open(file, RegionTestSupport.TIGHT);
		} catch (IOException allowed) {
			return;
		}
		try (reader) {
			assertEquals(content.length, reader.fileSize());
			checkHeaderInvariants(reader, content.length);
			for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
				ChunkReadResult result = reader.read(i);
				OUTCOMES.computeIfAbsent(result instanceof Failed f ? f.problem().kind().name() : result.getClass().getSimpleName(),
						k -> new AtomicInteger()).incrementAndGet();
				switch (result) {
					case Absent absent -> assertFalse(reader.header().isAllocated(i), "slot " + i);
					case Decoded decoded -> {
						assertNotNull(decoded.root());
						assertNotNull(decoded.compression());
						assertTrue(reader.header().isUsable(i), "decoded unusable slot " + i);
					}
					case Failed failed -> {
						assertEquals(i, failed.problem().index());
						assertNotNull(failed.problem().kind());
						assertNotNull(failed.problem().detail());
						assertTrue(reader.header().isAllocated(i), "failed absent slot " + i);
					}
					case Raw raw -> fail("read() returned Raw for slot " + i + ": " + raw);
				}
				ChunkReadResult raw = reader.readRaw(i);
				if (raw instanceof Decoded) {
					fail("readRaw() returned Decoded for slot " + i);
				}
			}
		}
	}

	/** Usable slots must lie inside the file, outside the header and must not share a sector. */
	private static void checkHeaderInvariants(RegionFileReader reader, long fileSize) {
		RegionHeader header = reader.header();
		long fileSectors = (fileSize + RegionFormat.SECTOR_BYTES - 1) / RegionFormat.SECTOR_BYTES;
		boolean[] taken = new boolean[(int) Math.max(fileSectors, 2)];
		for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
			if (!header.isUsable(i)) {
				continue;
			}
			assertTrue(header.isAllocated(i));
			assertTrue(header.sectorOffset(i) >= 2, "slot " + i + " in header");
			assertTrue(header.sectorCount(i) >= 1, "slot " + i + " empty");
			assertTrue((long) header.sectorOffset(i) + header.sectorCount(i) <= fileSectors, "slot " + i + " beyond file");
			for (int s = header.sectorOffset(i); s < header.sectorOffset(i) + header.sectorCount(i); s++) {
				assertFalse(taken[s], "sector " + s + " shared, slot " + i);
				taken[s] = true;
			}
		}
		int problemSlots = 0;
		for (ChunkProblem problem : header.problems()) {
			assertFalse(header.isUsable(problem.index()), "problem on usable slot " + problem);
			problemSlots++;
		}
		int allocated = header.allocatedCount();
		long usable = java.util.stream.IntStream.range(0, RegionFormat.CHUNKS_PER_REGION).filter(header::isUsable).count();
		assertEquals(allocated, usable + problemSlots, "every allocated slot is usable or has exactly one problem");
	}
}
