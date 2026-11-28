package de.mcaseserver.core.selection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Chunk selection of one world dimension.
 *
 * <p>Model: a map from region to a non-empty {@link ChunkSet} (the <em>stored</em> set) plus a global inverted flag.
 * A chunk is selected if it is in the stored set XOR the selection is inverted. A region whose stored set holds all
 * 1024 chunks is stored as the shared {@link ChunkSet#FULL} sentinel (the original used {@code null} for this). The map
 * is kept canonical: no empty entries, and a complete set is always {@link ChunkSet#FULL}, so {@link #equals} is
 * structural. Nothing in the public API returns or accepts {@code null}.
 *
 * <p>World limits: regions must lie within +-{@link RegionCoord#MAX_ABS}, chunks within {@link ChunkCoord#MIN}..{@link ChunkCoord#MAX};
 * mutators throw {@link IllegalArgumentException} for others. Queries do not validate. For counting purposes the
 * "world" of an inverted selection is every chunk of every region within the region limit
 * ({@link #WORLD_CHUNK_COUNT}), even though the chunk limit is slightly smaller at the edges.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.selection.Selection), MIT License.
 *
 * <p>Deviations from the original: no {@code null} values; merge/subtract are derived from set algebra on the stored
 * sets and never alias the other selection's sets (the original stores them by reference); {@code invertAll} builds a new
 * map instead of modifying it while iterating; {@code addRadius} and {@link #invertRegionsWithSelection()} refuse
 * inverted selections (the original silently applied the radius to the unselected chunks); counts are {@code long}.
 * Not ported: file I/O (see {@link SelectionCsv}), {@code getTrueSelection(WorldDirectories)} (see
 * {@link #materialize(Set)}), {@code Stats} buckets, {@code one()}, serialization. Not thread-safe.
 */
public final class Selection {
	/** Largest radius accepted by {@link #addRadius(int, Selection)}. */
	public static final int MAX_RADIUS = 128;

	/** Number of regions within the world limits. */
	public static final long WORLD_REGION_COUNT = RegionCoord.WORLD_AXIS_COUNT * RegionCoord.WORLD_AXIS_COUNT;

	/** Number of chunks in all regions within the world limits. */
	public static final long WORLD_CHUNK_COUNT = WORLD_REGION_COUNT * ChunkSet.SIZE;

	/** How much of a region is selected. */
	public enum RegionState {
		NONE, PARTIAL, FULL
	}

	private Map<Long, ChunkSet> stored = new HashMap<>();
	private boolean inverted;

	public Selection() {
	}

	/** Returns a deep copy. */
	public Selection copy() {
		Selection result = new Selection();
		result.stored = copyMap(stored);
		result.inverted = inverted;
		return result;
	}

	// ---------------------------------------------------------------- state

	public boolean isInverted() {
		return inverted;
	}

	/** Sets the inverted flag without touching the stored sets. This changes which chunks are selected. */
	public void setInverted(boolean inverted) {
		this.inverted = inverted;
	}

	/** Toggles the global inverted flag (what the original calls "invert selection"). */
	public void invert() {
		inverted = !inverted;
	}

	/** True if nothing is stored and the selection is not inverted. */
	public boolean isEmpty() {
		return !inverted && stored.isEmpty();
	}

	/** Removes everything and resets the inverted flag. */
	public void clear() {
		stored = new HashMap<>();
		inverted = false;
	}

	// -------------------------------------------------------------- queries

	public boolean isChunkSelected(ChunkCoord chunk) {
		return isChunkSelected(chunk.x(), chunk.z());
	}

	public boolean isChunkSelected(int cx, int cz) {
		ChunkSet set = stored.get(RegionCoord.pack(cx >> 5, cz >> 5));
		return (set != null && set.get(ChunkCoord.indexOf(cx, cz))) != inverted;
	}

	public RegionState regionState(RegionCoord region) {
		ChunkSet set = stored.get(region.key());
		if (set == null) {
			return inverted ? RegionState.FULL : RegionState.NONE;
		}
		if (set.isFull()) {
			return inverted ? RegionState.NONE : RegionState.FULL;
		}
		return RegionState.PARTIAL;
	}

	/** True if all 1024 chunks of the region are selected. */
	public boolean isRegionSelected(RegionCoord region) {
		return regionState(region) == RegionState.FULL;
	}

	/** True if at least one chunk of the region is selected (partially or fully). */
	public boolean isAnyChunkInRegionSelected(RegionCoord region) {
		return regionState(region) != RegionState.NONE;
	}

	/** The selected chunks of one region as an immutable set (takes the inverted flag into account). */
	public ChunkSet selectedChunks(RegionCoord region) {
		ChunkSet set = stored.get(region.key());
		if (set == null) {
			return inverted ? ChunkSet.FULL : ChunkSet.EMPTY;
		}
		return inverted ? normalize(set.flip()) : set.immutableCopy();
	}

	/** Regions with a stored entry, sorted by x then z. For an inverted selection these are the exceptions. */
	public List<RegionCoord> storedRegions() {
		List<RegionCoord> result = new ArrayList<>(stored.size());
		for (Long key : stored.keySet()) {
			result.add(RegionCoord.fromKey(key));
		}
		result.sort(null);
		return result;
	}

	/** The stored chunk set of a region as an immutable set, ignoring the inverted flag. Empty if not stored. */
	public ChunkSet storedChunks(RegionCoord region) {
		ChunkSet set = stored.get(region.key());
		return set == null ? ChunkSet.EMPTY : set.immutableCopy();
	}

	public int storedRegionCount() {
		return stored.size();
	}

	/** Number of chunks in the stored sets, ignoring the inverted flag (the original {@code count()}). */
	public long storedChunkCount() {
		long total = 0;
		for (ChunkSet set : stored.values()) {
			total += set.size();
		}
		return total;
	}

	/** Number of selected chunks; for an inverted selection all chunks of the world minus the stored ones. */
	public long selectedChunkCount() {
		long count = storedChunkCount();
		return inverted ? WORLD_CHUNK_COUNT - count : count;
	}

	/** Number of regions in which all 1024 chunks are selected. */
	public long fullRegionCount() {
		if (inverted) {
			return WORLD_REGION_COUNT - stored.size();
		}
		long count = 0;
		for (ChunkSet set : stored.values()) {
			if (set.isFull()) {
				count++;
			}
		}
		return count;
	}

	/** Number of regions in which some, but not all, chunks are selected. */
	public long partialRegionCount() {
		long count = 0;
		for (ChunkSet set : stored.values()) {
			if (!set.isFull()) {
				count++;
			}
		}
		return count;
	}

	// ------------------------------------------------------------ mutators

	/** Selects a chunk. Returns true if the selection changed. */
	public boolean addChunk(ChunkCoord chunk) {
		requireInWorld(chunk);
		return inverted ? storedClear(chunk.region().key(), chunk.index()) : storedSet(chunk.region().key(), chunk.index());
	}

	/** Deselects a chunk. Returns true if the selection changed. */
	public boolean removeChunk(ChunkCoord chunk) {
		requireInWorld(chunk);
		return inverted ? storedSet(chunk.region().key(), chunk.index()) : storedClear(chunk.region().key(), chunk.index());
	}

	/** Selects all chunks of a region. Returns the number of chunks that became selected. */
	public int addRegion(RegionCoord region) {
		requireInWorld(region);
		return inverted ? storedRemoveRegion(region.key()) : storedAddRegion(region.key());
	}

	/** Deselects all chunks of a region. Returns the number of chunks that became deselected. */
	public int removeRegion(RegionCoord region) {
		requireInWorld(region);
		return inverted ? storedAddRegion(region.key()) : storedRemoveRegion(region.key());
	}

	/**
	 * "Invert regions with selection": in every region that has a selection, selected and unselected chunks swap;
	 * a fully selected region becomes empty. Regions without selection stay empty. Not defined for an inverted
	 * selection (the original UI disables it), which throws {@link IllegalStateException}.
	 */
	public void invertRegionsWithSelection() {
		if (inverted) {
			throw new IllegalStateException("cannot invert regions of an inverted selection");
		}
		Map<Long, ChunkSet> result = new HashMap<>();
		for (Map.Entry<Long, ChunkSet> entry : stored.entrySet()) {
			ChunkSet flipped = normalize(entry.getValue().flip());
			if (!flipped.isEmpty()) {
				result.put(entry.getKey(), flipped);
			}
		}
		stored = result;
	}

	/** Union: afterwards a chunk is selected if it was selected in this or in {@code other}. */
	public void merge(Selection other) {
		Map<Long, ChunkSet> s1 = stored;
		Map<Long, ChunkSet> s2 = other.stored;
		boolean i1 = inverted;
		boolean i2 = other.inverted;
		if (!i1 && !i2) {
			stored = combine(s1, s2, SetOp.UNION);
		} else if (i1 && !i2) {
			stored = combine(s1, s2, SetOp.DIFFERENCE);
		} else if (!i1) {
			stored = combine(s2, s1, SetOp.DIFFERENCE);
			inverted = true;
		} else {
			stored = combine(s1, s2, SetOp.INTERSECTION);
		}
	}

	/** Difference: afterwards a chunk is selected if it was selected in this but not in {@code other}. */
	public void subtract(Selection other) {
		Map<Long, ChunkSet> s1 = stored;
		Map<Long, ChunkSet> s2 = other.stored;
		boolean i1 = inverted;
		boolean i2 = other.inverted;
		if (!i1 && !i2) {
			stored = combine(s1, s2, SetOp.DIFFERENCE);
		} else if (i1 && !i2) {
			stored = combine(s1, s2, SetOp.UNION);
		} else if (!i1) {
			stored = combine(s1, s2, SetOp.INTERSECTION);
		} else {
			stored = combine(s2, s1, SetOp.DIFFERENCE);
			inverted = false;
		}
	}

	/**
	 * Selects every chunk whose distance to a selected chunk is within the radius: all chunks with
	 * {@code dx*dx + dz*dz <= (radius + 0.3)^2}. Chunks outside the world limits are skipped.
	 *
	 * @param radius 0..{@value #MAX_RADIUS}
	 * @throws IllegalArgumentException if the radius is out of range
	 * @throws IllegalStateException if this selection is inverted (use {@link #materialize(Set)} first)
	 */
	public void addRadius(int radius) {
		addRadiusImpl(radius, null);
	}

	/** Like {@link #addRadius(int)}, but only chunks that are selected in {@code clip} are added. */
	public void addRadius(int radius, Selection clip) {
		addRadiusImpl(radius, Objects.requireNonNull(clip, "clip"));
	}

	@SuppressWarnings("ReferenceEquality")
	private void addRadiusImpl(int radius, Selection clipOrNull) {
		if (radius < 0 || radius > MAX_RADIUS) {
			throw new IllegalArgumentException("radius must be within 0.." + MAX_RADIUS + ": " + radius);
		}
		if (inverted) {
			throw new IllegalStateException("cannot add a radius to an inverted selection");
		}
		if (radius == 0) {
			return;
		}
		Selection clip = clipOrNull == this ? copy() : clipOrNull;

		// A chunk whose four neighbours are all selected adds nothing: every chunk within its radius is also within the
		// radius of the neighbour that lies closer to it. Only boundary chunks are therefore used as sources.
		List<ChunkCoord> sources = new ArrayList<>();
		for (Map.Entry<Long, ChunkSet> entry : stored.entrySet()) {
			RegionCoord region = RegionCoord.fromKey(entry.getKey());
			ChunkSet set = entry.getValue();
			for (int index : set) {
				ChunkCoord c = region.chunk(index);
				int lx = index & 31;
				int lz = index >> 5;
				if (!neighbourSelected(set, lx - 1, lz, c.x() - 1, c.z())
						|| !neighbourSelected(set, lx + 1, lz, c.x() + 1, c.z())
						|| !neighbourSelected(set, lx, lz - 1, c.x(), c.z() - 1)
						|| !neighbourSelected(set, lx, lz + 1, c.x(), c.z() + 1)) {
					sources.add(c);
				}
			}
		}

		double radiusSquared = ((double) radius + 0.3) * ((double) radius + 0.3);
		int[] halfWidth = new int[2 * radius + 1];
		for (int dz = -radius; dz <= radius; dz++) {
			int dx = radius;
			while (dx * dx + dz * dz > radiusSquared) {
				dx--;
			}
			halfWidth[dz + radius] = dx;
		}
		for (ChunkCoord source : sources) {
			for (int dz = -radius; dz <= radius; dz++) {
				int z = source.z() + dz;
				int w = halfWidth[dz + radius];
				if (w < 0) {
					continue;
				}
				for (int x = source.x() - w; x <= source.x() + w; x++) {
					if (ChunkCoord.inWorld(x, z) && (clip == null || clip.isChunkSelected(x, z))) {
						storedSet(RegionCoord.pack(x >> 5, z >> 5), ChunkCoord.indexOf(x, z));
					}
				}
			}
		}
	}

	private boolean neighbourSelected(ChunkSet set, int lx, int lz, int cx, int cz) {
		if (lx >= 0 && lx < 32 && lz >= 0 && lz < 32) {
			return set.get(lx + lz * 32);
		}
		return isChunkSelected(cx, cz);
	}

	/**
	 * Returns a non-inverted selection with the same chunks as this one, limited to the given existing regions if
	 * this selection is inverted (replaces the original {@code getTrueSelection(world)}; the caller collects the existing
	 * regions). A non-inverted selection is returned as an unchanged copy; it is not clipped to the existing regions.
	 *
	 * @throws IllegalArgumentException if an existing region is outside the world limits
	 */
	public Selection materialize(Set<RegionCoord> existingRegions) {
		Selection result = new Selection();
		if (!inverted) {
			result.stored = copyMap(stored);
			return result;
		}
		for (RegionCoord region : existingRegions) {
			requireInWorld(region);
			ChunkSet set = stored.get(region.key());
			if (set == null) {
				result.stored.put(region.key(), ChunkSet.FULL);
			} else if (!set.isFull()) {
				result.stored.put(region.key(), set.flip());
			}
		}
		return result;
	}

	// ------------------------------------------------------ stored-set ops

	private boolean storedSet(long key, int index) {
		ChunkSet set = stored.get(key);
		if (set == null) {
			ChunkSet created = new ChunkSet();
			created.set(index);
			stored.put(key, created);
			return true;
		}
		if (set.get(index)) {
			return false;
		}
		// A partial set in the map is always mutable and exclusively owned.
		set.set(index);
		if (set.isFull()) {
			stored.put(key, ChunkSet.FULL);
		}
		return true;
	}

	private boolean storedClear(long key, int index) {
		ChunkSet set = stored.get(key);
		if (set == null || !set.get(index)) {
			return false;
		}
		ChunkSet updated = set.isImmutable() ? set.copy() : set;
		updated.clear(index);
		store(key, updated);
		return true;
	}

	private int storedAddRegion(long key) {
		ChunkSet set = stored.put(key, ChunkSet.FULL);
		return set == null ? ChunkSet.SIZE : ChunkSet.SIZE - set.size();
	}

	private int storedRemoveRegion(long key) {
		ChunkSet set = stored.remove(key);
		return set == null ? 0 : set.size();
	}

	private void store(long key, ChunkSet set) {
		ChunkSet normalized = normalize(set);
		if (normalized.isEmpty()) {
			stored.remove(key);
		} else {
			stored.put(key, normalized);
		}
	}

	/** Maps empty and complete sets to the shared sentinels. */
	private static ChunkSet normalize(ChunkSet set) {
		if (set.isEmpty()) {
			return ChunkSet.EMPTY;
		}
		return set.isFull() ? ChunkSet.FULL : set;
	}

	private enum SetOp {
		UNION, INTERSECTION, DIFFERENCE
	}

	/** Combines two stored maps into a new one; the result shares no mutable set with the inputs. */
	private static Map<Long, ChunkSet> combine(Map<Long, ChunkSet> a, Map<Long, ChunkSet> b, SetOp op) {
		return switch (op) {
			case UNION -> union(a, b);
			case INTERSECTION -> intersection(a, b);
			case DIFFERENCE -> difference(a, b);
		};
	}

	private static Map<Long, ChunkSet> union(Map<Long, ChunkSet> a, Map<Long, ChunkSet> b) {
		Map<Long, ChunkSet> result = copyMap(a);
		for (Map.Entry<Long, ChunkSet> entry : b.entrySet()) {
			ChunkSet existing = result.get(entry.getKey());
			if (existing == null) {
				result.put(entry.getKey(), own(entry.getValue()));
			} else {
				ChunkSet merged = existing.copy();
				merged.or(entry.getValue());
				result.put(entry.getKey(), normalize(merged));
			}
		}
		return result;
	}

	private static Map<Long, ChunkSet> intersection(Map<Long, ChunkSet> a, Map<Long, ChunkSet> b) {
		Map<Long, ChunkSet> result = new HashMap<>();
		for (Map.Entry<Long, ChunkSet> entry : a.entrySet()) {
			ChunkSet other = b.get(entry.getKey());
			if (other != null) {
				ChunkSet both = entry.getValue().copy();
				both.and(other);
				putIfNotEmpty(result, entry.getKey(), both);
			}
		}
		return result;
	}

	private static Map<Long, ChunkSet> difference(Map<Long, ChunkSet> a, Map<Long, ChunkSet> b) {
		Map<Long, ChunkSet> result = new HashMap<>();
		for (Map.Entry<Long, ChunkSet> entry : a.entrySet()) {
			ChunkSet other = b.get(entry.getKey());
			if (other == null) {
				result.put(entry.getKey(), own(entry.getValue()));
			} else {
				ChunkSet rest = entry.getValue().copy();
				rest.andNot(other);
				putIfNotEmpty(result, entry.getKey(), rest);
			}
		}
		return result;
	}

	private static void putIfNotEmpty(Map<Long, ChunkSet> map, Long key, ChunkSet set) {
		ChunkSet normalized = normalize(set);
		if (!normalized.isEmpty()) {
			map.put(key, normalized);
		}
	}

	private static ChunkSet own(ChunkSet set) {
		return set.isImmutable() ? set : set.copy();
	}

	private static Map<Long, ChunkSet> copyMap(Map<Long, ChunkSet> source) {
		Map<Long, ChunkSet> result = new HashMap<>(Math.max(16, source.size() * 2));
		for (Map.Entry<Long, ChunkSet> entry : source.entrySet()) {
			result.put(entry.getKey(), own(entry.getValue()));
		}
		return result;
	}

	// ----------------------------------------------------------- validation

	private static void requireInWorld(ChunkCoord chunk) {
		if (!chunk.isInWorld()) {
			throw new IllegalArgumentException("chunk outside the world limits (" + ChunkCoord.MIN + ".." + ChunkCoord.MAX + "): " + chunk);
		}
	}

	private static void requireInWorld(RegionCoord region) {
		if (!region.isInWorld()) {
			throw new IllegalArgumentException("region outside the world limits (+-" + RegionCoord.MAX_ABS + "): " + region);
		}
	}

	// ----------------------------------------------------- equals/toString

	/** Structural equality: same stored sets and same inverted flag. */
	@Override
	public boolean equals(Object obj) {
		return obj instanceof Selection other && inverted == other.inverted && stored.equals(other.stored);
	}

	@Override
	public int hashCode() {
		return stored.hashCode() * 31 + Boolean.hashCode(inverted);
	}

	@Override
	public String toString() {
		return "Selection[inverted=" + inverted + ", storedRegions=" + stored.size() + ", storedChunks=" + storedChunkCount() + "]";
	}
}
