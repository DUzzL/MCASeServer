package de.mcaseserver.core.nbt;

/**
 * Resource limits applied while decoding NBT. Input size is bounded by the caller (the reader only sees a byte array);
 * these limits bound nesting and object count, which input size alone does not bound tightly enough.
 *
 * @param maxDepth maximum nesting of compounds and lists, at most 512 (vanilla's limit; deeper nesting risks a
 *                 StackOverflowError in the recursive reader/writer on default thread stacks)
 * @param maxTags  maximum number of tags in one document, including the root
 */
public record NbtLimits(int maxDepth, long maxTags) {
	/** Defaults for chunk data: vanilla depth limit and a tag budget far above any real chunk. */
	public static final NbtLimits DEFAULT = new NbtLimits(512, 4_000_000L);

	public NbtLimits {
		if (maxDepth < 1 || maxDepth > 512) {
			throw new IllegalArgumentException("maxDepth out of range: " + maxDepth);
		}
		if (maxTags < 1) {
			throw new IllegalArgumentException("maxTags must be positive: " + maxTags);
		}
	}
}
