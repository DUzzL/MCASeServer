package de.mcaseserver.web;

import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.world.DimensionInfo;
import java.util.List;
import java.util.UUID;

/**
 * Everything the web module needs from the running Minecraft server. Implemented by the Fabric integration; tests use
 * a fake. Implementations must be thread-safe and must never block on the server thread without a timeout.
 */
public interface ServerBridge {

	/** Current operator snapshot (cheap, non-blocking). */
	OpSnapshot ops();

	/** True if the server verifies player identities with Mojang ({@code online-mode=true}). */
	boolean onlineMode();

	/**
	 * Sends a private system message to an online player (e.g. "your password was changed"). Returns false if the
	 * player is offline. Must not block.
	 */
	boolean notifyPlayer(UUID player, String message);

	/** Dimensions of the running server with their storage folders (fixed after server start). */
	List<DimensionInfo> dimensions();

	/** Average server tick time in milliseconds (cheap, non-blocking); used to pause background work under load. */
	double averageTickMillis();

	/**
	 * Runs a world write in the safe state: players kicked, joins blocked, affected regions unloaded and flushed,
	 * server caches evicted, autosave paused, access tripwire armed. Always restores normal operation, also on errors.
	 * Called on a job thread; blocks until done.
	 *
	 * @throws de.mcaseserver.web.ops.MaintenanceException if the safe state could not be reached (the world was not touched)
	 */
	void runWorldWrite(de.mcaseserver.web.ops.WorldWrite write) throws Exception;

	/**
	 * Saves the dimension and waits for pending writes, so a following read job sees a consistent state. Does nothing
	 * if saving is turned off on the server. May take seconds; never call it on a request thread.
	 */
	default void flushForRead(String dimension) throws Exception {
	}

	/** Positions of online players and the last saved positions of offline players (for the PlayerLocation filter). */
	default java.util.List<de.mcaseserver.core.filter.FilterContext.PlayerPoint> playerLocations() {
		return java.util.List.of();
	}

	/** Respawn points of all known players (for the PlayerSpawn filter). */
	default java.util.List<de.mcaseserver.core.filter.FilterContext.PlayerPoint> playerSpawns() {
		return java.util.List.of();
	}
}
