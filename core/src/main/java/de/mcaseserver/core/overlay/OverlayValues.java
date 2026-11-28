package de.mcaseserver.core.overlay;

import de.mcaseserver.core.chunk.ChunkAccessor;
import de.mcaseserver.core.chunk.ChunkAccessors;
import de.mcaseserver.core.chunk.ChunkData;
import de.mcaseserver.core.chunk.ChunkFormat;
import de.mcaseserver.core.chunk.ChunkUnavailableException;
import de.mcaseserver.core.chunk.Heightmaps;
import de.mcaseserver.core.chunk.PalettedContainer;
import de.mcaseserver.core.chunk.SectionRange;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionHeader;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.script.ScriptChunk;
import de.mcaseserver.core.script.ScriptEngine;
import de.mcaseserver.core.script.ScriptExecutionException;
import de.mcaseserver.core.script.ScriptSession;
import de.mcaseserver.core.script.ScriptTimeoutException;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.version.DataVersions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Computes the value of an {@link Overlay} for every chunk of a region.
 *
 * <p>Like the filter runner, it never throws for corrupt data: a chunk that cannot be read has no value and is counted
 * and reported. A chunk also has no value if the region slot is empty or the chunk cannot provide the value for its
 * DataVersion. (The original shows the value 0 for all of these.)
 *
 * <p>Values per type (the chunk is the region chunk unless noted):
 * <ul>
 *   <li>{@code InhabitedTime}, {@code LastUpdate}: the tag in ticks, 0 if missing;</li>
 *   <li>{@code Timestamp}: the timestamp of the region header (the chunk is not decoded);</li>
 *   <li>{@code #Entities}: entities in the entities chunk (from DataVersion 2681, 0 if there is none) or in the region
 *       chunk before;</li>
 *   <li>{@code #TileEntities}: block entities of the region chunk;</li>
 *   <li>{@code DataVersion}: the stored DataVersion, 0 if missing;</li>
 *   <li>{@code AverageHeight}: DataVersion 2834 and above only. Average over the 256 columns of the highest block
 *       position, taken from the {@code WORLD_SURFACE} heightmap: {@code minY + h - 1} for a column with height
 *       {@code h > 0}, 0 for a column without block, integer division by 256. {@code minY} is {@code yPos * 16} (the
 *       lowest section with content before {@code yPos} exists). Only chunks with the status {@code full} have a
 *       value, because the heightmaps of chunks that are still being generated are placeholders. The original scans the blocks and treats
 *       {@code barrier} and {@code structure_void} like air, which {@code WORLD_SURFACE} does not; chunks without a
 *       {@code WORLD_SURFACE} heightmap have no value;</li>
 *   <li>{@code #Blocks}: DataVersion 2834 and above only. Number of blocks in all sections whose id is in the data
 *       list (sections with a single palette entry are counted, the original skips them);</li>
 *   <li>{@code Path}: see {@link PathSpec}; a chunk whose part does not exist has no value, a path that does not
 *       lead anywhere gives 0;</li>
 *   <li>{@code Script}: the number {@code get(chunk)} of the script returns (any number, {@code null} is 0), see
 *       {@link ScriptChunk}; the script sees chunks with any existing part. A script that fails makes the chunk
 *       unreadable, one that runs out of time makes the region unreadable.</li>
 * </ul>
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.job.ParseDataJob and net.querz.mcaselector.overlay.overlays.*),
 * MIT License.
 */
public final class OverlayValues {
	private static final int CANCEL_CHECK_INTERVAL = 32;
	private static final int MAX_PROBLEMS = 10;
	private static final int HEIGHTMAP_MIN_DATA_VERSION = 2834;
	private static final int FLAT_LAYOUT_DATA_VERSION = 2844;

	private OverlayValues() {
	}

	/**
	 * Computes the values of one region.
	 *
	 * @param folders the region, entities and poi folders of the dimension (entities and poi are only opened if the
	 *                overlay needs them)
	 * @param limits  limits for reading chunks
	 * @throws IllegalArgumentException if the region is outside the world limits
	 */
	public static RegionValues compute(RegionFolders folders, RegionCoord region, Overlay overlay,
			RegionReadLimits limits) {
		return compute(folders, region, overlay, limits, () -> false);
	}

	/** Like {@link #compute(RegionFolders, RegionCoord, Overlay, RegionReadLimits)}, polling {@code cancelled}. */
	public static RegionValues compute(RegionFolders folders, RegionCoord region, Overlay overlay,
			RegionReadLimits limits, BooleanSupplier cancelled) {
		return compute(folders, region, overlay, limits, cancelled, null);
	}

	/**
	 * Like {@link #compute(RegionFolders, RegionCoord, Overlay, RegionReadLimits, BooleanSupplier)}, with an engine for
	 * {@code Script} overlays. Every call starts a new script session (own shared variables).
	 *
	 * @param scripts engine that runs {@code Script} overlays; may be {@code null} for other types
	 * @throws IllegalArgumentException for a {@code Script} overlay if the engine is {@code null} or not enabled
	 *                                  ("scripts disabled"), or if its script does not compile
	 */
	public static RegionValues compute(RegionFolders folders, RegionCoord region, Overlay overlay,
			RegionReadLimits limits, BooleanSupplier cancelled, ScriptEngine scripts) {
		Objects.requireNonNull(folders, "folders");
		Objects.requireNonNull(region, "region");
		Objects.requireNonNull(overlay, "overlay");
		Objects.requireNonNull(limits, "limits");
		Objects.requireNonNull(cancelled, "cancelled");
		if (!RegionFormat.isValidRegionCoord(region.x(), region.z())) {
			throw new IllegalArgumentException("region coordinates out of range: " + region);
		}
		ScriptSession session = null;
		if (overlay.type() == OverlayType.SCRIPT) {
			if (scripts == null || !scripts.enabled()) {
				throw new IllegalArgumentException(OverlayType.SCRIPTS_DISABLED);
			}
			try {
				session = Overlay.validateScript(scripts, overlay.script()).newSession();
			} catch (OverlayFormatException e) {
				throw new IllegalArgumentException(e.getMessage(), e);
			}
		}
		Path file = folders.region().resolve(RegionFormat.regionFileName(region.x(), region.z()));
		List<String> problems = new ArrayList<>();
		try {
			if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) == 0) {
				return empty(RegionValues.Status.MISSING, problems);
			}
			try (RegionFileReader reader = RegionFileReader.open(file, limits)) {
				if (reader.fileProblem() != null) {
					problems.add(reader.fileProblem().detail());
					return empty(RegionValues.Status.UNREADABLE, problems);
				}
				return scan(folders, region, overlay, limits, reader, cancelled, problems, session);
			}
		} catch (IOException | RuntimeException e) {
			// An unreadable file must not abort a job; the region is reported instead.
			problems.add(e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
			return empty(RegionValues.Status.UNREADABLE, problems);
		}
	}

	private static RegionValues empty(RegionValues.Status status, List<String> problems) {
		return new RegionValues(status, new long[ChunkSet.SIZE], ChunkSet.EMPTY, 0, 0, problems);
	}

	/** What a chunk gave: a value, nothing, or "cannot give a value for this version". */
	private record Outcome(boolean has, boolean unsupported, long value) {
		static final Outcome NONE = new Outcome(false, false, 0);
		static final Outcome UNSUPPORTED = new Outcome(false, true, 0);

		static Outcome of(long value) {
			return new Outcome(true, false, value);
		}
	}

	private static RegionValues scan(RegionFolders folders, RegionCoord region, Overlay overlay,
			RegionReadLimits limits, RegionFileReader reader, BooleanSupplier cancelled, List<String> problems,
			ScriptSession session) {
		long[] values = new long[ChunkSet.SIZE];
		ChunkSet has = new ChunkSet();
		int unreadable = 0;
		int unsupported = 0;
		int seen = 0;
		RegionValues.Status status = RegionValues.Status.OK;
		RegionHeader header = reader.header();
		Set<String> blockNames = overlay.type() == OverlayType.BLOCK_AMOUNT ? new HashSet<>(overlay.data()) : Set.of();
		try (Parts parts = new Parts(folders, region, reader, limits)) {
			for (int i = 0; i < ChunkSet.SIZE; i++) {
				if (!header.isAllocated(i)) {
					continue;
				}
				if (seen++ % CANCEL_CHECK_INTERVAL == 0 && cancelled.getAsBoolean()) {
					status = RegionValues.Status.CANCELLED;
					break;
				}
				if (!header.isUsable(i)) {
					unreadable++;
					ChunkReadResult failure = reader.readRaw(i);
					addProblem(problems, region.chunk(i), failure instanceof ChunkReadResult.Failed f
							? f.problem().kind() + ": " + f.problem().detail() : "invalid header entry");
					continue;
				}
				try {
					Outcome outcome = evaluate(overlay, blockNames, new ScanChunk(parts, i), session);
					if (outcome.has()) {
						values[i] = outcome.value();
						has.set(i);
					} else if (outcome.unsupported()) {
						unsupported++;
					}
				} catch (ChunkUnavailableException e) {
					unreadable++;
					addProblem(problems, region.chunk(i), e.getMessage());
				} catch (ScriptTimeoutException e) {
					// a script that never returns would cost the time limit for every remaining chunk
					throw e;
				} catch (RuntimeException e) {
					// A chunk whose structure violates the format (for example a bad palette) is reported, not fatal.
					unreadable++;
					addProblem(problems, region.chunk(i), e.getClass().getSimpleName() + ": " + e.getMessage());
				}
			}
		}
		return new RegionValues(status, values, has, unreadable, unsupported, problems);
	}

	private static void addProblem(List<String> problems, ChunkCoord chunk, String message) {
		if (problems.size() < MAX_PROBLEMS) {
			problems.add("chunk " + chunk.x() + "," + chunk.z() + ": " + message);
		}
	}

	private static Outcome evaluate(Overlay overlay, Set<String> blockNames, ChunkData data, ScriptSession session) {
		if (overlay.type() == OverlayType.SCRIPT) {
			return scriptValue(session, data);
		}
		if (overlay.type() == OverlayType.TIMESTAMP) {
			return Outcome.of(data.timestamp());
		}
		if (overlay.type() == OverlayType.PATH) {
			PathSpec path = overlay.path();
			CompoundTag part = switch (path.root()) {
				case "poi" -> data.poi();
				case "entities" -> data.entities();
				default -> data.region();
			};
			return part == null ? Outcome.NONE : Outcome.of(path.evaluate(part));
		}
		CompoundTag root = data.region();
		if (root == null) {
			return Outcome.NONE;
		}
		ChunkAccessor accessor = ChunkAccessors.forChunk(data);
		return switch (overlay.type()) {
			case INHABITED_TIME -> Outcome.of(accessor.inhabitedTime(data));
			case LAST_UPDATE -> Outcome.of(accessor.lastUpdate(data));
			case ENTITY_AMOUNT -> Outcome.of(accessor.entityCount(data));
			case TILE_ENTITY_AMOUNT -> Outcome.of(accessor.blockEntityCount(data));
			case DATA_VERSION -> Outcome.of(ChunkAccessors.storedDataVersion(data).orElse(0));
			case AVERAGE_HEIGHT -> averageHeight(root, accessor, data);
			case BLOCK_AMOUNT -> accessor.supportsBlockData()
					? Outcome.of(countBlocks(root, blockNames)) : Outcome.UNSUPPORTED;
			case TIMESTAMP, PATH, SCRIPT -> throw new IllegalStateException(overlay.type().name());
		};
	}

	/** The value of a script overlay: any number, null is 0. */
	private static Outcome scriptValue(ScriptSession session, ChunkData data) {
		Object result = session.call("get", ScriptChunk.of(data));
		if (result == null) {
			return Outcome.of(0);
		}
		if (result instanceof Number number) {
			double d = number.doubleValue();
			return Outcome.of(Double.isNaN(d) ? 0 : number.longValue());
		}
		throw new ScriptExecutionException("get(chunk) must return a number but returned " + result.getClass().getName());
	}

	// ---- #Blocks ----------------------------------------------------------------------------------------------------

	/** The id of a block palette entry in any layout: a string, or a compound with {@code Name}, {@code ""} or {@code id}. */
	private static String blockId(Tag entry) {
		if (entry instanceof StringTag s) {
			return s.value();
		}
		if (entry instanceof CompoundTag c) {
			String id = c.getString("Name");
			if (id == null) {
				id = c.getString("");
			}
			return id != null ? id : c.getString("id");
		}
		return null;
	}

	private static long countBlocks(CompoundTag root, Set<String> names) {
		CompoundTag body = bodyOf(root);
		ListTag sections = body == null ? null : body.getList(sectionsKey(root));
		if (sections == null || names.isEmpty()) {
			return 0;
		}
		long total = 0;
		for (Tag tag : sections.elements()) {
			if (!(tag instanceof CompoundTag section)) {
				continue;
			}
			CompoundTag states = section.getCompound("block_states");
			ListTag palette = states == null ? null : states.getList("palette");
			if (palette == null || palette.isEmpty()) {
				continue;
			}
			boolean[] wanted = new boolean[palette.size()];
			boolean any = false;
			for (int p = 0; p < wanted.length; p++) {
				String id = blockId(palette.get(p));
				wanted[p] = id != null && names.contains(id);
				any |= wanted[p];
			}
			if (!any) {
				continue;
			}
			PalettedContainer container = PalettedContainer.decode(palette, states.getLongArray("data"),
					PalettedContainer.BLOCK_ENTRIES, PalettedContainer.BLOCK_MIN_BITS);
			for (int k = 0; k < PalettedContainer.BLOCK_ENTRIES; k++) {
				if (wanted[container.index(k)]) {
					total++;
				}
			}
		}
		return total;
	}

	// ---- AverageHeight ----------------------------------------------------------------------------------------------

	private static boolean levelWrapped(CompoundTag root) {
		return DataVersions.of(root) < FLAT_LAYOUT_DATA_VERSION;
	}

	private static CompoundTag bodyOf(CompoundTag root) {
		return levelWrapped(root) ? root.getCompound("Level") : root;
	}

	private static String sectionsKey(CompoundTag root) {
		return levelWrapped(root) ? "Sections" : "sections";
	}

	private static Outcome averageHeight(CompoundTag root, ChunkAccessor accessor, ChunkData data) {
		if (DataVersions.of(root) < HEIGHTMAP_MIN_DATA_VERSION
				|| !"full".equals(ChunkFormat.bareStatus(accessor.status(data)))) {
			// the heightmaps of chunks that are still being generated are placeholders
			return Outcome.UNSUPPORTED;
		}
		CompoundTag body = bodyOf(root);
		CompoundTag heightmaps = body == null ? null : body.getCompound("Heightmaps");
		long[] surface = heightmaps == null ? null : heightmaps.getLongArray("WORLD_SURFACE");
		ListTag sections = body == null ? null : body.getList(sectionsKey(root));
		SectionRange range = sections == null ? null : Heightmaps.findSectionRange(body, sections);
		if (surface == null || range == null) {
			return Outcome.UNSUPPORTED;
		}
		int bits = heightBits(surface.length, range.count());
		if (bits < 0) {
			return Outcome.UNSUPPORTED;
		}
		OptionalInt yPos = accessor.yPos(data);
		long minY = 16L * (yPos.isPresent() ? yPos.getAsInt() : range.from());
		int perLong = 64 / bits;
		long mask = (1L << bits) - 1;
		long sum = 0;
		for (int i = 0; i < 256; i++) {
			long height = (surface[i / perLong] >>> ((i % perLong) * bits)) & mask;
			if (height > 0) {
				sum += minY + height - 1;
			}
		}
		return Outcome.of(sum / 256);
	}

	private static int longsFor(int bits) {
		int perLong = 64 / bits;
		return (256 + perLong - 1) / perLong;
	}

	/**
	 * Bits per height value: the one that follows from the number of sections if the array length fits, else the
	 * closest width with that array length (several widths share a length), or -1 if none fits. Vanilla packs
	 * {@code 64 / bits} values per long, none spanning two longs.
	 */
	static int heightBits(int arrayLength, int sectionCount) {
		int fromCount = 32 - Integer.numberOfLeadingZeros(Math.max(1, sectionCount) * 16);
		if (fromCount <= 16 && longsFor(fromCount) == arrayLength) {
			return fromCount;
		}
		int best = -1;
		for (int bits = 1; bits <= 16; bits++) {
			if (longsFor(bits) == arrayLength && (best < 0 || Math.abs(bits - fromCount) < Math.abs(best - fromCount))) {
				best = bits;
			}
		}
		return best;
	}

	// ---- reading ----------------------------------------------------------------------------------------------------

	/** The open files of one region: the region file and, on demand, its entities and poi files. */
	private static final class Parts implements AutoCloseable {
		private final RegionFolders folders;
		private final RegionCoord region;
		private final RegionFileReader regionReader;
		private final RegionReadLimits limits;
		private Opened entities;
		private Opened poi;

		Parts(RegionFolders folders, RegionCoord region, RegionFileReader regionReader, RegionReadLimits limits) {
			this.folders = folders;
			this.region = region;
			this.regionReader = regionReader;
			this.limits = limits;
		}

		/** A part file that was tried to open: the reader, or why there is none. */
		private record Opened(RegionFileReader reader, String failure) {
		}

		private Opened open(Path folder) {
			Path file = folder.resolve(RegionFormat.regionFileName(region.x(), region.z()));
			if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
				return new Opened(null, null);
			}
			try {
				RegionFileReader reader = RegionFileReader.open(file, limits);
				if (reader.fileProblem() != null) {
					String detail = reader.fileProblem().detail();
					reader.close();
					return new Opened(null, detail);
				}
				return new Opened(reader, null);
			} catch (IOException | RuntimeException e) {
				return new Opened(null, e.getClass().getSimpleName());
			}
		}

		RegionFileReader entitiesReader() {
			if (entities == null) {
				entities = open(folders.entities());
			}
			return check("entities", entities);
		}

		RegionFileReader poiReader() {
			if (poi == null) {
				poi = open(folders.poi());
			}
			return check("poi", poi);
		}

		private static RegionFileReader check(String part, Opened opened) {
			if (opened.failure() != null) {
				throw new ChunkUnavailableException(part + " file unreadable: " + opened.failure());
			}
			return opened.reader();
		}

		@Override
		public void close() {
			for (Opened opened : new Opened[] {entities, poi}) {
				if (opened != null && opened.reader() != null) {
					try {
						opened.reader().close();
					} catch (IOException e) {
						// read-only channel: nothing to recover
					}
				}
			}
		}
	}

	/** {@link ChunkData} that reads its parts on first access. */
	private static final class ScanChunk implements ChunkData {
		private final Parts parts;
		private final int index;
		private final ChunkCoord coord;
		private Part region;
		private Part entities;
		private Part poi;

		ScanChunk(Parts parts, int index) {
			this.parts = parts;
			this.index = index;
			this.coord = parts.region.chunk(index);
		}

		/** A decoded part, or the reason it is not available. */
		private record Part(CompoundTag root, String failure) {
		}

		@Override
		public ChunkCoord coord() {
			return coord;
		}

		@Override
		public int timestamp() {
			return parts.regionReader.header().timestamp(index);
		}

		@Override
		public List<StoredCompression> storedCompressions() {
			return List.of();
		}

		@Override
		public CompoundTag region() {
			if (region == null) {
				region = load(parts.regionReader);
			}
			return value("region", region);
		}

		@Override
		public CompoundTag entities() {
			if (entities == null) {
				entities = load(parts.entitiesReader());
			}
			return value("entities", entities);
		}

		@Override
		public CompoundTag poi() {
			if (poi == null) {
				poi = load(parts.poiReader());
			}
			return value("poi", poi);
		}

		private Part load(RegionFileReader reader) {
			if (reader == null) {
				return new Part(null, null);
			}
			return switch (reader.read(index)) {
				case ChunkReadResult.Absent absent -> new Part(null, null);
				case ChunkReadResult.Failed failed ->
					new Part(null, failed.problem().kind() + ": " + failed.problem().detail());
				case ChunkReadResult.Decoded decoded -> new Part(decoded.root(), null);
				case ChunkReadResult.Raw raw -> new Part(null, "unexpected raw result");
			};
		}

		private static CompoundTag value(String name, Part part) {
			if (part.failure() != null) {
				throw new ChunkUnavailableException(name + " chunk unreadable: " + part.failure());
			}
			return part.root();
		}

		/** Only the region file of this scan is known; other positions are reported as not generated. */
		@Override
		public boolean chunkGenerated(int chunkX, int chunkZ) {
			return (chunkX >> 5) == parts.region.x() && (chunkZ >> 5) == parts.region.z()
					&& parts.regionReader.header().isAllocated(RegionFormat.chunkIndex(chunkX, chunkZ));
		}
	}
}
