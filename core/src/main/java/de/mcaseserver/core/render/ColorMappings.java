package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.version.VersionRegistry;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The bundled colour mappings for all chunk DataVersions from 100 (Minecraft 1.9 and chunks without DataVersion), one
 * per colour table that MCA Selector ships:
 *
 * <table>
 * <caption>Colour mapping steps</caption>
 * <tr><th>min DataVersion</th><th>original class</th><th>table</th><th>blocks</th><th>biome</th></tr>
 * <tr><td>100</td><td>ColorMapping_15w32a</td><td>java_1_9/colors.csv, biome_colors.csv</td><td>numeric</td><td>id</td></tr>
 * <tr><td>1451</td><td>ColorMapping_17w47a</td><td>java_1_13/colors_17w47a.json</td><td>legacy</td><td>id</td></tr>
 * <tr><td>1901</td><td>ColorMapping_18w43a</td><td>java_1_14/colors_18w43a.json</td><td>legacy</td><td>id</td></tr>
 * <tr><td>2200</td><td>ColorMapping_19w34a</td><td>java_1_15/colors_19w34a.json</td><td>legacy</td><td>id</td></tr>
 * <tr><td>2504</td><td>ColorMapping_20w06a</td><td>java_1_16/colors_20w06a.json</td><td>legacy</td><td>id</td></tr>
 * <tr><td>2681</td><td>ColorMapping_20w45a</td><td>java_1_17/colors_20w45a.json</td><td>legacy</td><td>id</td></tr>
 * <tr><td>2834</td><td>ColorMapping_21w37a</td><td>java_1_18/colors_21w37a.json</td><td>legacy</td><td>name</td></tr>
 * <tr><td>3080</td><td>ColorMapping_22w11a</td><td>java_1_19/colors_22w11a.json</td><td>legacy</td><td>name</td></tr>
 * <tr><td>3207</td><td>ColorMapping_23w12a</td><td>java_1_20/colors_23w12a.json</td><td>legacy</td><td>name</td></tr>
 * <tr><td>3940</td><td>ColorMapping_24w18a</td><td>java_1_21/colors_24w18a.json</td><td>legacy</td><td>name</td></tr>
 * <tr><td>4536</td><td>ColorMapping_25w32a</td><td>java_1_21/colors_25w32a.json</td><td>legacy</td><td>name</td></tr>
 * <tr><td>4764</td><td>ColorMapping_26_1_snapshot_1</td><td>java_26/colors_26.1-snapshot-1.json</td><td>legacy</td><td>name</td></tr>
 * <tr><td>4883</td><td>ColorMapping_26_2_snapshot_1</td><td>java_26/colors_26.2-snapshot-1.json</td><td>legacy</td><td>name</td></tr>
 * <tr><td>4998</td><td>ColorMapping_26_3_snapshot_1</td><td>java_26/colors_26.3-snapshot-1.json</td><td>legacy</td><td>name</td></tr>
 * <tr><td>5009</td><td>ColorMapping_26_3_snapshot_7</td><td>java_26/colors_26.3-snapshot-1.json</td><td>compact</td><td>name</td></tr>
 * </table>
 *
 * <p>"numeric" blocks are the int tags of {@link NumericColorMapping}; "legacy" blocks are palette compounds with
 * {@code Name} and {@code Properties}; "compact" blocks are strings or compounds with {@code ""} or {@code id} and
 * {@code properties}. Before 2834 the biome is passed as the decimal biome id (the tints of those tables are keyed by
 * id), since 2834 as the biome name.
 *
 * <p>The original has one class per step that only differs in the table; here one implementation is parameterised
 * with the table and the block layout. Tables are parsed lazily on first use and shared between registries.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_9 .. java_26 ColorMapping_*), MIT License.
 */
public final class ColorMappings {
	private static final String ROOT = "/mcaseserver/mapping/";

	private static final LazyResource<ColorTable.Properties> PROPERTIES = new LazyResource<>(
			ROOT + "color_properties.json", ColorMappings.class, ColorTable.Properties::parse);

	/** How a palette entry stores the block id and its state. */
	private enum BlockLayout {
		/** Compound with {@code Name} and {@code Properties} (1.13 up to 26.3 snapshot 1). */
		LEGACY,
		/** String, or compound with {@code ""} or {@code id} and {@code properties} (26.3 snapshot 7 on). */
		COMPACT
	}

	/**
	 * @param biomeIds true if the tints of the table are keyed by numeric biome id (before 2834), which also selects
	 *                 the tint lookup of the original's {@code getLegacyColor}
	 */
	private record Step(int minDataVersion, String table, BlockLayout layout, boolean biomeIds) {
		LazyResource<ColorTable> resource() {
			return new LazyResource<>(ROOT + table, ColorMappings.class, ColorTable::parse);
		}
	}

	/** DataVersion of the numeric step, which is also the lowest DataVersion that has a mapping. */
	private static final int NUMERIC_FROM = 100;

	private static final NumericColorMapping NUMERIC = new NumericColorMapping();

