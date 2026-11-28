package de.mcaseserver.core.render;

/**
 * Supplies a colour for blocks that the bundled colour tables do not know, for example blocks added by mods or by
 * Minecraft versions newer than the tables. The Fabric layer implements this with the vanilla map colours of the
 * server's block registry.
 *
 * <p>It is consulted only if a block id has no entry in the bundled table; known blocks never reach it. Such blocks
 * are not tinted.
 */
@FunctionalInterface
public interface FallbackColors {
	/** No fallback: unknown blocks are rendered white, like MCA Selector does. */
	FallbackColors NONE = blockId -> 0;

	/**
	 * Returns the colour of a block.
	 *
	 * @param blockId namespaced block id, e.g. {@code minecraft:stone}
	 * @return an ARGB colour (alpha is ignored, the colour is drawn opaque), or 0 if the block is unknown
	 */
	int colorOf(String blockId);
}
