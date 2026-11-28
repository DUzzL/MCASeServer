package de.mcaseserver.web.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.mcaseserver.core.change.ChangeParseException;
import de.mcaseserver.core.change.ChangeParser;
import de.mcaseserver.core.change.Changes;
import de.mcaseserver.core.chunk.SectionRange;
import de.mcaseserver.core.filter.ParseOptions;
import de.mcaseserver.core.ops.ChangeOperation;
import de.mcaseserver.core.ops.ChunkEditOperation;
import de.mcaseserver.core.ops.DefragmentOperation;
import de.mcaseserver.core.ops.ImportOperation;
import de.mcaseserver.core.ops.ImportOptions;
import de.mcaseserver.core.ops.SwapOperation;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.web.auth.ClientInfo;
import de.mcaseserver.web.ops.RegionOperation;
import java.util.ArrayList;
import java.util.function.Supplier;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.ServerBridge;
import de.mcaseserver.web.auth.AuthEventSink;
import de.mcaseserver.web.auth.AuthService;
import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.auth.SecureTokens;
import de.mcaseserver.web.auth.Session;
import de.mcaseserver.web.http.Request;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.http.Router.Access;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.ops.DeletePlan;
import de.mcaseserver.web.ops.DeleteWrite;
import de.mcaseserver.web.ops.MaintenanceException;
import de.mcaseserver.web.ops.PlanStore;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.ops.RegionWrite;
import de.mcaseserver.web.ops.TrackedWrite;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.ops.WritePlan;
import java.time.Duration;
import de.mcaseserver.web.world.WorldPaths;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * World-writing operations. Every write is a two-step flow:
 *
 * <ol>
 *   <li>{@code POST /api/ops/plan}: a read job computes exactly what would change (no world access beyond reading)
 *       and stores the plan for this session.</li>
 *   <li>{@code POST /api/ops/execute}: the operator confirms the summary and the backup notice and re-enters the
 *       password (and TOTP). The plan is consumed and a write job runs it in maintenance mode.</li>
 * </ol>
 */
public final class OpsApi {
	private static final int MAX_PASSWORD_CHARS = 1024;

	private final ServerBridge bridge;
	private final AuthService auth;
	private final WorldPaths paths;
	private final JobManager jobs;
	private final PlanStore plans;
	private final AuthEventSink events;
	private final RegionReadLimits limits;
	private final double pauseAboveMspt;
	private final WriteGate gate;
	private volatile String writesBlocked = "";
	private volatile UploadApi uploads;
	private volatile ScriptAccess scripts = ScriptAccess.off();

	/** Enables Groovy change fields (configuration switch plus recent password confirmation). */
	public void useScripts(ScriptAccess access) {
		this.scripts = access;
	}
	private final SelectionInput selections = new SelectionInput();
	/** Requests behind stored plans, for writes applied at the next start (bounded; dropped on execute). */
	private final Map<String, Replay> replays = new java.util.LinkedHashMap<>();
	private volatile java.nio.file.Path scheduledDir;

	/** A plan request that can be planned again at server start, with the confirmed chunk count per unit. */
	private record Replay(JsonObject request, Map<RegionCoord, Integer> confirmed, long chunks, String description) {
	}

	public OpsApi(ServerBridge bridge, AuthService auth, WorldPaths paths, JobManager jobs, PlanStore plans,
			AuthEventSink events, int maxChunkBytes, double pauseAboveMspt) {
		this(bridge, auth, paths, jobs, plans, events, maxChunkBytes, pauseAboveMspt, new WriteGate());
	}

	public OpsApi(ServerBridge bridge, AuthService auth, WorldPaths paths, JobManager jobs, PlanStore plans,
			AuthEventSink events, int maxChunkBytes, double pauseAboveMspt, WriteGate gate) {
		this.gate = gate;
		this.bridge = bridge;
		this.auth = auth;
		this.paths = paths;
		this.jobs = jobs;
		this.plans = plans;
		this.events = events;
		this.limits = new RegionReadLimits(64L << 20, maxChunkBytes, NbtLimits.DEFAULT);
		this.pauseAboveMspt = pauseAboveMspt;
	}

