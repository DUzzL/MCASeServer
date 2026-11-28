package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.LongArrayTag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import de.mcaseserver.core.nbt.TagType;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/**
 * {@link ChunkAccessor} for the Anvil chunk layouts, configured by a {@link Layout}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_*.ChunkFilter_*), MIT License. The original has one
 * class per interface and version; this class holds the same field lookups in one place.
 */
public final class AnvilChunkAccessor implements ChunkAccessor {

	/** Where the light-populated flag lives. */
	public enum LightField {
		/** {@code Level.LightPopulated} (before 18w06a). */
		LEVEL_LIGHT_POPULATED,
		/** Not stored (18w06a up to 19w02a). */
		NONE,
		/** {@code Level.isLightOn} (19w02a up to 21w43a). */
		LEVEL_IS_LIGHT_ON,
		/** {@code isLightOn} at the chunk root. */
		ROOT_IS_LIGHT_ON
	}

	/**
	 * Differences between the layouts.
	 *
	 * @param levelWrapped chunk fields are inside a {@code Level} compound (before 21w43a)
	 * @param hasStatus    the chunk stores a generation status (18w06a and above)
	 * @param light        location of the light flag
	 * @param entitiesFile entities are stored in a separate entities chunk (20w45a and above)
	 * @param blockStates  sections use paletted containers {@code block_states}/{@code biomes} (21w37a and above)
	 * @param paletteIdKey block palette entries are strings or compounds with {@code ""}/{@code id} instead of
	 *                     {@code Name} (26.3 snapshot 7 and above)
	 */
	public record Layout(boolean levelWrapped, boolean hasStatus, LightField light, boolean entitiesFile,
			boolean blockStates, boolean paletteIdKey) {
	}

	private final Layout layout;

	public AnvilChunkAccessor(Layout layout) {
		this.layout = layout;
	}

	public Layout layout() {
		return layout;
	}

	@Override
	public boolean supportsBlockData() {
		return layout.blockStates();
	}

	@Override
	public boolean supportsStructures() {
		return layout.blockStates();
	}

	/** The compound that holds the chunk fields: {@code Level} or the root. {@code null} if not present. */
	private CompoundTag body(ChunkData data) {
		CompoundTag root = data.region();
		if (root == null) {
			return null;
		}
		return layout.levelWrapped() ? root.getCompound("Level") : root;
	}

	private List<CompoundTag> sections(CompoundTag body) {
		ListTag list = body == null ? null : body.getList(layout.levelWrapped() ? "Sections" : "sections");
		if (list == null) {
			return List.of();
		}
		List<CompoundTag> result = new ArrayList<>(list.size());
		for (Tag tag : list.elements()) {
			if (tag instanceof CompoundTag c) {
				result.add(c);
			}
		}
		return result;
	}

	@Override
	public Set<String> blockNames(ChunkData data) {
		Set<String> names = new LinkedHashSet<>();
		if (!layout.blockStates()) {
			return names;
		}
		for (CompoundTag section : sections(body(data))) {
			CompoundTag states = section.getCompound("block_states");
			ListTag palette = states == null ? null : states.getList("palette");
			if (palette == null) {
				continue;
			}
			for (Tag entry : palette.elements()) {
				String id = blockId(entry);
				if (id != null) {
					names.add(id);
				}
			}
		}
		return names;
	}

	private String blockId(Tag entry) {
		if (layout.paletteIdKey()) {
			return compactId(entry);
		}
		return entry instanceof CompoundTag c ? c.getString("Name") : null;
	}

	/** Id of a palette entry that is a string or a compound with {@code ""} or {@code id}. */
	private static String compactId(Tag entry) {
		if (entry instanceof StringTag s) {
			return s.value();
		}
		if (entry instanceof CompoundTag c) {
			String id = c.getString("");
			return id != null ? id : c.getString("id");
		}
		return null;
	}

	@Override
	public Set<String> biomeNames(ChunkData data) {
		Set<String> names = new LinkedHashSet<>();
		if (!layout.blockStates()) {
			return names;
		}
		for (CompoundTag section : sections(body(data))) {
			CompoundTag biomes = section.getCompound("biomes");
			ListTag palette = biomes == null ? null : biomes.getList("palette");
			if (palette == null) {
				continue;
			}
			for (Tag entry : palette.elements()) {
				String id = compactId(entry);
				if (id != null) {
					names.add(id);
				}
			}
		}
		return names;
	}

