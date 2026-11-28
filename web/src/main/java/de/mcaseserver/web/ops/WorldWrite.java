package de.mcaseserver.web.ops;

import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.Transaction;
import java.nio.file.Path;
import java.util.Set;

/**
 * A world modification that must run in the server's safe state (maintenance mode). The bridge enters maintenance
 * for {@link #regions()} of {@link #dimension()}, then calls {@link #run(Context)}, and always leaves maintenance
 * afterwards.
 */
public interface WorldWrite {

	/** What the write may use while maintenance is held. */
	interface Context {
		/** Hooks to pass to every {@link Transaction}: they arm the access tripwire and block access while committing. */
		Transaction.Hooks hooks();

		/** Journal directory for transaction manifests (inside the world folder, recovered at server start). */
		Path journalDir();

		/** Reports progress to the job. */
		void progress(long done, long total, String message);

		/** True if the job was cancelled; checked between transactions. */
		boolean cancelled();
	}

	String dimension();

	/** Every region coordinate whose files may be changed. */
	Set<RegionCoord> regions();

	/** Name of the operator, used in kick messages and logs. */
	String actor();

	/** Short German description for the kick message, e.g. "Chunks löschen". */
	String description();

	void run(Context context) throws Exception;
}
