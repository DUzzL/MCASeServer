package de.mcaseserver.web.jobs;

import com.google.gson.JsonObject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs long operations in the background, independent of browser connections. Results stay available (in memory) for
 * the retention period. Read jobs run in parallel up to a limit; write jobs (later phases) will be serialised.
 */
public final class JobManager implements AutoCloseable {
	/** Lifecycle of a job. */
	public enum State {
		QUEUED, RUNNING, CANCELLING, SUCCEEDED, FAILED, CANCELLED
	}

	/** Work of a job. Implementations report progress and check {@link Progress#cancelled()} regularly. */
	@FunctionalInterface
	public interface Work {
		JsonObject run(Progress progress) throws Exception;
	}

	/** Ends a job as failed while keeping a result and a user-facing message. */
	public static final class Failure extends Exception {
		private static final long serialVersionUID = 1L;
		private final transient JsonObject result;

		public Failure(String message, JsonObject result) {
			super(message);
			this.result = result;
		}

		public JsonObject result() {
			return result;
		}
	}

	/** Progress reporting and cancellation flag for a running job. */
	public interface Progress {
		void update(long done, long total, String message);

		boolean cancelled();
	}

	/** Immutable snapshot of a job for the API. */
	public record Snapshot(String id, String type, UUID owner, String ownerName, State state, long done, long total,
			String message, JsonObject result, Instant created, Instant finished) {
	}

	private static final int MAX_JOBS_KEPT = 200;

	private final Clock clock;
	private final Duration retention;
	private final ExecutorService executor;
	/** World writes run strictly one after another on their own thread. */
	private final ExecutorService writeExecutor;
	private final java.nio.file.Path resultsDir;
	private final Map<String, JobState> jobs = new LinkedHashMap<>();
	private final int maxQueued;
	private static final int MAX_QUEUED_PER_ACCOUNT = 8;

	private static final class JobState implements Progress {
		final String id;
		final String type;
		final UUID owner;
		final String ownerName;
		final Instant created;
		volatile State state = State.QUEUED;
		volatile long done;
		volatile long total;
		volatile String message = "";
		volatile JsonObject result;
		volatile Instant finished;

		JobState(String id, String type, UUID owner, String ownerName, Instant created) {
			this.id = id;
			this.type = type;
			this.owner = owner;
			this.ownerName = ownerName;
			this.created = created;
		}

		@Override
		public void update(long done, long total, String message) {
			this.done = done;
			this.total = total;
			this.message = message == null ? "" : message;
		}

		@Override
		public boolean cancelled() {
			return state == State.CANCELLING || Thread.currentThread().isInterrupted();
		}

		Snapshot snapshot() {
			return new Snapshot(id, type, owner, ownerName, state, done, total, message, result, created, finished);
		}
	}

	public JobManager(Clock clock, int maxConcurrent, Duration retention) {
		this(clock, maxConcurrent, retention, null);
	}

