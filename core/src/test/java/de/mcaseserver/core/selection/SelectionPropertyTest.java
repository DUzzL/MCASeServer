package de.mcaseserver.core.selection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;

/**
 * Property tests that compare {@link Selection} against a brute-force boolean grid. The grid covers the chunks of the
 * 3 x 3 regions around the origin ({@code -32..63}); everything outside it is uniformly selected or not selected.
 */
class SelectionPropertyTest {
	private static final int LO = -32;
	private static final int HI = 63;
	private static final int N = HI - LO + 1;
	private static final int[] EDGES = {-1_875_001, -1_874_999, -33, 0, 31, 32, 1_874_976, 1_875_001};

	record Op(int kind, int a, int b, int c, int d) {
	}

	/** Brute-force reference: one boolean per chunk of the window plus the state of everything outside of it. */
	private static final class Model {
		final boolean[][] grid = new boolean[N][N];
		boolean outside;

		boolean get(int x, int z) {
			return grid[x - LO][z - LO];
		}

		void set(int x, int z, boolean value) {
			grid[x - LO][z - LO] = value;
		}

		void invert() {
			for (int x = LO; x <= HI; x++) {
				for (int z = LO; z <= HI; z++) {
					set(x, z, !get(x, z));
				}
			}
			outside = !outside;
		}

		int selectedInWindow() {
			int count = 0;
			for (int x = LO; x <= HI; x++) {
				for (int z = LO; z <= HI; z++) {
					if (get(x, z)) {
						count++;
					}
				}
			}
			return count;
		}

		/** Number of selected chunks in the region with the given coordinates (-1..1). */
		int selectedInRegion(int rx, int rz) {
			int count = 0;
			for (int x = rx * 32; x < rx * 32 + 32; x++) {
				for (int z = rz * 32; z < rz * 32 + 32; z++) {
					if (get(x, z)) {
						count++;
					}
				}
			}
			return count;
		}
	}

	// ----------------------------------------------------------- generators

	private static Arbitrary<Op> ops(int maxKind) {
		Arbitrary<Integer> coord = Arbitraries.integers().between(LO, HI);
		Arbitrary<Integer> kind = Arbitraries.of(0, 0, 0, 1, 1, 2, 3, 4, 4, 5, 6, 7).filter(k -> k <= maxKind);
		return Combinators.combine(kind, coord, coord, Arbitraries.integers().between(1, 20), Arbitraries.integers().between(1, 20))
				.as(Op::new);
	}

	@Provide
	Arbitrary<List<Op>> windowOps() {
		return ops(6).list().ofMaxSize(30);
	}

	@Provide
	Arbitrary<List<Op>> anyOps() {
		return ops(7).list().ofMaxSize(30);
	}

	@Provide
	Arbitrary<Selection> windowSelections() {
		return windowOps().map(SelectionPropertyTest::build);
	}

	@Provide
	Arbitrary<Selection> anySelections() {
		return anyOps().map(SelectionPropertyTest::build);
	}

	private static Selection build(List<Op> ops) {
		Selection s = new Selection();
		for (Op op : ops) {
			apply(s, op);
		}
		return s;
	}

	private static void apply(Selection s, Op op) {
		switch (op.kind()) {
			case 0 -> s.addChunk(new ChunkCoord(op.a(), op.b()));
			case 1 -> s.removeChunk(new ChunkCoord(op.a(), op.b()));
			case 2 -> s.addRegion(new RegionCoord(op.a() >> 5, op.b() >> 5));
			case 3 -> s.removeRegion(new RegionCoord(op.a() >> 5, op.b() >> 5));
			case 4 -> {
				for (int x = op.a(); x < Math.min(op.a() + op.c(), HI + 1); x++) {
					for (int z = op.b(); z < Math.min(op.b() + op.d(), HI + 1); z++) {
						s.addChunk(new ChunkCoord(x, z));
					}
				}
			}
			case 5 -> s.invert();
			case 6 -> {
				if (!s.isInverted()) {
					s.invertRegionsWithSelection();
				}
			}
			case 7 -> {
				ChunkCoord chunk = new ChunkCoord(EDGES[Math.floorMod(op.a(), EDGES.length)], EDGES[Math.floorMod(op.b(), EDGES.length)]);
				s.addChunk(chunk);
			}
			default -> throw new IllegalArgumentException();
		}
	}

