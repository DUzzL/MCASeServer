package de.mcaseserver.core.ops;

import de.mcaseserver.core.chunk.SectionRange;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import java.util.List;
import java.util.function.Function;

/**
 * Parameters of an import.
 *
 * @param offsetX         horizontal offset in chunks (source x + offset = target x)
 * @param offsetZ         horizontal offset in chunks
 * @param offsetY         vertical offset in sections (16 blocks), from -24 to 24
 * @param overwrite       replace chunks that already exist in the target; if false, existing target chunks (a chunk
 *                        exists if any of its parts exists) are kept and only missing ones are imported
 * @param targetSelection chunks of each target region that may be written; {@code null} for all. The function returns
 *                        {@code null} or an empty set for a region without selected chunks.
 * @param sourceSelection chunks of each source region that are imported; {@code null} for all
 * @param sectionRanges   only these sections of the source chunks are merged into the target chunks (ranges in source
 *                        section coordinates); {@code null} for whole chunks
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.job.ImportJob and the import dialog), MIT License.
 */
public record ImportOptions(int offsetX, int offsetZ, int offsetY, boolean overwrite,
		Function<RegionCoord, ChunkSet> targetSelection, Function<RegionCoord, ChunkSet> sourceSelection,
		List<SectionRange> sectionRanges) {

	/** Largest horizontal offset in chunks. */
	public static final int MAX_OFFSET_CHUNKS = 4_000_000;
	/** Largest vertical offset in sections. */
	public static final int MAX_OFFSET_SECTIONS = 24;

	public ImportOptions {
		if (Math.abs((long) offsetX) > MAX_OFFSET_CHUNKS || Math.abs((long) offsetZ) > MAX_OFFSET_CHUNKS) {
			throw new IllegalArgumentException("horizontal offset must be within +-" + MAX_OFFSET_CHUNKS + " chunks");
		}
		if (offsetY < -MAX_OFFSET_SECTIONS || offsetY > MAX_OFFSET_SECTIONS) {
			throw new IllegalArgumentException("vertical offset must be within +-" + MAX_OFFSET_SECTIONS + " sections");
		}
		if (sectionRanges != null) {
			if (sectionRanges.isEmpty() || sectionRanges.size() > SectionRange.MAX_RANGES) {
				throw new IllegalArgumentException("section ranges must have 1 to " + SectionRange.MAX_RANGES
						+ " entries (use null for all sections)");
			}
			sectionRanges = List.copyOf(sectionRanges);
		}
	}

	/** Whole chunks, no selection. */
	public static ImportOptions plain(int offsetX, int offsetZ, int offsetY, boolean overwrite) {
		return new ImportOptions(offsetX, offsetZ, offsetY, overwrite, null, null, null);
	}

	/** True if chunks are neither moved nor merged, so that they can be copied byte for byte. */
	public boolean isPureCopy() {
		return offsetX == 0 && offsetZ == 0 && offsetY == 0 && sectionRanges == null;
	}
}
