package de.mcaseserver.core.selection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

class CoordTest {
	@Test
	void indexAndRegionForPositiveCoordinates() {
		ChunkCoord c = new ChunkCoord(33, 66);
		assertEquals(new RegionCoord(1, 2), c.region());
		assertEquals(1 + 2 * 32, c.index());
		assertEquals(c, c.region().chunk(c.index()));
	}

	@Test
	void indexAndRegionForNegativeCoordinates() {
		// -1 is the last chunk of region -1
		assertEquals(new RegionCoord(-1, -1), new ChunkCoord(-1, -1).region());
		assertEquals(31 + 31 * 32, new ChunkCoord(-1, -1).index());
		// -32 is the first chunk of region -1, -33 the last chunk of region -2
		assertEquals(new RegionCoord(-1, 0), new ChunkCoord(-32, 0).region());
		assertEquals(0, new ChunkCoord(-32, 0).index());
		assertEquals(new RegionCoord(-2, 0), new ChunkCoord(-33, 0).region());
		assertEquals(31, new ChunkCoord(-33, 0).index());
		assertEquals(new RegionCoord(-1, -2), new ChunkCoord(-17, -33).region());
		assertEquals(15 + 31 * 32, new ChunkCoord(-17, -33).index());
	}

	@Test
	void regionChunkConversion() {
		assertEquals(new ChunkCoord(-32, -32), new RegionCoord(-1, -1).chunk(0));
		assertEquals(new ChunkCoord(-1, -1), new RegionCoord(-1, -1).chunk(1023));
		assertEquals(new ChunkCoord(64, 96), new RegionCoord(2, 3).chunk(0));
		assertEquals(new ChunkCoord(95, 127), new RegionCoord(2, 3).chunk(1023));
		assertThrows(IndexOutOfBoundsException.class, () -> new RegionCoord(0, 0).chunk(1024));
		assertThrows(IndexOutOfBoundsException.class, () -> new RegionCoord(0, 0).chunk(-1));
	}

	@Test
	void packedKeys() {
		assertEquals(0x0000000100000002L, new RegionCoord(1, 2).key());
		assertEquals(0xFFFFFFFFFFFFFFFFL, new RegionCoord(-1, -1).key());
		assertEquals(0x00000001FFFFFFFFL, new RegionCoord(1, -1).key());
		assertEquals(new RegionCoord(-5, 7), RegionCoord.fromKey(new RegionCoord(-5, 7).key()));
		assertEquals(new ChunkCoord(-5, -7), ChunkCoord.fromKey(new ChunkCoord(-5, -7).key()));
		assertEquals((123L << 32) | (-456 & 0xFFFFFFFFL), ChunkCoord.pack(123, -456));
	}

	@Test
	void regionOrderIsSignedByXThenZ() {
		List<RegionCoord> list = new ArrayList<>(List.of(
				new RegionCoord(1, 0), new RegionCoord(0, 1), new RegionCoord(0, -1), new RegionCoord(-1, 5),
				new RegionCoord(0, 0)));
		Collections.sort(list);
		assertEquals(List.of(new RegionCoord(-1, 5), new RegionCoord(0, -1), new RegionCoord(0, 0),
				new RegionCoord(0, 1), new RegionCoord(1, 0)), list);
	}

	@Test
	void worldLimits() {
		assertEquals(58_594, RegionCoord.MAX_ABS);
		assertEquals(-1_875_008, ChunkCoord.MIN);
		assertEquals(1_875_039, ChunkCoord.MAX);
		assertTrue(new RegionCoord(58_594, -58_594).isInWorld());
		assertFalse(new RegionCoord(58_595, 0).isInWorld());
		assertFalse(new RegionCoord(0, -58_595).isInWorld());
		assertFalse(new RegionCoord(Integer.MIN_VALUE, 0).isInWorld());
		assertTrue(new ChunkCoord(1_875_039, -1_875_008).isInWorld());
		assertFalse(new ChunkCoord(1_875_040, 0).isInWorld());
		assertFalse(new ChunkCoord(0, -1_875_009).isInWorld());
		// every chunk of a valid region is valid
		assertTrue(new RegionCoord(58_594, -58_594).chunk(1023).isInWorld());
		assertTrue(new RegionCoord(-58_594, 58_594).chunk(0).isInWorld());
		assertFalse(new ChunkCoord(0, Integer.MAX_VALUE).isInWorld());
	}

	@Property
	boolean chunkRegionIndexRoundTrip(
			@ForAll @IntRange(min = ChunkCoord.MIN, max = ChunkCoord.MAX) int x,
			@ForAll @IntRange(min = ChunkCoord.MIN, max = ChunkCoord.MAX) int z) {
		ChunkCoord c = new ChunkCoord(x, z);
		RegionCoord r = c.region();
		int index = c.index();
		return index >= 0 && index < 1024 && r.chunk(index).equals(c) && c.region().equals(ChunkCoord.fromKey(c.key()).region());
	}

	@Property
	boolean keyRoundTrip(@ForAll int x, @ForAll int z) {
		return ChunkCoord.fromKey(ChunkCoord.pack(x, z)).equals(new ChunkCoord(x, z))
				&& RegionCoord.fromKey(RegionCoord.pack(x, z)).equals(new RegionCoord(x, z));
	}
}
