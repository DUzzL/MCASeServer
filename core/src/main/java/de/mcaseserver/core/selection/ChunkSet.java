package de.mcaseserver.core.selection;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.PrimitiveIterator;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

/**
 * Set of up to 1024 chunks inside one region, stored as a bit set of 16 longs.
 *
 * <p>The index of a chunk is {@code (cx & 31) + (cz & 31) * 32}, see {@link ChunkCoord#index()}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.selection.ChunkSet), MIT License.
 *
 * <p>Not ported: {@code getMinX/getMaxX/getMinZ/getMaxZ} (quirky bounds helpers, only needed for rendering),
 * {@code forEachFrom/forEachFromInverse} (the latter is off by one), {@code removeIf} (does not advance its position
 * when it skips empty words), {@code xnor} and {@code otherNotAnd} (equivalent to {@link #xor} + {@link #invert()} and
 * {@link #andNot}). {@link #get(int)} and friends reject indices outside 0..1023 instead of silently wrapping.
 * Instances are not thread-safe unless immutable.
 */
public final class ChunkSet implements Iterable<Integer> {
	/** Number of chunks in one region. */
	public static final int SIZE = 1024;

	private static final int WORD_COUNT = SIZE / Long.SIZE;

	/** Shared immutable empty set. */
	public static final ChunkSet EMPTY = new ChunkSet(new long[WORD_COUNT], 0, true);

	/** Shared immutable set with all 1024 chunks. */
	public static final ChunkSet FULL = createFull();

	private final long[] words;
	private int setBits;
	private final boolean immutable;

	/** Creates an empty, mutable set. */
	public ChunkSet() {
		this(new long[WORD_COUNT], 0, false);
	}

	private ChunkSet(long[] words, int setBits, boolean immutable) {
		this.words = words;
		this.setBits = setBits;
		this.immutable = immutable;
	}

	private static ChunkSet createFull() {
		long[] w = new long[WORD_COUNT];
		Arrays.fill(w, -1L);
		return new ChunkSet(w, SIZE, true);
	}

	/** Creates a mutable set from 128 bytes (16 big-endian longs, the layout of the original {@code toBytes}). */
	public static ChunkSet fromBytes(byte[] bytes) {
		Objects.requireNonNull(bytes, "bytes");
		if (bytes.length != WORD_COUNT * Long.BYTES) {
			throw new IllegalArgumentException("expected " + WORD_COUNT * Long.BYTES + " bytes, got " + bytes.length);
		}
		long[] w = new long[WORD_COUNT];
		ByteBuffer.wrap(bytes).asLongBuffer().get(w);
		ChunkSet result = new ChunkSet(w, 0, false);
		result.recount();
		return result;
	}

	/** Serializes the set as 16 big-endian longs. */
	public byte[] toBytes() {
		ByteBuffer buffer = ByteBuffer.allocate(WORD_COUNT * Long.BYTES);
		buffer.asLongBuffer().put(words);
		return buffer.array();
	}

	public boolean isImmutable() {
		return immutable;
	}

	/** Returns a mutable copy. */
	public ChunkSet copy() {
		return new ChunkSet(words.clone(), setBits, false);
	}

	/** Returns this set if it is already immutable, otherwise an immutable copy. */
	public ChunkSet immutableCopy() {
		return immutable ? this : new ChunkSet(words.clone(), setBits, true);
	}

	/** Sets a chunk. Returns true if the chunk was not set before. */
	public boolean set(int index) {
		checkMutable();
		Objects.checkIndex(index, SIZE);
		long mask = 1L << index;
		if ((words[index >> 6] & mask) != 0) {
			return false;
		}
		words[index >> 6] |= mask;
		setBits++;
		return true;
	}

	/** Clears a chunk. Returns true if the chunk was set before. */
	public boolean clear(int index) {
		checkMutable();
		Objects.checkIndex(index, SIZE);
		long mask = 1L << index;
		if ((words[index >> 6] & mask) == 0) {
			return false;
		}
		words[index >> 6] &= ~mask;
		setBits--;
		return true;
	}

	/** Clears all chunks. */
	public void clear() {
		checkMutable();
		Arrays.fill(words, 0L);
		setBits = 0;
	}

	/** Sets all 1024 chunks. */
	public void fill() {
		checkMutable();
		Arrays.fill(words, -1L);
		setBits = SIZE;
	}

