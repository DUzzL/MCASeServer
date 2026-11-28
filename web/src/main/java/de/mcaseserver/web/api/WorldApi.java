package de.mcaseserver.web.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.mcaseserver.core.McaseCore;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.render.RenderSettings;
import de.mcaseserver.web.ServerBridge;
import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.http.BadRequestException;
import de.mcaseserver.web.http.Request;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.http.Router.Access;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.jobs.StatsJob;
import de.mcaseserver.web.tiles.TileService;
import de.mcaseserver.web.world.WorldPaths;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** Read-only world endpoints: dimensions, region lists, map tiles and read jobs. */
public final class WorldApi {
	private static final int MAX_GROUP_COORD = RegionFormat.MAX_REGION_COORD / 8 + 1;

	private final ServerBridge bridge;
	private final WorldPaths paths;
	private final TileService tiles;
	private final JobManager jobs;
	private final int maxChunkBytes;
	private final double pauseAboveMspt;
	private final de.mcaseserver.web.ops.WriteGate gate;

	public WorldApi(ServerBridge bridge, WorldPaths paths, TileService tiles, JobManager jobs, int maxChunkBytes,
			double pauseAboveMspt) {
		this(bridge, paths, tiles, jobs, maxChunkBytes, pauseAboveMspt, new de.mcaseserver.web.ops.WriteGate());
	}

	public WorldApi(ServerBridge bridge, WorldPaths paths, TileService tiles, JobManager jobs, int maxChunkBytes,
			double pauseAboveMspt, de.mcaseserver.web.ops.WriteGate gate) {
		this.gate = gate;
		this.bridge = bridge;
		this.paths = paths;
		this.tiles = tiles;
		this.jobs = jobs;
		this.maxChunkBytes = maxChunkBytes;
		this.pauseAboveMspt = pauseAboveMspt;
	}

	public void register(Router router) {
		router.get("/api/world", Access.SESSION, this::world);
		router.get("/api/regions", Access.SESSION, this::regions);
		router.get("/api/tile", Access.SESSION, r -> badTileOn(r, this::tile));
		router.get("/api/overview", Access.SESSION, r -> badTileOn(r, this::overview));
		router.post("/api/jobs", Access.SESSION, this::submitJob);
		router.getPassive("/api/jobs", Access.SESSION, this::listJobs);
		router.post("/api/jobs/cancel", Access.SESSION, this::cancelJob);
	}

	/** Tile endpoints answer every malformed parameter with the same specific error code. */
	private static Response badTileOn(Request request, Router.Handler handler) throws Exception {
		try {
			return handler.handle(request);
		} catch (BadRequestException e) {
			return Response.error(400, "bad_tile_request");
		}
	}

	private Response world(Request request) {
		JsonObject json = new JsonObject();
		JsonArray dims = new JsonArray();
		for (String id : paths.dimensionIds()) {
			dims.add(id);
		}
		json.add("dimensions", dims);
		json.addProperty("maxDataVersion", McaseCore.MAX_TESTED_DATA_VERSION);
		json.addProperty("minRenderHeight", RenderSettings.MIN_RENDER_HEIGHT);
		json.addProperty("maxRenderHeight", RenderSettings.MAX_RENDER_HEIGHT);
		return Response.json(200, json);
	}

	private Response regions(Request request) throws Exception {
		String dim;
		try {
			dim = request.query("dim");
		} catch (BadRequestException e) {
			dim = null;
		}
		if (!paths.hasDimension(dim)) {
			return Response.error(400, "unknown_dimension");
		}
		List<WorldPaths.RegionEntry> entries = paths.listRegions(dim, WorldPaths.Kind.REGION);
		JsonArray list = new JsonArray();
		for (WorldPaths.RegionEntry entry : entries) {
			JsonArray row = new JsonArray();
			row.add(entry.x());
			row.add(entry.z());
			row.add(entry.size());
			row.add(entry.lastModifiedMillis());
			list.add(row);
		}
		JsonObject json = new JsonObject();
		json.addProperty("dimension", dim);
		json.add("regions", list);
		return Response.json(200, json);
	}

