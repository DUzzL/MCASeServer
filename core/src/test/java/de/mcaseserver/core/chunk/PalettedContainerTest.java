package de.mcaseserver.core.chunk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PalettedContainerTest {

	private static List<Tag> palette(int size) {
		List<Tag> palette = new ArrayList<>();
		for (int i = 0; i < size; i++) {
			palette.add(new StringTag("minecraft:block_" + i));
		}
		return palette;
	}

	private static ListTag list(List<Tag> entries) {
		ListTag list = new ListTag();
		entries.forEach(list::add);
		return list;
	}

	@ParameterizedTest
	@CsvSource({"1,0", "2,1", "3,2", "4,2", "5,3", "8,3", "9,4", "16,4", "17,5", "256,8", "257,9", "1025,11",
			"2049,12"})
	void bitsComeFromThePaletteSize(int size, int expectedLog) {
		assertEquals(Math.max(4, expectedLog), PalettedContainer.bitsFor(size, 4));
		assertEquals(expectedLog, PalettedContainer.bitsFor(size, 0));
	}

	@ParameterizedTest
	@CsvSource({"2,4096,256", "16,4096,256", "17,4096,342", "33,4096,410", "1025,4096,820", "2,64,1", "5,64,4",
			"3,64,2", "9,64,4"})
	void dataLengthFollowsVanillaLayout(int paletteSize, int entries, int expectedLongs) {
		int minBits = entries == 4096 ? 4 : 0;
		int[] indices = new int[entries];
		for (int i = 0; i < entries; i++) {
			indices[i] = i % paletteSize;
		}
		PalettedContainer container = PalettedContainer.of(palette(paletteSize), indices, minBits);
		long[] data = container.toData();
		assertEquals(expectedLongs, data.length);
		PalettedContainer decoded = PalettedContainer.decode(list(palette(paletteSize)), data, entries, minBits);
		for (int i = 0; i < entries; i++) {
			assertEquals(indices[i], decoded.index(i), "entry " + i);
		}
		assertArrayEquals(data, decoded.toData());
	}

	@Test
	void randomContainersRoundTrip() {
		Random random = new Random(7);
		for (int round = 0; round < 40; round++) {
			int size = 2 + random.nextInt(300);
			int[] indices = new int[4096];
			for (int i = 0; i < indices.length; i++) {
				indices[i] = random.nextInt(size);
			}
			PalettedContainer container = PalettedContainer.of(palette(size), indices, 4);
			PalettedContainer back = PalettedContainer.decode(list(palette(size)), container.toData(), 4096, 4);
			for (int i = 0; i < indices.length; i++) {
				assertEquals(indices[i], back.index(i));
			}
		}
	}

	@Test
	void singleEntryPaletteHasNoData() {
		PalettedContainer container = PalettedContainer.uniform(new StringTag("minecraft:air"), 4096, 4);
		assertNull(container.toData());
		PalettedContainer decoded = PalettedContainer.decode(list(palette(1)), null, 4096, 4);
		assertEquals(0, decoded.index(4095));
		// vanilla ignores data of a single entry palette; so do we
		assertEquals(0, PalettedContainer.decode(list(palette(1)), new long[256], 4096, 4).index(10));
	}

	@Test
	void rejectsMalformedContainers() {
		assertThrows(ChunkFormatException.class, () -> PalettedContainer.decode(null, null, 4096, 4));
		assertThrows(ChunkFormatException.class, () -> PalettedContainer.decode(new ListTag(), null, 4096, 4));
		assertThrows(ChunkFormatException.class, () -> PalettedContainer.decode(list(palette(2)), null, 4096, 4));
		assertThrows(ChunkFormatException.class,
				() -> PalettedContainer.decode(list(palette(2)), new long[255], 4096, 4));
		assertThrows(ChunkFormatException.class,
				() -> PalettedContainer.decode(list(palette(2)), new long[257], 4096, 4));
		// index 5 in a palette of 3
		long[] data = new long[256];
		data[0] = 5;
		assertThrows(ChunkFormatException.class, () -> PalettedContainer.decode(list(palette(3)), data, 4096, 4));
		assertThrows(ChunkFormatException.class,
				() -> PalettedContainer.decode(list(palette(70_000)), new long[10], 4096, 4));
	}

	@Test
	void compactDropsUnusedAndDuplicateEntries() {
		List<Tag> entries = new ArrayList<>(palette(4));
		entries.add(new StringTag("minecraft:block_1"));
		int[] indices = new int[4096];
		for (int i = 0; i < indices.length; i++) {
			indices[i] = i % 2 == 0 ? 1 : 4;
		}
		PalettedContainer container = PalettedContainer.of(entries, indices, 4);
		container.compact();
		assertEquals(1, container.paletteSize());
		assertEquals(new StringTag("minecraft:block_1"), container.paletteEntry(0));
		assertNull(container.toData());
	}

	@Test
	void mutationApi() {
		PalettedContainer container = PalettedContainer.uniform(new StringTag("a"), 64, 0);
		int b = container.add(new StringTag("b"));
		container.set(3, b);
		assertEquals(new StringTag("b"), container.entryAt(3));
		assertEquals(b, container.indexOf(new StringTag("b")));
		assertEquals(-1, container.indexOf(new StringTag("zzz")));
		assertThrows(IllegalArgumentException.class, () -> container.set(0, 5));
		container.replaceEntry(b, new StringTag("c"));
		assertEquals(new StringTag("c"), container.entryAt(3));
		assertEquals(2, container.palette().size());
		assertEquals(1, container.toData().length);
	}
}
