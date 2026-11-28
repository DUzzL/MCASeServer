package de.mcaseserver.web.ops;

import de.mcaseserver.core.ops.RegionChanges;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.IOException;

/** Computes the change set of one write unit without writing anything. */
@FunctionalInterface
public interface RegionOperation {
	/**
	 * Plans one unit.
	 *
	 * @param anchor region coordinate identifying the unit
	 * @param chunks chunks the unit applies to, or {@code null} if the operation decides itself (import, swap)
	 */
	RegionChanges changesFor(RegionCoord anchor, ChunkSet chunks) throws IOException;
}