	/** Applies the op to the selection and to the model and checks the return values. */
	private static void applyBoth(Selection s, Model m, Op op) {
		switch (op.kind()) {
			case 0 -> {
				assertEquals(!m.get(op.a(), op.b()), s.addChunk(new ChunkCoord(op.a(), op.b())));
				m.set(op.a(), op.b(), true);
			}
			case 1 -> {
				assertEquals(m.get(op.a(), op.b()), s.removeChunk(new ChunkCoord(op.a(), op.b())));
				m.set(op.a(), op.b(), false);
			}
			case 2 -> {
				int rx = op.a() >> 5;
				int rz = op.b() >> 5;
				int expected = 1024 - m.selectedInRegion(rx, rz);
				assertEquals(expected, s.addRegion(new RegionCoord(rx, rz)));
				fillRegion(m, rx, rz, true);
			}
			case 3 -> {
				int rx = op.a() >> 5;
				int rz = op.b() >> 5;
				int expected = m.selectedInRegion(rx, rz);
				assertEquals(expected, s.removeRegion(new RegionCoord(rx, rz)));
				fillRegion(m, rx, rz, false);
			}
			case 4 -> {
				for (int x = op.a(); x < Math.min(op.a() + op.c(), HI + 1); x++) {
					for (int z = op.b(); z < Math.min(op.b() + op.d(), HI + 1); z++) {
						assertEquals(!m.get(x, z), s.addChunk(new ChunkCoord(x, z)));
						m.set(x, z, true);
					}
				}
			}
			case 5 -> {
				s.invert();
				m.invert();
			}
			case 6 -> {
				if (s.isInverted()) {
					assertThrows(IllegalStateException.class, s::invertRegionsWithSelection);
				} else {
					s.invertRegionsWithSelection();
					for (int rx = -1; rx <= 1; rx++) {
						for (int rz = -1; rz <= 1; rz++) {
							if (m.selectedInRegion(rx, rz) > 0) {
								flipRegion(m, rx, rz);
							}
						}
					}
				}
			}
			default -> throw new IllegalArgumentException();
		}
	}

	private static void fillRegion(Model m, int rx, int rz, boolean value) {
		for (int x = rx * 32; x < rx * 32 + 32; x++) {
			for (int z = rz * 32; z < rz * 32 + 32; z++) {
				m.set(x, z, value);
			}
		}
	}

	private static void flipRegion(Model m, int rx, int rz) {
		for (int x = rx * 32; x < rx * 32 + 32; x++) {
			for (int z = rz * 32; z < rz * 32 + 32; z++) {
				m.set(x, z, !m.get(x, z));
			}
		}
	}

	private static void assertMatches(Model m, Selection s) {
		for (int x = LO; x <= HI; x++) {
			for (int z = LO; z <= HI; z++) {
				assertEquals(m.get(x, z), s.isChunkSelected(x, z), "chunk " + x + "," + z);
			}
		}
		assertEquals(m.outside, s.isChunkSelected(1000, 1000));
		assertEquals(m.outside, s.isChunkSelected(-5000, 77));
		assertEquals(m.outside, s.isInverted());
	}

	private static Model snapshot(Selection s) {
		Model m = new Model();
		for (int x = LO; x <= HI; x++) {
			for (int z = LO; z <= HI; z++) {
				m.set(x, z, s.isChunkSelected(x, z));
			}
		}
		m.outside = s.isChunkSelected(1000, 1000);
		return m;
	}

	// ----------------------------------------------------------- properties

	@Property(tries = 300)
	void mutatorsMatchBruteForceModel(@ForAll("windowOps") List<Op> ops) {
		Selection s = new Selection();
		Model m = new Model();
		for (Op op : ops) {
			applyBoth(s, m, op);
		}
		assertMatches(m, s);

		// counts
		int windowSelected = m.selectedInWindow();
		long fullWindowRegions = 0;
		long partialWindowRegions = 0;
		for (int rx = -1; rx <= 1; rx++) {
			for (int rz = -1; rz <= 1; rz++) {
				int count = m.selectedInRegion(rx, rz);
				RegionCoord region = new RegionCoord(rx, rz);
				Selection.RegionState expectedState = count == 0 ? Selection.RegionState.NONE
						: count == 1024 ? Selection.RegionState.FULL : Selection.RegionState.PARTIAL;
				assertEquals(expectedState, s.regionState(region));
				assertEquals(count, s.selectedChunks(region).size());
				assertEquals(count > 0, s.isAnyChunkInRegionSelected(region));
				assertEquals(count == 1024, s.isRegionSelected(region));
				if (count == 1024) {
					fullWindowRegions++;
				} else if (count > 0) {
					partialWindowRegions++;
				}
			}
		}
		if (s.isInverted()) {
			assertEquals(Selection.WORLD_CHUNK_COUNT - (N * N - windowSelected), s.selectedChunkCount());
			assertEquals(Selection.WORLD_REGION_COUNT - 9 + fullWindowRegions, s.fullRegionCount());
		} else {
			assertEquals(windowSelected, s.selectedChunkCount());
			assertEquals(fullWindowRegions, s.fullRegionCount());
		}
		assertEquals(partialWindowRegions, s.partialRegionCount());

		// stored entries are canonical: only window regions, never empty
		for (RegionCoord region : s.storedRegions()) {
			assertTrue(region.x() >= -1 && region.x() <= 1 && region.z() >= -1 && region.z() <= 1);
			assertFalse(s.storedChunks(region).isEmpty());
		}
	}

