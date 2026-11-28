package de.mcaseserver.core.render;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.Tag;
import java.io.IOException;
import java.io.Reader;
import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Parsed colour table of one Minecraft version: block state encoding, per-block colours and biome tints. Immutable
 * after parsing.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.mapping.color.* and
 * net.querz.mcaselector.version.mapping.generator.ColorConfig), MIT License. The JSON files are the originals;
 * only loading was ported, not the generator.
 *
 * <p>Difference to the original: tinted colours are computed when a block is looked up, from the colour of the exact
 * block state, instead of from a precomputed cache of all biomes. The result is the same for every block state that
 * has a table entry.
 */
final class ColorTable {
	/** Block colour flag bits, see {@code BlockColor} in the original. */
	static final int TRANSPARENT = 0b00000001;
	static final int GRASS_TINT = 0b00000010;
	static final int FOLIAGE_TINT = 0b00000100;
	static final int WATER = 0b00001000;
	static final int FOLIAGE = 0b00010000;
	static final int STATIC_TINT = 0b00100000;
	static final int STATIC_COLOR = 0b01000000;
	static final int DRY_FOLIAGE_TINT = 0b10000000;
	static final int TINTED = GRASS_TINT | FOLIAGE_TINT | WATER | DRY_FOLIAGE_TINT;

	/** Colour of blocks without a table entry (opaque white). */
	static final BlockColor MISSING = new BlockColor(0xFFFFFFFF, 0);

	private static final String PLAINS = "minecraft:plains";

	record BlockColor(int color, int properties) {
	}

	/** Colours of one block: either one colour for all states, or one per state bit set plus a default. */
	private record StateColors(BlockColor single, Map<BitSet, BlockColor> states, BlockColor defaultColor) {
		BlockColor get(BitSet state) {
			if (single != null) {
				return single;
			}
			// immutable maps reject null keys, and a block without properties uses the default colour
			return state == null ? defaultColor : states.getOrDefault(state, defaultColor);
		}

		/** The colour that tints of the legacy lookup are based on: the single colour, else the default colour. */
		BlockColor base() {
			return single != null ? single : defaultColor;
		}
	}

	/** Grass, foliage, water and dry foliage tint of one biome as RGB. */
	private record BiomeTints(int grass, int foliage, int water, int dryFoliage) {
	}

	/** Property name to (value to bit index). */
	private final Map<String, Map<String, Integer>> states;
	private final Map<String, StateColors> colors;
	private final Map<String, BiomeTints> tints;

	private ColorTable(Map<String, Map<String, Integer>> states, Map<String, StateColors> colors,
			Map<String, BiomeTints> tints) {
		this.states = states;
		this.colors = colors;
		this.tints = tints;
	}

	/** True if the table has an entry for the block, regardless of its state. */
	boolean knows(String blockName) {
		return blockName != null && colors.containsKey(blockName);
	}

	/**
	 * Looks up the colour of a block state, applying the biome tint if the block is tinted. Unknown blocks yield
	 * {@link #MISSING}.
	 *
	 * @param properties block state properties as stored in the chunk, or {@code null}
	 */
	BlockColor getColor(String name, String biome, CompoundTag properties) {
		StateColors stateColors = name == null ? null : colors.get(name);
		if (stateColors == null) {
			return MISSING;
		}
		BitSet state = toStateBits(properties);
		BlockColor color = stateColors.get(state);
		if (color == null) {
			return MISSING;
		}
		if ((color.properties & TINTED) == 0) {
			return color;
		}
		BiomeTints biomeTints = biome == null ? null : tints.get(biome);
		if (biomeTints == null) {
			biomeTints = tints.get(PLAINS);
		}
		if (biomeTints == null) {
			return color;
		}
		int tint;
		if ((color.properties & GRASS_TINT) != 0) {
			tint = biomeTints.grass;
		} else if ((color.properties & FOLIAGE_TINT) != 0) {
			tint = biomeTints.foliage;
		} else if ((color.properties & WATER) != 0) {
			tint = biomeTints.water;
		} else {
			tint = biomeTints.dryFoliage;
		}
		return new BlockColor(applyTint(color.color, tint), 0);
	}

	/**
	 * Looks up the colour of a block state in a table of DataVersions 1451 to 2833 (1.13 up to 1.17), whose tints are
	 * keyed by numeric biome id. As in the original ({@code ColorConfig#getLegacyColor}), the tint is applied to the
	 * default colour of the block whatever its state, the state colour only decides whether the block is tinted. A
	 * biome id without tint entry yields 0 (black once the alpha is added); a tinted state of a block whose default
	 * colour is not tinted yields white.
	 *
	 * @param biomeId decimal biome id, e.g. {@code "1"}
	 * @return the RGB colour without alpha
	 */
	int getLegacyColor(String name, String biomeId, CompoundTag properties) {
		StateColors stateColors = name == null ? null : colors.get(name);
		if (stateColors == null) {
			return MISSING.color;
		}
		BlockColor color = stateColors.get(toStateBits(properties));
		if (color == null) {
			return MISSING.color;
		}
		if ((color.properties & TINTED) == 0) {
			return color.color;
		}
		BlockColor base = stateColors.base();
		if (base == null || (base.properties & TINTED) == 0) {
			return MISSING.color;
		}
		BiomeTints biomeTints = biomeId == null ? null : tints.get(biomeId);
		if (biomeTints == null) {
			return 0;
		}
		return applyTint(base.color, tintOf(base.properties, biomeTints));
	}