	/**
	 * @param resultsDir directory where results of write jobs are persisted (and re-loaded at start), or null
	 */
	public JobManager(Clock clock, int maxConcurrent, Duration retention, java.nio.file.Path resultsDir) {
		this.clock = clock;
		this.resultsDir = resultsDir;
		this.writeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
			Thread thread = new Thread(r, "mcase-write-job");
			thread.setDaemon(true);
			return thread;
		});
		this.retention = retention;
		this.maxQueued = 32;
		AtomicInteger counter = new AtomicInteger();
		ThreadPoolExecutor pool = new ThreadPoolExecutor(maxConcurrent, maxConcurrent, 30, TimeUnit.SECONDS,
				new LinkedBlockingQueue<>(), r -> {
					Thread thread = new Thread(r, "mcase-jobs-" + counter.incrementAndGet());
					thread.setDaemon(true);
					return thread;
				});
		pool.allowCoreThreadTimeOut(true);
		this.executor = pool;
		loadPersisted();
	}

	/** Submits a read job; returns its snapshot, or {@code null} if too many jobs are queued. */
	public synchronized Snapshot submit(String type, UUID owner, String ownerName, Work work) {
		return submit(type, owner, ownerName, work, false);
	}

	/** Submits a world-write job (serialised, result persisted); {@code null} if too many jobs are queued. */
	public synchronized Snapshot submitWrite(String type, UUID owner, String ownerName, Work work) {
		return submit(type, owner, ownerName, work, true);
	}

	private Snapshot submit(String type, UUID owner, String ownerName, Work work, boolean write) {
		purge();
		// Every unfinished job counts, including cancelled ones that have not left the executor queue yet.
		long active = jobs.values().stream().filter(j -> j.finished == null).count();
		long own = owner == null ? 0 : jobs.values().stream()
				.filter(j -> j.finished == null && owner.equals(j.owner)).count();
		// One operator must not be able to fill the queue for everybody.
		if (active >= maxQueued || own >= MAX_QUEUED_PER_ACCOUNT) {
			return null;
		}
		JobState job = new JobState(UUID.randomUUID().toString(), type, owner, ownerName, clock.instant());
		jobs.put(job.id, job);
		(write ? writeExecutor : executor).execute(() -> {
			if (write && job.state == State.QUEUED) {
				// A RUNNING record survives a crash; at the next start it is shown as interrupted.
				JobState started = job;
				persist(new Snapshot(started.id, started.type, started.owner, started.ownerName, State.RUNNING,
						started.done, started.total, started.message, null, started.created, null));
			}
			run(job, work);
			if (write) {
				persist(job.snapshot());
			}
		});
		return job.snapshot();
	}

	private void run(JobState job, Work work) {
		if (job.state != State.QUEUED) {
			finish(job, State.CANCELLED, null, "cancelled before start");
			return;
		}
		job.state = State.RUNNING;
		try {
			JsonObject result = work.run(job);
			if (job.cancelled()) {
				finish(job, State.CANCELLED, result, "cancelled");
			} else {
				finish(job, State.SUCCEEDED, result, job.message);
			}
		} catch (Failure e) {
			finish(job, State.FAILED, e.result(), e.getMessage());
		} catch (Exception e) {
			// Only the exception type is shown; messages may contain paths.
			finish(job, job.cancelled() ? State.CANCELLED : State.FAILED, null, e.getClass().getSimpleName());
		} catch (Error e) {
			finish(job, State.FAILED, null, e.getClass().getSimpleName());
			throw e;
		}
	}

	private void finish(JobState job, State state, JsonObject result, String message) {
		job.result = result;
		job.message = message == null ? "" : message;
		job.finished = clock.instant();
		job.state = state;
	}

	/** Cancels a job of {@code requester}; jobs of other operators cannot be cancelled. */
	public synchronized boolean cancel(String id, UUID requester) {
		JobState job = jobs.get(id);
		if (job == null || requester == null || !requester.equals(job.owner)) {
			return false;
		}
		return cancel(id);
	}

	/** Requests cancellation; returns false if the job is unknown or already finished. */
	public synchronized boolean cancel(String id) {
		JobState job = jobs.get(id);
		if (job == null || job.finished != null) {
			return false;
		}
		job.state = State.CANCELLING;
		return true;
	}

	public synchronized Snapshot get(String id) {
		JobState job = jobs.get(id);
		return job == null ? null : job.snapshot();
	}

	/** All known jobs, newest first. */
	public synchronized List<Snapshot> list() {
		purge();
		List<Snapshot> list = new ArrayList<>();
		for (JobState job : jobs.values()) {
			list.add(job.snapshot());
		}
		list.sort(Comparator.comparing(Snapshot::created).reversed());
		return list;
	}

	private void purge() {
		Instant cutoff = clock.instant().minus(retention);
		jobs.values().removeIf(j -> j.finished != null && j.finished.isBefore(cutoff));
		while (jobs.size() > MAX_JOBS_KEPT) {
			String oldestFinished = null;
			for (JobState job : jobs.values()) {
				if (job.finished != null) {
					oldestFinished = job.id;
					break;
				}
			}
			if (oldestFinished == null) {
				break;
			}
			jobs.remove(oldestFinished);
		}
	}

	/** Writes a finished job as JSON (atomic replace); failures only lose the persisted copy. */
	private void persist(Snapshot snapshot) {
		if (resultsDir == null) {
			return;
		}
		try {
			java.nio.file.Files.createDirectories(resultsDir);
			java.nio.file.Path file = resultsDir.resolve(snapshot.id() + ".json");
			java.nio.file.Path tmp = resultsDir.resolve(snapshot.id() + ".json.tmp");
			JsonObject json = toJson(snapshot);
			if (snapshot.owner() != null) {
				json.addProperty("ownerUuid", snapshot.owner().toString());
			}
			java.nio.file.Files.writeString(tmp, json.toString(), java.nio.charset.StandardCharsets.UTF_8);
			// On Windows a concurrent reader (virus scanner, indexer) can make the replace fail for a moment.
			for (int attempt = 1;; attempt++) {
				try {
					java.nio.file.Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
							java.nio.file.StandardCopyOption.ATOMIC_MOVE);
					break;
				} catch (java.nio.file.FileSystemException e) {
					if (attempt >= 20) {
						throw e;
					}
					Thread.sleep(50);
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (java.io.IOException | RuntimeException e) {
			// Persisting is best effort; the result stays available in memory.
		}
	}

	private void loadPersisted() {
		if (resultsDir == null || !java.nio.file.Files.isDirectory(resultsDir)) {
			return;
		}
		Instant cutoff = clock.instant().minus(retention);
		try (java.nio.file.DirectoryStream<java.nio.file.Path> stream =
				java.nio.file.Files.newDirectoryStream(resultsDir, "*.json")) {
			for (java.nio.file.Path file : stream) {
				try {
					JsonObject json = com.google.gson.JsonParser.parseString(
							java.nio.file.Files.readString(file, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
					Instant created = Instant.parse(json.get("created").getAsString());
					Instant finished = json.has("finished") ? Instant.parse(json.get("finished").getAsString()) : created;
					if (finished.isBefore(cutoff)) {
						java.nio.file.Files.deleteIfExists(file);
						continue;
					}
					JobState job = new JobState(json.get("id").getAsString(), json.get("type").getAsString(),
							json.has("ownerUuid") ? UUID.fromString(json.get("ownerUuid").getAsString()) : null,
							json.get("owner").getAsString(), Instant.parse(json.get("created").getAsString()));
					job.state = State.valueOf(json.get("state").getAsString().toUpperCase(java.util.Locale.ROOT));
					job.done = json.get("done").getAsLong();
					job.total = json.get("total").getAsLong();
					job.message = json.get("message").getAsString();
					if (job.state != State.SUCCEEDED && job.state != State.FAILED && job.state != State.CANCELLED) {
						job.state = State.FAILED;
						job.message = "Unterbrochen (Server gestoppt oder abgestürzt). Die Wiederherstellung beim Start ist "
								+ "im Audit-Log und im Server-Log protokolliert.";
					}
					job.result = json.has("result") ? json.getAsJsonObject("result") : null;
					job.finished = finished;
					jobs.put(job.id, job);
				} catch (java.io.IOException | RuntimeException e) {
					// Skip unreadable result files.
				}
			}
		} catch (java.io.IOException e) {
			// No persisted results available.
		}
	}

	/** JSON form of a job for the API and for persistence. */
	public static JsonObject toJson(Snapshot job) {
		JsonObject json = new JsonObject();
		json.addProperty("id", job.id());
		json.addProperty("type", job.type());
		json.addProperty("owner", job.ownerName());
		json.addProperty("state", job.state().name().toLowerCase(java.util.Locale.ROOT));
		json.addProperty("done", job.done());
		json.addProperty("total", job.total());
		json.addProperty("message", job.message());
		json.addProperty("created", java.time.format.DateTimeFormatter.ISO_INSTANT.format(job.created()));
		if (job.finished() != null) {
			json.addProperty("finished", java.time.format.DateTimeFormatter.ISO_INSTANT.format(job.finished()));
		}
		if (job.result() != null) {
			json.add("result", job.result().deepCopy());
		}
		return json;
	}

	/**
	 * Stops all jobs. Write jobs are asked to cancel (they stop between transactions) and are waited for up to
	 * {@code writeWait}; a running transaction is never interrupted (recovery completes it at the next start otherwise).
	 */
	public void close(Duration writeWait) {
		executor.shutdownNow();
		synchronized (this) {
			for (JobState job : jobs.values()) {
				if (job.finished == null) {
					job.state = State.CANCELLING;
				}
			}
		}
		writeExecutor.shutdown();
		try {
			writeExecutor.awaitTermination(writeWait.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	@Override
	public void close() {
		close(Duration.ZERO);
	}
}
