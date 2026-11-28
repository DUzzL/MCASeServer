package de.mcaseserver.web.testsupport;

import de.mcaseserver.web.jobs.JobManager;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Job progress that records its updates and whose cancellation flag the test controls. */
public final class TestProgress implements JobManager.Progress {
	public volatile boolean cancelled;
	public final List<String> messages = new CopyOnWriteArrayList<>();

	@Override
	public void update(long done, long total, String message) {
		messages.add(done + "/" + total + " " + message);
	}

	@Override
	public boolean cancelled() {
		return cancelled;
	}
}