	private static int tintOf(int properties, BiomeTints biomeTints) {
		if ((properties & GRASS_TINT) != 0) {
			return biomeTints.grass;
		} else if ((properties & FOLIAGE_TINT) != 0) {
			return biomeTints.foliage;
		} else if ((properties & WATER) != 0) {
			return biomeTints.water;
		}
		return biomeTints.dryFoliage;
	}

	/** Multiplies each colour channel with the tint, as the original does. */
	static int applyTint(int color, int tint) {
		int nr = ((tint >> 16 & 0xFF) * (color >> 16 & 0xFF)) >> 8;
		int ng = ((tint >> 8 & 0xFF) * (color >> 8 & 0xFF)) >> 8;
		int nb = ((tint & 0xFF) * (color & 0xFF)) >> 8;
		return (color & 0xFF000000) | nr << 16 | ng << 8 | nb;
	}

	/** True if the properties contain {@code waterlogged=true}. */
	static boolean isWaterlogged(CompoundTag properties) {
		return properties != null && "true".equals(properties.getString("waterlogged"));
	}

	private BitSet toStateBits(CompoundTag properties) {
		if (properties == null) {
			return null;
		}
		BitSet state = new BitSet();
		for (Map.Entry<String, Tag> property : properties.entrySet()) {
			Map<String, Integer> values = states.get(property.getKey());
			if (values != null && property.getValue() instanceof Tag.StringTag value) {
				Integer bit = values.get(value.value());
				if (bit != null) {
					state.set(bit);
				}
			}
		}
		return state;
	}

	static ColorTable parse(Reader reader) throws IOException {
		JsonObject root;
		try {
			root = JsonParser.parseReader(reader).getAsJsonObject();
		} catch (RuntimeException e) {
			throw new IOException("invalid colour table JSON: " + e, e);
		}
		try {
			Map<String, Map<String, Integer>> states = new HashMap<>();
			for (Map.Entry<String, JsonElement> property : root.getAsJsonObject("states").entrySet()) {
				Map<String, Integer> values = new HashMap<>();
				for (Map.Entry<String, JsonElement> value : property.getValue().getAsJsonObject().entrySet()) {
					values.put(value.getKey(), value.getValue().getAsInt());
				}
				states.put(property.getKey(), Map.copyOf(values));
			}
			Map<String, Integer> waterlogged = states.get("waterlogged");
			if (waterlogged == null || !waterlogged.containsKey("true")) {
				throw new IOException("state table has no waterlogged=true entry");
			}

			Map<String, StateColors> colors = new HashMap<>();
			for (Map.Entry<String, JsonElement> block : root.getAsJsonObject("colors").entrySet()) {
				colors.put(block.getKey(), parseStateColors(block.getValue()));
			}

			Map<String, BiomeTints> tints = new HashMap<>();
			for (Map.Entry<String, JsonElement> biome : root.getAsJsonObject("tints").entrySet()) {
				JsonArray values = biome.getValue().getAsJsonArray();
				// the dry foliage tint was added later; the original reads 0 if it is missing
				tints.put(biome.getKey(), new BiomeTints(hex(values.get(0)), hex(values.get(1)), hex(values.get(2)),
						values.size() > 3 ? hex(values.get(3)) : 0));
			}
			return new ColorTable(Map.copyOf(states), Map.copyOf(colors), Map.copyOf(tints));
		} catch (RuntimeException e) {
			throw new IOException("invalid colour table structure: " + e, e);
		}
	}

	private static StateColors parseStateColors(JsonElement element) {
		if (element.isJsonObject() && !element.getAsJsonObject().has("color")) {
			JsonObject object = element.getAsJsonObject();
			Map<BitSet, BlockColor> states = new HashMap<>();
			for (Map.Entry<String, JsonElement> state : object.getAsJsonObject("states").entrySet()) {
				BitSet bits = BitSet.valueOf(Base64.getDecoder().decode(state.getKey()));
				states.put(bits, parseBlockColor(state.getValue()));
			}
			BlockColor defaultColor = object.has("default") ? parseBlockColor(object.get("default")) : MISSING;
			return new StateColors(null, Map.copyOf(states), defaultColor);
		}
		return new StateColors(parseBlockColor(element), null, null);
	}

	private static BlockColor parseBlockColor(JsonElement element) {
		if (element.isJsonObject()) {
			JsonObject object = element.getAsJsonObject();
			int properties = object.has("properties") ? object.get("properties").getAsInt() : 0;
			return new BlockColor(hex(object.get("color")), properties);
		}
		return new BlockColor(hex(element), 0);
	}

	private static int hex(JsonElement element) {
		return Integer.parseInt(element.getAsString(), 16);
	}

	/** Block id sets of {@code color_properties.json}; only the sets needed for rendering are read. */
	record Properties(Set<String> transparent, Set<String> water, Set<String> foliage) {
		static Properties parse(Reader reader) throws IOException {
			try {
				JsonObject root = JsonParser.parseReader(reader).getAsJsonObject();
				return new Properties(stringSet(root, "transparent"), stringSet(root, "water"),
						stringSet(root, "foliage"));
			} catch (RuntimeException e) {
				throw new IOException("invalid colour properties JSON: " + e, e);
			}
		}

		private static Set<String> stringSet(JsonObject root, String key) {
			Set<String> set = new HashSet<>();
			for (JsonElement element : root.getAsJsonArray(key)) {
				set.add(element.getAsString());
			}
			return Set.copyOf(set);
		}
	}
}