	public void register(Router router) {
		router.get("/api/ops/status", Access.SESSION, this::status);
		router.post("/api/ops/plan", Access.SESSION, this::plan);
		router.post("/api/ops/execute", Access.SESSION, this::execute);
		router.get("/api/ops/scheduled", Access.SESSION, this::scheduled);
		router.post("/api/ops/scheduled/cancel", Access.SESSION, this::cancelScheduled);
	}

	/** Enables "apply at next server start" with pending writes stored in this directory. */
	public void useScheduledDir(java.nio.file.Path dir) {
		this.scheduledDir = dir;
	}

	/** Lets requests name a filter result ({@code filterResultId}) instead of sending the selection. */
	public void useFilterResults(FilterApi filterApi) {
		selections.useFilterResults(filterApi);
	}

	private WritePreparer preparer() {
		UploadApi uploadApi = uploads;
		return new WritePreparer(paths, limits, selections,
				uploadApi == null ? null : account -> id -> uploadApi.folders(id, account));
	}

	/** Enables uploaded archives as import source. */
	public void useUploads(UploadApi uploadApi) {
		this.uploads = uploadApi;
	}

	/** Disables all world writes (e.g. after an unresolved recovery); the reason is shown in the panel. */
	public void blockWrites(String reason) {
		writesBlocked = reason == null ? "" : reason;
	}

	private Response status(Request request) {
		JsonObject json = new JsonObject();
		json.addProperty("writesEnabled", writesBlocked.isEmpty());
		json.addProperty("blockedReason", writesBlocked);
		json.addProperty("planTtlSeconds", plans.ttl().toSeconds());
		return Response.json(200, json);
	}

	private Response plan(Request request) throws JsonBody.Malformed {
		if (!writesBlocked.isEmpty()) {
			return Response.error(409, "writes_blocked");
		}
		JsonBody body = JsonBody.parse(request.body());
		String type = body.string("type", 32);
		String dimension = body.string("dimension", 128);
		if (type == null || !paths.hasDimension(dimension)) {
			return Response.error(400, "bad_ops_request");
		}
		if (!type.equals("delete")) {
			return planWrite(request, body, type, dimension);
		}
		Selection selection;
		try {
			selection = selections.read(body, "selection", request.session().account());
		} catch (SelectionCodec.InvalidSelection e) {
			return Response.error(400, "bad_selection");
		}
		if (selection.isEmpty()) {
			return Response.error(400, "empty_selection");
		}
		Session session = request.session();
		String name = nameOf(session);
		RegionFolders folders = paths.folders(dimension);
		de.mcaseserver.web.auth.ClientInfo client = request.client();
		JsonObject replayBody = body.json();
		JobManager.Snapshot job = jobs.submit("plan-delete", session.account(), name, progress -> {
			DeletePlan plan = DeletePlan.compute(dimension, folders, selection, existingRegions(dimension), limits,
					progress, bridge::averageTickMillis, pauseAboveMspt, gate);
			String planId = plan.regions().isEmpty() ? "" : plans.put(plan, session.account(), session.logTag());
			if (!planId.isEmpty()) {
				Map<RegionCoord, Integer> confirmed = new java.util.HashMap<>();
				plan.regions().forEach(r -> confirmed.put(r.region(), Math.max(0, r.regionChunks())));
				remember(planId, replayRequest(replayBody, selection), confirmed, plan.summary().chunks(),
						"Chunks löschen");
			}
			JsonObject result = plan.summary().toJson();
			result.addProperty("operation", "delete");
			result.addProperty("dimension", dimension);
			result.addProperty("planId", planId);
			result.addProperty("expiresInSeconds", plans.ttl().toSeconds());
			events.emit("ops.plan", session.account(), name, client, session.logTag(), Map.of("operation", "delete",
					"dimension", dimension, "regions", Integer.toString(plan.summary().regions()), "chunks",
					Long.toString(plan.summary().chunks())));
			return result;
		});
		if (job == null) {
			return Response.error(429, "too_many_jobs");
		}
		return Response.json(202, JobManager.toJson(job));
	}

