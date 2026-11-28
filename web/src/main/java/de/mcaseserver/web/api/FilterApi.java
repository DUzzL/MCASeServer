package de.mcaseserver.web.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.mcaseserver.core.filter.FilterContext;
import de.mcaseserver.core.filter.FilterParseException;
import de.mcaseserver.core.filter.FilterParser;
import de.mcaseserver.core.filter.FilterRunner;
import de.mcaseserver.core.filter.FilterWarning;
import de.mcaseserver.core.filter.GroupFilter;
import de.mcaseserver.core.filter.ParseOptions;
import de.mcaseserver.core.filter.ParsedFilter;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.ServerBridge;
import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.auth.SecureTokens;
import de.mcaseserver.web.auth.Session;
import de.mcaseserver.web.http.BadRequestException;
import de.mcaseserver.web.http.Request;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.http.Router.Access;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.world.WorldPaths;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.DoubleSupplier;
import java.util.regex.Pattern;

/**
 * Chunk filters (MCA Selector's "Filter chunks"): validation of the text syntax and a read job that turns a filter
 * into a selection. Deleting or exporting by filter uses that selection with the normal delete and export flows, so
 * the operator always confirms exactly the chunks the filter found.
 */
public final class FilterApi {
	public static final String RUN_PATH = "/api/filter/run";
	/** Name under which a request's own selection can be referenced ({@code Selection = current}). */
	public static final String CURRENT_SELECTION = "current";
	private static final Pattern RESULT_ID = Pattern.compile("^[0-9a-f]{32}$");
	private static final int MAX_SELECTION_CHARS = 4 * 1024 * 1024;
	private static final int MAX_RESULTS_PER_ACCOUNT = 8;
	private static final int MAX_RESULTS = 32;
	private static final Duration RESULT_TTL = Duration.ofMinutes(30);

	private record StoredResult(UUID account, Selection selection, Instant created) {
	}

	private final ServerBridge bridge;
	private final WorldPaths paths;
	private final JobManager jobs;
	private final RegionReadLimits limits;
	private final DoubleSupplier tickMillis;
	private final double pauseAboveMspt;
	private final WriteGate gate;
	private final Clock clock;
	private final Map<String, StoredResult> results = new LinkedHashMap<>();
	private volatile ScriptAccess scripts = ScriptAccess.off();

	/** Enables Groovy filters (only with the configuration switch and a recent password confirmation). */
	public void useScripts(ScriptAccess access) {
		this.scripts = access;
	}

	public FilterApi(ServerBridge bridge, WorldPaths paths, JobManager jobs, int maxChunkBytes, double pauseAboveMspt,
			WriteGate gate, Clock clock) {
		this.bridge = bridge;
		this.paths = paths;
		this.jobs = jobs;
		this.limits = new RegionReadLimits(64L << 20, maxChunkBytes, NbtLimits.DEFAULT);
		this.tickMillis = bridge::averageTickMillis;
		this.pauseAboveMspt = pauseAboveMspt;
		this.gate = gate;
		this.clock = clock;
	}

	public void register(Router router) {
		router.post("/api/filter/validate", Access.SESSION, this::validate);
		router.post(RUN_PATH, Access.SESSION, this::run);
		router.get("/api/filter/result", Access.SESSION, this::result);
	}

	private static ParseOptions options(String zone) {
		ParseOptions options = ParseOptions.defaults().withKnownSelections(Set.of(CURRENT_SELECTION));
		if (zone != null) {
			try {
				options = options.withZone(ZoneId.of(zone));
			} catch (RuntimeException e) {
				// Unknown zone ids fall back to the default.
			}
		}
		return options;
	}

	private Response validate(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String text = body.string("text", FilterParser.MAX_LENGTH_WITH_SCRIPTS);
		JsonObject json = new JsonObject();
		if (text == null) {
			json.addProperty("ok", false);
			json.addProperty("position", 0);
			json.addProperty("message", "Filtertext fehlt oder ist zu lang");
			return Response.json(200, json);
		}
		try {
			ParsedFilter parsed = FilterParser.parseWithWarnings(text, options(body.string("zone", 64))
					.withScripts(scripts.forSession(request.session())));
			json.addProperty("ok", true);
			json.addProperty("canonical", parsed.filter().toString());
			json.addProperty("selectionOnly", parsed.filter().selectionOnly());
			json.add("warnings", warnings(parsed));
		} catch (FilterParseException e) {
			json.addProperty("ok", false);
			json.addProperty("position", e.position());
			json.addProperty("message", e.detail());
			if (ScriptAccess.isScriptRefusal(e.detail())) {
				json.addProperty("code", scripts.refusal());
			}
		}
		return Response.json(200, json);
	}

