package de.mcaseserver.core.filter;

import java.util.Optional;

/**
 * Lists of known names that filter values are checked against. The bundled lists come from MCA Selector and cover
 * vanilla; a later step can supply the live registries of the running server through this interface.
 *
 * <p>Ids are namespaced ({@code minecraft:stone}) unless stated otherwise.
 */
public interface NameRegistries {

	/** True if the block id is known. */
	boolean isBlock(String id);

	/** True if the entity id is known. */
	boolean isEntity(String id);

	/** True if the biome id is known. */
	boolean isBiome(String id);

	/** The biome id for a legacy numeric biome id. */
	Optional<String> biomeOfLegacyId(int legacyId);

	/** True if the generation status is known; the name is given without namespace. */
	boolean isStatus(String name);

	/**
	 * True if the structure name is known. Names are as listed by MCA Selector: lower case with or without
	 * {@code minecraft:}, plus the capitalised legacy spellings.
	 */
	boolean isStructure(String name);

	/** The lists bundled with this library. */
	static NameRegistries bundled() {
		return BundledNameRegistries.INSTANCE;
	}
}
