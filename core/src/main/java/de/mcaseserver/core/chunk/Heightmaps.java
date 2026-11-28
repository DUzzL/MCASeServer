package de.mcaseserver.core.chunk;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.version.VersionRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Recomputes the four heightmaps of a chunk ({@code WORLD_SURFACE}, {@code OCEAN_FLOOR}, {@code MOTION_BLOCKING},
 * {@code MOTION_BLOCKING_NO_LEAVES}) from its blocks. Which blocks count for which heightmap is taken from the lists
 * bundled for each DataVersion (generated from the vanilla heightmaps of a debug world by MCA Selector).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.*.ChunkFilter_*.Heightmap), MIT License. Differences:
 * <ul>
 *   <li>The values are packed with {@code 64 / bits} values per long and no value spanning two longs, like vanilla.
 *       The original packs {@code bits - 1} values per long, which corrupts the array.</li>
 *   <li>The heightmaps are written to the chunk body also for the flat layout (2844 and above). The original looks
 *       for a {@code Level} compound there and therefore never wrote anything.</li>
 *   <li>Sections with a single palette entry (no data array) are taken into account; the original skips them.</li>
 * </ul>
 */
public final class Heightmaps {

	/**
	 * Block ids per heightmap.
	 *
	 * @param leaves blocks of {@code MOTION_BLOCKING} that are leaves; these do not count for the no-leaves variant
	 */
	public record Config(Set<String> worldSurface, Set<String> oceanFloor, Set<String> motionBlocking,
			Set<String> leaves) {
	}

	private static final class Holder {
		static final VersionRegistry<Supplier<Config>> CONFIGS = VersionRegistry.<Supplier<Config>>builder()
				.register(2834, lazy("heightmaps_21w37a.json"))
				.register(3080, lazy("heightmaps_22w11a.json"))
				.register(3207, lazy("heightmaps_23w12a.json"))
				.register(3940, lazy("heightmaps_24w18a.json"))
				.register(4536, lazy("heightmaps_25w32a.json"))
				.register(4764, lazy("heightmaps_26.1-snapshot-1.json"))
				.register(4883, lazy("heightmaps_26.2-snapshot-1.json"))
				.register(4998, lazy("heightmaps_26.3-snapshot-1.json"))
				.register(5003, lazy("heightmaps_26.3-snapshot-4.json"))
				.build();
	}

	private Heightmaps() {
	}

	private static Supplier<Config> lazy(String file) {
		return new Supplier<>() {
			private volatile Config config;

			@Override
			public Config get() {
				Config current = config;
				if (current == null) {
					synchronized (this) {
						if (config == null) {
							config = load(file);
						}
						current = config;
					}
				}
				return current;
			}
		};
	}

