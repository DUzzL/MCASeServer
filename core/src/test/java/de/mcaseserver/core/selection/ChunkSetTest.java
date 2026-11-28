package de.mcaseserver.core.selection;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PrimitiveIterator;
import java.util.Set;
import java.util.TreeSet;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

class ChunkSetTest {
	private static ChunkSet of(int... indices) {
		ChunkSet set = new ChunkSet();
		for (int i : indices) {
			set.set(i);
		}
		return set;
	}

	private static List<Integer> indices(ChunkSet set) {
		List<Integer> result = new ArrayList<>();
		for (int i : set) {
			result.add(i);
		}
		return result;
	}

	@Test
	void setClearGetAndSize() {
		ChunkSet set = new ChunkSet();
		assertTrue(set.isEmpty());
		assertTrue(set.set(0));
		assertFalse(set.set(0), "setting twice does not change the set");
		assertTrue(set.set(63));
		assertTrue(set.set(64));
		assertTrue(set.set(1023));
		assertEquals(4, set.size());
		assertTrue(set.get(63) && set.get(64) && set.get(1023) && set.get(0));
		assertFalse(set.get(1));
		assertTrue(set.clear(64));
		assertFalse(set.clear(64), "clearing twice does not change the set");
		assertEquals(3, set.size());
		set.clear();
		assertTrue(set.isEmpty());
		assertEquals(0, set.size());
	}

	@Test
	void fillAndFull() {
		ChunkSet set = new ChunkSet();
		set.fill();
		assertTrue(set.isFull());
		assertEquals(1024, set.size());
		set.clear(500);
		assertFalse(set.isFull());
		assertEquals(1023, set.size());
		assertTrue(ChunkSet.FULL.isFull());
		assertTrue(ChunkSet.EMPTY.isEmpty());
	}

	@Test
	void indexOutOfRangeIsRejected() {
		ChunkSet set = new ChunkSet();
		assertThrows(IndexOutOfBoundsException.class, () -> set.get(1024));
		assertThrows(IndexOutOfBoundsException.class, () -> set.get(-1));
		assertThrows(IndexOutOfBoundsException.class, () -> set.set(1024));
		assertThrows(IndexOutOfBoundsException.class, () -> set.clear(-1));
	}

	@Test
	void immutableSetsRejectAllMutations() {
		ChunkSet frozen = of(1, 2, 3).immutableCopy();
		assertTrue(frozen.isImmutable());
		assertThrows(UnsupportedOperationException.class, () -> frozen.set(5));
		assertThrows(UnsupportedOperationException.class, () -> frozen.clear(1));
		assertThrows(UnsupportedOperationException.class, frozen::clear);
		assertThrows(UnsupportedOperationException.class, frozen::fill);
		assertThrows(UnsupportedOperationException.class, frozen::invert);
		assertThrows(UnsupportedOperationException.class, () -> frozen.or(new ChunkSet()));
		assertThrows(UnsupportedOperationException.class, () -> frozen.and(new ChunkSet()));
		assertThrows(UnsupportedOperationException.class, () -> frozen.andNot(new ChunkSet()));
		assertThrows(UnsupportedOperationException.class, () -> frozen.xor(new ChunkSet()));
		assertThrows(UnsupportedOperationException.class, () -> ChunkSet.FULL.clear(0));
		assertEquals(3, frozen.size());
		// A copy of an immutable set is mutable and independent.
		ChunkSet copy = frozen.copy();
		copy.set(9);
		assertEquals(4, copy.size());
		assertEquals(3, frozen.size());
	}

	@Test
	void setOperations() {
		ChunkSet a = of(1, 2, 3, 100);
		ChunkSet b = of(3, 4, 100, 1000);

		ChunkSet or = a.copy();
		or.or(b);
		assertEquals(of(1, 2, 3, 4, 100, 1000), or);
		assertEquals(6, or.size());

		ChunkSet and = a.copy();
		and.and(b);
		assertEquals(of(3, 100), and);
		assertEquals(2, and.size());

		ChunkSet andNot = a.copy();
		andNot.andNot(b);
		assertEquals(of(1, 2), andNot);
		assertEquals(2, andNot.size());

		ChunkSet xor = a.copy();
		xor.xor(b);
		assertEquals(of(1, 2, 4, 1000), xor);
		assertEquals(4, xor.size());

		assertTrue(or.containsAll(a));
		assertFalse(a.containsAll(b));
	}

	@Test
	void flipReturnsComplementAndKeepsOriginal() {
		ChunkSet a = of(0, 5, 1023);
		ChunkSet flipped = a.flip();
		assertEquals(1021, flipped.size());
		assertFalse(flipped.get(0));
		assertFalse(flipped.get(5));
		assertFalse(flipped.get(1023));
		assertTrue(flipped.get(1));
		assertEquals(3, a.size());
		flipped.invert();
		assertEquals(a, flipped);
		assertEquals(ChunkSet.EMPTY, ChunkSet.FULL.flip());
		assertEquals(ChunkSet.FULL, ChunkSet.EMPTY.flip());
	}

	@Test
	void iterationIsAscending() {
		ChunkSet set = of(1023, 0, 64, 63, 65, 500);
		assertEquals(List.of(0, 63, 64, 65, 500, 1023), indices(set));
		List<Integer> viaForEach = new ArrayList<>();
		set.forEachIndex(viaForEach::add);
		assertEquals(List.of(0, 63, 64, 65, 500, 1023), viaForEach);
		assertArrayEquals(new int[] {0, 63, 64, 65, 500, 1023}, set.stream().toArray());
		assertEquals(List.of(), indices(new ChunkSet()));
		assertEquals(1024, indices(ChunkSet.FULL).size());
		PrimitiveIterator.OfInt it = new ChunkSet().iterator();
		assertThrows(NoSuchElementException.class, it::nextInt);
	}

	@Test
	void bytesRoundTrip() {
		ChunkSet set = of(0, 1, 63, 64, 1023);
		byte[] bytes = set.toBytes();
		assertEquals(128, bytes.length);
		// big-endian longs: bit 0 is the lowest bit of the first long
		assertEquals(0x03, bytes[7] & 0x03);
		assertEquals(set, ChunkSet.fromBytes(bytes));
		assertEquals(5, ChunkSet.fromBytes(bytes).size());
		assertThrows(IllegalArgumentException.class, () -> ChunkSet.fromBytes(new byte[127]));
	}

	@Test
	void equalsIgnoresMutability() {
		assertEquals(of(1, 2), of(1, 2).immutableCopy());
		assertEquals(of(1, 2).hashCode(), of(1, 2).immutableCopy().hashCode());
		assertNotEquals(of(1, 2), of(1, 3));
	}

	@Property
	boolean sizeMatchesDistinctIndices(@ForAll @Size(max = 200) List<@IntRange(min = 0, max = 1023) Integer> values) {
		ChunkSet set = new ChunkSet();
		Set<Integer> expected = new TreeSet<>();
		for (int v : values) {
			assertEquals(expected.add(v), set.set(v));
		}
		return set.size() == expected.size() && indices(set).equals(new ArrayList<>(expected));
	}

	@Property
	boolean flipTwiceIsIdentity(@ForAll @Size(max = 200) List<@IntRange(min = 0, max = 1023) Integer> values) {
		ChunkSet set = new ChunkSet();
		for (int v : values) {
			set.set(v);
		}
		ChunkSet flipped = set.flip();
		return flipped.size() + set.size() == 1024 && flipped.flip().equals(set);
	}
}
