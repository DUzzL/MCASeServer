package de.mcaseserver.core.render;

/** Chunk data that cannot be rendered because it violates the chunk format. Callers draw the corrupted marker. */
final class MalformedChunkException extends RuntimeException {
	private static final long serialVersionUID = 1L;

	MalformedChunkException(String message) {
		super(message);
	}
}
