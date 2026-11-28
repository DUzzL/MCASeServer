package de.mcaseserver.web.ops;

import com.google.gson.JsonObject;
import de.mcaseserver.core.ops.RegionChanges;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.Transaction;
import de.mcaseserver.core.txn.TransactionException;
import de.mcaseserver.web.jobs.JobManager;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;

/**
 * Applies a confirmed {@link WritePlan} inside maintenance, with the same two passes as {@link DeleteWrite}:
 *
 * <ol>
 *   <li>Check: every unit whose files changed since planning (size and modification time) is re-planned; a different
 *       confirmed chunk count or a new problem aborts before anything is written.</li>
 *   <li>Apply: one atomic transaction per unit, re-planned and compared once more right before it.</li>
 * </ol>
 * Cancelling stops between units. A failed transaction stops the write; finished units stay applied.
 */
public final class RegionWrite implements TrackedWrite {
	private final WritePlan plan;
	private final String actor;
	private final String opId;
	private final JobManager.Progress progress;

	// State is only touched by the job thread.
	private DeleteWrite.Status status = DeleteWrite.Status.NOT_STARTED;
	private String detail = "";
	private int unitsDone;
	private long chunksAffected;
	private boolean worldUnchanged = true;

	public RegionWrite(WritePlan plan, String actor, String opId, JobManager.Progress progress) {
		this.plan = plan;
		this.actor = actor;
		this.opId = opId;
		this.progress = progress;
	}

	@Override
	public String dimension() {
		return plan.dimension();
	}

	@Override
	public Set<RegionCoord> regions() {
		return plan.coords();
	}

	@Override
	public String actor() {
		return actor;
	}

	@Override
	public String description() {
		return plan.description();
	}

	@Override
	public void run(Context context) throws IOException {
		int total = plan.units().size();
		RegionOperation check = plan.factory().get();
		int checked = 0;
		for (WritePlan.Unit unit : plan.units()) {
			progress.update(checked++, total, "Prüfe Regionen");
			if (unit.fingerprint().equals(WritePlan.fingerprint(plan.folders(), unit.touched(), unit.source()))) {
				continue;
			}
			String mismatch = mismatch(unit, check.changesFor(unit.anchor(), unit.chunks()));
			if (mismatch != null) {
				status = DeleteWrite.Status.CHANGED_SINCE_PLAN;
				detail = mismatch;
				return;
			}
		}
		RegionOperation apply = plan.factory().get();
		int index = 0;
		for (WritePlan.Unit unit : plan.units()) {
			if (progress.cancelled()) {
				status = DeleteWrite.Status.CANCELLED;
				return;
			}
			progress.update(unitsDone, total, plan.description());
			RegionChanges changes = apply.changesFor(unit.anchor(), unit.chunks());
			String mismatch = mismatch(unit, changes);
			if (mismatch != null) {
				status = DeleteWrite.Status.CHANGED_SINCE_PLAN;
				detail = mismatch;
				return;
			}
			try {
				// A dimension may lack an entities or poi folder until something is written there.
				for (var change : changes.changes()) {
					java.nio.file.Files.createDirectories(change.target().getParent());
				}
				Transaction.execute(context.journalDir(), opId + "-" + index++, changes.changes(), context.hooks());
			} catch (TransactionException e) {
				worldUnchanged = unitsDone == 0 && e.worldUnchanged();
				status = e.worldUnchanged() ? DeleteWrite.Status.ABORTED : DeleteWrite.Status.FAILED;
				detail = name(unit.anchor()) + ": " + Messages.redactPaths(e.getMessage());
				return;
			}
			unitsDone++;
			chunksAffected += unit.expected();
			worldUnchanged = false;
		}
		progress.update(total, total, "");
		status = DeleteWrite.Status.COMPLETED;
	}

	/** Null if the re-planned unit matches the confirmed count, else a user-facing reason. */
	private String mismatch(WritePlan.Unit unit, RegionChanges actual) {
		if (!actual.problems().isEmpty()) {
			return name(unit.anchor()) + ": " + actual.problems().getFirst();
		}
		if (actual.changes().isEmpty() || WritePlan.regionCount(plan.folders(), actual) != unit.expected()) {
			return name(unit.anchor()) + ": Anzahl der betroffenen Chunks hat sich seit der Planung geändert";
		}
		return null;
	}

	private static String name(RegionCoord region) {
		return "r." + region.x() + "." + region.z();
	}

	@Override
	public DeleteWrite.Status status() {
		return status;
	}

	@Override
	public String doneVerb() {
		return "geändert";
	}

	@Override
	public int unitsPlanned() {
		return plan.units().size();
	}

	@Override
	public JsonObject result() {
		JsonObject json = new JsonObject();
		json.addProperty("operation", plan.operation());
		json.addProperty("opId", opId);
		json.addProperty("dimension", plan.dimension());
		json.addProperty("status", status.name().toLowerCase(Locale.ROOT));
		json.addProperty("detail", detail);
		json.addProperty("regionsDone", unitsDone);
		json.addProperty("regionsPlanned", plan.units().size());
		json.addProperty("chunksAffected", chunksAffected);
		json.addProperty("worldUnchanged", worldUnchanged);
		json.add("plan", plan.summary().deepCopy());
		return json;
	}
}