	private static JsonArray warnings(ParsedFilter parsed) {
		JsonArray list = new JsonArray();
		for (FilterWarning warning : parsed.warnings()) {
			JsonObject w = new JsonObject();
			w.addProperty("position", warning.position());
			w.addProperty("message", warning.message());
			list.add(w);
		}
		return list;
	}

	private Response run(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String dimension = body.string("dimension", 128);
		boolean corrupt = body.bool("corrupt");
		// "Select corrupt chunks": every chunk is decoded; the result are the chunks that could not be read.
		String text = corrupt ? "DataVersion >= 0" : body.string("text", FilterParser.MAX_LENGTH_WITH_SCRIPTS);
		if (!paths.hasDimension(dimension) || text == null) {
			return Response.error(400, "bad_filter_request");
		}
		GroupFilter filter;
		try {
			filter = FilterParser.parseWithWarnings(text, options(body.string("zone", 64))
					.withScripts(scripts.forSession(request.session()))).filter();
		} catch (FilterParseException e) {
			if (ScriptAccess.isScriptRefusal(e.detail())) {
				return Response.error(scripts.enabled() ? 403 : 400, scripts.refusal());
			}
			return Response.error(400, "bad_filter");
		}
		if (filter.usesScripts()) {
			OpSnapshot.Op scriptOp = bridge.ops().get(request.session().account());
			scripts.audit(request.session(), scriptOp == null ? "" : scriptOp.name(), request.client(), "filter", text);
		}
		Selection current = null;
		String encoded = body.string("selection", MAX_SELECTION_CHARS);
		String previous = body.string("filterResultId", 64);
		if (previous != null) {
			// Narrowing a previous filter result without sending it back.
			current = resultSelection(previous, request.session().account());
			if (current == null) {
				return Response.error(400, "bad_selection");
			}
		} else if (encoded != null) {
			try {
				current = SelectionCodec.decode(encoded);
			} catch (SelectionCodec.InvalidSelection e) {
				return Response.error(400, "bad_selection");
			}
		}
		Selection scope = body.bool("onlySelected") ? current : null;
		if (body.bool("onlySelected") && (current == null || current.isEmpty())) {
			return Response.error(400, "empty_selection");
		}
		Map<String, Selection> selections = current == null ? Map.of() : Map.of(CURRENT_SELECTION, current);
		if (!selections.keySet().containsAll(filter.referencedSelections())) {
			return Response.error(400, "selection_required");
		}
		Session session = request.session();
		OpSnapshot.Op op = bridge.ops().get(session.account());
		JobManager.Snapshot job = jobs.submit("filter", session.account(), op == null ? "" : op.name(), progress -> {
			progress.update(0, 0, "Speichere Welt");
			bridge.flushForRead(dimension);
			// Player files are read in the job, never on the request thread.
			FilterContext context = new FilterContext(dimension, bridge.playerLocations(), bridge.playerSpawns(),
					selections);
			FilterRunner runner = new FilterRunner(paths.folders(dimension), filter, context, limits,
					FilterRunner.Action.SELECT);
			filter.before();
			try {
				return scan(runner, dimension, scope, session.account(), filter, progress, corrupt);
			} finally {
				filter.after();
			}
		});
		if (job == null) {
			return Response.error(429, "too_many_jobs");
		}
		return Response.json(202, JobManager.toJson(job));
	}

