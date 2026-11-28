package de.mcaseserver.core.chunk;

/**
 * Chunk data that violates the chunk format in a way that makes an edit unsafe (for example a palette index outside
 * the palette). Callers skip the chunk and report it; nothing is repaired silently.
 */
public final class ChunkFormatException extends RuntimeException {
	private static final long serialVersionUID = 1L;

	public ChunkFormatException(String message) {
		super(message);
	}
}
