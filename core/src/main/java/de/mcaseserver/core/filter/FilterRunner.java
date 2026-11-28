package de.mcaseserver.core.filter;

import de.mcaseserver.core.chunk.ChunkData;
import de.mcaseserver.core.chunk.ChunkUnavailableException;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionHeader;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Scans the regions of one dimension with a filter and collects the matching chunks.
 *
 * <p>Regions that the filter excludes by {@link Filter#matchRegion region prefilter} are not opened. Chunks are taken
 * from the region folder (a chunk that exists only in the entities or poi file is not scanned); the entities and poi
 * chunks of the same position are read lazily, only if the filter needs them. A chunk or region that cannot be read
 * is counted and reported, never matched; the runner does not throw for corrupt files. A chunk for which the filter
 * is not supported because of its DataVersion is counted as unsupported and never matched.
 *
 * <p>The {@code Border} filter looks at which neighbours exist in the region files. Its result changes when chunks are
 * deleted or exported while the world is processed, so a filter that uses it is only accepted for
 * {@link Action#SELECT}: first select with the filter, then act on the finished selection.
 *
 * <p>An instance may be shared between threads: {@link #scanRegion} keeps no per-scan state except a small cache of
 * region headers for the border filter.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.job.SelectFilterJob and related), MIT License.
 */
public final class FilterRunner {
	/** What the result of the scan is used for. */
	public enum Action {
		SELECT,
		EXPORT,
		DELETE
	}

	/** How a region ended up. */
	public enum RegionStatus {
		/** The region was scanned. */
		SCANNED,
		/** The region prefilter excluded the region (or the scope has no chunk in it); the file was not opened. */
		SKIPPED,
		/** There is no (non-empty) region file for the coordinate. */
		MISSING,
		/** The file could not be opened or has a truncated header. */
		UNREADABLE,
		/** The scan was cancelled; the result holds the chunks found so far. */
		CANCELLED
	}

	/**
	 * Result for one region.
	 *
	 * @param region      the region
	 * @param status      how the region ended up
	 * @param matched     the matching chunks (by chunk index within the region, see {@link ChunkCoord#index()})
	 * @param scanned     chunks that were evaluated
	 * @param unreadable  chunks that could not be read
	 * @param unreadableChunks the chunks counted in {@code unreadable} (for "select corrupt chunks")
	 * @param unsupported chunks the filter does not support for their DataVersion
	 * @param problems    the first few problems as text
	 */
	public record RegionResult(RegionCoord region, RegionStatus status, ChunkSet matched, int scanned, int unreadable,
			int unsupported, List<String> problems, ChunkSet unreadableChunks) {
		public RegionResult {
			matched = matched.immutableCopy();
			problems = List.copyOf(problems);
			unreadableChunks = unreadableChunks.immutableCopy();
		}

		public RegionResult(RegionCoord region, RegionStatus status, ChunkSet matched, int scanned, int unreadable,
				int unsupported, List<String> problems) {
			this(region, status, matched, scanned, unreadable, unsupported, problems, ChunkSet.EMPTY);
		}

		public int matchedCount() {
			return matched.size();
		}
	}

	/** Sums over all regions of a run. */
	public record Totals(int regionsScanned, int regionsSkipped, int regionsMissing, int regionsUnreadable,
			long chunksScanned, long chunksMatched, long chunksUnreadable, long chunksUnsupported) {
	}

	/**
	 * Result of a run.
	 *
	 * @param regions   one entry per region that was handled, in order
	 * @param totals    sums
	 * @param cancelled the run was cancelled before all regions were handled
	 */
	public record Result(List<RegionResult> regions, Totals totals, boolean cancelled) {
		public Result {
			regions = List.copyOf(regions);
		}
	}

	/** Receives progress and can cancel a run. */
	public interface Listener {
		Listener NONE = new Listener() {
		};

		/** Called after each region. */
		default void regionDone(RegionResult result, int regionsDone, int regionsTotal) {
		}

		/** Polled between regions and while scanning a region; return true to stop. */
		default boolean isCancelled() {
			return false;
		}
	}

	private static final int MAX_PROBLEMS = 10;
	private static final int HEADER_CACHE_SIZE = 64;
	private static final int CANCEL_CHECK_INTERVAL = 32;

	private final RegionFolders folders;
	private final GroupFilter filter;
	private final FilterContext context;
	private final RegionReadLimits limits;
	private final Map<Long, Optional<RegionHeader>> headerCache = new LinkedHashMap<>(16, 0.75f, true) {
		private static final long serialVersionUID = 1L;

		@Override
		protected boolean removeEldestEntry(Map.Entry<Long, Optional<RegionHeader>> eldest) {
			return size() > HEADER_CACHE_SIZE;
		}
	};

	/**
	 * @param folders the region, entities and poi folders of the dimension
	 * @param filter  the filter
	 * @param context external data of the filter
	 * @param limits  limits for reading chunks
	 * @param action  what the result is used for
	 * @throws IllegalArgumentException if the filter is selection-only and the action is not {@link Action#SELECT}, or
	 *                                  if the filter refers to a selection that the context does not hold
	 */
	public FilterRunner(RegionFolders folders, GroupFilter filter, FilterContext context, RegionReadLimits limits,
			Action action) {
		this.folders = Objects.requireNonNull(folders, "folders");
		this.filter = Objects.requireNonNull(filter, "filter");
		this.context = Objects.requireNonNull(context, "context");
		this.limits = Objects.requireNonNull(limits, "limits");
		Objects.requireNonNull(action, "action");
		if (filter.selectionOnly() && action != Action.SELECT) {
			throw new IllegalArgumentException(
					"the Border filter can only be used to select chunks, not for " + action);
		}
		for (String name : filter.referencedSelections()) {
			if (!context.hasSelection(name)) {
				throw new IllegalArgumentException("selection \"" + name + "\" is not available");
			}
		}
	}

	/** The coordinates of all non-empty region files in the region folder, sorted. */
	public List<RegionCoord> listRegions() throws IOException {
		List<RegionCoord> result = new ArrayList<>();
		if (!Files.isDirectory(folders.region(), LinkOption.NOFOLLOW_LINKS)) {
			return result;
		}
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(folders.region())) {
			for (Path path : stream) {
				int[] coords = RegionFormat.parseRegionFileName(path.getFileName().toString());
				if (coords != null && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
						&& Files.size(path) > RegionFormat.HEADER_BYTES) {
					result.add(new RegionCoord(coords[0], coords[1]));
				}
			}
		}
		result.sort(null);
		return result;
	}

	/**
	 * Scans regions.
	 *
	 * @param regions the regions to scan, or {@code null} for every non-empty region file
	 * @param scope   only chunks in this selection are scanned, or {@code null} for all
	 * @param listener progress and cancellation
	 * @throws de.mcaseserver.core.script.ScriptExecutionException if a script hook ({@code before()}, {@code after()}) fails
	 * @throws IOException if the region folder cannot be listed (only when {@code regions} is {@code null})
	 */
	public Result run(Collection<RegionCoord> regions, Selection scope, Listener listener) throws IOException {
		Objects.requireNonNull(listener, "listener");
		filter.before();
		try {
			return runRegions(regions, scope, listener);
		} finally {
			filter.after();
		}
	}

	private Result runRegions(Collection<RegionCoord> regions, Selection scope, Listener listener)
			throws IOException {
		Collection<RegionCoord> list = regions == null ? listRegions() : new LinkedHashSet<>(regions);
		List<RegionResult> results = new ArrayList<>(list.size());
		int scanned = 0;
		int skipped = 0;
		int missing = 0;
		int unreadableRegions = 0;
		long chunksScanned = 0;
		long chunksMatched = 0;
		long chunksUnreadable = 0;
		long chunksUnsupported = 0;
		boolean cancelled = false;
		int done = 0;
		for (RegionCoord region : list) {
			if (listener.isCancelled()) {
				cancelled = true;
				break;
			}
			ChunkSet regionScope = scope == null ? null : scope.selectedChunks(region);
			RegionResult result = regionScope != null && regionScope.isEmpty()
					? new RegionResult(region, RegionStatus.SKIPPED, ChunkSet.EMPTY, 0, 0, 0, List.of())
					: scanRegion(region, regionScope, listener::isCancelled);
			results.add(result);
			done++;
			switch (result.status()) {
				case SCANNED -> scanned++;
				case SKIPPED -> skipped++;
				case MISSING -> missing++;
				case UNREADABLE -> unreadableRegions++;
				case CANCELLED -> {
					cancelled = true;
				}
			}
			chunksScanned += result.scanned();
			chunksMatched += result.matchedCount();
			chunksUnreadable += result.unreadable();
			chunksUnsupported += result.unsupported();
			listener.regionDone(result, done, list.size());
			if (cancelled) {
				break;
			}
		}
		return new Result(results, new Totals(scanned, skipped, missing, unreadableRegions, chunksScanned,
				chunksMatched, chunksUnreadable, chunksUnsupported), cancelled);
	}

	/**
	 * Scans one region.
	 *
	 * @param scope     chunks to scan, or {@code null} for all that exist
	 * @param cancelled polled while scanning; when it returns true the scan stops with
	 *                  {@link RegionStatus#CANCELLED}
	 */
	public RegionResult scanRegion(RegionCoord region, ChunkSet scope, BooleanSupplier cancelled) {
		Objects.requireNonNull(region, "region");
		if (!RegionFormat.isValidRegionCoord(region.x(), region.z())) {
			throw new IllegalArgumentException("region coordinates out of range: " + region);
		}
		if (!filter.mayMatchRegion(region, context)) {
			return new RegionResult(region, RegionStatus.SKIPPED, ChunkSet.EMPTY, 0, 0, 0, List.of());
		}
		Path file = folders.region().resolve(RegionFormat.regionFileName(region.x(), region.z()));
		List<String> problems = new ArrayList<>();
		try {
			if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
				return new RegionResult(region, RegionStatus.MISSING, ChunkSet.EMPTY, 0, 0, 0, List.of());
			}
			try (RegionFileReader reader = RegionFileReader.open(file, limits)) {
				if (reader.fileProblem() != null) {
					problems.add(reader.fileProblem().detail());
					return new RegionResult(region, RegionStatus.UNREADABLE, ChunkSet.EMPTY, 0, 0, 0, problems);
				}
				return scan(region, reader, scope, cancelled, problems);
			}
		} catch (IOException | RuntimeException e) {
			// An unreadable file must not abort a scan; the region is reported instead.
			problems.add(e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
			return new RegionResult(region, RegionStatus.UNREADABLE, ChunkSet.EMPTY, 0, 0, 0, problems);
		}
	}

	private RegionResult scan(RegionCoord region, RegionFileReader reader, ChunkSet scope, BooleanSupplier cancelled,
			List<String> problems) {
		ChunkSet matched = new ChunkSet();
		int scanned = 0;
		int unreadable = 0;
		int unsupported = 0;
		ChunkSet broken = new ChunkSet();
		RegionStatus status = RegionStatus.SCANNED;
		try (RegionScan scan = new RegionScan(region, reader)) {
			RegionHeader header = reader.header();
			for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
				if (!header.isAllocated(i) || (scope != null && !scope.get(i))) {
					continue;
				}
				if (!header.isUsable(i)) {
					// The header entry is invalid (overlap, out of bounds): filters that never read the NBT would
					// match such a slot, so it is reported and skipped before any filter sees it.
					scanned++;
					unreadable++;
					broken.set(i);
					ChunkReadResult failure = reader.readRaw(i);
					addProblem(problems, "chunk " + region.chunk(i).x() + "," + region.chunk(i).z() + ": "
							+ (failure instanceof ChunkReadResult.Failed f
									? f.problem().kind() + ": " + f.problem().detail() : "invalid header entry"));
					continue;
				}
				if (scanned % CANCEL_CHECK_INTERVAL == 0 && cancelled.getAsBoolean()) {
					status = RegionStatus.CANCELLED;
					break;
				}
				scanned++;
				try {
					Filter.Outcome outcome = filter.evaluate(scan.chunk(i), context);
					if (outcome.unsupported()) {
						unsupported++;
					} else if (outcome.matched()) {
						matched.set(i);
					}
				} catch (ChunkUnavailableException e) {
					unreadable++;
					broken.set(i);
					addProblem(problems, "chunk " + region.chunk(i).x() + "," + region.chunk(i).z() + ": "
							+ e.getMessage());
				}
			}
		}
		return new RegionResult(region, status, matched, scanned, unreadable, unsupported, problems, broken);
	}

	private static void addProblem(List<String> problems, String message) {
		if (problems.size() < MAX_PROBLEMS) {
			problems.add(message);
		}
	}

	/** Header of a region file, from the cache; empty if the file is missing or unreadable. */
	private Optional<RegionHeader> headerOf(int regionX, int regionZ) {
		if (!RegionFormat.isValidRegionCoord(regionX, regionZ)) {
			return Optional.empty();
		}
		long key = RegionCoord.pack(regionX, regionZ);
		synchronized (headerCache) {
			Optional<RegionHeader> cached = headerCache.get(key);
			if (cached != null) {
				return cached;
			}
			Optional<RegionHeader> loaded = Optional.empty();
			Path file = folders.region().resolve(RegionFormat.regionFileName(regionX, regionZ));
			if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
				try (RegionFileReader reader = RegionFileReader.open(file, limits)) {
					loaded = Optional.of(reader.header());
				} catch (IOException | RuntimeException e) {
					// treated like a missing neighbour
					loaded = Optional.empty();
				}
			}
			headerCache.put(key, loaded);
			return loaded;
		}
	}

	/** Open files of one region while it is scanned. */
	private final class RegionScan implements AutoCloseable {
		private final RegionCoord region;
		private final RegionFileReader regionReader;
		private Opened entities;
		private Opened poi;

		RegionScan(RegionCoord region, RegionFileReader regionReader) {
			this.region = region;
			this.regionReader = regionReader;
		}

		/** A part file that was tried to open: the reader, or why there is none. */
		private record Opened(RegionFileReader reader, String failure) {
		}

		ChunkData chunk(int index) {
			return new LazyChunk(this, index);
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

		/** The reader of the entities file, or {@code null} if there is none. */
		RegionFileReader entitiesReader() {
			if (entities == null) {
				entities = open(folders.entities());
			}
			return check("entities", entities);
		}

		/** The reader of the poi file, or {@code null} if there is none. */
		RegionFileReader poiReader() {
			if (poi == null) {
				poi = open(folders.poi());
			}
			return check("poi", poi);
		}

		private RegionFileReader check(String part, Opened opened) {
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
	private final class LazyChunk implements ChunkData {
		private final RegionScan scan;
		private final int index;
		private final ChunkCoord coord;
		private Part region;
		private Part entities;
		private Part poi;
		private List<StoredCompression> compressions;

		LazyChunk(RegionScan scan, int index) {
			this.scan = scan;
			this.index = index;
			this.coord = scan.region.chunk(index);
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
			return scan.regionReader.header().timestamp(index);
		}

		@Override
		public CompoundTag region() {
			if (region == null) {
				region = load(scan.regionReader);
			}
			return value("region", region);
		}

		@Override
		public CompoundTag entities() {
			if (entities == null) {
				entities = load(scan.entitiesReader());
			}
			return value("entities", entities);
		}

		@Override
		public CompoundTag poi() {
			if (poi == null) {
				poi = load(scan.poiReader());
			}
			return value("poi", poi);
		}

		private Part load(RegionFileReader reader) {
			if (reader == null) {
				return new Part(null, null);
			}
			ChunkReadResult result = reader.read(index);
			return switch (result) {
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

		@Override
		public List<StoredCompression> storedCompressions() {
			if (compressions == null) {
				List<StoredCompression> list = new ArrayList<>(3);
				addRaw(list, "region", scan.regionReader);
				addRaw(list, "entities", scan.entitiesReader());
				addRaw(list, "poi", scan.poiReader());
				compressions = List.copyOf(list);
			}
			return compressions;
		}

		private void addRaw(List<StoredCompression> list, String name, RegionFileReader reader) {
			if (reader == null) {
				return;
			}
			ChunkReadResult result = reader.readRaw(index);
			if (result instanceof ChunkReadResult.Raw raw) {
				list.add(new StoredCompression(raw.compression(), raw.external()));
			} else if (result instanceof ChunkReadResult.Failed failed) {
				throw new ChunkUnavailableException(name + " chunk unreadable: " + failed.problem().kind() + ": "
						+ failed.problem().detail());
			}
		}

		@Override
		public boolean chunkGenerated(int chunkX, int chunkZ) {
			int regionX = chunkX >> 5;
			int regionZ = chunkZ >> 5;
			int slot = RegionFormat.chunkIndex(chunkX, chunkZ);
			if (regionX == scan.region.x() && regionZ == scan.region.z()) {
				return scan.regionReader.header().isAllocated(slot);
			}
			return headerOf(regionX, regionZ).map(h -> h.isAllocated(slot)).orElse(false);
		}
	}
}
