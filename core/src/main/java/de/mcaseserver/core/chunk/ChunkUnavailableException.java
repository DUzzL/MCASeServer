package de.mcaseserver.core.chunk;

/**
 * A part of a chunk exists but could not be read (corrupt data, I/O error). Thrown by lazy {@link ChunkData}
 * accessors; filter evaluation callers count the chunk as unreadable and never treat it as a match.
 */
public final class ChunkUnavailableException extends RuntimeException {
	private static final long serialVersionUID = 1L;

	public ChunkUnavailableException(String message) {
		super(message);
	}

	public ChunkUnavailableException(String message, Throwable cause) {
		super(message, cause);
	}
}
