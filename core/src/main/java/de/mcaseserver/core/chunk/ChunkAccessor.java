package de.mcaseserver.core.chunk;

import java.util.OptionalInt;
import java.util.Set;

/**
 * Version-aware read access to the chunk fields that filters need. One implementation covers a range of
 * DataVersions (see {@link ChunkAccessors}). Accessors never throw for missing or mistyped tags: they return the
 * documented default instead, like the original (null checks and 0 defaults), so a malformed chunk cannot crash a
 * scan. Reading a lazy part of {@link ChunkData} may throw {@link ChunkUnavailableException}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.ChunkFilter), MIT License.
 */
public interface ChunkAccessor {

	/** True if block palettes and biome palettes can be read (DataVersion 2834 and above). */
	boolean supportsBlockData();

	/** True if structure starts and references can be read (DataVersion 2834 and above). */
	boolean supportsStructures();

	/** Distinct block ids of all section palettes. Empty if the chunk has no sections. */
	Set<String> blockNames(ChunkData data);

	/** Distinct biome names of all section biome palettes. Empty if the chunk has no sections. */
	Set<String> biomeNames(ChunkData data);

	/** Generation status exactly as stored (with or without {@code minecraft:}), or {@code null}. */
	String status(ChunkData data);

	/** Structure ids that have a non-empty reference list. */
	Set<String> structureReferences(ChunkData data);

	/** Structure ids that have a start (ignoring starts stored as {@code INVALID}). */
	Set<String> structureStarts(ChunkData data);

	/** Lowest section index stored in the chunk ({@code yPos}); empty before DataVersion 2844 or if missing. */
	OptionalInt yPos(ChunkData data);

	/** {@code InhabitedTime} in ticks, 0 if missing. */
	long inhabitedTime(ChunkData data);

	/** {@code LastUpdate} in ticks, 0 if missing. */
	long lastUpdate(ChunkData data);

	/** The light-populated flag of the DataVersion, 0 if missing or not stored by this version. */
	byte lightPopulated(ChunkData data);

	/**
	 * Entity ids of the chunk. Read from the entities chunk from DataVersion 2681, from the region chunk before. Empty
	 * if there are none.
	 */
	Set<String> entityIds(ChunkData data);

	/** Number of entities (see {@link #entityIds}), 0 if none. */
	int entityCount(ChunkData data);

	/** Number of block entities (tile entities), 0 if none. */
	int blockEntityCount(ChunkData data);

	/** Size of the {@code entities} list at the root of the region chunk (proto-chunk entities), 0 if none. */
	int protoEntityCount(ChunkData data);
}
