package de.mcaseserver.web.ops;

import com.google.gson.JsonObject;

/** A world write that reports its outcome for the job and the audit log. Used only from the job thread. */
public interface TrackedWrite extends WorldWrite {
	DeleteWrite.Status status();

	/** Result for the job, also persisted; contains at least status, detail, regionsDone, worldUnchanged. */
	JsonObject result();

	/** Past participle for the partial-result message, e.g. "gelöscht". */
	String doneVerb();

	int unitsPlanned();
}
