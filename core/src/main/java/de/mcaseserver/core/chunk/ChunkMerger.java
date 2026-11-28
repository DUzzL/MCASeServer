package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.TagType;
import de.mcaseserver.core.version.DataVersions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/**
 * Merges the sections of a source chunk that lie in given section ranges into a destination chunk.
 *
 * <p>The source chunk must already be relocated to the position of the destination (see {@link ChunkRelocator}) by
 * {@code sectionDy} sections. The ranges are given in <em>source</em> coordinates, that is, before the vertical
 * offset: a range {@code 0:3} with {@code sectionDy = 2} replaces the destination sections 2 to 5 by the source
 * sections 0 to 3. Everything in the replaced zone of the destination that the source does not provide is removed;
 * everything outside the zone stays as it is.
 *
 * <p>Merged per part:
 * <ul>
 *   <li>region chunk: {@code sections}, block entities, block and fluid ticks (by the section of their {@code y}),
 *       {@code PostProcessing} (and {@code Lights}, {@code ToBeTicked}, {@code LiquidsToBeTicked} of the
 *       {@code Level} layout) by section index, structure starts (their children by bounding box)</li>
 *   <li>entities chunk: entities by the section of their {@code Pos}</li>
 *   <li>poi chunk: the {@code Sections} entries by key</li>
 * </ul>
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.*.Merge / MergeEntities / MergePOI), MIT License.
 * Differences: both sides use the same coordinate system (the original uses {@code y + offset} for the destination
 * and {@code y - offset} for the source, adds destination elements once per non-matching range, and has operator
 * precedence errors in the structure bounding boxes); {@code PostProcessing} indices account for the lowest
 * section; the merged sections are sorted by {@code Y}; destination chunks of a different DataVersion are refused
 * instead of merged with a log message; the POI merge also removes sections in the replaced zone.
 */
public final class ChunkMerger {
	private static final Pattern SECTION_KEY = Pattern.compile("^-?\\d{1,3}$");

	private ChunkMerger() {
	}

	// ---- zone predicates ----

	private record Zone(List<SectionRange> ranges, int dy) {
		/** True if destination section {@code y} is replaced. */
		boolean replaces(int y) {
			return SectionRange.anyContains(ranges, y - dy);
		}

		/** True if the (relocated) source section {@code y} is taken over. */
		boolean takes(int y) {
			return SectionRange.anyContains(ranges, y - dy);
		}
	}

	// ---- empty chunks ----

	/**
	 * A minimal region chunk, used when the destination has none.
	 *
	 * @param minSection the lowest section index of the dimension ({@code yPos}); ignored for the {@code Level} layout
	 */
	public static CompoundTag newEmptyRegionChunk(int chunkX, int chunkZ, int dataVersion, int minSection) {
		ChunkFormat format = ChunkFormat.of(dataVersion);
		CompoundTag root = new CompoundTag();
		CompoundTag body = format.levelWrapped() ? new CompoundTag() : root;
		body.putInt("xPos", chunkX);
		if (!format.levelWrapped()) {
			body.putInt("yPos", minSection);
		}
		body.putInt("zPos", chunkZ);
		body.putString("Status", format.statusText("full"));
		if (format.levelWrapped()) {
			root.put("Level", body);
		}
		root.putInt("DataVersion", dataVersion);
		return root;
	}

	/** A minimal entities chunk, used when the destination has none. */
	public static CompoundTag newEmptyEntitiesChunk(int chunkX, int chunkZ, int dataVersion) {
		CompoundTag root = new CompoundTag();
		root.putIntArray("Position", new int[] {chunkX, chunkZ});
		root.putInt("DataVersion", dataVersion);
		root.put("Entities", new ListTag());
		return root;
	}

	/** A minimal point-of-interest chunk, used when the destination has none. */
	public static CompoundTag newEmptyPoiChunk(int dataVersion) {
		CompoundTag root = new CompoundTag();
		root.put("Sections", new CompoundTag());
		root.putInt("DataVersion", dataVersion);
		return root;
	}

	// ---- region chunk ----