	public boolean get(int index) {
		Objects.checkIndex(index, SIZE);
		return (words[index >> 6] & (1L << index)) != 0;
	}

	/** Number of set chunks, 0..1024. */
	public int size() {
		return setBits;
	}

	public boolean isEmpty() {
		return setBits == 0;
	}

	public boolean isFull() {
		return setBits == SIZE;
	}

	/** In-place union. */
	public void or(ChunkSet other) {
		checkMutable();
		for (int i = 0; i < WORD_COUNT; i++) {
			words[i] |= other.words[i];
		}
		recount();
	}

	/** In-place intersection. */
	public void and(ChunkSet other) {
		checkMutable();
		for (int i = 0; i < WORD_COUNT; i++) {
			words[i] &= other.words[i];
		}
		recount();
	}

	/** In-place difference: removes all chunks that are set in {@code other}. */
	public void andNot(ChunkSet other) {
		checkMutable();
		for (int i = 0; i < WORD_COUNT; i++) {
			words[i] &= ~other.words[i];
		}
		recount();
	}

	/** In-place symmetric difference. */
	public void xor(ChunkSet other) {
		checkMutable();
		for (int i = 0; i < WORD_COUNT; i++) {
			words[i] ^= other.words[i];
		}
		recount();
	}

	/** Inverts this set in place. */
	public void invert() {
		checkMutable();
		for (int i = 0; i < WORD_COUNT; i++) {
			words[i] = ~words[i];
		}
		setBits = SIZE - setBits;
	}

	/** Returns a new mutable set that contains exactly the chunks missing in this set. */
	public ChunkSet flip() {
		ChunkSet result = copy();
		result.invert();
		return result;
	}

	/** True if every chunk of {@code other} is also set in this set. */
	public boolean containsAll(ChunkSet other) {
		for (int i = 0; i < WORD_COUNT; i++) {
			if ((other.words[i] & ~words[i]) != 0) {
				return false;
			}
		}
		return true;
	}

	/** Iterates over the indices of the set chunks in ascending order. Do not modify the set while iterating. */
	@Override
	public PrimitiveIterator.OfInt iterator() {
		return new ChunkIterator();
	}

	/** Calls the action with the index of every set chunk in ascending order. */
	public void forEachIndex(IntConsumer action) {
		for (int i = 0; i < WORD_COUNT; i++) {
			long w = words[i];
			while (w != 0) {
				int bit = Long.numberOfTrailingZeros(w);
				action.accept((i << 6) | bit);
				w &= w - 1;
			}
		}
	}

	/** Indices of the set chunks in ascending order. */
	public IntStream stream() {
		return IntStream.range(0, SIZE).filter(this::get);
	}

	private void recount() {
		int count = 0;
		for (int i = 0; i < WORD_COUNT; i++) {
			count += Long.bitCount(words[i]);
		}
		setBits = count;
	}

	private void checkMutable() {
		if (immutable) {
			throw new UnsupportedOperationException("cannot modify immutable ChunkSet");
		}
	}

	@Override
	public boolean equals(Object obj) {
		return obj instanceof ChunkSet other && Arrays.equals(words, other.words);
	}

	@Override
	public int hashCode() {
		return Arrays.hashCode(words);
	}

	/** Grid of 32 rows (z) with 32 columns (x), one character per chunk. */
	@Override
	public String toString() {
		StringBuilder sb = new StringBuilder(SIZE + 32);
		for (int z = 0; z < 32; z++) {
			for (int x = 0; x < 32; x++) {
				sb.append(get(x + z * 32) ? '1' : '0');
			}
			sb.append('\n');
		}
		return sb.toString();
	}

	private final class ChunkIterator implements PrimitiveIterator.OfInt {
		private int next = advance(0);

		private int advance(int from) {
			int index = from;
			while (index < SIZE) {
				long w = words[index >> 6] >>> (index & 63);
				if (w != 0) {
					return index + Long.numberOfTrailingZeros(w);
				}
				index = (index | 63) + 1;
			}
			return SIZE;
		}

		@Override
		public boolean hasNext() {
			return next < SIZE;
		}

		@Override
		public int nextInt() {
			if (next >= SIZE) {
				throw new NoSuchElementException();
			}
			int result = next;
			next = advance(result + 1);
			return result;
		}
	}
}
