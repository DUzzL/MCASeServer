package de.mcaseserver.web.ops;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.mcaseserver.core.ops.RegionChanges;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.web.jobs.JobManager;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * The confirmed effect of a world-changing operation other than delete (field changes, defragment, import, swap):
 * write units, each an atomic transaction over the files of one or more region coordinates. Computed by a read job
 * without writing; {@link RegionWrite} recomputes every unit inside maintenance and only proceeds while the confirmed
 * chunk count still matches.
 *
 * @param operation   operation id, e.g. {@code change}
 * @param description short German description for kick message and logs
 * @param factory     creates a fresh operation instance per pass (instances may cache directory listings)
 */
public record WritePlan(String operation, String description, String dimension, RegionFolders folders,
		Supplier<RegionOperation> factory, List<Unit> units, JsonObject summary) {

	/**
	 * What to plan: the anchor region, all region coordinates whose files may change, and the chunks (or null).
	 *
	 * @param source        files the unit reads from elsewhere (import source), or null; part of the fingerprint
	 */
	public record UnitSpec(RegionCoord anchor, Set<RegionCoord> touched, ChunkSet chunks, Source source) {
		public UnitSpec(RegionCoord anchor, Set<RegionCoord> touched, ChunkSet chunks) {
			this(anchor, touched, chunks, null);
		}
	}

	/** Region files outside the written dimension that a unit reads (import from another dimension or upload). */
	public record Source(RegionFolders folders, Set<RegionCoord> regions) {
	}

	/**
	 * A planned unit.
	 *
	 * @param expected    chunks affected in region files (the number the operator confirmed)
	 * @param fingerprint size and modification time of all touched files at planning time
	 */
	public record Unit(RegionCoord anchor, Set<RegionCoord> touched, ChunkSet chunks, Source source, int expected,
			String fingerprint) {
	}

	private static final int MAX_LISTED = 50;

	public WritePlan {
		units = List.copyOf(units);
	}

	/** Every region coordinate the write may change. */
	public Set<RegionCoord> coords() {
		Set<RegionCoord> coords = new TreeSet<>();
		units.forEach(u -> coords.addAll(u.touched()));
		return coords;
	}

	public static WritePlan compute(String operation, String description, String dimension, RegionFolders folders,
			List<UnitSpec> specs, Supplier<RegionOperation> factory, JobManager.Progress progress,
			DoubleSupplier tickMillis, double pauseAboveMspt, WriteGate gate) throws IOException, InterruptedException {
		return compute(operation, description, dimension, null, folders, specs, factory, progress, tickMillis,
				pauseAboveMspt, gate);
	}

	/**
	 * Plans the units.
	 *
	 * @param sourceDimension a second dimension the units read from (import), or null; reads of it pause while it is
	 *                        being written
	 */
	public static WritePlan compute(String operation, String description, String dimension, String sourceDimension,
			RegionFolders folders, List<UnitSpec> specs, Supplier<RegionOperation> factory,
			JobManager.Progress progress, DoubleSupplier tickMillis, double pauseAboveMspt, WriteGate gate)
			throws IOException, InterruptedException {
		RegionOperation op = factory.get();
		List<Unit> units = new ArrayList<>();
		List<String> problems = new ArrayList<>();
		List<String> warnings = new ArrayList<>();
		int problemCount = 0;
		int warningCount = 0;
		long chunks = 0;
		int filesDeleted = 0;
		int filesRewritten = 0;
		int skipped = 0;
		int done = 0;
		for (UnitSpec spec : specs) {
			if (progress.cancelled()) {
				throw new InterruptedException("cancelled");
			}
			while (tickMillis.getAsDouble() > pauseAboveMspt && !progress.cancelled()) {
				progress.update(done, specs.size(), "paused: server under load");
				Thread.sleep(500);
			}
			progress.update(done++, specs.size(), "");
			if (!gate.enterRead(dimension, progress::cancelled)) {
				throw new InterruptedException("cancelled");
			}
			String fingerprint;
			RegionChanges changes;
			try {
				if (sourceDimension != null && !gate.enterRead(sourceDimension, progress::cancelled)) {
					throw new InterruptedException("cancelled");
				}
				try {
					fingerprint = fingerprint(folders, spec.touched(), spec.source());
					changes = op.changesFor(spec.anchor(), spec.chunks());
				} finally {
					if (sourceDimension != null) {
						gate.exitRead(sourceDimension);
					}
				}
			} finally {
				gate.exitRead(dimension);
			}
			for (String warning : changes.warnings()) {
				warningCount++;
				if (warnings.size() < MAX_LISTED) {
					warnings.add(warning);
				}
			}
			if (!changes.problems().isEmpty()) {
				skipped++;
				for (String problem : changes.problems()) {
					problemCount++;
					if (problems.size() < MAX_LISTED) {
						problems.add("r." + spec.anchor().x() + "." + spec.anchor().z() + ": " + problem);
					}
				}
				continue;
			}
			if (changes.changes().isEmpty()) {
				continue;
			}
			int expected = regionCount(folders, changes);
			for (RegionChanges.FileEffect effect : changes.effects()) {
				if (effect.deleteFile()) {
					filesDeleted++;
				} else {
					filesRewritten++;
				}
			}
			chunks += expected;
			units.add(new Unit(spec.anchor(), Set.copyOf(spec.touched()), spec.chunks() == null ? null
					: spec.chunks().immutableCopy(), spec.source(), expected, fingerprint));
		}
		progress.update(specs.size(), specs.size(), "");
		JsonObject summary = new JsonObject();
		summary.addProperty("operation", operation);
		summary.addProperty("dimension", dimension);
		summary.addProperty("units", units.size());
		summary.addProperty("chunks", chunks);
		summary.addProperty("filesDeleted", filesDeleted);
		summary.addProperty("filesRewritten", filesRewritten);
		summary.addProperty("skippedRegions", skipped);
		summary.addProperty("problemCount", problemCount);
		// Machine-readable: the chunk editor offers a reload when its chunk changed since it was loaded.
		summary.addProperty("stale", problems.stream()
				.anyMatch(p -> p.contains(de.mcaseserver.core.ops.ChunkEditOperation.STALE)));
		summary.add("problems", array(problems));
		summary.addProperty("warningCount", warningCount);
		summary.add("warnings", array(warnings));
		return new WritePlan(operation, description, dimension, folders, factory, units, summary);
	}

	private static JsonArray array(List<String> values) {
		JsonArray array = new JsonArray();
		values.forEach(array::add);
		return array;
	}

	/** Chunks affected in region-folder files (entities and POI follow their chunk and are not counted). */
	static int regionCount(RegionFolders folders, RegionChanges changes) {
		int count = 0;
		for (RegionChanges.FileEffect effect : changes.effects()) {
			if (effect.file().getParent().equals(folders.region())) {
				count += effect.chunksAffected();
			}
		}
		return count;
	}

	static String fingerprint(RegionFolders folders, Set<RegionCoord> touched, Source source) throws IOException {
		StringBuilder builder = new StringBuilder();
		for (RegionCoord region : new TreeSet<>(touched)) {
			builder.append(DeletePlan.fingerprint(folders, region)).append('|');
		}
		if (source != null) {
			builder.append("source|");
			for (RegionCoord region : new TreeSet<>(source.regions())) {
				builder.append(DeletePlan.fingerprint(source.folders(), region)).append('|');
			}
		}
		return builder.toString();
	}
}
