package de.mcaseserver.web.ops;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.mcaseserver.core.ops.DeleteOperation;
import de.mcaseserver.core.ops.RegionChanges;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.jobs.JobManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.DoubleSupplier;

/**
 * The confirmed effect of deleting a selection: per region coordinate the chunks to delete and how many chunks each
 * file loses. Computed by a read job without touching the world; the write re-computes inside maintenance and only
 * proceeds if every count still matches.
 */
public record DeletePlan(String dimension, List<Region> regions, Summary summary) {

	/**
	 * Chunks deleted per file kind; {@code -1} where the file does not exist or loses nothing.
	 *
	 * @param fingerprint size and modification time of the region's files at planning time; if unchanged inside
	 *                    maintenance, the counts cannot have changed either
	 */
	public record Region(RegionCoord region, ChunkSet chunks, int regionChunks, int entityChunks, int poiChunks,
			String fingerprint) {
	}

	/** Totals shown to the operator before confirmation. */
	public record Summary(int regions, long chunks, long entityChunks, long poiChunks, int filesDeleted,
			int filesRewritten, int skippedRegions, List<String> problems) {

		public JsonObject toJson() {
			JsonObject json = new JsonObject();
			json.addProperty("regions", regions);
			json.addProperty("chunks", chunks);
			json.addProperty("entityChunks", entityChunks);
			json.addProperty("poiChunks", poiChunks);
			json.addProperty("filesDeleted", filesDeleted);
			json.addProperty("filesRewritten", filesRewritten);
			json.addProperty("skippedRegions", skippedRegions);
			JsonArray list = new JsonArray();
			problems.forEach(list::add);
			json.add("problems", list);
			return json;
		}
	}

	private static final int MAX_LISTED_PROBLEMS = 50;

	public DeletePlan {
		regions = List.copyOf(regions);
	}

	public Set<RegionCoord> coords() {
		Set<RegionCoord> coords = new TreeSet<>();
		regions.forEach(r -> coords.add(r.region()));
		return coords;
	}

	/**
	 * Plans the deletion of a selection.
	 *
	 * @param existing every region coordinate with at least one file in the dimension (needed for inverted selections)
	 */
	public static DeletePlan compute(String dimension, RegionFolders folders, Selection selection,
			Set<RegionCoord> existing, RegionReadLimits limits, JobManager.Progress progress, DoubleSupplier tickMillis,
			double pauseAboveMspt) throws IOException, InterruptedException {
		return compute(dimension, folders, selection, existing, limits, progress, tickMillis, pauseAboveMspt,
				new WriteGate());
	}

	/**
	 * Plans the deletion of a selection; reads pause while the dimension is being written.
	 *
	 * @param gate keeps planning reads away from files being written
	 */
	public static DeletePlan compute(String dimension, RegionFolders folders, Selection selection,
			Set<RegionCoord> existing, RegionReadLimits limits, JobManager.Progress progress, DoubleSupplier tickMillis,
			double pauseAboveMspt, WriteGate gate) throws IOException, InterruptedException {
		Selection concrete = selection.materialize(existing);
		List<RegionCoord> candidates = new ArrayList<>();
		for (RegionCoord region : concrete.storedRegions()) {
			if (existing.contains(region)) {
				candidates.add(region);
			}
		}
		DeleteOperation operation = new DeleteOperation(folders, limits);
		List<Region> planned = new ArrayList<>();
		List<String> problems = new ArrayList<>();
		long chunks = 0;
		long entityChunks = 0;
		long poiChunks = 0;
		int filesDeleted = 0;
		int filesRewritten = 0;
		int skipped = 0;
		int done = 0;
		for (RegionCoord region : candidates) {
			if (progress.cancelled()) {
				throw new InterruptedException("cancelled");
			}
			while (tickMillis.getAsDouble() > pauseAboveMspt && !progress.cancelled()) {
				progress.update(done, candidates.size(), "paused: server under load");
				Thread.sleep(500);
			}
			progress.update(done++, candidates.size(), "");
			ChunkSet chunkSet = concrete.storedChunks(region).immutableCopy();
			if (!gate.enterRead(dimension, progress::cancelled)) {
				throw new InterruptedException("cancelled");
			}
			String fingerprint;
			RegionChanges changes;
			try {
				fingerprint = fingerprint(folders, region);
				changes = operation.changesFor(region, chunkSet);
			} finally {
				gate.exitRead(dimension);
			}
			if (!changes.problems().isEmpty()) {
				skipped++;
				for (String problem : changes.problems()) {
					if (problems.size() < MAX_LISTED_PROBLEMS) {
						problems.add("r." + region.x() + "." + region.z() + ": " + problem);
					}
				}
				continue;
			}
			if (changes.changes().isEmpty()) {
				continue;
			}
			int[] counts = counts(folders, changes);
			for (RegionChanges.FileEffect effect : changes.effects()) {
				if (effect.deleteFile()) {
					filesDeleted++;
				} else {
					filesRewritten++;
				}
			}
			chunks += Math.max(0, counts[0]);
			entityChunks += Math.max(0, counts[1]);
			poiChunks += Math.max(0, counts[2]);
			planned.add(new Region(region, chunkSet, counts[0], counts[1], counts[2], fingerprint));
		}
		progress.update(candidates.size(), candidates.size(), "");
		return new DeletePlan(dimension, planned, new Summary(planned.size(), chunks, entityChunks, poiChunks,
				filesDeleted, filesRewritten, skipped, problems));
	}

	/** Chunks deleted per folder (region, entities, poi); -1 if that file is not affected. */
	static int[] counts(RegionFolders folders, RegionChanges changes) {
		int[] counts = {-1, -1, -1};
		for (RegionChanges.FileEffect effect : changes.effects()) {
			Path parent = effect.file().getParent();
			int index = parent.equals(folders.region()) ? 0 : parent.equals(folders.entities()) ? 1 : 2;
			counts[index] = effect.chunksAffected();
		}
		return counts;
	}

	/** Size and modification time of the three files of a region coordinate. */
	static String fingerprint(RegionFolders folders, RegionCoord region) throws IOException {
		StringBuilder builder = new StringBuilder();
		String name = de.mcaseserver.core.region.RegionFormat.regionFileName(region.x(), region.z());
		for (Path folder : folders.all()) {
			try {
				BasicFileAttributes attributes = Files.readAttributes(folder.resolve(name), BasicFileAttributes.class,
						LinkOption.NOFOLLOW_LINKS);
				builder.append(attributes.size()).append(':').append(attributes.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS));
			} catch (NoSuchFileException e) {
				builder.append('-');
			}
			builder.append(';');
		}
		return builder.toString();
	}
}
