package de.mcaseserver.core.ops;

import de.mcaseserver.core.McaseCore;
import de.mcaseserver.core.chunk.ChunkEdits;
import de.mcaseserver.core.chunk.ChunkFormat;
import de.mcaseserver.core.chunk.ChunkFormatException;
import de.mcaseserver.core.chunk.ChunkMerger;
import de.mcaseserver.core.chunk.ChunkRelocator;
import de.mcaseserver.core.chunk.Heightmaps;
import de.mcaseserver.core.chunk.UnsupportedVersionException;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import de.mcaseserver.core.version.DataVersions;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.random.RandomGenerator;

/**
 * Copies chunks from a source world folder set into a target folder set, optionally moved by an offset, optionally only
 * some sections of them. Plans only; nothing is written here.
 *
 * <p>Per target region coordinate, one change set covers the chunk data, entities and poi files (a chunk position is
 * one unit across the three files) and the external {@code .mcc} files. External files of source chunks are read from
 * the <em>source</em> folders and written next to the target region file (the original reads them from the target
 * world).
 *
 * <p>Rules:
 * <ul>
 *   <li>Without offset and section ranges, chunks are copied as the raw compressed streams (version independent).</li>
 *   <li>Otherwise every part is decoded, moved by the offset ({@link ChunkRelocator}, entity UUIDs are renewed) and
 *       re-encoded with its compression and timestamp. Only DataVersions 2834 to 5023 are processed; a source chunk
 *       with another DataVersion is skipped and reported in {@link RegionChanges#warnings()}.</li>
 *   <li>With section ranges, the sections of the source chunk in the ranges are merged into the target chunk
 *       ({@link ChunkMerger}); a missing target chunk is created. Source and target chunk must have the same
 *       DataVersion, otherwise the chunk is skipped. Heightmaps of merged region chunks are recomputed.</li>
 *   <li>A target chunk that exists (any part) is kept if {@code overwrite} is false. With {@code overwrite} and
 *       without ranges the chunk is replaced as a whole: parts the source chunk does not have are removed from the
 *       target.</li>
 *   <li>A chunk that cannot be read or processed is skipped (warning), the other chunks are imported. A target slot
 *       that has to be kept but cannot be carried over makes the region a problem (nothing is applied).</li>
 * </ul>
 *
 * <p>If source and target folders are the same, compute the change sets of <em>all</em> target regions
 * ({@link #targetRegions()}) before applying any of them; every change set only depends on the files as they were when
 * it was computed. Instances are not thread safe and meant to be short-lived (they cache directory listings).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.job.ImportJob, {@code MCAFile.mergeChunksInto}), MIT License.
 * Differences: see the list above, plus: heightmaps are recomputed after a vertical offset, source selection and target
 * selection are applied per chunk, and chunk existence is judged across the three files.
 */
public final class ImportOperation {
	private static final long EMPTY_REGION_BYTES = 8192;

	private final RegionFolders source;
	private final RegionFolders target;
	private final ImportOptions options;
	private final RegionReadLimits limits;
	private final RandomGenerator uuids;
	private final ExternalFiles external = new ExternalFiles();
	private Set<RegionCoord> sourceRegions;

	public ImportOperation(RegionFolders source, RegionFolders target, ImportOptions options, RegionReadLimits limits) {
		this(source, target, options, limits, RandomGenerator.getDefault());
	}

	/** @param uuids source of the new entity UUIDs (a seeded generator makes results reproducible in tests) */
	public ImportOperation(RegionFolders source, RegionFolders target, ImportOptions options, RegionReadLimits limits,
			RandomGenerator uuids) {
		this.source = Objects.requireNonNull(source, "source");
		this.target = Objects.requireNonNull(target, "target");
		this.options = Objects.requireNonNull(options, "options");
		this.limits = Objects.requireNonNull(limits, "limits");
		this.uuids = Objects.requireNonNull(uuids, "uuids");
	}

	/** True if source and target are the same folders; see the class description. */
	public boolean sameFolders() {
		return source.region().toAbsolutePath().normalize().equals(target.region().toAbsolutePath().normalize());
	}

	// ---- which regions ----