	/** Plans field changes, defragmentation, swap or import; the plan job stores a {@link WritePlan}. */
	private Response planWrite(Request request, JsonBody body, String type, String dimension)
			throws JsonBody.Malformed {
		RegionFolders folders = paths.folders(dimension);
		WritePreparer.Prepared prepared;
		try {
			prepared = preparer().prepare(type, dimension, body, request.session().account(),
					scripts.forSession(request.session()));
		} catch (WritePreparer.Rejected e) {
			if (e.code().equals(ScriptAccess.STEP_UP)) {
				return Response.error(scripts.enabled() ? 403 : 400, scripts.refusal());
			}
			return Response.error(400, e.code());
		}
		if ("true".equals(prepared.audit().get("scripts"))) {
			scripts.audit(request.session(), nameOf(request.session()), request.client(), "fields",
					body.string("fields", ChangeParser.MAX_LENGTH_WITH_SCRIPTS));
		}
		String description = prepared.description();
		Supplier<RegionOperation> factory = prepared.factory();
		WritePreparer.PlanSpecs specs = prepared.specs();
		String readDimension = prepared.readDimension();
		String pinnedUpload = prepared.pinnedUpload();
		Map<String, String> auditDetails = prepared.audit();
		Session session = request.session();
		String name = nameOf(session);
		ClientInfo client = request.client();
		String finalDescription = description;
		Supplier<RegionOperation> finalFactory = factory;
		WritePreparer.PlanSpecs finalSpecs = specs;
		String finalReadDimension = readDimension;
		String finalPinnedUpload = pinnedUpload;
		JsonObject replayBody = pinnedUpload != null ? null : body.json();
		Selection replaySelection;
		try {
			replaySelection = replayBody != null && replayBody.has("filterResultId")
					? selections.read(body, "selection", request.session().account()) : null;
		} catch (SelectionCodec.InvalidSelection e) {
			return Response.error(400, "bad_selection");
		}
		JobManager.Snapshot job = jobs.submit("plan-" + type, session.account(), name, progress -> {
			WritePlan plan = WritePlan.compute(type, finalDescription, dimension, finalReadDimension, folders,
					finalSpecs.get(), finalFactory, progress, bridge::averageTickMillis, pauseAboveMspt, gate);
			String planId = plan.units().isEmpty() ? "" : plans.put(plan, session.account(), session.logTag());
			if (!planId.isEmpty() && replayBody != null) {
				Map<RegionCoord, Integer> confirmed = new java.util.HashMap<>();
				plan.units().forEach(u -> confirmed.put(u.anchor(), u.expected()));
				remember(planId, replayRequest(replayBody, replaySelection), confirmed,
						plan.summary().get("chunks").getAsLong(), finalDescription);
			}
			UploadApi uploadApi = uploads;
			if (finalPinnedUpload != null && uploadApi != null && !planId.isEmpty()) {
				// The upload must outlive the plan (and the write that may follow within the plan's lifetime).
				uploadApi.pinUntil(finalPinnedUpload, plans.ttl().plusHours(2));
			}
			JsonObject result = plan.summary().deepCopy();
			result.addProperty("planId", planId);
			result.addProperty("expiresInSeconds", plans.ttl().toSeconds());
			Map<String, String> details = new HashMap<>(auditDetails);
			details.put("operation", type);
			details.put("dimension", dimension);
			details.put("units", Integer.toString(plan.units().size()));
			details.put("chunks", result.get("chunks").getAsString());
			events.emit("ops.plan", session.account(), name, client, session.logTag(), details);
			return result;
		});
		if (job == null) {
			return Response.error(429, "too_many_jobs");
		}
		return Response.json(202, JobManager.toJson(job));
	}


