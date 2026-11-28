package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.BOB;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.gson.JsonObject;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.api.ExportApi;
import de.mcaseserver.web.api.FilterApi;
import de.mcaseserver.web.api.OpsApi;
import de.mcaseserver.web.api.UploadApi;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.ops.PlanStore;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/**
 * The phase 6 routes (filter, ops, export, uploads) on top of {@link WorldApiHarness}. The controlled dimension is the
 * nether (empty at the start); the overworld is cleared of its real fixtures and serves as second dimension.
 */
final class ApiHarness implements AutoCloseable {
	static final String DIM = WorldApiHarness.NETHER;
	static final String OTHER = WorldApiHarness.OVERWORLD;
	static final String PLAN = "/api/ops/plan";
	static final String EXECUTE = "/api/ops/execute";
	static final String FILTER_RUN = "/api/filter/run";
	static final String FILTER_VALIDATE = "/api/filter/validate";
	static final String FILTER_RESULT = "/api/filter/result";

	final WorldApiHarness w;
	final SecurityHarness h;
	final WriteGate gate = new WriteGate();
	final PlanStore plans;
	final OpsApi ops;
	final FilterApi filter;
	final ExportApi export;
	final UploadApi uploads;
	final Path uploadDir;
	final Path exportDir;
	final Path dimDir;
	final Path otherDir;
	final RegionFolders folders;
	final Sess alice;
	final Sess bob;

	ApiHarness(Path dir, long maxUploadBytes) throws IOException {
		w = new WorldApiHarness(dir);
		h = w.h;
		dimDir = w.netherDir;
		otherDir = w.worldDir;
		// The real fixtures would show up in every scan of the overworld.
		Files.deleteIfExists(otherDir.resolve("region").resolve("r.-1.0.mca"));
		Files.deleteIfExists(otherDir.resolve("region").resolve("r.-1.-1.mca"));
		plans = new PlanStore(h.clock, Duration.ofMinutes(10));
		ops = new OpsApi(h.bridge, h.auth, w.paths, w.jobs, plans, h.events, 32 << 20, 50.0, gate);
		filter = new FilterApi(h.bridge, w.paths, w.jobs, 32 << 20, 50.0, gate, h.clock);
		exportDir = dir.resolve("exports");
		export = new ExportApi(h.bridge, w.paths, w.jobs, h.events, exportDir, Duration.ofHours(1), 1L << 30, 32 << 20,
				50.0, gate, h.clock);
		uploadDir = dir.resolve("uploads");
		uploads = new UploadApi(h.bridge, w.jobs, h.events, uploadDir, maxUploadBytes, Duration.ofHours(1), h.clock);
		ops.register(h.router);
		filter.register(h.router);
		export.register(h.router);
		uploads.register(h.router);
		ops.useFilterResults(filter);
		ops.useUploads(uploads);
		export.useFilterResults(filter);
		folders = w.paths.folders(DIM);
		alice = h.tokenSession(ALICE);
		bob = h.tokenSession(BOB);
	}

	@Override
	public void close() {
		w.close();
	}

	Path region(int rx, int rz) {
		return dimDir.resolve("region").resolve("r." + rx + "." + rz + ".mca");
	}

	Path entities(int rx, int rz) {
		return dimDir.resolve("entities").resolve("r." + rx + "." + rz + ".mca");
	}

	Path poi(int rx, int rz) {
		return dimDir.resolve("poi").resolve("r." + rx + "." + rz + ".mca");
	}

	// ------------------------------------------------------------------ requests

	static String encoded(Selection selection) {
		return Base64.getEncoder().encodeToString(SelectionCodec.encode(selection));
	}

	JsonObject awaitJob(String id) {
		return awaitJob(id, 30);
	}

	JsonObject awaitJob(String id, int seconds) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
		while (System.nanoTime() < deadline) {
			JobManager.Snapshot job = w.jobs.get(id);
			if (job != null && job.finished() != null) {
				return JobManager.toJson(job);
			}
			try {
				Thread.sleep(5);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
		}
		throw new AssertionError("job " + id + " did not finish: " + w.jobs.get(id));
	}

	/** Posts a body that must be accepted as a job and waits for the job. */
	JsonObject job(Sess session, String path, JsonObject body) {
		Result r = h.post(session, path, body.toString());
		assertEquals(202, r.status(), r.toString());
		return awaitJob(r.json().get("id").getAsString());
	}

	/** Result object of a succeeded job. */
	JsonObject jobOk(Sess session, String path, JsonObject body) {
		JsonObject job = job(session, path, body);
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		return job.getAsJsonObject("result");
	}

	static JsonObject planBody(String type, String dimension) {
		JsonObject body = new JsonObject();
		body.addProperty("type", type);
		body.addProperty("dimension", dimension);
		return body;
	}

	static JsonObject planBody(String type, String dimension, Selection selection) {
		JsonObject body = planBody(type, dimension);
		body.addProperty("selection", encoded(selection));
		return body;
	}

	/** Plans, expects a succeeded job and returns its result (with {@code planId}). */
	JsonObject plan(Sess session, JsonObject body) {
		return jobOk(session, PLAN, body);
	}

	static JsonObject executeBody(String planId, String password) {
		JsonObject body = new JsonObject();
		body.addProperty("planId", planId);
		body.addProperty("backupConfirmed", true);
		body.addProperty("password", password);
		return body;
	}

	/** Executes a plan as Alice and returns the finished job JSON (state may be failed). */
	JsonObject execute(String planId) {
		return execute(alice, planId, ALICE_PASSWORD);
	}

	JsonObject execute(Sess session, String planId, String password) {
		Result r = h.post(session, EXECUTE, executeBody(planId, password).toString());
		assertEquals(202, r.status(), r.toString());
		return awaitJob(r.json().get("id").getAsString());
	}

	/** Runs a filter job and returns its result object. */
	JsonObject runFilter(Sess session, String text) {
		return runFilter(session, text, DIM, null);
	}

	JsonObject runFilter(Sess session, String text, String dimension, Selection selection) {
		JsonObject body = new JsonObject();
		body.addProperty("dimension", dimension);
		body.addProperty("text", text);
		if (selection != null) {
			body.addProperty("selection", encoded(selection));
		}
		return jobOk(session, FILTER_RUN, body);
	}

	static Selection chunks(int z, int... xs) {
		Selection selection = new Selection();
		for (int x : xs) {
			selection.addChunk(new de.mcaseserver.core.selection.ChunkCoord(x, z));
		}
		return selection;
	}

	/** The chunk x coordinates (all with z = 0) of a selection read back from a filter result. */
	static java.util.List<Integer> xsOf(Selection selection) {
		java.util.List<Integer> xs = new java.util.ArrayList<>();
		for (de.mcaseserver.core.selection.RegionCoord region : selection.storedRegions()) {
			selection.storedChunks(region).forEachIndex(i -> xs.add(region.chunk(i).x()));
		}
		java.util.Collections.sort(xs);
		return xs;
	}

	static void deleteTree(Path root) {
		try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
			walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
				try {
					Files.deleteIfExists(p);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			});
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