	/**
	 * Merges a relocated source region chunk into the destination region chunk.
	 *
	 * @throws ChunkFormatException        if the two chunks have different DataVersions or lack their body
	 * @throws UnsupportedVersionException if the DataVersion is not writable
	 */
	public static void mergeRegionChunk(CompoundTag source, CompoundTag destination, List<SectionRange> ranges,
			int sectionDy) {
		int version = DataVersions.of(destination);
		if (DataVersions.of(source) != version) {
			throw new ChunkFormatException("DataVersion differs: source " + DataVersions.of(source) + ", destination "
					+ version);
		}
		ChunkFormat format = ChunkFormat.of(version);
		CompoundTag sourceBody = format.body(source);
		CompoundTag destBody = format.body(destination);
		if (sourceBody == null || destBody == null) {
			throw new ChunkFormatException("chunk has no Level compound");
		}
		Zone zone = new Zone(ranges, sectionDy);

		mergeList(sourceBody, destBody, format.sectionsKey(), zone, section -> ((CompoundTag) section).getInt("Y", 0),
				true);
		ToIntFunction<Tag> blockSection = tag -> ((CompoundTag) tag).getInt("y", 0) >> 4;
		mergeList(sourceBody, destBody, format.blockEntitiesKey(), zone, blockSection, false);
		mergeList(sourceBody, destBody, format.blockTicksKey(), zone, blockSection, false);
		mergeList(sourceBody, destBody, format.fluidTicksKey(), zone, blockSection, false);

		int minSection = minSection(destBody, format);
		mergeSectionIndexed(sourceBody, destBody, "PostProcessing", zone, minSection);
		if (format.levelWrapped()) {
			mergeSectionIndexed(sourceBody, destBody, "Lights", zone, minSection);
			mergeSectionIndexed(sourceBody, destBody, "LiquidsToBeTicked", zone, minSection);
			mergeSectionIndexed(sourceBody, destBody, "ToBeTicked", zone, minSection);
		}
		mergeStructures(sourceBody, destBody, format, zone);
	}

	private static int minSection(CompoundTag body, ChunkFormat format) {
		if (body.getNumber("yPos") != null) {
			return body.getInt("yPos", 0);
		}
		ListTag sections = body.getList(format.sectionsKey());
		SectionRange range = sections == null ? null : Heightmaps.findSectionRange(body, sections);
		return range == null ? 0 : range.from();
	}

	private static void mergeList(CompoundTag source, CompoundTag destination, String key, Zone zone,
			ToIntFunction<Tag> section, boolean sortBySection) {
		ListTag sourceList = source.getList(key);
		ListTag destList = destination.getList(key);
		if (sourceList == null && destList == null) {
			return;
		}
		List<Tag> kept = new ArrayList<>();
		if (destList != null) {
			for (Tag element : destList.elements()) {
				if (!(element instanceof CompoundTag) || !zone.replaces(section.applyAsInt(element))) {
					kept.add(element);
				}
			}
		}
		if (sourceList != null) {
			for (Tag element : sourceList.elements()) {
				if (element instanceof CompoundTag && zone.takes(section.applyAsInt(element))) {
					kept.add(element);
				}
			}
		}
		if (sortBySection) {
			kept.sort(Comparator.comparingInt(tag -> tag instanceof CompoundTag c ? c.getInt("Y", 0) : 0));
		}
		ListTag result = new ListTag();
		for (Tag element : kept) {
			result.add(element);
		}
		destination.put(key, result);
	}

	/** Lists with one entry per section, index 0 being the lowest section. */
	private static void mergeSectionIndexed(CompoundTag source, CompoundTag destination, String key, Zone zone,
			int minSection) {
		ListTag sourceList = source.getList(key);
		ListTag destList = destination.getList(key);
		if (sourceList == null || destList == null || sourceList.size() != destList.size()
				|| sourceList.elementType() != destList.elementType()) {
			return;
		}
		for (int i = 0; i < destList.size(); i++) {
			if (zone.replaces(minSection + i)) {
				destList.set(i, sourceList.get(i));
			}
		}
	}