	private Response execute(Request request) throws JsonBody.Malformed {
		if (!writesBlocked.isEmpty()) {
			return Response.error(409, "writes_blocked");
		}
		JsonBody body = JsonBody.parse(request.body());
		Session session = request.session();
		String planId = body.string("planId", 64);
		if (plans.peekAny(planId, session.account(), session.logTag()) == null) {
			return Response.error(404, "plan_not_found");
		}
		if (!body.bool("backupConfirmed")) {
			return Response.error(400, "backup_not_confirmed");
		}
		if ("restart".equals(body.string("mode", 16))) {
			// Checked before the password and before the plan is consumed, so the operator can still run it now.
			java.nio.file.Path dir = scheduledDir;
			boolean replayable;
			synchronized (this) {
				replayable = replays.containsKey(planId);
			}
			if (dir == null || !replayable) {
				return Response.error(400, "restart_not_supported");
			}
			if (ScheduledWrites.list(dir).size() >= 8) {
				return Response.error(409, "too_many_scheduled");
			}
		}
		// Every destructive action needs a fresh password (and TOTP) check; an earlier step-up does not count.
		AuthService.Outcome verified = auth.stepUp(session, body.string("password", MAX_PASSWORD_CHARS),
				body.string("totp", 6), request.client());
		if (verified instanceof AuthService.Outcome.Failure failure) {
			Response response = Response.error(failure.httpStatus(), failure.code());
			if (!failure.retryAfter().isZero()) {
				response.header("Retry-After", Long.toString(Math.max(1, failure.retryAfter().toSeconds())));
			}
			return response;
		}
		Object taken = plans.takeAny(planId, session.account(), session.logTag());
		if (taken == null) {
			return Response.error(404, "plan_not_found");
		}
		String name = nameOf(session);
		Replay replay = forget(planId);
		if ("restart".equals(body.string("mode", 16))) {
			return scheduleForRestart(request, session, name, taken, replay);
		}
		String operation;
		String dimension;
		java.util.function.Function<JobManager.Progress, TrackedWrite> writeFactory;
		Map<String, String> details = new HashMap<>();
		if (taken instanceof DeletePlan plan) {
			operation = "delete";
			dimension = plan.dimension();
			RegionFolders folders = paths.folders(plan.dimension());
			String opId = "del-" + HexFormat.of().formatHex(SecureTokens.randomBytes(8));
			details.put("opId", opId);
			details.put("regions", Integer.toString(plan.summary().regions()));
			details.put("chunks", Long.toString(plan.summary().chunks()));
			writeFactory = progress -> new DeleteWrite(plan, folders, limits, name, opId, progress);
		} else {
			WritePlan plan = (WritePlan) taken;
			operation = plan.operation();
			dimension = plan.dimension();
			String opId = plan.operation().substring(0, Math.min(6, plan.operation().length())) + "-"
					+ HexFormat.of().formatHex(SecureTokens.randomBytes(8));
			details.put("opId", opId);
			details.put("regions", Integer.toString(plan.units().size()));
			details.put("chunks", plan.summary().get("chunks").getAsString());
			writeFactory = progress -> new RegionWrite(plan, name, opId, progress);
		}
		JobManager.Snapshot job = jobs.submitWrite(operation, session.account(), name,
				progress -> runWrite(session, name, dimension, writeFactory.apply(progress), progress));
		if (job == null) {
			return Response.error(429, "too_many_jobs");
		}
		details.put("operation", operation);
		details.put("dimension", dimension);
		events.emit("ops.execute", session.account(), name, request.client(), session.logTag(), details);
		return Response.json(202, JobManager.toJson(job));
	}

	private synchronized void remember(String planId, JsonObject request, Map<RegionCoord, Integer> confirmed,
			long chunks, String description) {
		for (var it = replays.keySet().iterator(); it.hasNext() && replays.size() >= 32;) {
			it.next();
			it.remove();
		}
		replays.put(planId, new Replay(request, Map.copyOf(confirmed), chunks, description));
	}

	private synchronized Replay forget(String planId) {
		return replays.remove(planId);
	}

	/** The request as stored for a restart: filter results are replaced by the selection they stand for. */
	private static final Map<String, Set<String>> REPLAY_FIELDS = Map.of(
			"delete", Set.of("selection"),
			"change", Set.of("selection", "fields", "force"),
			"defragment", Set.of("selection"),
			"swap", Set.of("ax", "az", "bx", "bz"),
			"import", Set.of("sourceDimension", "offsetX", "offsetZ", "offsetY", "overwrite", "targetSelection",
					"sourceSelection", "sections"),
			"edit-chunk", Set.of("cx", "cz", "hashes", "region", "entities", "poi"));

