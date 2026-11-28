package de.mcaseserver.web.ops;

import com.google.gson.JsonObject;
import de.mcaseserver.core.ops.DeleteOperation;
import de.mcaseserver.core.ops.RegionChanges;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.Transaction;
import de.mcaseserver.core.txn.TransactionException;
import de.mcaseserver.web.jobs.JobManager;
import java.io.IOException;
import java.util.Set;

/**
 * Deletes the chunks of a confirmed {@link DeletePlan}. Runs inside maintenance:
 *
 * <ol>
 *   <li>Check: every planned region is re-planned from the files on disk (skipped if size and modification time are
 *       unchanged since planning). Any difference to the confirmed chunk count, or a new problem, aborts before anything
 *       is written.</li>
 *   <li>Apply: one atomic transaction per region coordinate (region, entities and poi file together). The counts are
 *       compared once more right before each transaction.</li>
 * </ol>
 * Cancelling stops between transactions. A failed transaction stops the write; finished regions stay deleted.
 */
public final class DeleteWrite implements TrackedWrite {
	/** Outcome of the write; {@link #result()} describes it for the job. State is only touched by the job thread. */
	public enum Status {
		NOT_STARTED, COMPLETED, CHANGED_SINCE_PLAN, CANCELLED, ABORTED, FAILED
	}

	private final DeletePlan plan;
	private final RegionFolders folders;
	private final RegionReadLimits limits;
	private final String actor;
	private final String opId;
	private final JobManager.Progress progress;

	private Status status = Status.NOT_STARTED;
	private String detail = "";
	private int regionsDone;
	private long chunksDeleted;
	private boolean worldUnchanged = true;

	public DeleteWrite(DeletePlan plan, RegionFolders folders, RegionReadLimits limits, String actor, String opId,
			JobManager.Progress progress) {
		this.plan = plan;
		this.folders = folders;
		this.limits = limits;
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
		return "Chunks löschen";
	}

	@Override
	public void run(Context context) throws IOException {
		int total = plan.regions().size();
		DeleteOperation check = new DeleteOperation(folders, limits);
		int checked = 0;
		for (DeletePlan.Region region : plan.regions()) {
			progress.update(checked++, total, "Prüfe Regionen");
			if (region.fingerprint().equals(DeletePlan.fingerprint(folders, region.region()))) {
				continue;
			}
			String mismatch = mismatch(region, check.changesFor(region.region(), region.chunks()));
			if (mismatch != null) {
				status = Status.CHANGED_SINCE_PLAN;
				detail = mismatch;
				return;
			}
		}
		DeleteOperation apply = new DeleteOperation(folders, limits);
		int index = 0;
		for (DeletePlan.Region region : plan.regions()) {
			if (progress.cancelled()) {
				status = Status.CANCELLED;
				return;
			}
			progress.update(regionsDone, total, "Lösche Chunks");
			RegionChanges changes = apply.changesFor(region.region(), region.chunks());
			String mismatch = mismatch(region, changes);
			if (mismatch != null) {
				status = Status.CHANGED_SINCE_PLAN;
				detail = mismatch;
				return;
			}
			if (changes.changes().isEmpty()) {
				regionsDone++;
				continue;
			}
			try {
				Transaction.execute(context.journalDir(), opId + "-" + index++, changes.changes(), context.hooks());
			} catch (TransactionException e) {
				worldUnchanged = regionsDone == 0 && e.worldUnchanged();
				status = e.worldUnchanged() ? Status.ABORTED : Status.FAILED;
				detail = name(region.region()) + ": " + Messages.redactPaths(e.getMessage());
				return;
			}
			regionsDone++;
			chunksDeleted += Math.max(0, region.regionChunks());
			worldUnchanged = false;
		}
		progress.update(total, total, "");
		status = Status.COMPLETED;
	}

	/** Null if the re-planned changes match the confirmed counts, else a user-facing reason. */
	private String mismatch(DeletePlan.Region planned, RegionChanges actual) {
		if (!actual.problems().isEmpty()) {
			return name(planned.region()) + ": " + actual.problems().getFirst();
		}
		// Only the confirmed chunk count is strict. Entity and POI files may gain or lose data at the confirmed chunk
		// positions through the maintenance save (players were there while planning); they are only ever touched at
		// those positions, so that is not a change of scope.
		if (DeletePlan.counts(folders, actual)[0] != planned.regionChunks()) {
			return name(planned.region()) + ": Anzahl der zu löschenden Chunks hat sich seit der Planung geändert";
		}
		return null;
	}

	private static String name(RegionCoord region) {
		return "r." + region.x() + "." + region.z();
	}

	@Override
	public Status status() {
		return status;
	}

	@Override
	public String doneVerb() {
		return "gelöscht";
	}

	@Override
	public int unitsPlanned() {
		return plan.regions().size();
	}

	/** Result for the job, also persisted. */
	@Override
	public JsonObject result() {
		JsonObject json = new JsonObject();
		json.addProperty("operation", "delete");
		json.addProperty("opId", opId);
		json.addProperty("dimension", plan.dimension());
		json.addProperty("status", status.name().toLowerCase(java.util.Locale.ROOT));
		json.addProperty("detail", detail);
		json.addProperty("regionsDone", regionsDone);
		json.addProperty("regionsPlanned", plan.regions().size());
		json.addProperty("chunksDeleted", chunksDeleted);
		json.addProperty("worldUnchanged", worldUnchanged);
		json.add("plan", plan.summary().toJson());
		return json;
	}
}
