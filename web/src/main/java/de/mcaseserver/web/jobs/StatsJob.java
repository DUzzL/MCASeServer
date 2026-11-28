package de.mcaseserver.web.jobs;

import com.google.gson.JsonObject;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.region.ChunkProblem;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.version.DataVersions;
import de.mcaseserver.web.world.WorldPaths;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.DoubleSupplier;

/**
 * Read-only statistics of a dimension: region and chunk counts, problems by kind and, in deep mode, DataVersion and
 * compression distribution (decodes every chunk). Pauses while the server is under load.
 */
public final class StatsJob implements JobManager.Work {
	private final WorldPaths paths;
	private final String dimension;
	private final boolean deep;
	private final RegionReadLimits limits;
	private final DoubleSupplier tickMillis;
	private final double pauseAboveMspt;
	private final de.mcaseserver.web.ops.WriteGate gate;

	public StatsJob(WorldPaths paths, String dimension, boolean deep, int maxChunkBytes, DoubleSupplier tickMillis,
			double pauseAboveMspt) {
		this(paths, dimension, deep, maxChunkBytes, tickMillis, pauseAboveMspt, new de.mcaseserver.web.ops.WriteGate());
	}

	public StatsJob(WorldPaths paths, String dimension, boolean deep, int maxChunkBytes, DoubleSupplier tickMillis,
			double pauseAboveMspt, de.mcaseserver.web.ops.WriteGate gate) {
		this.gate = gate;
		this.paths = paths;
		this.dimension = dimension;
		this.deep = deep;
		this.limits = new RegionReadLimits(64L << 20, maxChunkBytes, NbtLimits.DEFAULT);
		this.tickMillis = tickMillis;
		this.pauseAboveMspt = pauseAboveMspt;
	}

	@Override
	public JsonObject run(JobManager.Progress progress) throws IOException, InterruptedException {
		List<WorldPaths.RegionEntry> regions = paths.listRegions(dimension, WorldPaths.Kind.REGION);
		long chunks = 0;
		long bytes = 0;
		long failed = 0;
		Map<String, Long> problems = new TreeMap<>();
		Map<Integer, Long> versions = new TreeMap<>();
		Map<String, Long> compression = new TreeMap<>();
		int done = 0;
		for (WorldPaths.RegionEntry entry : regions) {
			if (progress.cancelled()) {
				break;
			}
			while (tickMillis.getAsDouble() > pauseAboveMspt && !progress.cancelled()) {
				progress.update(done, regions.size(), "paused: server under load");
				Thread.sleep(500);
			}
			Path file = paths.regionFile(dimension, WorldPaths.Kind.REGION, entry.x(), entry.z());
			if (file == null) {
				continue;
			}
			bytes += entry.size();
			if (!gate.enterRead(dimension, progress::cancelled)) {
				break;
			}
			try (RegionFileReader reader = RegionFileReader.open(file, limits)) {
				chunks += reader.header().allocatedCount();
				if (reader.fileProblem() != null) {
					problems.merge(reader.fileProblem().kind().name(), 1L, Long::sum);
				}
				for (ChunkProblem problem : reader.headerProblems()) {
					problems.merge(problem.kind().name(), 1L, Long::sum);
					failed++;
				}
				if (deep) {
					for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
						if (!reader.header().isUsable(i)) {
							continue;
						}
						ChunkReadResult result = reader.read(i);
						if (result instanceof ChunkReadResult.Decoded decoded) {
							versions.merge(DataVersions.of(decoded.root()), 1L, Long::sum);
							compression.merge(decoded.compression().name() + (decoded.external() ? "+external" : ""),
									1L, Long::sum);
						} else if (result instanceof ChunkReadResult.Failed f) {
							problems.merge(f.problem().kind().name(), 1L, Long::sum);
							failed++;
						}
					}
				}
			} catch (NoSuchFileException e) {
				// Removed by the server meanwhile.
			} finally {
				gate.exitRead(dimension);
			}
			done++;
			progress.update(done, regions.size(), "");
		}
		JsonObject result = new JsonObject();
		result.addProperty("dimension", dimension);
		result.addProperty("deep", deep);
		result.addProperty("regions", done);
		result.addProperty("chunks", chunks);
		result.addProperty("bytes", bytes);
		result.addProperty("problemChunks", failed);
		result.add("problems", toJson(problems));
		if (deep) {
			JsonObject v = new JsonObject();
			versions.forEach((k, n) -> v.addProperty(Integer.toString(k), n));
			result.add("dataVersions", v);
			result.add("compression", toJson(compression));
		}
		return result;
	}

	private static JsonObject toJson(Map<String, Long> map) {
		JsonObject json = new JsonObject();
		map.forEach(json::addProperty);
		return json;
	}
}