	@Override
	public String status(ChunkData data) {
		if (!layout.hasStatus()) {
			return null;
		}
		CompoundTag body = body(data);
		if (body == null) {
			return null;
		}
		String status = body.getString("Status");
		// Minecraft 26.4 is announced to rename the field to lower case; accept both in the flat layout.
		return status == null && !layout.levelWrapped() ? body.getString("status") : status;
	}

	@Override
	public Set<String> structureReferences(ChunkData data) {
		Set<String> ids = new LinkedHashSet<>();
		CompoundTag references = structureCompound(data, "References");
		if (references == null) {
			return ids;
		}
		for (Map.Entry<String, Tag> entry : references.entrySet()) {
			if (entry.getValue() instanceof LongArrayTag a && a.value().length > 0) {
				ids.add(entry.getKey());
			}
		}
		return ids;
	}

	@Override
	public Set<String> structureStarts(ChunkData data) {
		Set<String> ids = new LinkedHashSet<>();
		CompoundTag starts = structureCompound(data, layout.levelWrapped() ? "Starts" : "starts");
		if (starts == null) {
			return ids;
		}
		for (Map.Entry<String, Tag> entry : starts.entrySet()) {
			if (entry.getValue() instanceof CompoundTag start && !"INVALID".equals(start.getString("id"))) {
				ids.add(entry.getKey());
			}
		}
		return ids;
	}

	private CompoundTag structureCompound(ChunkData data, String key) {
		CompoundTag body = body(data);
		if (body == null) {
			return null;
		}
		CompoundTag structures = body.getCompound(layout.levelWrapped() ? "Structures" : "structures");
		return structures == null ? null : structures.getCompound(key);
	}

	@Override
	public OptionalInt yPos(ChunkData data) {
		if (layout.levelWrapped()) {
			return OptionalInt.empty();
		}
		CompoundTag body = body(data);
		if (body == null || body.getNumber("yPos") == null) {
			return OptionalInt.empty();
		}
		return OptionalInt.of(body.getInt("yPos", 0));
	}

	@Override
	public long inhabitedTime(ChunkData data) {
		CompoundTag body = body(data);
		return body == null ? 0L : body.getLong("InhabitedTime", 0L);
	}

	@Override
	public long lastUpdate(ChunkData data) {
		CompoundTag body = body(data);
		return body == null ? 0L : body.getLong("LastUpdate", 0L);
	}

	@Override
	public byte lightPopulated(ChunkData data) {
		CompoundTag body = body(data);
		if (body == null) {
			return 0;
		}
		return switch (layout.light()) {
			case LEVEL_LIGHT_POPULATED -> body.getByte("LightPopulated", (byte) 0);
			case NONE -> 0;
			case LEVEL_IS_LIGHT_ON, ROOT_IS_LIGHT_ON -> body.getByte("isLightOn", (byte) 0);
		};
	}

	/** The entity list for the layout, or {@code null}. */
	private ListTag entityList(ChunkData data) {
		if (layout.entitiesFile()) {
			CompoundTag entities = data.entities();
			return entities == null ? null : entities.getList("Entities");
		}
		CompoundTag body = body(data);
		return body == null ? null : body.getList("Entities");
	}

	@Override
	public Set<String> entityIds(ChunkData data) {
		Set<String> ids = new LinkedHashSet<>();
		ListTag list = entityList(data);
		if (list == null || list.elementType() != TagType.COMPOUND) {
			return ids;
		}
		for (Tag tag : list.elements()) {
			if (tag instanceof CompoundTag entity) {
				String id = entity.getString("id");
				if (id != null) {
					ids.add(id);
				}
			}
		}
		return ids;
	}

	@Override
	public int entityCount(ChunkData data) {
		ListTag list = entityList(data);
		return list == null ? 0 : list.size();
	}

	@Override
	public int blockEntityCount(ChunkData data) {
		CompoundTag body = body(data);
		ListTag list = body == null ? null : body.getList(layout.levelWrapped() ? "TileEntities" : "block_entities");
		return list == null ? 0 : list.size();
	}

	@Override
	public int protoEntityCount(ChunkData data) {
		CompoundTag root = data.region();
		ListTag list = root == null ? null : root.getList("entities");
		return list == null ? 0 : list.size();
	}
}