	@Property(tries = 200)
	void mergeMatchesBruteForceModel(@ForAll("windowSelections") Selection a, @ForAll("windowSelections") Selection b) {
		Model ma = snapshot(a);
		Model mb = snapshot(b);
		Selection bBefore = b.copy();
		Selection result = a.copy();
		result.merge(b);
		Model expected = new Model();
		for (int x = LO; x <= HI; x++) {
			for (int z = LO; z <= HI; z++) {
				expected.set(x, z, ma.get(x, z) || mb.get(x, z));
			}
		}
		expected.outside = ma.outside || mb.outside;
		assertMatches(expected, result);
		assertEquals(bBefore, b, "the other selection is not modified");
		// the result must not share mutable state with the other selection
		result.addChunk(new ChunkCoord(0, 0));
		result.removeChunk(new ChunkCoord(1, 1));
		assertEquals(bBefore, b);
	}

	@Property(tries = 200)
	void subtractMatchesBruteForceModel(@ForAll("windowSelections") Selection a, @ForAll("windowSelections") Selection b) {
		Model ma = snapshot(a);
		Model mb = snapshot(b);
		Selection bBefore = b.copy();
		Selection result = a.copy();
		result.subtract(b);
		Model expected = new Model();
		for (int x = LO; x <= HI; x++) {
			for (int z = LO; z <= HI; z++) {
				expected.set(x, z, ma.get(x, z) && !mb.get(x, z));
			}
		}
		expected.outside = ma.outside && !mb.outside;
		assertMatches(expected, result);
		assertEquals(bBefore, b, "the other selection is not modified");
		result.addChunk(new ChunkCoord(0, 0));
		result.removeChunk(new ChunkCoord(1, 1));
		assertEquals(bBefore, b);
	}

	@Property(tries = 100)
	void mergeAndSubtractKeepStoredSetsCanonical(@ForAll("windowSelections") Selection a, @ForAll("windowSelections") Selection b) {
		Selection merged = a.copy();
		merged.merge(b);
		Selection subtracted = a.copy();
		subtracted.subtract(b);
		for (Selection s : List.of(merged, subtracted)) {
			for (RegionCoord region : s.storedRegions()) {
				assertFalse(s.storedChunks(region).isEmpty());
			}
			// rebuilding the same content from scratch gives a structurally equal selection
			Selection rebuilt = new Selection();
			for (int x = LO; x <= HI; x++) {
				for (int z = LO; z <= HI; z++) {
					if (s.isChunkSelected(x, z) != s.isInverted()) {
						rebuilt.addChunk(new ChunkCoord(x, z));
					}
				}
			}
			rebuilt.setInverted(s.isInverted());
			assertEquals(rebuilt, s);
		}
	}

	@Property(tries = 150)
	void radiusMatchesBruteForce(@ForAll("windowSelections") Selection source, @ForAll("windowSelections") Selection clipSelection,
			@ForAll boolean useClip, @ForAll @IntRange(min = 0, max = 4) int radius) {
		Set<RegionCoord> regions = new HashSet<>();
		for (int rx = -1; rx <= 1; rx++) {
			for (int rz = -1; rz <= 1; rz++) {
				regions.add(new RegionCoord(rx, rz));
			}
		}
		Selection base = source.isInverted() ? source.materialize(regions) : source.copy();
		Model baseModel = snapshot(base);

		int margin = 6;
		int size = N + 2 * margin;
		int origin = LO - margin;
		boolean[][] expected = new boolean[size][size];
		double limit = (radius + 0.3) * (radius + 0.3);
		for (int x = LO; x <= HI; x++) {
			for (int z = LO; z <= HI; z++) {
				if (!baseModel.get(x, z)) {
					continue;
				}
				expected[x - origin][z - origin] = true;
				for (int dx = -radius; dx <= radius; dx++) {
					for (int dz = -radius; dz <= radius; dz++) {
						if (dx * dx + dz * dz <= limit && (!useClip || clipSelection.isChunkSelected(x + dx, z + dz))) {
							expected[x + dx - origin][z + dz - origin] = true;
						}
					}
				}
			}
		}

		if (useClip) {
			base.addRadius(radius, clipSelection);
		} else {
			base.addRadius(radius);
		}
		long expectedCount = 0;
		for (int x = origin; x < origin + size; x++) {
			for (int z = origin; z < origin + size; z++) {
				assertEquals(expected[x - origin][z - origin], base.isChunkSelected(x, z), "chunk " + x + "," + z);
				if (expected[x - origin][z - origin]) {
					expectedCount++;
				}
			}
		}
		assertEquals(expectedCount, base.selectedChunkCount());
	}