	private Response tile(Request request) throws BadRequestException {
		String dim = request.query("dim");
		Integer x = request.queryInt("x", -RegionFormat.MAX_REGION_COORD, RegionFormat.MAX_REGION_COORD);
		Integer z = request.queryInt("z", -RegionFormat.MAX_REGION_COORD, RegionFormat.MAX_REGION_COORD);
		Integer scale = request.queryInt("scale", 1, 16);
		RenderSettings settings = settings(request);
		if (!paths.hasDimension(dim) || x == null || z == null || scale == null || Integer.bitCount(scale) != 1
				|| settings == null) {
			return Response.error(400, "bad_tile_request");
		}
		return tileResponse(request, tiles.region(dim, x, z, scale, settings));
	}

	private Response overview(Request request) throws BadRequestException {
		String dim = request.query("dim");
		Integer gx = request.queryInt("gx", -MAX_GROUP_COORD, MAX_GROUP_COORD);
		Integer gz = request.queryInt("gz", -MAX_GROUP_COORD, MAX_GROUP_COORD);
		if (!paths.hasDimension(dim) || gx == null || gz == null) {
			return Response.error(400, "bad_tile_request");
		}
		return tileResponse(request, tiles.overview(dim, gx, gz));
	}

	private static Response tileResponse(Request request, TileService.Tile tile) {
		return switch (tile) {
			case TileService.Tile.Absent absent -> new Response(204, null, new byte[0]);
			case TileService.Tile.Busy busy -> Response.error(503, "busy").header("Retry-After", "2");
			case TileService.Tile.Failed failed -> Response.error(500, "render_failed");
			case TileService.Tile.Png png -> png.etag().equals(request.header("if-none-match"))
					? new Response(304, null, new byte[0]).header("ETag", png.etag()).header("Cache-Control",
							"private, no-cache")
					: new Response(200, "image/png", png.bytes()).header("ETag", png.etag()).header("Cache-Control",
							"private, no-cache");
		};
	}

	/** Render settings from query parameters (defaults like MCA Selector); null if any value is invalid. */
	private static RenderSettings settings(Request request) throws BadRequestException {
		Integer height = request.query("height") == null ? Integer.valueOf(RenderSettings.DEFAULT_RENDER_HEIGHT)
				: request.queryInt("height", RenderSettings.MIN_RENDER_HEIGHT, RenderSettings.MAX_RENDER_HEIGHT);
		String mode = request.query("mode");
		if (height == null || (mode != null && !mode.equals("default") && !mode.equals("caves") && !mode.equals("layer"))) {
			return null;
		}
		Boolean shade = flag(request, "shade");
		Boolean water = flag(request, "water");
		Boolean altitude = flag(request, "altitude");
		if (shade == null || water == null || altitude == null) {
			return null;
		}
		return new RenderSettings(height, shade, water, altitude, "caves".equals(mode), "layer".equals(mode));
	}

	private static Boolean flag(Request request, String name) throws BadRequestException {
		String value = request.query(name);
		if (value == null || value.equals("1")) {
			return Boolean.TRUE;
		}
		return value.equals("0") ? Boolean.FALSE : null;
	}

	private Response submitJob(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String type = body.string("type", 32);
		String dim = body.string("dimension", 128);
		if (!"stats".equals(type) || !paths.hasDimension(dim)) {
			return Response.error(400, "bad_job_request");
		}
		boolean deep = body.bool("deep");
		OpSnapshot.Op op = bridge.ops().get(request.session().account());
		JobManager.Snapshot job = jobs.submit(deep ? "stats-deep" : "stats", request.session().account(),
				op == null ? "" : op.name(),
				new StatsJob(paths, dim, deep, maxChunkBytes, bridge::averageTickMillis, pauseAboveMspt, gate));
		if (job == null) {
			return Response.error(429, "too_many_jobs");
		}
		return Response.json(202, toJson(job));
	}

	private Response listJobs(Request request) {
		JsonArray list = new JsonArray();
		for (JobManager.Snapshot job : jobs.list()) {
			list.add(toJson(job));
		}
		JsonObject json = new JsonObject();
		json.add("jobs", list);
		return Response.json(200, json);
	}

	private Response cancelJob(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String id = body.string("id", 64);
		if (id == null || !jobs.cancel(id, request.session().account())) {
			return Response.error(404, "job_not_found");
		}
		return Response.noContent();
	}

	private static JsonObject toJson(JobManager.Snapshot job) {
		return JobManager.toJson(job);
	}
}
