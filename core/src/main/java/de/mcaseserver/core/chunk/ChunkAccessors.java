package de.mcaseserver.core.chunk;

import de.mcaseserver.core.chunk.AnvilChunkAccessor.Layout;
import de.mcaseserver.core.chunk.AnvilChunkAccessor.LightField;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.TagType;
import de.mcaseserver.core.version.DataVersions;
import de.mcaseserver.core.version.VersionRegistry;
import java.util.OptionalInt;

/**
 * Chunk accessors per DataVersion range, selected like the version handler of MCA Selector (floor lookup).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.VersionHandler), MIT License.
 *
 * <table>
 * <caption>Layout changes</caption>
 * <tr><td>100</td><td>{@code Level} compound, {@code LightPopulated}, entities in {@code Level.Entities}</td></tr>
 * <tr><td>1466</td><td>18w06a: {@code Level.Status}, no light flag</td></tr>
 * <tr><td>1921</td><td>19w02a: {@code Level.isLightOn}</td></tr>
 * <tr><td>2681</td><td>20w45a: entities in the entities file</td></tr>
 * <tr><td>2834</td><td>21w37a: {@code block_states}/{@code biomes} palettes in {@code Level.Sections}</td></tr>
 * <tr><td>2844</td><td>21w43a: no {@code Level} compound, {@code yPos}, {@code block_entities}</td></tr>
 * <tr><td>5009</td><td>26.3 snapshot 7: block palette entries by {@code id}</td></tr>
 * </table>
 */
public final class ChunkAccessors {
	private static final VersionRegistry<ChunkAccessor> REGISTRY = VersionRegistry.<ChunkAccessor>builder()
			.register(0, accessor(true, false, LightField.LEVEL_LIGHT_POPULATED, false, false, false))
			.register(1466, accessor(true, true, LightField.NONE, false, false, false))
			.register(1921, accessor(true, true, LightField.LEVEL_IS_LIGHT_ON, false, false, false))
			.register(2681, accessor(true, true, LightField.LEVEL_IS_LIGHT_ON, true, false, false))
			.register(2834, accessor(true, true, LightField.LEVEL_IS_LIGHT_ON, true, true, false))
			.register(2844, accessor(false, true, LightField.ROOT_IS_LIGHT_ON, true, true, false))
			.register(5009, accessor(false, true, LightField.ROOT_IS_LIGHT_ON, true, true, true))
			.build();

	private ChunkAccessors() {
	}

	private static ChunkAccessor accessor(boolean levelWrapped, boolean hasStatus, LightField light,
			boolean entitiesFile, boolean blockStates, boolean paletteIdKey) {
		return new AnvilChunkAccessor(new Layout(levelWrapped, hasStatus, light, entitiesFile, blockStates,
				paletteIdKey));
	}

	/** The registry of accessors by minimum DataVersion. */
	public static VersionRegistry<ChunkAccessor> registry() {
		return REGISTRY;
	}

	/** The accessor for a DataVersion; versions below the lowest registered one use the oldest layout. */
	public static ChunkAccessor forDataVersion(int dataVersion) {
		ChunkAccessor accessor = REGISTRY.get(dataVersion);
		return accessor != null ? accessor : REGISTRY.implementations().getFirst();
	}

	/** The accessor for a chunk, chosen by {@link #effectiveDataVersion(ChunkData)}. */
	public static ChunkAccessor forChunk(ChunkData data) {
		return forDataVersion(effectiveDataVersion(data));
	}

	/**
	 * The DataVersion used to pick an accessor: the version of the region chunk, else of the entities chunk, else of
	 * the poi chunk (the first that exists), {@value DataVersions#UNKNOWN} if that one has no DataVersion.
	 */
	public static int effectiveDataVersion(ChunkData data) {
		CompoundTag root = data.region();
		if (root == null) {
			root = data.entities();
		}
		if (root == null) {
			root = data.poi();
		}
		return DataVersions.of(root);
	}

	/**
	 * The DataVersion stored in the region chunk (at the root, or in {@code Level} before 15w33a). Empty if the chunk
	 * is absent or has no int DataVersion tag.
	 */
	public static OptionalInt storedDataVersion(ChunkData data) {
		CompoundTag root = data.region();
		if (root == null) {
			return OptionalInt.empty();
		}
		Tag tag;
		if (!root.containsKey("DataVersion") && root.contains("Level", TagType.COMPOUND)) {
			tag = root.getCompound("Level").get("DataVersion");
		} else {
			tag = root.get("DataVersion");
		}
		return tag instanceof Tag.IntTag i ? OptionalInt.of(i.value()) : OptionalInt.empty();
	}
}