	@Property(tries = 100)
	void materializeMatchesModel(@ForAll("windowSelections") Selection source) {
		Set<RegionCoord> existing = new HashSet<>();
		for (int rx = -1; rx <= 1; rx++) {
			for (int rz = -1; rz <= 1; rz++) {
				if ((rx + rz) % 2 == 0) {
					existing.add(new RegionCoord(rx, rz));
				}
			}
		}
		existing.add(new RegionCoord(5, 5));
		Selection materialized = source.materialize(existing);
		assertFalse(materialized.isInverted());
		for (int x = LO; x <= HI; x++) {
			for (int z = LO; z <= HI; z++) {
				boolean exists = existing.contains(new ChunkCoord(x, z).region());
				boolean expected = source.isInverted() ? exists && source.isChunkSelected(x, z) : source.isChunkSelected(x, z);
				assertEquals(expected, materialized.isChunkSelected(x, z), "chunk " + x + "," + z);
			}
		}
		if (source.isInverted()) {
			assertTrue(materialized.isRegionSelected(new RegionCoord(5, 5)));
		}
	}

	// ------------------------------------------------------------------ CSV

	@Property(seed = "42", tries = 300)
	void csvRoundTrip(@ForAll("anySelections") Selection selection) throws SelectionFormatException {
		String csv = SelectionCsv.toCsv(selection);
		Selection parsed = SelectionCsv.parse(csv);
		assertEquals(selection, parsed);
		assertEquals(csv, SelectionCsv.toCsv(parsed), "output is deterministic");
		assertEquals(selection.isInverted(), csv.startsWith("inverted\n"));
		// regions are sorted by (x, z) and chunks by index
		RegionCoord previousRegion = null;
		int previousIndex = -1;
		for (String line : csv.lines().toList()) {
			if (line.equals("inverted")) {
				continue;
			}
			String[] f = line.split(";", -1);
			RegionCoord region = new RegionCoord(Integer.parseInt(f[0]), Integer.parseInt(f[1]));
			if (previousRegion != null) {
				assertTrue(previousRegion.compareTo(region) <= 0, "regions in order: " + previousRegion + " then " + region);
			}
			if (f.length == 4) {
				int index = new ChunkCoord(Integer.parseInt(f[2]), Integer.parseInt(f[3])).index();
				if (region.equals(previousRegion)) {
					assertTrue(index > previousIndex, "chunk indices ascend within a region");
				}
				previousIndex = index;
			} else {
				previousIndex = ChunkSet.SIZE;
			}
			previousRegion = region;
		}
	}

	@Property(seed = "42", tries = 300)
	void csvStreamRoundTrip(@ForAll("anySelections") Selection selection) throws IOException, SelectionFormatException {
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		SelectionCsv.write(selection, out);
		assertEquals(selection, SelectionCsv.read(new ByteArrayInputStream(out.toByteArray())));
	}

	@Property(seed = "42", tries = 1000)
	void readerOnlyThrowsFormatExceptionForGarbageText(
			@ForAll("garbageText") String text) throws SelectionFormatException {
		Selection parsed;
		try {
			parsed = SelectionCsv.read(new java.io.StringReader(text), new SelectionCsv.Limits(20, 24));
		} catch (SelectionFormatException ex) {
			assertTrue(ex.lineNumber() >= 1);
			return;
		} catch (IOException ex) {
			throw new AssertionError(ex);
		}
		// whatever was accepted must survive a round trip
		assertEquals(parsed, SelectionCsv.parse(SelectionCsv.toCsv(parsed)));
	}

	@Property(seed = "42", tries = 500)
	void readerOnlyThrowsFormatExceptionForGarbageBytes(@ForAll @Size(max = 200) byte[] bytes) throws IOException {
		try {
			SelectionCsv.read(new ByteArrayInputStream(bytes), new SelectionCsv.Limits(20, 24));
		} catch (SelectionFormatException ex) {
			assertTrue(ex.lineNumber() >= 1);
		}
	}

	@Provide
	Arbitrary<String> garbageText() {
		return Arbitraries.strings().withChars("0123456789;;;-+ \n\n\r\tinverted.e").ofMaxLength(200);
	}
}