	private static JsonObject replayRequest(JsonObject body, Selection resolved) {
		JsonObject request = new JsonObject();
		String type = body.has("type") && body.get("type").isJsonPrimitive() ? body.get("type").getAsString() : "";
		request.addProperty("type", type);
		request.add("dimension", body.get("dimension"));
		for (String field : REPLAY_FIELDS.getOrDefault(type, Set.of())) {
			if (body.has(field)) {
				request.add(field, body.get(field).deepCopy());
			}
		}
		if (body.has("filterResultId")) {
			request.addProperty("filterResultId", body.get("filterResultId").getAsString());
		}
		if (resolved != null && request.has("filterResultId")) {
			request.remove("filterResultId");
			request.addProperty("selection",
					java.util.Base64.getEncoder().encodeToString(SelectionCodec.encode(resolved)));
		}
		return request;
	}

	private Response scheduleForRestart(Request request, Session session, String name, Object plan, Replay replay) {
		java.nio.file.Path dir = scheduledDir;
		if (dir == null || replay == null) {
			// Upload sources do not survive a restart; very old plans lost their request.
			return Response.error(400, "restart_not_supported");
		}
		String operation = plan instanceof DeletePlan ? "delete" : ((WritePlan) plan).operation();
		String dimension = plan instanceof DeletePlan d ? d.dimension() : ((WritePlan) plan).dimension();
		String id;
		try {
			de.mcaseserver.web.auth.Account account = auth.account(session.account());
			id = ScheduledWrites.schedule(dir, replay.request(), operation, dimension, replay.description(),
					session.account(), name, account == null ? -1 : account.credentialVersion(), replay.confirmed(),
					replay.chunks());
		} catch (java.io.IOException e) {
			return Response.error(409, "too_many_scheduled");
		}
		Map<String, String> details = new HashMap<>();
		details.put("operation", operation);
		details.put("dimension", dimension);
		details.put("scheduledId", id);
		details.put("units", Integer.toString(replay.confirmed().size()));
		details.put("chunks", Long.toString(replay.chunks()));
		events.emit("ops.scheduled", session.account(), name, request.client(), session.logTag(), details);
		JsonObject json = new JsonObject();
		json.addProperty("scheduledId", id);
		return Response.json(200, json);
	}

	private Response scheduled(Request request) {
		java.nio.file.Path dir = scheduledDir;
		JsonArray list = new JsonArray();
		if (dir != null) {
			for (ScheduledWrites.Pending p : ScheduledWrites.list(dir)) {
				JsonObject json = new JsonObject();
				json.addProperty("id", p.id());
				json.addProperty("operation", p.operation());
				json.addProperty("dimension", p.dimension());
				json.addProperty("description", p.description());
				json.addProperty("owner", p.accountName());
				json.addProperty("created", java.time.format.DateTimeFormatter.ISO_INSTANT.format(p.created()));
				json.addProperty("units", p.units());
				json.addProperty("chunks", p.chunks());
				list.add(json);
			}
		}
		JsonObject json = new JsonObject();
		json.addProperty("enabled", dir != null);
		json.add("scheduled", list);
		return Response.json(200, json);
	}

	private Response cancelScheduled(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String id = body.string("id", 64);
		java.nio.file.Path dir = scheduledDir;
		boolean removed;
		try {
			removed = dir != null && ScheduledWrites.cancel(dir, id);
		} catch (java.io.IOException e) {
			removed = false;
		}
		if (!removed) {
			return Response.error(404, "not_found");
		}
		Session session = request.session();
		events.emit("ops.scheduled.cancel", session.account(), nameOf(session), request.client(), session.logTag(),
				Map.of("scheduledId", id));
		return Response.noContent();
	}

