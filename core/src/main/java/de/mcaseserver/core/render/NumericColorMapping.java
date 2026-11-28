package de.mcaseserver.core.render;

import de.mcaseserver.core.nbt.Tag;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.Arrays;

/**
 * Colour mapping for chunks before the flattening (DataVersion 100 up to 1450, Minecraft 1.9 up to 1.12), whose blocks
 * are numeric ids with a data value. A block is passed around as a {@link Tag.IntTag} holding
 * {@code id << 4 | data}; the biome is the decimal biome id as a string, see {@link #biomeKey(int)}.
 *
 * <p>Tables: {@code java_1_9/colors.csv} ({@code id;data;rrggbb}) and {@code java_1_9/biome_colors.csv}
 * ({@code id;grass;foliage;water} as {@code rrggbb}), the originals.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.java_1_9.ColorMapping_15w32a), MIT License.
 *
 * <p>Differences to the original: ids above 255 ({@code Add} array of the chunk) are accepted and rendered black like
 * every id and data value without table entry, the original ignored {@code Add}; the tables are parsed lazily and a
 * broken table raises {@link ColorMappingLoadException}.
 */
final class NumericColorMapping implements ColorMapping {
	private static final String ROOT = "/mcaseserver/mapping/java_1_9/";

	/** Number of values of {@code id << 4 | data} that can have a table entry. */
	private static final int TABLE_SIZE = 256 * 16;
	private static final int BLACK = 0xFF000000;

	private static final Tag.IntTag[] BLOCK_TAGS = new Tag.IntTag[TABLE_SIZE];
	private static final String[] BIOME_KEYS = new String[256];

	static {
		for (int i = 0; i < BLOCK_TAGS.length; i++) {
			BLOCK_TAGS[i] = new Tag.IntTag(i);
		}
		for (int i = 0; i < BIOME_KEYS.length; i++) {
			BIOME_KEYS[i] = Integer.toString(i);
		}
	}

	/** Block colours by {@code id << 4 | data}; 0 marks a missing entry, real entries always have alpha 255. */
	private static final class Colors {
		final int[] blocks = new int[TABLE_SIZE];

		static Colors parse(Reader reader) throws IOException {
			Colors colors = new Colors();
			BufferedReader lines = new BufferedReader(reader);
			String line;
			while ((line = lines.readLine()) != null) {
				if (line.isBlank()) {
					continue;
				}
				String[] split = line.trim().split(";", -1);
				if (split.length < 3) {
					throw new IOException("invalid colour line: " + line);
				}
				int id = Integer.parseInt(split[0]);
				int data = Integer.parseInt(split[1]);
				if (id < 0 || id > 255 || data < 0 || data > 15) {
					throw new IOException("block " + id + ":" + data + " is out of range");
				}
				colors.blocks[id << 4 | data] = Integer.parseInt(split[2], 16) | BLACK;
			}
			return colors;
		}
	}

	/** Tints by biome id, filled with the plains tints where the table has no entry. */
	private static final class Tints {
		final int[] grass = new int[256];
		final int[] foliage = new int[256];
		final int[] water = new int[256];

		static Tints parse(Reader reader) throws IOException {
			Tints tints = new Tints();
			Arrays.fill(tints.grass, DEFAULT_GRASS_TINT);
			Arrays.fill(tints.foliage, DEFAULT_FOLIAGE_TINT);
			Arrays.fill(tints.water, DEFAULT_WATER_TINT);
			BufferedReader lines = new BufferedReader(reader);
			String line;
			while ((line = lines.readLine()) != null) {
				if (line.isBlank()) {
					continue;
				}
				String[] split = line.trim().split(";", -1);
				if (split.length < 4) {
					throw new IOException("invalid biome line: " + line);
				}
				int id = Integer.parseInt(split[0]);
				if (id < 0 || id > 255) {
					throw new IOException("biome " + id + " is out of range");
				}
				tints.grass[id] = Integer.parseInt(split[1], 16);
				tints.foliage[id] = Integer.parseInt(split[2], 16);
				tints.water[id] = Integer.parseInt(split[3], 16);
			}
			return tints;
		}
	}

	private final LazyResource<Colors> colors = new LazyResource<>(ROOT + "colors.csv", NumericColorMapping.class,
			Colors::parse);
	private final LazyResource<Tints> tints = new LazyResource<>(ROOT + "biome_colors.csv", NumericColorMapping.class,
			Tints::parse);

	/** The block tag for {@code id << 4 | data}; ids above 255 get a fresh tag. */
	static Tag.IntTag blockTag(int idAndData) {
		return idAndData >= 0 && idAndData < BLOCK_TAGS.length ? BLOCK_TAGS[idAndData] : new Tag.IntTag(idAndData);
	}

	/** The biome string for a biome id in 0..255. */
	static String biomeKey(int id) {
		return BIOME_KEYS[id];
	}

	/** Loads both tables now. */
	void preload() {
		colors.get();
		tints.get();
	}

	@Override
	public int getRGB(Tag block, String biome) {
		int value = value(block);
		int color = value >= 0 && value < TABLE_SIZE ? colors.get().blocks[value] : 0;
		if (color == 0) {
			color = BLACK;
		}
		int id = value >> 4;
		if (isGrassTinted(id)) {
			return ColorTable.applyTint(color, tints.get().grass[biomeId(biome)]);
		} else if (isFoliageId(id)) {
			return ColorTable.applyTint(color, tints.get().foliage[biomeId(biome)]);
		} else if (isWaterId(id)) {
			return ColorTable.applyTint(color, tints.get().water[biomeId(biome)]);
		}
		return color;
	}

	@Override
	public boolean isFoliage(Tag block) {
		return isFoliageId(value(block) >> 4);
	}

	@Override
	public boolean isTransparent(Tag block) {
		int id = value(block) >> 4;
		return id == 0 || id == 166 || id == 217;
	}

	@Override
	public boolean isWater(Tag block) {
		return isWaterId(value(block) >> 4);
	}

	@Override
	public boolean isWaterlogged(Tag block) {
		return false;
	}

	private static boolean isGrassTinted(int id) {
		return id == 2 || id == 31 || id == 104 || id == 105 || id == 175;
	}

	private static boolean isFoliageId(int id) {
		return id == 18 || id == 106 || id == 161;
	}

	private static boolean isWaterId(int id) {
		return id == 8 || id == 9;
	}

	/** The block value, or -1 (an id that does not exist) for anything but an int tag. */
	private static int value(Tag block) {
		return block instanceof Tag.IntTag tag && tag.value() >= 0 ? tag.value() : -1;
	}

	/** The biome id of a biome string; 0 (ocean) for anything that is not an id in 0..255. */
	private static int biomeId(String biome) {
		if (biome == null || biome.isEmpty() || biome.length() > 3) {
			return 0;
		}
		int id = 0;
		for (int i = 0; i < biome.length(); i++) {
			int digit = biome.charAt(i) - '0';
			if (digit < 0 || digit > 9) {
				return 0;
			}
			id = id * 10 + digit;
		}
		return id > 255 ? 0 : id;
	}
}
