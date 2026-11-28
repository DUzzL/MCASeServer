package de.mcaseserver.core.selection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.selection.Selection.RegionState;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SelectionTest {
	private static ChunkCoord chunk(int x, int z) {
		return new ChunkCoord(x, z);
	}

	private static RegionCoord region(int x, int z) {
		return new RegionCoord(x, z);
	}

	private static Selection ofChunks(ChunkCoord... chunks) {
		Selection s = new Selection();
		for (ChunkCoord c : chunks) {
			s.addChunk(c);
		}
		return s;
	}

	@Test
	void emptySelection() {
		Selection s = new Selection();
		assertTrue(s.isEmpty());
		assertFalse(s.isInverted());
		assertFalse(s.isChunkSelected(0, 0));
		assertEquals(RegionState.NONE, s.regionState(region(0, 0)));
		assertEquals(0, s.selectedChunkCount());
		assertEquals(0, s.fullRegionCount());
		assertEquals(0, s.partialRegionCount());
		assertTrue(s.selectedChunks(region(0, 0)).isEmpty());
	}

	@Test
	void addAndRemoveChunk() {
		Selection s = new Selection();
		assertTrue(s.addChunk(chunk(-1, -1)));
		assertFalse(s.addChunk(chunk(-1, -1)));
		assertTrue(s.isChunkSelected(-1, -1));
		assertTrue(s.isChunkSelected(chunk(-1, -1)));
		assertFalse(s.isChunkSelected(0, 0));
		assertEquals(RegionState.PARTIAL, s.regionState(region(-1, -1)));
		assertTrue(s.isAnyChunkInRegionSelected(region(-1, -1)));
		assertFalse(s.isRegionSelected(region(-1, -1)));
		assertEquals(1, s.selectedChunkCount());
		assertEquals(1, s.partialRegionCount());
		assertTrue(s.removeChunk(chunk(-1, -1)));
		assertFalse(s.removeChunk(chunk(-1, -1)));
		assertTrue(s.isEmpty(), "an emptied region entry is removed");
		assertEquals(0, s.storedRegionCount());
	}

	@Test
	void addingAllChunksOfARegionMakesItFull() {
		Selection byChunks = new Selection();
		for (int i = 0; i < 1024; i++) {
			byChunks.addChunk(region(2, -3).chunk(i));
		}
		Selection byRegion = new Selection();
		assertEquals(1024, byRegion.addRegion(region(2, -3)));
		assertTrue(byChunks.isRegionSelected(region(2, -3)));
		assertEquals(RegionState.FULL, byChunks.regionState(region(2, -3)));
		assertEquals(byRegion, byChunks);
		assertEquals(byRegion.hashCode(), byChunks.hashCode());
		assertEquals(1, byChunks.fullRegionCount());
		assertEquals(0, byChunks.partialRegionCount());
		assertEquals(1024, byChunks.selectedChunkCount());
	}

	@Test
	void removingOneChunkFromFullRegion() {
		Selection s = new Selection();
		s.addRegion(region(0, 0));
		assertTrue(s.removeChunk(chunk(5, 7)));
		assertEquals(RegionState.PARTIAL, s.regionState(region(0, 0)));
		assertFalse(s.isChunkSelected(5, 7));
		assertTrue(s.isChunkSelected(6, 7));
		assertEquals(1023, s.selectedChunkCount());
		assertEquals(1023, s.selectedChunks(region(0, 0)).size());
	}

	@Test
	void regionOperationsReturnChangedChunkCounts() {
		Selection s = ofChunks(chunk(0, 0), chunk(1, 0), chunk(2, 0));
		assertEquals(1021, s.addRegion(region(0, 0)));
		assertEquals(0, s.addRegion(region(0, 0)));
		assertEquals(1024, s.removeRegion(region(0, 0)));
		assertEquals(0, s.removeRegion(region(0, 0)));
		assertTrue(s.isEmpty());
	}

	@Test
	void invertFlagSemantics() {
		Selection s = ofChunks(chunk(0, 0));
		s.addRegion(region(1, 0));
		s.invert();
		assertTrue(s.isInverted());
		assertFalse(s.isEmpty());
		// the stored chunk is now the only chunk of its region that is not selected
		assertFalse(s.isChunkSelected(0, 0));
		assertTrue(s.isChunkSelected(1, 0));
		assertEquals(RegionState.PARTIAL, s.regionState(region(0, 0)));
		// the stored full region is now not selected at all
		assertEquals(RegionState.NONE, s.regionState(region(1, 0)));
		assertFalse(s.isAnyChunkInRegionSelected(region(1, 0)));
		// untouched regions are fully selected
		assertEquals(RegionState.FULL, s.regionState(region(5, 5)));
		assertTrue(s.isChunkSelected(1000, -1000));
		assertEquals(1023, s.selectedChunks(region(0, 0)).size());
		assertFalse(s.selectedChunks(region(0, 0)).get(0));
		assertTrue(s.selectedChunks(region(5, 5)).isFull());
		assertTrue(s.selectedChunks(region(1, 0)).isEmpty());
		s.invert();
		assertFalse(s.isInverted());
		assertTrue(s.isChunkSelected(0, 0));
	}

	@Test
	void mutatorsOnInvertedSelection() {
		Selection s = new Selection();
		s.invert();
		assertTrue(s.isChunkSelected(7, 7));
		// deselecting a chunk stores it
		assertTrue(s.removeChunk(chunk(7, 7)));
		assertFalse(s.removeChunk(chunk(7, 7)));
		assertFalse(s.isChunkSelected(7, 7));
		assertEquals(RegionState.PARTIAL, s.regionState(region(0, 0)));
		// selecting it again drops the stored entry
		assertTrue(s.addChunk(chunk(7, 7)));
		assertFalse(s.addChunk(chunk(7, 7)));
		assertEquals(0, s.storedRegionCount());
		// deselecting a region
		assertEquals(1024, s.removeRegion(region(3, 3)));
		assertEquals(0, s.removeRegion(region(3, 3)));
		assertEquals(RegionState.NONE, s.regionState(region(3, 3)));
		// adding a partially deselected region back
		s.addChunk(chunk(96, 96));
		assertEquals(1023, s.addRegion(region(3, 3)), "the chunk selected before is not counted again");
		assertEquals(RegionState.FULL, s.regionState(region(3, 3)));
	}

	@Test
	void addRegionToInvertedSelectionReturnsNumberOfNewlySelectedChunks() {
		Selection s = new Selection();
		s.invert();
		s.removeChunk(chunk(0, 0));
		s.removeChunk(chunk(1, 0));
		assertEquals(2, s.addRegion(region(0, 0)));
		assertEquals(0, s.addRegion(region(0, 0)));
		assertEquals(0, s.storedRegionCount());
	}

	@Test
	void clearResetsInvertedFlag() {
		Selection s = ofChunks(chunk(1, 1));
		s.invert();
		s.clear();
		assertTrue(s.isEmpty());
		assertFalse(s.isInverted());
	}

	@Test
	void invertRegionsWithSelection() {
		Selection s = ofChunks(chunk(0, 0), chunk(1, 0));
		s.addRegion(region(5, 5));
		s.invertRegionsWithSelection();
		// partial region: chunks swap
		assertFalse(s.isChunkSelected(0, 0));
		assertFalse(s.isChunkSelected(1, 0));
		assertTrue(s.isChunkSelected(2, 0));
		assertEquals(1022, s.selectedChunks(region(0, 0)).size());
		// fully selected region becomes empty and is removed
		assertEquals(RegionState.NONE, s.regionState(region(5, 5)));
		assertEquals(1, s.storedRegionCount());
		// regions that had no selection stay empty
		assertFalse(s.isChunkSelected(100, 100));
		// applying it twice restores a partial region
		s.invertRegionsWithSelection();
		assertEquals(ofChunks(chunk(0, 0), chunk(1, 0)), s);
	}

	@Test
	void invertRegionsWithSelectionIsRejectedWhenInverted() {
		Selection s = ofChunks(chunk(0, 0));
		s.invert();
		assertThrows(IllegalStateException.class, s::invertRegionsWithSelection);
		assertTrue(s.isInverted());
		assertFalse(s.isChunkSelected(0, 0), "a rejected call leaves the selection unchanged");
	}

	@Test
	void mergeWithFullRegions() {
		Selection a = ofChunks(chunk(0, 0), chunk(33, 0));
		a.addRegion(region(0, 1));
		Selection b = ofChunks(chunk(1, 0));
		b.addRegion(region(1, 0));
		b.addRegion(region(0, 1));
		a.merge(b);
		assertTrue(a.isChunkSelected(0, 0));
		assertTrue(a.isChunkSelected(1, 0));
		assertFalse(a.isChunkSelected(2, 0));
		assertEquals(RegionState.FULL, a.regionState(region(1, 0)), "a full region absorbs a partial one");
		assertEquals(RegionState.FULL, a.regionState(region(0, 1)));
		assertEquals(2 + 2 * 1024, a.selectedChunkCount());
		// the other selection is not modified and shares no state with the result
		assertEquals(3, b.storedRegionCount());
		a.removeChunk(chunk(1, 0));
		assertTrue(b.isChunkSelected(1, 0));
	}

	@Test
	void mergeDoesNotAliasOtherSelection() {
		Selection a = new Selection();
		Selection b = ofChunks(chunk(0, 0));
		a.merge(b);
		a.addChunk(chunk(1, 0));
		assertFalse(b.isChunkSelected(1, 0));
		assertEquals(1, b.selectedChunkCount());
	}

	@Test
	void mergeInvertedCases() {
		Selection partial = ofChunks(chunk(0, 0), chunk(1, 0));
		Selection other = ofChunks(chunk(1, 0), chunk(2, 0));

		// inverted + normal: everything except (stored minus other)
		Selection a = partial.copy();
		a.invert();
		a.merge(other);
		assertTrue(a.isInverted());
		assertFalse(a.isChunkSelected(0, 0));
		assertTrue(a.isChunkSelected(1, 0));
		assertTrue(a.isChunkSelected(2, 0));
		assertTrue(a.isChunkSelected(3, 0));

		// normal + inverted
		Selection b = other.copy();
		Selection inv = partial.copy();
		inv.invert();
		b.merge(inv);
		assertTrue(b.isInverted());
		assertFalse(b.isChunkSelected(0, 0));
		assertTrue(b.isChunkSelected(1, 0));
		assertTrue(b.isChunkSelected(2, 0));
		assertTrue(b.isChunkSelected(3, 0));

		// inverted + inverted: unselected only where both leave it unselected
		Selection c = partial.copy();
		c.invert();
		Selection inv2 = other.copy();
		inv2.invert();
		c.merge(inv2);
		assertTrue(c.isInverted());
		assertTrue(c.isChunkSelected(0, 0));
		assertFalse(c.isChunkSelected(1, 0));
		assertTrue(c.isChunkSelected(2, 0));
	}

	@Test
	void mergeOfInvertedSelectionsDropsRegionsThatBecomeFullySelected() {
		Selection a = new Selection();
		a.addRegion(region(0, 0));
		a.invert();
		Selection b = new Selection();
		b.addChunk(chunk(0, 0));
		b.invert();
		// a deselects region (0,0) entirely, b deselects chunk 0/0: the union of the selections selects everything
		// except chunks deselected in both
		a.merge(b);
		assertTrue(a.isInverted());
		assertFalse(a.isChunkSelected(0, 0));
		assertTrue(a.isChunkSelected(1, 0));
		assertEquals(1, a.storedChunkCount());
	}

	@Test
	void subtractWithFullRegions() {
		Selection a = new Selection();
		a.addRegion(region(0, 0));
		a.addRegion(region(1, 0));
		a.addChunk(chunk(0, 32));
		Selection b = ofChunks(chunk(3, 3), chunk(0, 32));
		b.addRegion(region(1, 0));
		a.subtract(b);
		assertEquals(RegionState.PARTIAL, a.regionState(region(0, 0)));
		assertFalse(a.isChunkSelected(3, 3));
		assertTrue(a.isChunkSelected(4, 3));
		assertEquals(RegionState.NONE, a.regionState(region(1, 0)), "subtracting a full region removes the region");
		assertEquals(RegionState.NONE, a.regionState(region(0, 1)), "an emptied region entry is removed");
		assertEquals(1023, a.selectedChunkCount());
		assertEquals(1, a.storedRegionCount());
	}

	@Test
	void subtractPartialFromFullRegionLeavesRemainder() {
		Selection a = new Selection();
		a.addRegion(region(0, 0));
		Selection b = ofChunks(chunk(0, 0));
		a.subtract(b);
		assertEquals(1023, a.selectedChunkCount());
		assertFalse(a.isChunkSelected(0, 0));
		assertEquals(1023, a.selectedChunks(region(0, 0)).size());
	}

	@Test
	void subtractInvertedCases() {
		Selection base = ofChunks(chunk(0, 0), chunk(1, 0), chunk(2, 0));
		Selection other = ofChunks(chunk(1, 0), chunk(9, 9));

		Selection inverted = other.copy();
		inverted.invert();
		// normal minus inverted = intersection
		Selection a = base.copy();
		a.subtract(inverted);
		assertFalse(a.isInverted());
		assertEquals(ofChunks(chunk(1, 0)), a);

		// inverted minus normal = inverted union
		Selection b = base.copy();
		b.invert();
		b.subtract(other);
		assertTrue(b.isInverted());
		assertFalse(b.isChunkSelected(0, 0));
		assertFalse(b.isChunkSelected(1, 0));
		assertFalse(b.isChunkSelected(9, 9));
		assertTrue(b.isChunkSelected(3, 0));

		// inverted minus inverted
		Selection c = base.copy();
		c.invert();
		Selection d = other.copy();
		d.invert();
		c.subtract(d);
		assertFalse(c.isInverted());
		assertEquals(ofChunks(chunk(9, 9)), c);
	}

	@Test
	void subtractSelfIsEmptyAndMergeSelfIsIdentity() {
		Selection s = ofChunks(chunk(3, 4), chunk(-40, 70));
		s.addRegion(region(2, 2));
		Selection copy = s.copy();
		s.merge(s);
		assertEquals(copy, s);
		s.subtract(s);
		assertTrue(s.isEmpty());
		Selection inv = copy.copy();
		inv.invert();
		inv.subtract(inv);
		assertTrue(inv.isEmpty());
	}

	@Test
	void materializeOfInvertedSelection() {
		Selection s = new Selection();
		s.addRegion(region(1, 1));
		s.addChunk(chunk(0, 0));
		s.invert();
		Selection m = s.materialize(Set.of(region(0, 0), region(1, 1), region(2, 2)));
		assertFalse(m.isInverted());
		// region with a stored partial set: complement
		assertEquals(1023, m.selectedChunks(region(0, 0)).size());
		assertFalse(m.isChunkSelected(0, 0));
		// region stored as fully excluded is dropped
		assertEquals(RegionState.NONE, m.regionState(region(1, 1)));
		// region without an entry is fully selected
		assertEquals(RegionState.FULL, m.regionState(region(2, 2)));
		assertEquals(1023 + 1024, m.selectedChunkCount());
		// regions that do not exist are not part of the result
		assertEquals(RegionState.NONE, m.regionState(region(7, 7)));
		// the original is untouched
		assertTrue(s.isInverted());
	}

	@Test
	void materializeOfNormalSelectionIsAnIndependentCopy() {
		Selection s = ofChunks(chunk(0, 0));
		Selection m = s.materialize(Set.of());
		assertEquals(s, m);
		m.addChunk(chunk(1, 1));
		assertFalse(s.isChunkSelected(1, 1));
	}

	@Test
	void materializeRejectsRegionsOutsideWorld() {
		Selection s = new Selection();
		s.invert();
		assertThrows(IllegalArgumentException.class, () -> s.materialize(Set.of(region(RegionCoord.MAX_ABS + 1, 0))));
	}

	@Test
	void materializeOfEmptyInvertedSelectionSelectsAllExistingRegions() {
		Selection s = new Selection();
		s.invert();
		Selection m = s.materialize(Set.of(region(0, 0), region(-1, 3)));
		assertEquals(2, m.fullRegionCount());
		assertEquals(2048, m.selectedChunkCount());
	}

	@Test
	void radiusZeroAndOneAroundSingleChunk() {
		Selection s = ofChunks(chunk(0, 0));
		s.addRadius(0);
		assertEquals(1, s.selectedChunkCount());
		s.addRadius(1);
		// dist^2 <= 1.69: the plus shape plus nothing else (diagonal is 2)
		assertEquals(5, s.selectedChunkCount());
		assertTrue(s.isChunkSelected(1, 0) && s.isChunkSelected(-1, 0) && s.isChunkSelected(0, 1) && s.isChunkSelected(0, -1));
		assertFalse(s.isChunkSelected(1, 1));
	}

	@Test
	void radiusTwoMatchesCircleRule() {
		Selection s = ofChunks(chunk(0, 0));
		s.addRadius(2);
		// (r + 0.3)^2 = 5.29: includes (2,1) with dist^2 = 5, excludes (2,2) with 8
		assertTrue(s.isChunkSelected(2, 1));
		assertTrue(s.isChunkSelected(1, 2));
		assertFalse(s.isChunkSelected(2, 2));
		assertEquals(21, s.selectedChunkCount());
	}

	@Test
	void radiusCrossesRegionBordersIncludingNegativeSide() {
		Selection s = ofChunks(chunk(0, 0));
		s.addRadius(3);
		assertTrue(s.isChunkSelected(-3, 0));
		assertEquals(RegionState.PARTIAL, s.regionState(region(-1, 0)));
		assertEquals(RegionState.PARTIAL, s.regionState(region(0, -1)));
	}

	@Test
	void radiusWithClip() {
		Selection s = ofChunks(chunk(0, 0));
		Selection clip = new Selection();
		clip.addChunk(chunk(1, 0));
		clip.addChunk(chunk(0, -1));
		clip.addChunk(chunk(5, 5));
		s.addRadius(1, clip);
		assertEquals(3, s.selectedChunkCount());
		assertTrue(s.isChunkSelected(1, 0));
		assertTrue(s.isChunkSelected(0, -1));
		assertFalse(s.isChunkSelected(-1, 0));
		assertFalse(s.isChunkSelected(5, 5));
	}

	@Test
	void radiusWithInvertedClip() {
		Selection s = ofChunks(chunk(0, 0));
		Selection clip = ofChunks(chunk(1, 0));
		clip.invert();
		s.addRadius(1, clip);
		assertTrue(s.isChunkSelected(-1, 0));
		assertFalse(s.isChunkSelected(1, 0));
		assertEquals(4, s.selectedChunkCount());
	}

	@Test
	void radiusWithSelfAsClipUsesTheOriginalSelection() {
		Selection s = ofChunks(chunk(0, 0), chunk(1, 0));
		s.addRadius(2, s);
		assertEquals(2, s.selectedChunkCount());
	}

	@Test
	void radiusIsLimitedTo0Through128() {
		Selection s = ofChunks(chunk(0, 0));
		assertThrows(IllegalArgumentException.class, () -> s.addRadius(-1));
		assertThrows(IllegalArgumentException.class, () -> s.addRadius(129));
		assertThrows(IllegalArgumentException.class, () -> s.addRadius(Integer.MAX_VALUE));
		assertThrows(IllegalArgumentException.class, () -> s.addRadius(129, new Selection()));
		assertEquals(1, s.selectedChunkCount(), "rejected calls leave the selection unchanged");
		s.addRadius(Selection.MAX_RADIUS);
		// number of lattice points with x^2 + z^2 <= 128.3^2
		long expected = 0;
		double limit = 128.3 * 128.3;
		for (int x = -128; x <= 128; x++) {
			for (int z = -128; z <= 128; z++) {
				if (x * x + z * z <= limit) {
					expected++;
				}
			}
		}
		assertEquals(expected, s.selectedChunkCount());
	}

	@Test
	void radiusOfInvertedSelectionIsRejected() {
		Selection s = ofChunks(chunk(0, 0));
		s.invert();
		assertThrows(IllegalStateException.class, () -> s.addRadius(1));
		assertThrows(IllegalStateException.class, () -> s.addRadius(1, new Selection()));
	}

	@Test
	void radiusSkipsChunksOutsideWorld() {
		Selection s = ofChunks(chunk(ChunkCoord.MAX, 0));
		s.addRadius(2);
		assertFalse(s.isChunkSelected(ChunkCoord.MAX + 1, 0));
		assertTrue(s.isChunkSelected(ChunkCoord.MAX - 2, 0));
		// only the dx <= 0 half of the disc is in the world: row z=0 has 3, rows z=+-1 have 3 each, rows z=+-2 have 2 each
		assertEquals(3 + 3 + 3 + 2 + 2, s.selectedChunkCount());
	}

	@Test
	void radiusOnFullRegionOnlyGrowsAtTheBorder() {
		Selection s = new Selection();
		s.addRegion(region(0, 0));
		s.addRadius(2);
		// two layers on each of the four sides plus three chunks per corner
		assertEquals(1024 + 4 * 64 + 4 * 3, s.selectedChunkCount());
		assertTrue(s.isChunkSelected(-2, 10));
		assertTrue(s.isChunkSelected(33, 10));
		assertTrue(s.isChunkSelected(10, -2));
		assertTrue(s.isChunkSelected(10, 33));
		assertFalse(s.isChunkSelected(-3, 10));
		// corner (-1,-1) is within distance of chunk (0,0); (-2,-2) is not (dist^2 = 8 > 5.29)
		assertTrue(s.isChunkSelected(-1, -1));
		assertFalse(s.isChunkSelected(-2, -2));
	}

	@Test
	void worldLimitsForRegions() {
		Selection s = new Selection();
		assertEquals(1024, s.addRegion(region(58_594, -58_594)));
		assertEquals(1024, s.addRegion(region(-58_594, 58_594)));
		assertThrows(IllegalArgumentException.class, () -> s.addRegion(region(58_595, 0)));
		assertThrows(IllegalArgumentException.class, () -> s.addRegion(region(0, -58_595)));
		assertThrows(IllegalArgumentException.class, () -> s.removeRegion(region(-58_595, 0)));
		assertThrows(IllegalArgumentException.class, () -> s.removeRegion(region(0, 58_595)));
		assertThrows(IllegalArgumentException.class, () -> s.addRegion(region(Integer.MAX_VALUE, 0)));
		assertEquals(2, s.storedRegionCount());
	}

	@Test
	void worldLimitsForChunks() {
		Selection s = new Selection();
		assertTrue(s.addChunk(chunk(1_875_039, -1_875_008)));
		assertTrue(s.addChunk(chunk(-1_875_008, 1_875_039)));
		assertThrows(IllegalArgumentException.class, () -> s.addChunk(chunk(1_875_040, 0)));
		assertThrows(IllegalArgumentException.class, () -> s.addChunk(chunk(0, -1_875_009)));
		assertThrows(IllegalArgumentException.class, () -> s.removeChunk(chunk(-1_875_009, 0)));
		assertThrows(IllegalArgumentException.class, () -> s.removeChunk(chunk(0, 1_875_040)));
		assertThrows(IllegalArgumentException.class, () -> s.addChunk(chunk(Integer.MIN_VALUE, 0)));
		assertEquals(2, s.selectedChunkCount());
	}

	@Test
	void queriesOutsideTheWorldDoNotThrow() {
		Selection s = new Selection();
		assertFalse(s.isChunkSelected(Integer.MAX_VALUE, Integer.MIN_VALUE));
		assertEquals(RegionState.NONE, s.regionState(region(Integer.MAX_VALUE, 0)));
	}

	@Test
	void countsDoNotOverflow() {
		Selection s = new Selection();
		s.invert();
		long expectedRegions = 117_189L * 117_189L;
		assertEquals(expectedRegions, Selection.WORLD_REGION_COUNT);
		assertEquals(expectedRegions * 1024, Selection.WORLD_CHUNK_COUNT);
		assertTrue(Selection.WORLD_CHUNK_COUNT > 10_000_000_000_000L);
		assertEquals(Selection.WORLD_CHUNK_COUNT, s.selectedChunkCount());
		assertEquals(expectedRegions, s.fullRegionCount());
		s.removeChunk(chunk(0, 0));
		s.removeRegion(region(1, 1));
		assertEquals(Selection.WORLD_CHUNK_COUNT - 1 - 1024, s.selectedChunkCount());
		assertEquals(expectedRegions - 2, s.fullRegionCount());
		assertEquals(1, s.partialRegionCount());
	}

	@Test
	void storedViewsIgnoreInversionAndAreSorted() {
		Selection s = new Selection();
		s.addChunk(chunk(0, 32));
		s.addChunk(chunk(0, -1));
		s.addRegion(region(-1, 5));
		s.addChunk(chunk(40, 0));
		assertEquals(List.of(region(-1, 5), region(0, -1), region(0, 1), region(1, 0)), s.storedRegions());
		s.invert();
		assertEquals(List.of(region(-1, 5), region(0, -1), region(0, 1), region(1, 0)), s.storedRegions());
		assertTrue(s.storedChunks(region(-1, 5)).isFull());
		assertEquals(1, s.storedChunks(region(0, 1)).size());
		assertTrue(s.storedChunks(region(9, 9)).isEmpty());
		assertTrue(s.storedChunks(region(0, 1)).isImmutable());
		assertEquals(1027, s.storedChunkCount());
	}

	@Test
	void selectedChunksReturnsImmutableSnapshot() {
		Selection s = ofChunks(chunk(1, 1));
		ChunkSet snapshot = s.selectedChunks(region(0, 0));
		assertThrows(UnsupportedOperationException.class, () -> snapshot.set(5));
		s.addChunk(chunk(2, 2));
		assertEquals(1, snapshot.size(), "a snapshot is not a live view");
	}

	@Test
	void copyIsIndependent() {
		Selection s = ofChunks(chunk(1, 1));
		s.addRegion(region(3, 3));
		Selection copy = s.copy();
		assertEquals(s, copy);
		copy.addChunk(chunk(2, 2));
		copy.removeChunk(chunk(100, 100));
		copy.removeChunk(chunk(1, 1));
		assertTrue(s.isChunkSelected(1, 1));
		assertFalse(s.isChunkSelected(2, 2));
		assertNotEquals(s, copy);
		assertTrue(s.toString().contains("storedRegions=2"));
	}
}