	/** Body of every write job: checks, maintenance, outcome mapping, audit and write blocking. */
	private JsonObject runWrite(Session session, String name, String dimension, TrackedWrite write,
			JobManager.Progress progress) throws Exception {
		String opId = write.result().get("opId").getAsString();
		OpSnapshot.Op op = bridge.ops().get(session.account());
		if (op == null || op.level() < auth.settings().minPermissionLevel()) {
			JsonObject result = write.result();
			result.addProperty("detail", "Operator-Status entzogen");
			audit(session, name, opId, result);
			throw new JobManager.Failure("Nicht ausgeführt: Operator-Status wurde entzogen", result);
		}
		if (progress.cancelled()) {
			// Cancelled while queued: do not kick anybody.
			return write.result();
		}
		try {
			gate.beginWrite(dimension, Duration.ofSeconds(60));
			try {
				bridge.runWorldWrite(write);
			} finally {
				gate.endWrite();
			}
		} catch (de.mcaseserver.web.ops.ServerStateException e) {
			JsonObject result = write.result();
			result.addProperty("detail", e.getMessage());
			audit(session, name, opId, result);
			blockWrites(e.getMessage());
			throw new JobManager.Failure(e.getMessage(), result);
		} catch (MaintenanceException e) {
			JsonObject result = write.result();
			result.addProperty("detail", e.getMessage());
			audit(session, name, opId, result);
			throw new JobManager.Failure("Wartungsmodus nicht erreicht: " + e.getMessage(), result);
		} catch (Exception e) {
			JsonObject result = write.result();
			result.addProperty("status", "failed");
			result.addProperty("detail", e.getClass().getSimpleName());
			audit(session, name, opId, result);
			if (!result.get("worldUnchanged").getAsBoolean()) {
				blockWrites("Ein Schreibvorgang ist mit einem Fehler abgebrochen (" + opId
						+ "). Bitte Server-Log prüfen und den Server neu starten.");
			}
			throw new JobManager.Failure("Schreibvorgang fehlgeschlagen", result);
		}
		JsonObject result = write.result();
		audit(session, name, opId, result);
		int done = result.get("regionsDone").getAsInt();
		String partial = done == 0 ? " Nichts wurde geändert." : " " + done + " von " + write.unitsPlanned()
				+ " Regionen wurden bereits " + write.doneVerb() + ".";
		return switch (write.status()) {
			case COMPLETED, CANCELLED -> result;
			case CHANGED_SINCE_PLAN -> throw new JobManager.Failure(
					"Die Welt hat sich seit der Planung geändert; bitte neu planen." + partial, result);
			case ABORTED -> throw new JobManager.Failure("Abgebrochen: " + result.get("detail").getAsString() + "."
					+ partial, result);
			case NOT_STARTED -> throw new JobManager.Failure("Nicht ausgeführt." + partial, result);
			case FAILED -> {
				blockWrites("Ein Schreibvorgang ist fehlgeschlagen (" + opId
						+ "). Bitte Server-Log prüfen und den Server neu starten; die Wiederherstellung läuft beim Start.");
				throw new JobManager.Failure("FEHLER beim Schreiben, siehe Server-Log: "
						+ result.get("detail").getAsString() + "." + partial, result);
			}
		};
	}

	private void audit(Session session, String name, String opId, JsonObject result) {
		Map<String, String> details = new HashMap<>();
		details.put("opId", opId);
		details.put("status", result.get("status").getAsString());
		details.put("regionsDone", result.get("regionsDone").getAsString());
		details.put("operation", result.get("operation").getAsString());
		String countKey = result.has("chunksDeleted") ? "chunksDeleted" : "chunksAffected";
		details.put(countKey, result.get(countKey).getAsString());
		details.put("worldUnchanged", result.get("worldUnchanged").getAsString());
		details.put("detail", result.get("detail").getAsString());
		events.emit("ops.result", session.account(), name, null, session.logTag(), details);
	}

	private Set<RegionCoord> existingRegions(String dimension) throws IOException {
		Set<RegionCoord> existing = new HashSet<>();
		for (WorldPaths.Kind kind : WorldPaths.Kind.values()) {
			for (WorldPaths.RegionEntry entry : paths.listRegions(dimension, kind)) {
				existing.add(new RegionCoord(entry.x(), entry.z()));
			}
		}
		return existing;
	}

	private String nameOf(Session session) {
		OpSnapshot.Op op = bridge.ops().get(session.account());
		return op == null ? "" : op.name();
	}
}
