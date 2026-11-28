package de.mcaseserver.core.script;

import de.mcaseserver.core.chunk.ChunkData;
import de.mcaseserver.core.chunk.ChunkParts;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.TagType;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.version.DataVersions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The chunk a script sees, with Java Bean getters so that Groovy property syntax works ({@code chunk.region},
 * {@code chunk.x}).
 *
 * <p>Parts are decoded on first access. A part that exists but cannot be read makes the access throw
 * {@link de.mcaseserver.core.chunk.ChunkUnavailableException}, which ends the call and counts the chunk as
 * unreadable. For change fields the roots are the ones being edited: changing a {@link CompoundTag} in the script
 * changes the chunk.
 *
 * <p>Differences to MCA Selector (which passes {@code ChunkData} with {@code region().getData()} etc.): here
 * {@link #getRegion()} is the root {@link CompoundTag} itself, with the API of this project's NBT classes (for
 * example no one-argument {@code getInt(key)}; use {@code getInt(key, default)}). Scripts of the original that call
 * Querz NBT methods need to be adapted.
 *
 * <p>Variables a script sees in addition ({@link #variables()}): {@code chunk} (this object), {@code region},
 * {@code entities}, {@code poi} (root tag or {@code null} if the part does not exist), {@code chunkX}, {@code chunkZ}
 * (absolute chunk coordinates, {@code null} if unknown), {@code dataVersion} and {@code timestamp}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.mca.ChunkData as passed to scripts), MIT License.
 */
public final class ScriptChunk {
	private final Supplier<CompoundTag> region;
	private final Supplier<CompoundTag> entities;
	private final Supplier<CompoundTag> poi;
	private final Supplier<ChunkCoord> coord;
	private final IntSupplier timestamp;

	private ScriptChunk(Supplier<CompoundTag> region, Supplier<CompoundTag> entities, Supplier<CompoundTag> poi,
			Supplier<ChunkCoord> coord, IntSupplier timestamp) {
		this.region = region;
		this.entities = entities;
		this.poi = poi;
		this.coord = coord;
		this.timestamp = timestamp;
	}

	/** A view of the parts of a chunk that are read lazily. */
	public static ScriptChunk of(ChunkData data) {
		Objects.requireNonNull(data, "data");
		return new ScriptChunk(data::region, data::entities, data::poi, data::coord, data::timestamp);
	}

	/**
	 * A view of the parts being edited.
	 *
	 * @param coord absolute chunk coordinate, or {@code null} if unknown (then it is read from the {@code xPos} and
	 *              {@code zPos} tags if they exist)
	 */
	public static ScriptChunk of(ChunkParts parts, ChunkCoord coord) {
		Objects.requireNonNull(parts, "parts");
		return new ScriptChunk(() -> parts.region().root(), () -> parts.entities().root(),
				() -> parts.poi().root(), () -> coord != null ? coord : coordFromTags(parts),
				() -> parts.region().present() ? parts.region().timestamp()
						: parts.entities().present() ? parts.entities().timestamp() : parts.poi().timestamp());
	}

	private static ChunkCoord coordFromTags(ChunkParts parts) {
		CompoundTag root = parts.region().root();
		if (root == null) {
			root = parts.entities().root();
		}
		if (root == null) {
			return null;
		}
		CompoundTag holder = !root.containsKey("xPos") && root.contains("Level", TagType.COMPOUND)
				? root.getCompound("Level") : root;
		if (holder.getNumber("xPos") == null || holder.getNumber("zPos") == null) {
			return null;
		}
		return new ChunkCoord(holder.getInt("xPos", 0), holder.getInt("zPos", 0));
	}

	/** Root of the region chunk, {@code null} if there is none. */
	public CompoundTag getRegion() {
		return region.get();
	}

	/** Root of the entities chunk, {@code null} if there is none. */
	public CompoundTag getEntities() {
		return entities.get();
	}

	/** Root of the point-of-interest chunk, {@code null} if there is none. */
	public CompoundTag getPoi() {
		return poi.get();
	}

	/** Absolute chunk x coordinate, {@code null} if unknown. */
	public Integer getX() {
		ChunkCoord c = coord.get();
		return c == null ? null : c.x();
	}

	/** Absolute chunk z coordinate, {@code null} if unknown. */
	public Integer getZ() {
		ChunkCoord c = coord.get();
		return c == null ? null : c.z();
	}

	/** The DataVersion of the first existing part (region, entities, poi); 100 if there is none or it has none. */
	public int getDataVersion() {
		CompoundTag root = region.get();
		if (root == null) {
			root = entities.get();
		}
		if (root == null) {
			root = poi.get();
		}
		return DataVersions.of(root);
	}

	/** Last-modified time of the region slot in epoch seconds. */
	public int getTimestamp() {
		return timestamp.getAsInt();
	}

	/** The variables a script sees for this chunk, see the class description. Values are computed on first use. */
	public Map<String, Supplier<Object>> variables() {
		Map<String, Supplier<Object>> map = new LinkedHashMap<>();
		map.put("chunk", () -> this);
		map.put("region", region::get);
		map.put("entities", entities::get);
		map.put("poi", poi::get);
		map.put("chunkX", this::getX);
		map.put("chunkZ", this::getZ);
		map.put("dataVersion", this::getDataVersion);
		map.put("timestamp", this::getTimestamp);
		return map;
	}

	@Override
	public String toString() {
		ChunkCoord c = coord.get();
		return "ScriptChunk" + (c == null ? "" : "[" + c.x() + "," + c.z() + "]");
	}
}
