package de.mcaseserver.core.filter;

import de.mcaseserver.core.chunk.ChunkUnavailableException;
import de.mcaseserver.core.script.ScriptExecutionException;
import de.mcaseserver.core.script.ScriptTimeoutException;

/** Shared helpers of the script filters. */
final class ScriptSupport {
	private ScriptSupport() {
	}

	/**
	 * What a failed script call does to the scan: an error in one chunk makes that chunk unreadable (it is counted and
	 * reported, never matched), like the original which logs the error and does not match. A timeout ends the scan of
	 * the region instead, so that a script that never returns does not cost the time limit for every chunk.
	 */
	static RuntimeException perChunk(ScriptExecutionException e) {
		if (e instanceof ScriptTimeoutException) {
			return e;
		}
		return new ChunkUnavailableException(e.getMessage(), e);
	}
}
