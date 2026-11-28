package de.mcaseserver.fabric.duck;

import it.unimi.dsi.fastutil.longs.LongSet;
import java.io.IOException;

/** Added to {@code RegionFileStorage}: drops cached handles (open and negative entries) of the given regions. */
public interface McaseRegionFileStorage {
	/** Must run on the owning IO worker's executor. Closes and removes cache entries for the region keys. */
	void mcaseserver$evict(LongSet regionKeys) throws IOException;
}
