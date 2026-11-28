package de.mcaseserver.core.ops;

import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import java.nio.file.Path;
import java.util.List;

/**
 * The planned change set for one region coordinate, produced by the operations in this package. Computing it never
 * writes; the {@link #changes()} are applied later by a {@link de.mcaseserver.core.txn.Transaction}.
 *
 * @param effects        per affected existing file (chunk data, entities, poi in this order)
 * @param chunksAffected chunks affected in the chunk data file (the number shown to users)
 * @param changes        file changes to apply atomically (empty if nothing to do or if there are problems)
 * @param problems       reasons why this region cannot be processed (non-empty means: skip, do not apply)
 * @param warnings       chunks that were skipped on purpose (for example an unsupported DataVersion in an import);
 *                       the rest of the change set is still valid and may be applied
 */
public record RegionChanges(RegionCoord region, List<FileEffect> effects, int chunksAffected,
		List<FileChange> changes, List<String> problems, List<String> warnings) {

	/** A change set without warnings. */
	public RegionChanges(RegionCoord region, List<FileEffect> effects, int chunksAffected, List<FileChange> changes,
			List<String> problems) {
		this(region, effects, chunksAffected, changes, problems, List.of());
	}

	/** True if this region can be applied: it has no problems and at least one change. */
	public boolean applicable() {
		return problems.isEmpty() && !changes.isEmpty();
	}

	/** Planned effect on one region-format file. */
	public record FileEffect(Path file, int chunksBefore, int chunksAffected, boolean deleteFile) {
	}
}