	private static final List<Step> STEPS = List.of(
			new Step(1451, "java_1_13/colors_17w47a.json", BlockLayout.LEGACY, true),
			new Step(1901, "java_1_14/colors_18w43a.json", BlockLayout.LEGACY, true),
			new Step(2200, "java_1_15/colors_19w34a.json", BlockLayout.LEGACY, true),
			new Step(2504, "java_1_16/colors_20w06a.json", BlockLayout.LEGACY, true),
			new Step(2681, "java_1_17/colors_20w45a.json", BlockLayout.LEGACY, true),
			new Step(2834, "java_1_18/colors_21w37a.json", BlockLayout.LEGACY, false),
			new Step(3080, "java_1_19/colors_22w11a.json", BlockLayout.LEGACY, false),
			new Step(3207, "java_1_20/colors_23w12a.json", BlockLayout.LEGACY, false),
			new Step(3940, "java_1_21/colors_24w18a.json", BlockLayout.LEGACY, false),
			new Step(4536, "java_1_21/colors_25w32a.json", BlockLayout.LEGACY, false),
			new Step(4764, "java_26/colors_26.1-snapshot-1.json", BlockLayout.LEGACY, false),
			new Step(4883, "java_26/colors_26.2-snapshot-1.json", BlockLayout.LEGACY, false),
			new Step(4998, "java_26/colors_26.3-snapshot-1.json", BlockLayout.LEGACY, false),
			new Step(5009, "java_26/colors_26.3-snapshot-1.json", BlockLayout.COMPACT, false));

	// One resource holder per table path, so that registries created later share the already parsed tables.
	private static final Map<String, LazyResource<ColorTable>> TABLES = new ConcurrentHashMap<>();

	private ColorMappings() {
	}

	/** The registry without fallback colours, which behaves like the original. */
	public static VersionRegistry<ColorMapping> registry() {
		return registry(FallbackColors.NONE);
	}

	/**
	 * Creates the registry of colour mappings. Nothing is loaded yet; tables are parsed on first use.
	 *
	 * @param fallback consulted only for blocks that have no entry in the bundled table
	 */
	public static VersionRegistry<ColorMapping> registry(FallbackColors fallback) {
		Objects.requireNonNull(fallback, "fallback");
		VersionRegistry.Builder<ColorMapping> builder = VersionRegistry.builder();
		builder.register(NUMERIC_FROM, NUMERIC);
		for (Step step : STEPS) {
			LazyResource<ColorTable> table = TABLES.computeIfAbsent(step.table(), key -> step.resource());
			builder.register(step.minDataVersion(),
					new BundledColorMapping(table, step.layout(), step.biomeIds(), fallback));
		}
		return builder.build();
	}

	/**
	 * Loads every bundled table now, e.g. at server start.
	 *
	 * @throws ColorMappingLoadException if a table is missing or invalid
	 */
	public static void preload() {
		PROPERTIES.get();
		NUMERIC.preload();
		for (Step step : STEPS) {
			TABLES.computeIfAbsent(step.table(), key -> step.resource()).get();
		}
	}

	/** Colour mapping on top of one bundled table. */
	private static final class BundledColorMapping implements ColorMapping {
		private final LazyResource<ColorTable> table;
		private final BlockLayout layout;
		private final boolean biomeIds;
		private final FallbackColors fallback;

		BundledColorMapping(LazyResource<ColorTable> table, BlockLayout layout, boolean biomeIds,
				FallbackColors fallback) {
			this.table = table;
			this.layout = layout;
			this.biomeIds = biomeIds;
			this.fallback = fallback;
		}

		@Override
		public int getRGB(Tag block, String biome) {
			String name = blockId(block);
			ColorTable colors = table.get();
			if (name != null && !colors.knows(name)) {
				int color = fallback.colorOf(name);
				if (color != 0) {
					return color | 0xFF000000;
				}
			}
			if (biomeIds) {
				return colors.getLegacyColor(name, biome, properties(block)) | 0xFF000000;
			}
			return colors.getColor(name, biome, properties(block)).color() | 0xFF000000;
		}

		@Override
		public boolean isFoliage(Tag block) {
			return PROPERTIES.get().foliage().contains(blockIdOrEmpty(block));
		}

		@Override
		public boolean isTransparent(Tag block) {
			return PROPERTIES.get().transparent().contains(blockIdOrEmpty(block));
		}

		@Override
		public boolean isWater(Tag block) {
			return PROPERTIES.get().water().contains(blockIdOrEmpty(block));
		}

		@Override
		public boolean isWaterlogged(Tag block) {
			return ColorTable.isWaterlogged(properties(block));
		}

		private String blockIdOrEmpty(Tag block) {
			String id = blockId(block);
			return id == null ? "" : id;
		}

		private String blockId(Tag block) {
			if (layout == BlockLayout.LEGACY) {
				return block instanceof CompoundTag compound ? compound.getString("Name") : null;
			}
			if (block instanceof Tag.StringTag string) {
				return string.value();
			}
			if (block instanceof CompoundTag compound) {
				String id = compound.getString("");
				return id != null ? id : compound.getString("id");
			}
			return null;
		}

		private CompoundTag properties(Tag block) {
			if (block instanceof CompoundTag compound) {
				return compound.getCompound(layout == BlockLayout.LEGACY ? "Properties" : "properties");
			}
			return null;
		}
	}
}
