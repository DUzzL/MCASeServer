package de.mcaseserver.core.version;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.TagType;

/**
 * DataVersion helpers.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.Helper), MIT License.
 */
public final class DataVersions {
	/** Lowest chunk DataVersion the map renderer supports: 100, the first with a chunk renderer (1.9, 15w32a). */
	public static final int MIN_RENDER_DATA_VERSION = 100;

	/** DataVersion assumed for chunks that do not store one. */
	public static final int UNKNOWN = 100;

	private DataVersions() {
	}

	/**
	 * Reads the DataVersion of a chunk root: the root {@code DataVersion}, else {@code Level.DataVersion} (before
	 * 15w33a), else {@value #UNKNOWN}.
	 */
	public static int of(CompoundTag root) {
		if (root == null) {
			return UNKNOWN;
		}
		if (!root.containsKey("DataVersion") && root.contains("Level", TagType.COMPOUND)) {
			CompoundTag level = root.getCompound("Level");
			return level.getInt("DataVersion", UNKNOWN);
		}
		return root.getInt("DataVersion", UNKNOWN);
	}
}
