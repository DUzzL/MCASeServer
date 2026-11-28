package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import java.util.ArrayList;
import java.util.List;

/**
 * Decoded paletted container of a chunk section ({@code block_states} with 4096 entries or {@code biomes} with 64):
 * a palette plus one palette index per entry.
 *
 * <p>The packed {@code data} array follows vanilla's {@code SimpleBitStorage}: {@code bits} bits per index with
 * {@code bits = max(minBits, ceil(log2(paletteSize)))}, {@code 64 / bits} indices per long, indices never span two
 * longs. The bit count comes from the palette size, never from the array length (the original derives it from the
 * length, which is wrong for some sizes). A palette with one entry has no data array.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.*.ChunkFilter_*.Blocks), MIT License.
 */
public final class PalettedContainer {
	/** Entries in a block states container (16 x 16 x 16). */
	public static final int BLOCK_ENTRIES = 4096;
	/** Entries in a biomes container (4 x 4 x 4). */
	public static final int BIOME_ENTRIES = 64;
	/** Minimum bits per entry for block states. */
	public static final int BLOCK_MIN_BITS = 4;
	/** Minimum bits per entry for biomes. */
	public static final int BIOME_MIN_BITS = 0;

	private static final int MAX_BITS = 16;

	private final int entries;
	private final int minBits;
	private final List<Tag> palette;
	private final int[] indices;

	private PalettedContainer(int entries, int minBits, List<Tag> palette, int[] indices) {
		this.entries = entries;
		this.minBits = minBits;
		this.palette = palette;
		this.indices = indices;
	}

	/** A container of {@code entries} entries that all use the single palette entry. */
	public static PalettedContainer uniform(Tag entry, int entries, int minBits) {
		List<Tag> palette = new ArrayList<>();
		palette.add(entry);
		return new PalettedContainer(entries, minBits, palette, new int[entries]);
	}

	/** A container from a palette and one index per entry (both are copied). */
	public static PalettedContainer of(List<Tag> palette, int[] indices, int minBits) {
		if (palette.isEmpty()) {
			throw new IllegalArgumentException("empty palette");
		}
		for (int index : indices) {
			if (index < 0 || index >= palette.size()) {
				throw new IllegalArgumentException("palette index " + index);
			}
		}
		return new PalettedContainer(indices.length, minBits, new ArrayList<>(palette), indices.clone());
	}

	/**
	 * Decodes a container.
	 *
	 * @param palette the palette list
	 * @param data    the packed indices; may be {@code null} if the palette has one entry
	 * @throws ChunkFormatException if the palette is empty, the array has the wrong length or an index is out of range
	 */
	public static PalettedContainer decode(ListTag palette, long[] data, int entries, int minBits) {
		if (palette == null || palette.isEmpty()) {
			throw new ChunkFormatException("empty or missing palette");
		}
		List<Tag> entriesList = new ArrayList<>(palette.elements());
		int size = entriesList.size();
		int[] indices = new int[entries];
		if (size > 1) {
			int bits = bitsFor(size, minBits);
			if (bits > MAX_BITS) {
				throw new ChunkFormatException("palette with " + size + " entries is too large");
			}
			if (data == null) {
				throw new ChunkFormatException("palette with " + size + " entries has no data");
			}
			int perLong = 64 / bits;
			int expected = (entries + perLong - 1) / perLong;
			if (data.length != expected) {
				throw new ChunkFormatException("data has " + data.length + " longs, expected " + expected + " for "
						+ bits + " bits");
			}
			long mask = (1L << bits) - 1;
			for (int i = 0; i < entries; i++) {
				int cell = i / perLong;
				int shift = (i % perLong) * bits;
				int index = (int) ((data[cell] >>> shift) & mask);
				if (index >= size) {
					throw new ChunkFormatException("palette index " + index + " outside palette of " + size);
				}
				indices[i] = index;
			}
		}
		return new PalettedContainer(entries, minBits, entriesList, indices);
	}

	/** Bits per entry for a palette of the given size. */
	public static int bitsFor(int paletteSize, int minBits) {
		int log = paletteSize <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(paletteSize - 1);
		return Math.max(minBits, log);
	}

	public int entries() {
		return entries;
	}

	public int paletteSize() {
		return palette.size();
	}

	public Tag paletteEntry(int paletteIndex) {
		return palette.get(paletteIndex);
	}

	/** The palette (a copy of the list; the tags are shared). */
	public List<Tag> palette() {
		return new ArrayList<>(palette);
	}

	/** The palette index at position {@code i}. */
	public int index(int i) {
		return indices[i];
	}

	/** The palette entry at position {@code i}. */
	public Tag entryAt(int i) {
		return palette.get(indices[i]);
	}

	public void set(int i, int paletteIndex) {
		if (paletteIndex < 0 || paletteIndex >= palette.size()) {
			throw new IllegalArgumentException("palette index " + paletteIndex);
		}
		indices[i] = paletteIndex;
	}

	/** Index of an equal palette entry, or -1. */
	public int indexOf(Tag entry) {
		return palette.indexOf(entry);
	}

	/** Appends a palette entry and returns its index. */
	public int add(Tag entry) {
		palette.add(entry);
		return palette.size() - 1;
	}

	/** Replaces the palette entry at an index (all positions that use it change). */
	public void replaceEntry(int paletteIndex, Tag entry) {
		palette.set(paletteIndex, entry);
	}

	/**
	 * Removes palette entries no position uses and merges entries that are equal. Keeps at least one entry (the one
	 * at index 0 if nothing is used, which cannot happen for a non-empty container).
	 */
	public void compact() {
		List<Tag> newPalette = new ArrayList<>();
		int[] mapping = new int[palette.size()];
		java.util.Arrays.fill(mapping, -1);
		for (int i = 0; i < entries; i++) {
			int old = indices[i];
			if (mapping[old] < 0) {
				Tag entry = palette.get(old);
				int existing = newPalette.indexOf(entry);
				if (existing < 0) {
					newPalette.add(entry);
					existing = newPalette.size() - 1;
				}
				mapping[old] = existing;
			}
			indices[i] = mapping[old];
		}
		palette.clear();
		palette.addAll(newPalette);
	}

	/** The packed data, or {@code null} if the palette has a single entry. */
	public long[] toData() {
		int size = palette.size();
		if (size <= 1) {
			return null;
		}
		int bits = bitsFor(size, minBits);
		int perLong = 64 / bits;
		long[] data = new long[(entries + perLong - 1) / perLong];
		for (int i = 0; i < entries; i++) {
			data[i / perLong] |= (long) indices[i] << ((i % perLong) * bits);
		}
		return data;
	}
}
