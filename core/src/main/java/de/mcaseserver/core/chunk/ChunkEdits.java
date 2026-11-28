package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.IntTag;
import de.mcaseserver.core.nbt.Tag.LongArrayTag;
import de.mcaseserver.core.nbt.Tag.NumberTag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import de.mcaseserver.core.nbt.TagType;
import de.mcaseserver.core.region.CompressionType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The primitive edits behind the change fields. Each edit works on the decoded parts of one chunk and follows the
 * DataVersion of the chunk ({@link ChunkParts#format()}); it throws {@link UnsupportedVersionException} for
 * DataVersions that may not be written and {@link ChunkFormatException} for malformed data it cannot edit safely.
 *
 * <p>"Change" edits (parameter {@code force = false}) set a value only where the tag already exists; "force" edits
 * create it.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.changer.fields.* and the {@code ChunkFilter} implementations of
 * 1.18 to 26.3), MIT License. Differences from the original are listed per method.
 */
public final class ChunkEdits {

	/** Statuses after which {@link #deleteSections} sets the chunk back to {@code features}. */
	private static final Set<String> RELIGHT_STATUSES = Set.of("initialize_light", "light", "spawn", "heightmaps",
			"full");

	private ChunkEdits() {
	}

	// ---- scalar fields ----

	/** Sets {@code DataVersion} of all present parts (change: only parts that already store one). */
	public static void setDataVersion(ChunkParts parts, int value, boolean force) {
		for (ChunkParts.Part part : new ChunkParts.Part[] {parts.region(), parts.poi(), parts.entities()}) {
			CompoundTag root = part.root();
			if (root != null && (force || root.get("DataVersion") instanceof IntTag)) {
				root.putInt("DataVersion", value);
			}
		}
	}

	public static void setInhabitedTime(ChunkParts parts, long value, boolean force) {
		setLong(parts, "InhabitedTime", value, force);
	}

	public static void setLastUpdate(ChunkParts parts, long value, boolean force) {
		setLong(parts, "LastUpdate", value, force);
	}

	private static void setLong(ChunkParts parts, String key, long value, boolean force) {
		CompoundTag body = body(parts);
		if (body != null && (force || body.getNumber(key) != null)) {
			body.putLong(key, value);
		}
	}

	/**
	 * Sets the generation status. A known status is written in the spelling of the DataVersion ({@code minecraft:full}
	 * from 3207); a custom status is written as given.
	 */
	public static void setStatus(ChunkParts parts, String name, boolean custom, boolean force) {
		CompoundTag body = body(parts);
		if (body != null && (force || body.get("Status") instanceof StringTag)) {
			body.putString("Status", custom ? name : parts.format().statusText(ChunkFormat.bareStatus(name)));
		}
	}

	/**
	 * Sets the {@code isLightOn} flag as a byte (the original writes a long for 2834 to 2843). Change: only if the
	 * flag exists.
	 */
	public static void setLightPopulated(ChunkParts parts, byte value, boolean force) {
		CompoundTag body = body(parts);
		if (body != null && (force || body.getNumber("isLightOn") != null)) {
			body.putByte("isLightOn", value);
		}
	}

	public static void setCompression(ChunkParts parts, CompressionType type) {
		parts.region().setCompression(type);
		parts.poi().setCompression(type);
		parts.entities().setCompression(type);
	}

	public static void setTimestamp(ChunkParts parts, int timestamp) {
		parts.region().setTimestamp(timestamp);
		parts.poi().setTimestamp(timestamp);
		parts.entities().setTimestamp(timestamp);
	}

	// ---- biomes ----

	/**
	 * Sets all biomes of the chunk to one biome. Change: only sections that already have a "biomes" container;
	 * force: every section gets one. The container is written as a single palette entry without a data array, which is
	 * how vanilla stores a uniform container (the original also writes a one-element data array).
	 */
	public static void setBiome(ChunkParts parts, String biome, boolean force) {
		CompoundTag body = body(parts);
		if (body == null) {
			return;
		}
		ChunkFormat format = parts.format();
		for (CompoundTag section : sections(body, format)) {
			CompoundTag biomes = section.getCompound("biomes");
			ListTag palette = new ListTag();
			palette.add(new StringTag(biome));
			if (force) {
				CompoundTag fresh = new CompoundTag();
				fresh.put("palette", palette);
				section.put("biomes", fresh);
			} else if (biomes != null) {
				biomes.put("palette", palette);
				biomes.remove("data");
			}
		}
	}

	// ---- blocks ----

	/**
	 * Replaces blocks by id. Every palette entry whose id equals a key is replaced (any block state of that block).
	 * Block entities at the replaced positions are removed, or replaced by the block entity data of the replacement.
	 * If any block changed, the heightmaps are recomputed and the lighting information is removed and the chunk
	 * marked as not lit.
	 *
	 * <p>Differences: ids are compared for equality (the original compares with a regular expression), a section
	 * without a matching block is not rewritten, an existing block entity at a position that gets a new one is
	 * replaced (the original adds a second one), no unused {@code minecraft:air} palette entry is added, and the
	 * chunk is left completely untouched if nothing matches.
	 *
	 * @return true if the chunk was changed
	 */
	public static boolean replaceBlocks(ChunkParts parts, Map<String, BlockReplacement> replacements) {
		CompoundTag body = body(parts);
		if (body == null) {
			return false;
		}
		ChunkFormat format = parts.format();
		ListTag sectionList = body.getList(format.sectionsKey());
		if (sectionList == null || body.getNumber("xPos") == null || body.getNumber("zPos") == null) {
			return false;
		}
		SectionRange range = Heightmaps.findSectionRange(body, sectionList);
		if (range == null) {
			return false;
		}
		boolean changed = false;
		if (replacements.containsKey("minecraft:air")) {
			changed = fillMissingSections(body, sectionList, range, format);
			// the list was replaced by a complete one
			sectionList = body.getList(format.sectionsKey());
		}

		Map<String, BlockState> targets = new HashMap<>();
		for (Map.Entry<String, BlockReplacement> entry : replacements.entrySet()) {
			targets.put(entry.getKey(), entry.getValue().resolve());
		}
		int baseX = body.getInt("xPos", 0) * 16;
		int baseZ = body.getInt("zPos", 0) * 16;
		Map<Long, CompoundTag> newTiles = new LinkedHashMap<>();
		Set<Long> removedTiles = new HashSet<>();

		for (Tag tag : sectionList.elements()) {
			if (!(tag instanceof CompoundTag section) || section.getNumber("Y") == null) {
				continue;
			}
			int y = section.getInt("Y", 0);
			CompoundTag blockStates = section.getCompound("block_states");
			if (!range.contains(y) || blockStates == null || blockStates.getList("palette") == null) {
				continue;
			}
			changed |= replaceInSection(blockStates, y, baseX, baseZ, format, replacements, targets, newTiles,
					removedTiles);
		}

		if (!changed) {
			return false;
		}
		if (!newTiles.isEmpty() || !removedTiles.isEmpty()) {
			applyTileEntityChanges(body, format.blockEntitiesKey(), newTiles, removedTiles);
		}
		Heightmaps.recompute(parts.region().root(), format);
		removeLightingInfo(parts);
		return true;
	}

	private static boolean replaceInSection(CompoundTag blockStates, int sectionY, int baseX, int baseZ,
			ChunkFormat format, Map<String, BlockReplacement> replacements, Map<String, BlockState> targets,
			Map<Long, CompoundTag> newTiles, Set<Long> removedTiles) {
		PalettedContainer container = PalettedContainer.decode(blockStates.getList("palette"),
				blockStates.getLongArray("data"), PalettedContainer.BLOCK_ENTRIES, PalettedContainer.BLOCK_MIN_BITS);
		List<BlockState> states = new ArrayList<>();
		boolean[] matches = new boolean[container.paletteSize()];
		boolean any = false;
		for (int p = 0; p < container.paletteSize(); p++) {
			BlockState state;
			try {
				state = BlockState.of(container.paletteEntry(p));
			} catch (IllegalArgumentException e) {
				throw new ChunkFormatException("malformed block palette entry in section " + sectionY + ": "
						+ e.getMessage());
			}
			states.add(state);
			matches[p] = replacements.containsKey(state.id());
			any |= matches[p];
		}
		if (!any) {
			return false;
		}

		// Replacing positions: the palette grows by the new states; unused states are dropped afterwards.
		Map<BlockState, Integer> index = new HashMap<>();
		for (int p = 0; p < states.size(); p++) {
			index.putIfAbsent(states.get(p), p);
		}
		int[] indices = new int[PalettedContainer.BLOCK_ENTRIES];
		boolean changed = false;
		for (int i = 0; i < indices.length; i++) {
			int paletteIndex = container.index(i);
			indices[i] = paletteIndex;
			if (!matches[paletteIndex]) {
				continue;
			}
			BlockState old = states.get(paletteIndex);
			BlockReplacement replacement = replacements.get(old.id());
			BlockState target = targets.get(old.id());
			if (target.equals(old) && replacement.tile() == null) {
				continue;
			}
			Integer existing = index.get(target);
			if (existing == null) {
				states.add(target);
				existing = states.size() - 1;
				index.put(target, existing);
			}
			indices[i] = existing;
			changed = true;

			long key = tileKey(baseX + (i & 15), sectionY * 16 + (i >> 8), baseZ + ((i >> 4) & 15));
			if (replacement.tile() != null) {
				CompoundTag tile = replacement.tile().copy();
				tile.putInt("x", baseX + (i & 15));
				tile.putInt("y", sectionY * 16 + (i >> 8));
				tile.putInt("z", baseZ + ((i >> 4) & 15));
				newTiles.put(key, tile);
			} else {
				newTiles.remove(key);
			}
			removedTiles.add(key);
		}
		if (!changed) {
			return false;
		}

		// Keep the old order of surviving entries, append new ones.
		boolean[] used = new boolean[states.size()];
		for (int idx : indices) {
			used[idx] = true;
		}
		int[] remap = new int[states.size()];
		List<BlockState> survivors = new ArrayList<>();
		for (int p = 0; p < states.size(); p++) {
			if (used[p]) {
				remap[p] = survivors.size();
				survivors.add(states.get(p));
			}
		}
		for (int i = 0; i < indices.length; i++) {
			indices[i] = remap[indices[i]];
		}
		List<Tag> palette = new ArrayList<>();
		ListTag paletteTag = BlockState.toPalette(survivors, format);
		for (Tag entry : paletteTag.elements()) {
			palette.add(entry);
		}
		PalettedContainer result = PalettedContainer.of(palette, indices, PalettedContainer.BLOCK_MIN_BITS);
		blockStates.put("palette", paletteTag);
		long[] data = result.toData();
		if (data == null) {
			blockStates.remove("data");
		} else {
			blockStates.putLongArray("data", data);
		}
		return true;
	}

	private static long tileKey(int x, int y, int z) {
		return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
	}

	private static void applyTileEntityChanges(CompoundTag body, String key, Map<Long, CompoundTag> newTiles,
			Set<Long> removed) {
		ListTag existing = body.getList(key);
		ListTag result = new ListTag();
		if (existing != null) {
			for (Tag tag : existing.elements()) {
				if (tag instanceof CompoundTag tile && tile.getNumber("x") != null && tile.getNumber("y") != null
						&& tile.getNumber("z") != null
						&& removed.contains(tileKey(tile.getInt("x", 0), tile.getInt("y", 0), tile.getInt("z", 0)))) {
					continue;
				}
				result.add(tag);
			}
		}
		for (CompoundTag tile : newTiles.values()) {
			result.add(tile);
		}
		body.put(key, result);
	}

	/** Adds the sections missing between the lowest and highest section and completes sections without blocks. */
	private static boolean fillMissingSections(CompoundTag body, ListTag sectionList, SectionRange range,
			ChunkFormat format) {
		TreeMap<Integer, CompoundTag> byY = new TreeMap<>();
		List<Tag> noY = new ArrayList<>();
		boolean changed = false;
		for (Tag tag : sectionList.elements()) {
			if (tag instanceof CompoundTag section && section.getNumber("Y") != null) {
				byY.put(section.getInt("Y", 0), section);
			} else {
				noY.add(tag);
			}
		}
		for (int y = range.from(); y <= range.to(); y++) {
			CompoundTag section = byY.get(y);
			if (section == null) {
				byY.put(y, completeSection(new CompoundTag(), y, format));
				changed = true;
			} else if (!section.containsKey("block_states")) {
				completeSection(section, y, format);
				changed = true;
			}
		}
		if (changed) {
			ListTag result = new ListTag();
			for (CompoundTag section : byY.values()) {
				result.add(section);
			}
			for (Tag tag : noY) {
				result.add(tag);
			}
			body.put(format.sectionsKey(), result);
		}
		return changed;
	}

	private static CompoundTag completeSection(CompoundTag section, int y, ChunkFormat format) {
		section.putByte("Y", (byte) y);
		if (!section.containsKey("block_states")) {
			CompoundTag blockStates = new CompoundTag();
			blockStates.put("palette", BlockState.toPalette(List.of(BlockState.plain("minecraft:air")), format));
			section.put("block_states", blockStates);
		}
		if (!section.containsKey("biomes")) {
			CompoundTag biomes = new CompoundTag();
			ListTag palette = new ListTag();
			palette.add(new StringTag("minecraft:plains"));
			biomes.put("palette", palette);
			section.put("biomes", biomes);
		}
		return section;
	}

	// ---- entities ----

	/**
	 * Deletes entities from the entities chunk and from the proto-chunk entity list of the region chunk.
	 *
	 * @param ranges only entities whose position lies in these sections; {@code null} for all entities
	 *
	 * <p>The original looks up the entity lists under a {@code Level} compound that neither the entities chunk nor the
	 * flat region chunk has, so it never deleted anything from 2681 on.
	 */
	public static void deleteEntities(ChunkParts parts, List<SectionRange> ranges) {
		CompoundTag entities = parts.entities().root();
		if (entities != null) {
			removeEntities(entities.getList("Entities"), ranges);
		}
		CompoundTag body = body(parts);
		if (body != null) {
			removeEntities(body.getList(parts.format().protoEntitiesKey()), ranges);
		}
	}

	private static void removeEntities(ListTag list, List<SectionRange> ranges) {
		if (list == null) {
			return;
		}
		if (ranges == null) {
			list.clear();
			return;
		}
		for (int i = list.size() - 1; i >= 0; i--) {
			if (list.get(i) instanceof CompoundTag entity) {
				ListTag pos = entity.getList("Pos");
				if (pos != null && pos.size() == 3 && pos.get(1) instanceof NumberTag y
						&& SectionRange.anyContains(ranges, (int) Math.floor(y.asDouble()) >> 4)) {
					list.remove(i);
				}
			}
		}
	}

	// ---- sections ----

	/**
	 * Empties the blocks of all sections in the ranges (their block palette becomes a single air entry; sky light
	 * stays, block light and biomes are handled like the original: block light is removed, biomes stay). Only chunks
	 * with the status {@code initialize_light}, {@code light}, {@code spawn}, {@code heightmaps} or {@code full} are
	 * processed; they are set back to {@code features} so that the server regenerates what follows. Other chunks are
	 * left alone.
	 *
	 * <p>Differences: statuses are compared in both spellings in every version (the original compares the bare names
	 * up to 3457, so 3207 to 3457 never matched), and {@code initialize_light} counts as well.
	 *
	 * @return true if the chunk was processed (the status matched)
	 */
	public static boolean deleteSections(ChunkParts parts, List<SectionRange> ranges) {
		CompoundTag body = body(parts);
		if (body == null) {
			return false;
		}
		ChunkFormat format = parts.format();
		String status = ChunkFormat.bareStatus(body.getString("Status"));
		if (status == null || !RELIGHT_STATUSES.contains(status)) {
			return false;
		}
		body.putString("Status", format.statusText("features"));
		for (CompoundTag section : sections(body, format)) {
			if (section.getNumber("Y") != null && SectionRange.anyContains(ranges, section.getInt("Y", 0))) {
				CompoundTag blockStates = section.getCompound("block_states");
				if (blockStates == null) {
					blockStates = new CompoundTag();
					section.put("block_states", blockStates);
				}
				blockStates.remove("data");
				blockStates.put("palette", BlockState.toPalette(List.of(BlockState.plain("minecraft:air")), format));
				section.remove("BlockLight");
			}
		}
		return true;
	}

	/** Sets the status of a chunk with sections and status {@code empty} to {@code full}. */
	public static void fixStatus(ChunkParts parts) {
		CompoundTag body = body(parts);
		if (body == null) {
			return;
		}
		ChunkFormat format = parts.format();
		if ("empty".equals(ChunkFormat.bareStatus(body.getString("Status")))) {
			ListTag sections = body.getList(format.sectionsKey());
			if (sections != null && !sections.isEmpty()) {
				body.putString("Status", format.statusText("full"));
			}
		}
	}

	/** Recomputes the four heightmaps, see {@link Heightmaps}. */
	public static void fixHeightmaps(ChunkParts parts) {
		CompoundTag root = parts.region().root();
		if (root != null) {
			Heightmaps.recompute(root, parts.format());
		}
	}

	// ---- structures, retrogen, blending, light ----

	/**
	 * Removes structure references and starts. Names are compared without {@code minecraft:} and case-insensitively,
	 * so {@code village}, {@code minecraft:village} and {@code Village} all match.
	 */
	public static void deleteStructureReferences(ChunkParts parts, Collection<String> names) {
		CompoundTag body = body(parts);
		if (body == null) {
			return;
		}
		ChunkFormat format = parts.format();
		CompoundTag structures = body.getCompound(format.structuresKey());
		if (structures == null) {
			return;
		}
		Set<String> canonical = new HashSet<>();
		for (String name : names) {
			canonical.add(canonicalStructure(name));
		}
		for (String section : new String[] {"References", format.structureStartsKey()}) {
			CompoundTag compound = structures.getCompound(section);
			if (compound != null) {
				for (String key : new ArrayList<>(compound.keySet())) {
					if (canonical.contains(canonicalStructure(key))) {
						compound.remove(key);
					}
				}
			}
		}
	}

	/** Canonical form of a structure name: without {@code minecraft:}, lower case. */
	public static String canonicalStructure(String name) {
		String bare = name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
		return bare.toLowerCase(Locale.ROOT);
	}

	/** Removes {@code below_zero_retrogen} and sets the status to {@code full}. */
	public static void preventRetrogen(ChunkParts parts) {
		CompoundTag body = body(parts);
		if (body == null) {
			return;
		}
		body.remove("below_zero_retrogen");
		body.putString("Status", parts.format().statusText("full"));
	}

	/**
	 * Makes the server blend the chunk with its neighbours. 2834 to 2843: nothing (no such mechanism). 2844 to 4316
	 * and from 4324: {@code blending_data} is added and {@code Heightmaps} and {@code isLightOn} are removed. 4317 to
	 * 4323: blending data no longer works there, so the DataVersion is set to 4189 (1.21.4) like the original does.
	 */
	public static void forceBlend(ChunkParts parts) {
		CompoundTag root = parts.region().root();
		if (root == null) {
			return;
		}
		ChunkFormat format = parts.format();
		int version = format.dataVersion();
		if (format.levelWrapped()) {
			return;
		}
		if (version >= 4317 && version < 4324) {
			root.putInt("DataVersion", 4189);
			return;
		}
		ListTag sections = root.getList(format.sectionsKey());
		if (sections == null) {
			return;
		}
		int min = 0;
		int max = 0;
		for (Tag tag : sections.elements()) {
			if (tag instanceof CompoundTag section) {
				int y = section.getInt("Y", 0);
				min = Math.min(y, min);
				max = Math.max(y, max);
			}
		}
		min = Math.min(min, -4);
		max = Math.max(max, 20);
		CompoundTag blending = new CompoundTag();
		blending.putInt("min_section", min);
		blending.putInt("max_section", max);
		root.put("blending_data", blending);
		root.remove("Heightmaps");
		root.remove("isLightOn");
	}

	/** Sets {@code isLightOn} to false and removes block and sky light from all sections. */
	public static void removeLightingInfo(ChunkParts parts) {
		CompoundTag body = body(parts);
		if (body != null) {
			clearLight(body, parts.format());
		}
	}

	/** Like {@link #removeLightingInfo(ChunkParts)} for a bare region chunk root; the server relights on load. */
	public static void removeLightingInfo(CompoundTag root, ChunkFormat format) {
		CompoundTag body = format.body(root);
		if (body != null) {
			clearLight(body, format);
		}
	}

	private static void clearLight(CompoundTag body, ChunkFormat format) {
		body.putByte("isLightOn", (byte) 0);
		for (CompoundTag section : sections(body, format)) {
			section.remove("BlockLight");
			section.remove("SkyLight");
		}
	}

	/**
	 * Resets structure references that point more than 8 chunks away from the chunk to the chunk itself. Meant for
	 * chunks that were moved without their references.
	 */
	public static void fixStructureReferences(ChunkParts parts) {
		CompoundTag body = body(parts);
		if (body == null || body.getNumber("xPos") == null || body.getNumber("zPos") == null) {
			return;
		}
		CompoundTag structures = body.getCompound(parts.format().structuresKey());
		CompoundTag references = structures == null ? null : structures.getCompound("References");
		if (references == null) {
			return;
		}
		int xPos = body.getInt("xPos", 0);
		int zPos = body.getInt("zPos", 0);
		for (Map.Entry<String, Tag> entry : references.entrySet()) {
			if (entry.getValue() instanceof LongArrayTag array) {
				long[] values = array.value();
				for (int i = 0; i < values.length; i++) {
					int x = (int) values[i];
					int z = (int) (values[i] >> 32);
					if (Math.abs((long) x - xPos) > 8 || Math.abs((long) z - zPos) > 8) {
						values[i] = (((long) zPos & 0xFFFFFFFFL) << 32) | ((long) xPos & 0xFFFFFFFFL);
					}
				}
			}
		}
	}

	// ---- helpers ----

	/** The compound with the chunk fields of the region chunk, or {@code null} if there is no region chunk. */
	private static CompoundTag body(ChunkParts parts) {
		CompoundTag root = parts.region().root();
		return root == null ? null : parts.format().body(root);
	}

	private static List<CompoundTag> sections(CompoundTag body, ChunkFormat format) {
		ListTag list = body.getList(format.sectionsKey());
		List<CompoundTag> result = new ArrayList<>();
		if (list != null && list.elementType() == TagType.COMPOUND) {
			for (Tag tag : list.elements()) {
				result.add((CompoundTag) tag);
			}
		}
		return result;
	}
}