	private JsonObject scan(FilterRunner runner, String dimension, Selection scope, UUID account, GroupFilter filter,
			JobManager.Progress progress, boolean corrupt) throws Exception {
		Selection matched = new Selection();
		var regions = runner.listRegions();
		long chunksMatched = 0;
		long chunksScanned = 0;
		long chunksUnreadable = 0;
		long chunksUnsupported = 0;
		int regionsScanned = 0;
		int regionsUnreadable = 0;
		JsonArray problems = new JsonArray();
		int done = 0;
		for (de.mcaseserver.core.selection.RegionCoord region : regions) {
			while (!progress.cancelled() && tickMillis.getAsDouble() > pauseAboveMspt) {
				progress.update(done, regions.size(), "paused: server under load");
				Thread.sleep(500);
			}
			progress.update(done++, regions.size(), "");
			de.mcaseserver.core.selection.ChunkSet regionScope = scope == null ? null : scope.selectedChunks(region);
			if (regionScope != null && regionScope.isEmpty()) {
				continue;
			}
			// The panel never reads a dimension while a write changes its files.
			if (!gate.enterRead(dimension, progress::cancelled)) {
				throw new InterruptedException("cancelled");
			}
			FilterRunner.RegionResult result;
			try {
				result = runner.scanRegion(region, regionScope, progress::cancelled);
			} finally {
				gate.exitRead(dimension);
			}
			switch (result.status()) {
				case CANCELLED -> throw new InterruptedException("cancelled");
				case SCANNED -> regionsScanned++;
				case UNREADABLE -> regionsUnreadable++;
				case SKIPPED, MISSING -> {
				}
			}
			ChunkSet hits = corrupt ? result.unreadableChunks() : result.matched();
			hits.forEachIndex(index -> matched.addChunk(region.chunk(index)));
			chunksMatched += hits.size();
			chunksScanned += result.scanned();
			chunksUnreadable += result.unreadable();
			chunksUnsupported += result.unsupported();
			for (String problem : result.problems()) {
				if (problems.size() < 50) {
					problems.add("r." + region.x() + "." + region.z() + ": " + problem);
				}
			}
		}
		if (progress.cancelled()) {
			throw new InterruptedException("cancelled");
		}
		progress.update(regions.size(), regions.size(), "");
		String id = HexFormat.of().formatHex(SecureTokens.randomBytes(16));
		store(id, new StoredResult(account, matched, clock.instant()));
		JsonObject json = new JsonObject();
		json.addProperty("operation", "filter");
		json.addProperty("dimension", dimension);
		json.addProperty("filter", corrupt ? "(beschädigte Chunks)" : filter.toString());
		json.addProperty("corrupt", corrupt);
		json.addProperty("resultId", id);
		json.addProperty("chunksMatched", chunksMatched);
		json.addProperty("chunksScanned", chunksScanned);
		json.addProperty("chunksUnreadable", chunksUnreadable);
		json.addProperty("chunksUnsupported", chunksUnsupported);
		json.addProperty("regionsScanned", regionsScanned);
		json.addProperty("regionsUnreadable", regionsUnreadable);
		json.add("problems", problems);
		return json;
	}

	private synchronized void store(String id, StoredResult result) {
		purge();
		long own = results.values().stream().filter(r -> r.account().equals(result.account())).count();
		for (Iterator<StoredResult> it = results.values().iterator(); it.hasNext() && own >= MAX_RESULTS_PER_ACCOUNT;) {
			if (it.next().account().equals(result.account())) {
				it.remove();
				own--;
			}
		}
		for (Iterator<String> it = results.keySet().iterator(); it.hasNext() && results.size() >= MAX_RESULTS;) {
			it.next();
			it.remove();
		}
		results.put(id, result);
	}

	/** The matched selection of a filter run of this account (a copy), or null if unknown or expired. */
	public synchronized Selection resultSelection(String id, UUID account) {
		StoredResult stored = id == null || !RESULT_ID.matcher(id).matches() ? null : lookup(id, account);
		return stored == null ? null : stored.selection().copy();
	}

	private synchronized StoredResult lookup(String id, UUID account) {
		purge();
		StoredResult stored = results.get(id);
		return stored != null && stored.account().equals(account) ? stored : null;
	}

	private void purge() {
		Instant cutoff = clock.instant().minus(RESULT_TTL);
		results.values().removeIf(r -> r.created().isBefore(cutoff));
	}

	/** The matched selection of a finished filter job (SelectionCodec, base64); only for the account that ran it. */
	private Response result(Request request) throws BadRequestException {
		String id = request.query("id");
		if (id == null || !RESULT_ID.matcher(id).matches()) {
			return Response.error(404, "not_found");
		}
		StoredResult stored = lookup(id, request.session().account());
		if (stored == null) {
			return Response.error(404, "not_found");
		}
		JsonObject json = new JsonObject();
		json.addProperty("selection", Base64.getEncoder().encodeToString(SelectionCodec.encode(stored.selection())));
		return Response.json(200, json);
	}
}
