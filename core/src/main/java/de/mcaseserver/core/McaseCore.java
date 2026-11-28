package de.mcaseserver.core;

/**
 * Marker for the Minecraft-independent core module. Region, NBT, filter and operation code follows in phase 2.
 */
public final class McaseCore {
	/** Highest chunk DataVersion this build is tested against (Minecraft 26.3). */
	public static final int MAX_TESTED_DATA_VERSION = 5023;

	public static final String VERSION_TAG = "dv" + MAX_TESTED_DATA_VERSION;

	private McaseCore() {
	}
}