	private static Config load(String file) {
		String path = "/mcaseserver/mapping/heightmaps/" + file;
		try (InputStream in = Heightmaps.class.getResourceAsStream(path)) {
			if (in == null) {
				throw new IllegalStateException("missing resource " + path);
			}
			try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
				JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
				Set<String> motionBlocking = names(json, "motion_blocking");
				Set<String> leaves = json.has("leaves") ? names(json, "leaves") : leavesOf(motionBlocking);
				return new Config(names(json, "world_surface"), names(json, "ocean_floor"), motionBlocking, leaves);
			}
		} catch (IOException e) {
			throw new IllegalStateException("cannot read " + path, e);
		}
	}

	/**
	 * The lists for 26.3 snapshots 1 and 4 have no {@code leaves} entry (with the original, the no-leaves heightmap is
	 * then identical to the motion blocking one). Every earlier list consists of exactly the motion blocking blocks
	 * whose id ends with {@code _leaves}, so that is used there.
	 */
	private static Set<String> leavesOf(Set<String> motionBlocking) {
		Set<String> leaves = new HashSet<>();
		for (String id : motionBlocking) {
			if (id.endsWith("_leaves")) {
				leaves.add(id);
			}
		}
		return Set.copyOf(leaves);
	}

	private static Set<String> names(JsonObject json, String key) {
		Set<String> result = new HashSet<>();
		JsonElement element = json.get(key);
		if (element != null && element.isJsonArray()) {
			JsonArray array = element.getAsJsonArray();
			for (JsonElement name : array) {
				result.add(name.getAsString());
			}
		}
		return Set.copyOf(result);
	}

	/** The block lists for a DataVersion (2834 and above). */
	public static Config config(int dataVersion) {
		Supplier<Config> supplier = Holder.CONFIGS.get(Math.max(dataVersion, ChunkFormat.MIN_WRITE_VERSION));
		return supplier.get();
	}

	/**
	 * Recomputes the heightmaps and stores them in {@code Heightmaps} of the chunk body. Other entries of
	 * {@code Heightmaps} (for example the world generation variants) are kept.
	 *
	 * @return false if the chunk has no sections to compute from, in which case it is unchanged
	 * @throws ChunkFormatException if a section is malformed
	 */
	public static boolean recompute(CompoundTag root, ChunkFormat format) {
		return recompute(root, format, 0);
	}

	/**
	 * Like {@link #recompute(CompoundTag, ChunkFormat)}, for chunks whose own sections may cover less than the
	 * dimension (a chunk that was just created from a few sections).
	 *
	 * <p>The width of the packed values has to match what vanilla expects for the dimension height, otherwise vanilla
	 * ignores the heightmap and primes it again (and logs it). It is taken from the length of a heightmap that the
	 * chunk already has; if there is none, from the larger of the chunk's section count and {@code sectionCountHint}.
	 *
	 * @param sectionCountHint number of sections of the dimension, if known, else 0
	 */
	public static boolean recompute(CompoundTag root, ChunkFormat format, int sectionCountHint) {
		CompoundTag body = format.body(root);
		if (body == null) {
			return false;
		}
		ListTag sections = body.getList(format.sectionsKey());
		if (sections == null) {
			return false;
		}
		SectionRange range = findSectionRange(body, sections);
		if (range == null) {
			return false;
		}
		Config config = config(format.dataVersion());
		int count = range.count();

		// Per section: palette index for every block and the heightmap flags per palette entry.
		PalettedContainer[] containers = new PalettedContainer[count];
		boolean[][][] flags = new boolean[count][][];
		for (Tag tag : sections.elements()) {
			if (!(tag instanceof CompoundTag section)) {
				continue;
			}
			int y = section.getInt("Y", range.from() - 1);
			CompoundTag blockStates = section.getCompound("block_states");
			if (!range.contains(y) || blockStates == null || blockStates.getList("palette") == null) {
				continue;
			}
			PalettedContainer container = PalettedContainer.decode(blockStates.getList("palette"),
					blockStates.getLongArray("data"), PalettedContainer.BLOCK_ENTRIES, PalettedContainer.BLOCK_MIN_BITS);
			int slot = y - range.from();
			containers[slot] = container;
			boolean[][] perEntry = new boolean[container.paletteSize()][];
			for (int p = 0; p < perEntry.length; p++) {
				String id = format.blockId(container.paletteEntry(p));
				boolean motion = id != null && config.motionBlocking().contains(id);
				perEntry[p] = new boolean[] {id != null && config.worldSurface().contains(id),
						id != null && config.oceanFloor().contains(id), motion,
						motion && !config.leaves().contains(id)};
			}
			flags[slot] = perEntry;
		}

		short[][] heights = new short[4][256];
		for (int cx = 0; cx < 16; cx++) {
			for (int cz = 0; cz < 16; cz++) {
				int column = cz * 16 + cx;
				for (int map = 0; map < 4; map++) {
					heights[map][column] = height(containers, flags, map, cx, cz);
				}
			}
		}

		CompoundTag heightmaps = body.getCompound("Heightmaps");
		int bits = bitsFor(Math.max(count, sectionCountHint), heightmaps);
		if (heightmaps == null) {
			heightmaps = new CompoundTag();
			body.put("Heightmaps", heightmaps);
		}
		heightmaps.putLongArray("WORLD_SURFACE", pack(heights[0], bits));
		heightmaps.putLongArray("OCEAN_FLOOR", pack(heights[1], bits));
		heightmaps.putLongArray("MOTION_BLOCKING", pack(heights[2], bits));
		heightmaps.putLongArray("MOTION_BLOCKING_NO_LEAVES", pack(heights[3], bits));
		return true;
	}

	/** Bits per height value: from an existing heightmap if its length fits, else from the section count. */
	static int bitsFor(int sectionCount, CompoundTag existing) {
		int fromCount = 32 - Integer.numberOfLeadingZeros(sectionCount * 16);
		if (existing == null) {
			return fromCount;
		}
		int length = -1;
		for (String key : new String[] {"WORLD_SURFACE", "OCEAN_FLOOR", "MOTION_BLOCKING", "MOTION_BLOCKING_NO_LEAVES"}) {
			long[] data = existing.getLongArray(key);
			if (data != null) {
				length = data.length;
				break;
			}
		}
		if (length < 0 || longsFor(fromCount) == length) {
			return fromCount;
		}
		int best = fromCount;
		int distance = Integer.MAX_VALUE;
		for (int bits = 1; bits <= 16; bits++) {
			if (longsFor(bits) == length && Math.abs(bits - fromCount) < distance) {
				best = bits;
				distance = Math.abs(bits - fromCount);
			}
		}
		// never narrower than what the chunk's own sections need
		return Math.max(best, fromCount);
	}

	private static int longsFor(int bits) {
		int perLong = 64 / bits;
		return (256 + perLong - 1) / perLong;
	}

	private static short height(PalettedContainer[] containers, boolean[][][] flags, int map, int cx, int cz) {
		for (int i = containers.length - 1; i >= 0; i--) {
			PalettedContainer container = containers[i];
			if (container == null) {
				continue;
			}
			for (int cy = 15; cy >= 0; cy--) {
				int block = cy * 256 + cz * 16 + cx;
				if (flags[i][container.index(block)][map]) {
					return (short) (i * 16 + cy + 1);
				}
			}
		}
		return 0;
	}

	/** Vanilla {@code SimpleBitStorage} layout for 256 values. */
	static long[] pack(short[] values, int bits) {
		int perLong = 64 / bits;
		long[] data = new long[(256 + perLong - 1) / perLong];
		for (int i = 0; i < 256; i++) {
			data[i / perLong] |= (long) values[i] << ((i % perLong) * bits);
		}
		return data;
	}

	/** Number of sections between {@code yPos} (or the lowest section with content) and the highest; 0 if none. */
	public static int sectionCount(CompoundTag root, ChunkFormat format) {
		CompoundTag body = format.body(root);
		ListTag sections = body == null ? null : body.getList(format.sectionsKey());
		SectionRange range = sections == null ? null : findSectionRange(body, sections);
		return range == null ? 0 : range.count();
	}

	/**
	 * The range of section indices the chunk uses: from {@code yPos} (or the lowest section with content) to the
	 * highest section, cut to the storable window. Sections that only carry a {@code Y} tag (light only) and sections
	 * without {@code Y} do not count. {@code null} if no section has content and no {@code yPos} is given.
	 */
	public static SectionRange findSectionRange(CompoundTag body, ListTag sections) {
		int max = Integer.MIN_VALUE;
		int min = Integer.MAX_VALUE;
		for (Tag tag : sections.elements()) {
			if (!(tag instanceof CompoundTag section) || section.size() == 1 || !section.containsKey("Y")) {
				continue;
			}
			int current = section.getInt("Y", 0);
			max = Math.max(max, current);
			min = Math.min(min, current);
		}
		if (body.getNumber("yPos") != null) {
			min = body.getInt("yPos", 0);
		}
		if (min > max) {
			return null;
		}
		return new SectionRange(min, max).limit(SectionRange.STORABLE);
	}
}
