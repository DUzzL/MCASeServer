package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import java.util.Map;
import java.util.Objects;

/**
 * A block id with its properties, independent of how a DataVersion spells them ({@code Name}/{@code Properties}
 * before 5009, a string or {@code ""}/{@code id} with {@code properties} from 5009).
 *
 * @param id         the block id, for example {@code minecraft:oak_log}
 * @param properties the properties (all values are strings); empty if none
 */
public record BlockState(String id, CompoundTag properties) {
	public BlockState {
		Objects.requireNonNull(id, "id");
		Objects.requireNonNull(properties, "properties");
	}

	public static BlockState plain(String id) {
		return new BlockState(id, new CompoundTag());
	}

	/**
	 * Reads a palette entry or a user supplied block state. Both spellings of the name and properties keys are
	 * accepted so that a state written for one DataVersion can be applied to another.
	 *
	 * @throws IllegalArgumentException if the entry has no name or its properties are not strings
	 */
	public static BlockState of(Tag entry) {
		String id = null;
		CompoundTag properties = new CompoundTag();
		if (entry instanceof StringTag s) {
			id = s.value();
		} else if (entry instanceof CompoundTag c) {
			for (String key : new String[] {"Name", "id", ""}) {
				if (id == null) {
					id = c.getString(key);
				}
			}
			CompoundTag props = c.getCompound("Properties");
			if (props == null) {
				props = c.getCompound("properties");
			}
			if (props != null) {
				for (Map.Entry<String, Tag> property : props.entrySet()) {
					if (!(property.getValue() instanceof StringTag)) {
						throw new IllegalArgumentException("block property \"" + property.getKey()
								+ "\" must be a string");
					}
				}
				properties = props.copy();
			}
		}
		if (id == null) {
			throw new IllegalArgumentException("block state has no name");
		}
		return new BlockState(id, properties);
	}

	/** The state as a compound in the spelling of the given format; without properties it has only the name. */
	public CompoundTag toCompound(ChunkFormat format) {
		CompoundTag result = format.plainBlock(id);
		if (!properties.isEmpty()) {
			if (format.compactPalettes()) {
				result.remove("");
				result.putString("id", id);
				result.put("properties", properties.copy());
			} else {
				result.put("Properties", properties.copy());
			}
		}
		return result;
	}

	/**
	 * Turns a list of palette compounds into the stored form of the format. From 5009, a palette in which no entry has
	 * properties is stored as a list of strings; otherwise as compounds ({@code {id,properties}} with properties,
	 * {@code {"":id}} without).
	 */
	public static ListTag toPalette(Iterable<BlockState> states, ChunkFormat format) {
		ListTag result = new ListTag();
		if (format.compactPalettes()) {
			boolean anyProperties = false;
			for (BlockState state : states) {
				anyProperties |= !state.properties().isEmpty();
			}
			if (!anyProperties) {
				for (BlockState state : states) {
					result.add(new StringTag(state.id()));
				}
				return result;
			}
		}
		for (BlockState state : states) {
			result.add(state.toCompound(format));
		}
		return result;
	}
}