	private static void mergeStructures(CompoundTag source, CompoundTag destination, ChunkFormat format, Zone zone) {
		CompoundTag sourceStructures = source.getCompound(format.structuresKey());
		CompoundTag sourceStarts = sourceStructures == null ? null
				: sourceStructures.getCompound(format.structureStartsKey());
		CompoundTag destStructures = destination.getCompound(format.structuresKey());
		CompoundTag destStarts = destStructures == null ? null : destStructures.getCompound(format.structureStartsKey());
		if (sourceStarts == null && destStarts == null) {
			return;
		}
		if (destStarts == null) {
			destStarts = new CompoundTag();
		}

		// Remove the parts of destination structures that lie completely in the replaced zone.
		for (Map.Entry<String, Tag> start : new ArrayList<>(destStarts.entrySet())) {
			if (!(start.getValue() instanceof CompoundTag startTag) || "INVALID".equals(startTag.getString("id"))) {
				continue;
			}
			ListTag children = startTag.getList("Children");
			if (children != null) {
				ListTag remaining = new ListTag();
				for (Tag child : children.elements()) {
					if (!(child instanceof CompoundTag c) || !insideReplaced(c.getIntArray("BB"), zone)) {
						remaining.add(child);
					}
				}
				startTag.put("Children", remaining);
			}
			if ((children == null || startTag.getList("Children").isEmpty()) && insideReplaced(startTag.getIntArray("BB"),
					zone)) {
				CompoundTag invalid = new CompoundTag();
				invalid.putString("id", "INVALID");
				destStarts.put(start.getKey(), invalid);
			}
		}

		// Add the children of source structures that touch the taken zone; start the structure if necessary.
		if (sourceStarts != null) {
			for (Map.Entry<String, Tag> start : sourceStarts.entrySet()) {
				if (!(start.getValue() instanceof CompoundTag startTag)) {
					continue;
				}
				ListTag children = startTag.getList("Children");
				if (children == null) {
					continue;
				}
				for (Tag childTag : children.elements()) {
					if (!(childTag instanceof CompoundTag child)) {
						continue;
					}
					int[] box = child.getIntArray("BB");
					if (box == null || box.length != 6 || !(zone.takes(box[1] >> 4) || zone.takes(box[4] >> 4))) {
						continue;
					}
					CompoundTag destStart = destStarts.getCompound(start.getKey());
					if (destStart == null || "INVALID".equals(destStart.getString("id"))) {
						destStart = startTag.copy();
						destStart.put("Children", new ListTag());
						destStarts.put(start.getKey(), destStart);
					}
					ListTag destChildren = destStart.getList("Children");
					if (destChildren == null) {
						destChildren = new ListTag();
						destStart.put("Children", destChildren);
					}
					destChildren.add(child);
				}
			}
		}

		if (destStructures == null) {
			destStructures = new CompoundTag();
			destination.put(format.structuresKey(), destStructures);
		}
		destStructures.put(format.structureStartsKey(), destStarts);
	}

	private static boolean insideReplaced(int[] box, Zone zone) {
		return box != null && box.length == 6 && zone.replaces(box[1] >> 4) && zone.replaces(box[4] >> 4);
	}

	// ---- entities chunk ----

	/** Merges a relocated source entities chunk into the destination entities chunk. */
	public static void mergeEntitiesChunk(CompoundTag source, CompoundTag destination, List<SectionRange> ranges,
			int sectionDy) {
		Zone zone = new Zone(ranges, sectionDy);
		ListTag sourceList = source.getList("Entities");
		ListTag destList = destination.getList("Entities");
		ListTag result = new ListTag();
		if (destList != null) {
			for (Tag entity : destList.elements()) {
				Integer section = entitySection(entity);
				if (section == null || !zone.replaces(section)) {
					result.add(entity);
				}
			}
		}
		if (sourceList != null) {
			for (Tag entity : sourceList.elements()) {
				Integer section = entitySection(entity);
				if (section != null && zone.takes(section)) {
					result.add(entity);
				}
			}
		}
		destination.put("Entities", result);
	}

	private static Integer entitySection(Tag entity) {
		if (!(entity instanceof CompoundTag c)) {
			return null;
		}
		ListTag pos = c.getList("Pos");
		if (pos == null || pos.size() != 3 || !(pos.get(1) instanceof Tag.NumberTag y)) {
			return null;
		}
		return (int) Math.floor(y.asDouble()) >> 4;
	}

	// ---- poi chunk ----

	/** Merges a relocated source poi chunk into the destination poi chunk. */
	public static void mergePoiChunk(CompoundTag source, CompoundTag destination, List<SectionRange> ranges,
			int sectionDy) {
		Zone zone = new Zone(ranges, sectionDy);
		CompoundTag sourceSections = source.getCompound("Sections");
		CompoundTag destSections = destination.getCompound("Sections");
		CompoundTag result = new CompoundTag();
		if (destSections != null) {
			for (Map.Entry<String, Tag> entry : destSections.entrySet()) {
				boolean numeric = SECTION_KEY.matcher(entry.getKey()).matches();
				if (!numeric || !zone.replaces(Integer.parseInt(entry.getKey()))) {
					result.put(entry.getKey(), entry.getValue());
				}
			}
		}
		if (sourceSections != null) {
			for (Map.Entry<String, Tag> entry : sourceSections.entrySet()) {
				if (SECTION_KEY.matcher(entry.getKey()).matches() && zone.takes(Integer.parseInt(entry.getKey()))
						&& entry.getValue().type() == TagType.COMPOUND) {
					result.put(entry.getKey(), entry.getValue());
				}
			}
		}
		destination.put("Sections", result);
	}
}