	/**
	 * The target regions that receive chunks: those that overlap a source region (after the offset) and have a
	 * selected chunk. Sorted.
	 */
	public List<RegionCoord> targetRegions() throws IOException {
		TreeSet<RegionCoord> result = new TreeSet<>();
		int ox = options.offsetX();
		int oz = options.offsetZ();
		for (RegionCoord s : sourceRegions()) {
			if (select(options.sourceSelection(), s).isEmpty()) {
				continue;
			}
			int[] xs = {(s.x() * 32 + ox) >> 5, (s.x() * 32 + ox + 31) >> 5};
			int[] zs = {(s.z() * 32 + oz) >> 5, (s.z() * 32 + oz + 31) >> 5};
			for (int rx : xs) {
				for (int rz : zs) {
					RegionCoord candidate = new RegionCoord(rx, rz);
					if (candidate.isInWorld() && !select(options.targetSelection(), candidate).isEmpty()) {
						result.add(candidate);
					}
				}
			}
		}
		return List.copyOf(result);
	}

	private Set<RegionCoord> sourceRegions() throws IOException {
		if (sourceRegions != null) {
			return sourceRegions;
		}
		Set<RegionCoord> regions = new TreeSet<>();
		for (Path folder : source.all()) {
			if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
				continue;
			}
			try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder, "r.*.*.mca")) {
				for (Path file : stream) {
					int[] coords = RegionFormat.parseRegionFileName(file.getFileName().toString());
					if (coords != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
							&& Files.size(file) > EMPTY_REGION_BYTES) {
						regions.add(new RegionCoord(coords[0], coords[1]));
					}
				}
			}
		}
		sourceRegions = regions;
		return regions;
	}

	private static ChunkSet select(Function<RegionCoord, ChunkSet> selection, RegionCoord region) {
		if (selection == null) {
			return ChunkSet.FULL;
		}
		ChunkSet set = selection.apply(region);
		return set == null ? ChunkSet.EMPTY : set;
	}

	// ---- planning ----

	/** Plans the import into one target region. Reads files but never writes. */
	public RegionChanges changesFor(RegionCoord targetRegion) throws IOException {
		List<String> problems = new ArrayList<>();
		List<String> warnings = new ArrayList<>();
		Map<RegionCoord, RegionTriple> sources = new HashMap<>();
		try (RegionTriple targetFiles = RegionTriple.open(target, targetRegion, limits, problems)) {
			try {
				openSources(targetRegion, sources, problems);
				if (!problems.isEmpty()) {
					return failed(targetRegion, problems, warnings);
				}
				return plan(targetRegion, targetFiles, sources, problems, warnings);
			} finally {
				for (RegionTriple triple : sources.values()) {
					triple.close();
				}
			}
		}
	}

	private void openSources(RegionCoord targetRegion, Map<RegionCoord, RegionTriple> sources, List<String> problems)
			throws IOException {
		int ox = options.offsetX();
		int oz = options.offsetZ();
		int x0 = (targetRegion.x() * 32 - ox) >> 5;
		int x1 = (targetRegion.x() * 32 + 31 - ox) >> 5;
		int z0 = (targetRegion.z() * 32 - oz) >> 5;
		int z1 = (targetRegion.z() * 32 + 31 - oz) >> 5;
		for (int rx = x0; rx <= x1; rx++) {
			for (int rz = z0; rz <= z1; rz++) {
				RegionCoord coord = new RegionCoord(rx, rz);
				if (!coord.isInWorld() || select(options.sourceSelection(), coord).isEmpty()) {
					continue;
				}
				RegionTriple triple = RegionTriple.open(source, coord, limits, problems);
				sources.put(coord, triple);
			}
		}
	}

	private static RegionChanges failed(RegionCoord region, List<String> problems, List<String> warnings) {
		return new RegionChanges(region, List.of(), 0, List.of(), List.copyOf(problems), List.copyOf(warnings));
	}

	private RegionChanges plan(RegionCoord targetRegion, RegionTriple targetFiles,
			Map<RegionCoord, RegionTriple> sources, List<String> problems, List<String> warnings) throws IOException {
		FileBuilder[] builders = new FileBuilder[3];
		ChunkReadResult.Raw[][] targetRaw = new ChunkReadResult.Raw[3][RegionFormat.CHUNKS_PER_REGION];
		List<Map<Integer, String>> broken = List.of(new HashMap<>(), new HashMap<>(), new HashMap<>());
		boolean[] touched = new boolean[3];
		int[] partsImported = new int[3];
		for (int part = 0; part < 3; part++) {
			builders[part] = new FileBuilder(targetFiles.file(part), targetRegion, limits);
			if (!targetFiles.exists(part)) {
				continue;
			}
			for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
				if (!targetFiles.allocated(part, i)) {
					continue;
				}
				List<String> issue = new ArrayList<>(1);
				ChunkReadResult.Raw raw = ChunkCodec.readRaw(targetFiles.reader(part), i,
						ChangeOperation.describe(targetFiles, part, targetRegion, i), issue);
				if (raw != null) {
					targetRaw[part][i] = raw;
					builders[part].raw(i, raw);
				} else {
					broken.get(part).put(i, issue.getFirst());
				}
			}
		}

		ChunkSet selection = select(options.targetSelection(), targetRegion);
		ChunkRelocator relocator = new ChunkRelocator(uuids);
		int imported = 0;
		for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
			if (!selection.get(i)) {
				continue;
			}
			int targetX = targetRegion.x() * 32 + (i & 31);
			int targetZ = targetRegion.z() * 32 + (i >> 5);
			if (!new ChunkCoord(targetX, targetZ).isInWorld()) {
				continue;
			}
			int sourceX = targetX - options.offsetX();
			int sourceZ = targetZ - options.offsetZ();
			RegionCoord sourceRegion = new RegionCoord(sourceX >> 5, sourceZ >> 5);
			int sourceIndex = (sourceX & 31) + (sourceZ & 31) * 32;
			ChunkSet sourceSelection = select(options.sourceSelection(), sourceRegion);
			RegionTriple sourceFiles = sources.get(sourceRegion);
			if (sourceFiles == null || !sourceSelection.get(sourceIndex) || !sourceFiles.anyAllocated(sourceIndex)) {
				continue;
			}
			if (targetFiles.anyAllocated(i) && !options.overwrite()) {
				continue;
			}
			String chunkText = "chunk " + sourceX + "," + sourceZ + " -> " + targetX + "," + targetZ;
			ImportedChunk chunk = loadSource(sourceFiles, sourceRegion, sourceIndex, chunkText, warnings);
			if (chunk == null) {
				continue;
			}
			boolean done;
			if (options.isPureCopy()) {
				done = copyRaw(chunk, i, builders, broken, touched, partsImported);
			} else {
				done = moveAndPlace(chunk, relocator, targetFiles, targetRaw, i, targetX, targetZ, chunkText, builders,
						broken, touched, partsImported, warnings);
			}
			if (done) {
				imported++;
			}
		}

		if (imported == 0) {
			return new RegionChanges(targetRegion, List.of(), 0, List.of(), List.of(), List.copyOf(warnings));
		}
		List<RegionChanges.FileEffect> effects = new ArrayList<>();
		List<FileChange> fileChanges = new ArrayList<>();
		for (int part = 0; part < 3; part++) {
			if (!touched[part]) {
				continue;
			}
			problems.addAll(broken.get(part).values());
		}
		if (!problems.isEmpty()) {
			return failed(targetRegion, problems, warnings);
		}
		for (int part = 0; part < 3; part++) {
			if (!touched[part]) {
				continue;
			}
			FileBuilder builder = builders[part];
			builder.appendChanges(fileChanges, external);
			if (!targetFiles.exists(part) && builder.count() == 0) {
				continue;
			}
			int before = targetFiles.exists(part) ? targetFiles.reader(part).header().allocatedCount() : 0;
			effects.add(new RegionChanges.FileEffect(builder.file(), before, partsImported[part],
					builder.count() == 0));
		}
		if (fileChanges.isEmpty()) {
			return new RegionChanges(targetRegion, List.of(), 0, List.of(), List.of(), List.copyOf(warnings));
		}
		return new RegionChanges(targetRegion, List.copyOf(effects), imported, List.copyOf(fileChanges), List.of(),
				List.copyOf(warnings));
	}

	/** The parts of one source chunk as read. */
	@SuppressWarnings("ArrayRecordComponent")
	private record ImportedChunk(ChunkReadResult.Raw[] raws, CompoundTag[] roots) {
	}

	/** Reads (and for non-raw imports decodes) the parts of a source chunk; {@code null} after a warning. */
	private ImportedChunk loadSource(RegionTriple files, RegionCoord region, int index, String chunkText,
			List<String> warnings) {
		ChunkReadResult.Raw[] raws = new ChunkReadResult.Raw[3];
		CompoundTag[] roots = new CompoundTag[3];
		List<String> issues = new ArrayList<>();
		for (int part = 0; part < 3; part++) {
			if (!files.allocated(part, index)) {
				continue;
			}
			String what = "source " + ChangeOperation.describe(files, part, region, index);
			raws[part] = ChunkCodec.readRaw(files.reader(part), index, what, issues);
			// Raw copies are decoded too: a chunk from a newer Minecraft version must never enter the world (the server
			// could not load it and would regenerate the chunk over it).
			if (raws[part] != null) {
				roots[part] = ChunkCodec.decode(raws[part], limits, what, issues);
			}
			if (raws[part] == null || roots[part] == null) {
				warnings.add(chunkText + " skipped: " + issues.getLast());
				return null;
			}
			int version = DataVersions.of(roots[part]);
			if (version > McaseCore.MAX_TESTED_DATA_VERSION) {
				warnings.add(chunkText + " skipped: " + what + " has DataVersion " + version
						+ ", newer than this server supports (" + McaseCore.MAX_TESTED_DATA_VERSION + ")");
				return null;
			}
		}
		return new ImportedChunk(raws, roots);
	}

	/** True if the target file has a slot at the index (readable or not). */
	private static boolean targetHasPart(FileBuilder builder, Map<Integer, String> broken, int index) {
		return builder.has(index) || broken.containsKey(index);
	}

	private boolean copyRaw(ImportedChunk chunk, int index, FileBuilder[] builders, List<Map<Integer, String>> broken,
			boolean[] touched, int[] partsImported) {
		for (int part = 0; part < 3; part++) {
			if (chunk.raws()[part] != null) {
				builders[part].raw(index, chunk.raws()[part]);
				partsImported[part]++;
				touched[part] = true;
			} else if (targetHasPart(builders[part], broken.get(part), index)) {
				builders[part].remove(index);
				touched[part] = true;
			}
			broken.get(part).remove(index);
		}
		return true;
	}

	private boolean moveAndPlace(ImportedChunk chunk, ChunkRelocator relocator, RegionTriple targetFiles,
			ChunkReadResult.Raw[][] targetRaw, int index, int targetX, int targetZ, String chunkText,
			FileBuilder[] builders, List<Map<Integer, String>> broken, boolean[] touched, int[] partsImported,
			List<String> warnings) {
		int dx = options.offsetX();
		int dz = options.offsetZ();
		int dy = options.offsetY();
		CompoundTag[] roots = chunk.roots();
		try {
			for (int part = 0; part < 3; part++) {
				if (roots[part] == null) {
					continue;
				}
				ChunkFormat.of(DataVersions.of(roots[part]));
				boolean moved = switch (part) {
					case RegionTriple.REGION -> relocator.relocateRegionChunk(roots[part], dx, dz, dy);
					case RegionTriple.ENTITIES -> relocator.relocateEntitiesChunk(roots[part], dx, dz, dy);
					default -> relocator.relocatePoiChunk(roots[part], dx, dz, dy);
				};
				if (!moved) {
					warnings.add(chunkText + " skipped: " + RegionTriple.NAMES[part]
							+ " part has no position data to move");
					return false;
				}
			}
			if (dy != 0 && roots[RegionTriple.REGION] != null && options.sectionRanges() == null) {
				ChunkFormat format = ChunkFormat.of(DataVersions.of(roots[RegionTriple.REGION]));
				Heightmaps.recompute(roots[RegionTriple.REGION], format);
				// Light was computed for the old height; let the server relight the moved chunk.
				ChunkEdits.removeLightingInfo(roots[RegionTriple.REGION], format);
			}
		} catch (UnsupportedVersionException e) {
			warnings.add(chunkText + " skipped: " + e.getMessage());
			return false;
		} catch (ChunkFormatException | ArithmeticException e) {
			warnings.add(chunkText + " skipped: malformed chunk data (" + e.getMessage() + ")");
			return false;
		}

		// Results per part: the root and slot properties to write, or null to leave the target part as it is.
		CompoundTag[] results = new CompoundTag[3];
		ChunkReadResult.Raw[] properties = new ChunkReadResult.Raw[3];
		if (options.sectionRanges() == null) {
			for (int part = 0; part < 3; part++) {
				results[part] = roots[part];
				properties[part] = chunk.raws()[part];
			}
		} else if (!merge(chunk, roots, targetFiles, targetRaw, index, targetX, targetZ, chunkText, results,
				properties, warnings)) {
			return false;
		}

		for (int part = 0; part < 3; part++) {
			if (results[part] != null) {
				builders[part].encoded(index, results[part], properties[part].compression(), properties[part].timestamp());
				partsImported[part]++;
				touched[part] = true;
				broken.get(part).remove(index);
			} else if (options.sectionRanges() == null && targetHasPart(builders[part], broken.get(part), index)) {
				builders[part].remove(index);
				touched[part] = true;
				broken.get(part).remove(index);
			}
		}
		return true;
	}

	/** Merges the relocated source parts into the target parts. Returns false after a warning. */
	private boolean merge(ImportedChunk chunk, CompoundTag[] roots, RegionTriple targetFiles,
			ChunkReadResult.Raw[][] targetRaw, int index, int targetX, int targetZ, String chunkText,
			CompoundTag[] results, ChunkReadResult.Raw[] properties, List<String> warnings) {
		try {
			for (int part = 0; part < 3; part++) {
				if (roots[part] == null) {
					continue;
				}
				int version = DataVersions.of(roots[part]);
				CompoundTag destination = null;
				ChunkReadResult.Raw props = chunk.raws()[part];
				if (targetFiles.allocated(part, index)) {
					ChunkReadResult.Raw raw = targetRaw[part][index];
					List<String> issues = new ArrayList<>();
					destination = raw == null ? null : ChunkCodec.decode(raw, limits, "target " + RegionTriple.NAMES[part],
							issues);
					if (destination == null) {
						warnings.add(chunkText + " skipped: target " + RegionTriple.NAMES[part] + " part cannot be read"
								+ (issues.isEmpty() ? "" : " (" + issues.getFirst() + ")"));
						return false;
					}
					props = raw;
					if (DataVersions.of(destination) != version) {
						warnings.add(chunkText + " skipped: DataVersion differs (source " + version + ", target "
								+ DataVersions.of(destination) + ")");
						return false;
					}
				} else {
					destination = switch (part) {
						case RegionTriple.REGION -> ChunkMerger.newEmptyRegionChunk(targetX, targetZ, version,
								roots[part].getInt("yPos", -4));
						case RegionTriple.ENTITIES -> ChunkMerger.newEmptyEntitiesChunk(targetX, targetZ, version);
						default -> ChunkMerger.newEmptyPoiChunk(version);
					};
				}
				switch (part) {
					case RegionTriple.REGION -> {
						ChunkMerger.mergeRegionChunk(roots[part], destination, options.sectionRanges(),
								options.offsetY());
						// a chunk created from a few sections still gets the heightmap width of the whole dimension
						ChunkFormat format = ChunkFormat.of(version);
						Heightmaps.recompute(destination, format, Heightmaps.sectionCount(roots[part], format));
						// Merged sections carry light from another context; let the server relight the chunk.
						ChunkEdits.removeLightingInfo(destination, format);
					}
					case RegionTriple.ENTITIES -> ChunkMerger.mergeEntitiesChunk(roots[part], destination,
							options.sectionRanges(), options.offsetY());
					default -> ChunkMerger.mergePoiChunk(roots[part], destination, options.sectionRanges(),
							options.offsetY());
				}
				results[part] = destination;
				properties[part] = props;
			}
		} catch (UnsupportedVersionException e) {
			warnings.add(chunkText + " skipped: " + e.getMessage());
			return false;
		} catch (ChunkFormatException e) {
			warnings.add(chunkText + " skipped: " + e.getMessage());
			return false;
		}
		return true;
	}
}
