package de.mcaseserver.core.region;

import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.region.ChunkReadResult.Absent;
import de.mcaseserver.core.region.ChunkReadResult.Decoded;
import de.mcaseserver.core.region.ChunkReadResult.Failed;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Simulates a live server rewriting chunks in place while readers scan the region file. */
class RegionConcurrencyTest {
	private static final int SLOTS = 48;
	private static final long RUN_NANOS = 2_000_000_000L;

	private static CompoundTag version(int index, int revision, Random r) {
		CompoundTag root = RegionTestSupport.tinyChunk(index & 31, index >> 5);
		root.putInt("revision", revision);
		byte[] payload = new byte[r.nextInt(2500)];
		r.nextBytes(payload);
		root.putByteArray("payload", payload);
		return root;
	}

	@Test
	void readersSurviveInPlaceRewrites(@TempDir Path dir) throws Exception {
		Random seedRandom = new Random(1234);
		Slot[] slots = RegionTestSupport.emptySlots();
		for (int i = 0; i < SLOTS; i++) {
			// Pad each chunk to its own sector range: initial content is a large payload so that two sectors are reserved.
			CompoundTag root = RegionTestSupport.tinyChunk(i & 31, i >> 5);
			byte[] payload = new byte[5000];
			seedRandom.nextBytes(payload);
			root.putByteArray("payload", payload);
			root.putInt("revision", 0);
			slots[i] = RegionFileWriter.encode(root, CompressionType.NONE, 1000 + i, NbtLimits.DEFAULT);
		}
		Path file = RegionTestSupport.writeRegion(dir, 0, 0, slots);

		int[] sectorOf = new int[SLOTS];
		int[] sectorsOf = new int[SLOTS];
		try (RegionFileReader reader = RegionFileReader.open(file, RegionReadLimits.DEFAULT)) {
			for (int i = 0; i < SLOTS; i++) {
				sectorOf[i] = reader.header().sectorOffset(i);
				sectorsOf[i] = reader.header().sectorCount(i);
				assertTrue(sectorsOf[i] >= 2);
			}
		}

		AtomicReference<Throwable> failure = new AtomicReference<>();
		AtomicLong writes = new AtomicLong();
		AtomicLong scans = new AtomicLong();
		AtomicInteger decoded = new AtomicInteger();
		AtomicInteger failed = new AtomicInteger();
		AtomicInteger absent = new AtomicInteger();
		long deadline = System.nanoTime() + RUN_NANOS;

		Thread writer = new Thread(() -> {
			try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
				Random r = new Random(77);
				int revision = 1;
				while (System.nanoTime() < deadline && failure.get() == null) {
					int index = r.nextInt(SLOTS);
					CompoundTag root = version(index, revision++, r);
					CompressionType type = r.nextBoolean() ? CompressionType.ZLIB : CompressionType.NONE;
					Slot slot = RegionFileWriter.encode(root, type, 2000 + revision, NbtLimits.DEFAULT);
					byte[] chunk = new byte[RegionFormat.CHUNK_HEADER_BYTES + slot.data().length];
					RegionTestSupport.putInt(chunk, 0, slot.data().length + 1);
					chunk[4] = (byte) type.id();
					System.arraycopy(slot.data(), 0, chunk, 5, slot.data().length);
					long chunkPos = (long) sectorOf[index] * RegionFormat.SECTOR_BYTES;
					long locationPos = index * 4L;
					long timestampPos = RegionFormat.SECTOR_BYTES + index * 4L;
					int location = (sectorOf[index] << 8) | sectorsOf[index];
					switch (r.nextInt(4)) {
						case 0 -> {
							raf.seek(chunkPos);
							raf.write(chunk);
							raf.seek(timestampPos);
							raf.writeInt(slot.timestamp());
						}
						case 1 -> {
							// torn write: header, a pause, then the body
							raf.seek(chunkPos);
							raf.write(chunk, 0, RegionFormat.CHUNK_HEADER_BYTES);
							java.util.concurrent.locks.LockSupport.parkNanos(20_000L);
							raf.write(chunk, RegionFormat.CHUNK_HEADER_BYTES, chunk.length - RegionFormat.CHUNK_HEADER_BYTES);
						}
						case 2 -> {
							// server style: unlink the slot, write the data, link the slot again
							raf.seek(locationPos);
							raf.writeInt(0);
							raf.seek(chunkPos);
							raf.write(chunk);
							raf.seek(timestampPos);
							raf.writeInt(slot.timestamp());
							raf.seek(locationPos);
							raf.writeInt(location);
						}
						default -> {
							// rewrite the whole header block in one go with an updated timestamp
							raf.seek(chunkPos);
							raf.write(chunk);
							byte[] header = new byte[RegionFormat.HEADER_BYTES];
							raf.seek(0);
							raf.readFully(header);
							RegionTestSupport.putInt(header, RegionFormat.SECTOR_BYTES + index * 4, slot.timestamp());
							raf.seek(0);
							raf.write(header);
						}
					}
					writes.incrementAndGet();
				}
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
			}
		}, "region-writer");

		List<Thread> threads = new ArrayList<>();
		threads.add(writer);
		for (int n = 0; n < 2; n++) {
			threads.add(new Thread(() -> {
				try {
					while (System.nanoTime() < deadline && failure.get() == null) {
						try (RegionFileReader reader = RegionFileReader.open(file, RegionTestSupport.TIGHT)) {
							for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
								ChunkReadResult result = reader.read(i);
								switch (result) {
									case Decoded d -> {
										decoded.incrementAndGet();
										int expectedX = i & 31;
										int expectedZ = i >> 5;
										if (d.root().getInt("xPos", -1) != expectedX || d.root().getInt("zPos", -1) != expectedZ) {
											throw new AssertionError("slot " + i + " decoded foreign content " + d.root());
										}
									}
									case Failed f -> failed.incrementAndGet();
									case Absent a -> absent.incrementAndGet();
									default -> throw new AssertionError("unexpected result " + result);
								}
								if (i < SLOTS) {
									reader.readRaw(i);
								}
							}
						}
						scans.incrementAndGet();
					}
				} catch (Throwable t) {
					failure.compareAndSet(null, t);
				}
			}, "region-reader-" + n));
		}
		threads.forEach(Thread::start);
		for (Thread thread : threads) {
			thread.join(30_000);
			assertTrue(!thread.isAlive(), thread.getName() + " did not finish");
		}
		Throwable thrown = failure.get();
		if (thrown != null) {
			throw new AssertionError("concurrent access failed", thrown);
		}
		System.out.println("region concurrency: writes=" + writes + " scans=" + scans + " decoded=" + decoded
				+ " failed=" + failed + " absent=" + absent);
		assertTrue(writes.get() > 0, "writer made no progress");
		assertTrue(scans.get() > 0, "reader made no progress");
		assertTrue(decoded.get() > 0, "no chunk was ever decoded");
		// Failed and Absent are legal outcomes of racing a writer; their counts are informational only.
		assertTrue(failed.get() >= 0 && absent.get() >= 0);
	}

}
