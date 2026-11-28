package de.mcaseserver.web.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.Transaction;
import de.mcaseserver.web.jobs.JobManager;
import de.mcaseserver.web.ops.DeleteWrite;
import de.mcaseserver.web.ops.RegionWrite;
import de.mcaseserver.web.ops.WorldWrite;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.ops.WritePlan;
import de.mcaseserver.web.world.DimensionInfo;
import de.mcaseserver.web.world.WorldPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes applied at the next server start (variant C of architecture.md §8): the confirmed request is stored in
 * {@code mcaseserver/state/pending/<id>.json} and applied before any world is loaded, so no maintenance is needed.
 *
 * <p>At start-up the request is planned again exactly like in the panel; the write only runs if every unit still has
 * the confirmed chunk count. A file is renamed to {@code .running} before the first transaction, so a crash during the
 * start-up write is reported instead of being applied a second time.
 */
public final class ScheduledWrites {
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");
	private static final Pattern ID = Pattern.compile("^[0-9a-f]{24}$");
	/** Minimum time between two progress lines in the log. */
	private static final long LOG_INTERVAL_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
	private static final int MAX_PENDING = 8;

	/** One stored write. */
	public record Pending(String id, String operation, String dimension, String description, UUID account,
			String accountName, Instant created, int units, long chunks) {
	}

	/** Outcome of one start-up write, for the log and the audit log. */
	public record Outcome(String id, String operation, String dimension, String status, String detail, int unitsDone,
			int unitsPlanned) {
	}

	private ScheduledWrites() {
	}

	/** Stores a confirmed write; returns its id. */
	static synchronized String schedule(Path dir, JsonObject request, String operation, String dimension,
			String description, UUID account, String accountName, long credentialVersion,
			Map<RegionCoord, Integer> confirmed, long chunks) throws IOException {
		Files.createDirectories(dir);
		if (list(dir).size() >= MAX_PENDING) {
			throw new IOException("too many scheduled writes");
		}
		String id = HexFormat.of().formatHex(de.mcaseserver.web.auth.SecureTokens.randomBytes(12));
		JsonObject json = new JsonObject();
		json.addProperty("format", 1);
		json.addProperty("id", id);
		json.addProperty("operation", operation);
		json.addProperty("dimension", dimension);
		json.addProperty("description", description);
		json.addProperty("account", account.toString());
		json.addProperty("accountName", accountName);
		json.addProperty("credentialVersion", credentialVersion);
		json.addProperty("created", DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
		json.addProperty("chunks", chunks);
		JsonArray units = new JsonArray();
		confirmed.forEach((region, count) -> {
			JsonArray unit = new JsonArray();
			unit.add(region.x());
			unit.add(region.z());
			unit.add(count);
			units.add(unit);
		});
		json.add("units", units);
		json.add("request", request);
		Path tmp = dir.resolve(id + ".json.tmp");
		Files.writeString(tmp, json.toString(), StandardCharsets.UTF_8);
		Files.move(tmp, dir.resolve(id + ".json"), StandardCopyOption.ATOMIC_MOVE);
		return id;
	}

	/** Stored writes waiting for the next start, oldest first. */
	static synchronized List<Pending> list(Path dir) {
		List<Pending> list = new ArrayList<>();
		for (Path file : files(dir, ".json")) {
			try {
				JsonObject json = read(file);
				list.add(new Pending(json.get("id").getAsString(), json.get("operation").getAsString(),
						json.get("dimension").getAsString(), json.get("description").getAsString(),
						UUID.fromString(json.get("account").getAsString()), json.get("accountName").getAsString(),
						Instant.parse(json.get("created").getAsString()), json.getAsJsonArray("units").size(),
						json.get("chunks").getAsLong()));
			} catch (IOException | RuntimeException e) {
				// Unreadable files are reported at start-up.
			}
		}
		list.sort((a, b) -> a.created().compareTo(b.created()));
		return list;
	}

	/** Removes a stored write; false if unknown. */
	static synchronized boolean cancel(Path dir, String id) throws IOException {
		return id != null && ID.matcher(id).matches() && Files.deleteIfExists(dir.resolve(id + ".json"));
	}

	/**
	 * Applies every stored write. Must run before the server loads any world (nothing else may touch the files).
	 *
	 * @param dimensionFolder storage folder of a dimension id, or null if the id is not valid
	 * @param jobsDir         where results are stored as finished jobs (shown in the panel)
	 */
	public static synchronized List<Outcome> runAll(Path dir, Path journalDir, Path jobsDir,
			Function<String, Path> dimensionFolder, int maxChunkBytes,
			java.util.function.BiPredicate<UUID, Long> stillAuthorized, de.mcaseserver.core.script.ScriptEngine scripts) {
		List<Outcome> outcomes = new ArrayList<>();
		for (Path running : files(dir, ".running")) {
			String id = running.getFileName().toString().replace(".running", "");
			outcomes.add(new Outcome(id, "?", "?", "interrupted", "Der Server wurde während der Ausführung beim "
					+ "letzten Start beendet; die Wiederherstellung hat jede Region abgeschlossen oder zurückgesetzt.", 0,
					0));
			try {
				Files.move(running, dir.resolve(id + ".failed"), StandardCopyOption.REPLACE_EXISTING);
			} catch (IOException e) {
				// Reported anyway; a later start reports it again.
			}
		}
		for (Path file : files(dir, ".json")) {
			Outcome outcome = runOne(dir, file, journalDir, dimensionFolder, maxChunkBytes, stillAuthorized, scripts);
			outcomes.add(outcome);
			storeJob(jobsDir, outcome);
		}
		return outcomes;
	}

	private static Outcome runOne(Path dir, Path file, Path journalDir, Function<String, Path> dimensionFolder,
			int maxChunkBytes, java.util.function.BiPredicate<UUID, Long> stillAuthorized,
			de.mcaseserver.core.script.ScriptEngine scripts) {
		String id = file.getFileName().toString().replace(".json", "");
		JsonObject json;
		try {
			json = read(file);
		} catch (IOException | RuntimeException e) {
			moveQuietly(file, dir.resolve(id + ".failed"));
			return new Outcome(id, "?", "?", "failed", "Datei unlesbar", 0, 0);
		}
		String operation;
		String dimension;
		UUID owner;
		long credentialVersion;
		try {
			operation = json.get("operation").getAsString();
			dimension = json.get("dimension").getAsString();
			owner = UUID.fromString(json.get("account").getAsString());
			credentialVersion = json.has("credentialVersion") ? json.get("credentialVersion").getAsLong() : -1;
		} catch (RuntimeException e) {
			// Incomplete file: report it and continue with the others.
			moveQuietly(file, dir.resolve(id + ".failed"));
			return new Outcome(id, "?", "?", "failed", "Datei unvollständig", 0, 0);
		}
		// The confirmation is only valid while that operator still is one, with the same credentials.
		if (!stillAuthorized.test(owner, credentialVersion)) {
			moveQuietly(file, dir.resolve(id + ".failed"));
			return new Outcome(id, operation, dimension, "not_authorized", "Der bestätigende Operator ist kein "
					+ "Operator mehr oder hat sein Passwort geändert; nichts wurde geschrieben.", 0, 0);
		}
		try {
			JsonObject request = json.getAsJsonObject("request");
			Set<String> ids = new LinkedHashSet<>();
			ids.add(dimension);
			if (request.has("sourceDimension") && request.get("sourceDimension").isJsonPrimitive()) {
				ids.add(request.get("sourceDimension").getAsString());
			}
			List<DimensionInfo> dims = new ArrayList<>();
			for (String dim : ids) {
				Path folder = dimensionFolder.apply(dim);
				if (folder == null) {
					throw new IllegalArgumentException("unknown dimension " + dim);
				}
				dims.add(new DimensionInfo(dim, folder));
			}
			RegionReadLimits limits = new RegionReadLimits(64L << 20, maxChunkBytes, NbtLimits.DEFAULT);
			WritePreparer preparer = new WritePreparer(new WorldPaths(dims), limits, new SelectionInput(), null);
			JsonBody body = JsonBody.parse(request.toString().getBytes(StandardCharsets.UTF_8));
			UUID account = UUID.fromString(json.get("account").getAsString());
			WritePreparer.Prepared prepared = preparer.prepare(operation, dimension, body, account, scripts);
			// Runs before the world loads, so the console shows nothing else meanwhile: report progress, otherwise a
			// long write looks like a hung start and gets killed.
			LOGGER.warn("MCASeServer: applying scheduled write {} ({} in {}, {} region(s)) before the world loads. This can "
					+ "take a long time for large selections; do not stop the server.", id, operation, dimension,
					json.getAsJsonArray("units").size());
			WritePlan plan = WritePlan.compute(operation, prepared.description(), dimension, prepared.readDimension(),
					new WorldPaths(dims).folders(dimension), prepared.specs().get(), prepared.factory(),
					logging(id, "checking"), () -> 0, Double.MAX_VALUE, new WriteGate());
			Map<RegionCoord, Integer> confirmed = new HashMap<>();
			for (JsonElement unit : json.getAsJsonArray("units")) {
				JsonArray u = unit.getAsJsonArray();
				confirmed.put(new RegionCoord(u.get(0).getAsInt(), u.get(1).getAsInt()), u.get(2).getAsInt());
			}
			Map<RegionCoord, Integer> now = new HashMap<>();
			plan.units().forEach(u -> now.put(u.anchor(), u.expected()));
			if (!now.equals(confirmed)) {
				moveQuietly(file, dir.resolve(id + ".failed"));
				return new Outcome(id, operation, dimension, "changed_since_plan", "Die Welt hat sich seit der "
						+ "Bestätigung geändert; nichts wurde geschrieben. Bitte neu planen.", 0, confirmed.size());
			}
			Path running = dir.resolve(id + ".running");
			Files.move(file, running, StandardCopyOption.ATOMIC_MOVE);
			String opId = "start-" + id.substring(0, 12);
			RegionWrite write = new RegionWrite(plan, json.get("accountName").getAsString(), opId, logging(id, "writing"));
			write.run(new WorldWrite.Context() {
				@Override
				public Transaction.Hooks hooks() {
					return Transaction.Hooks.NONE;
				}

				@Override
				public Path journalDir() {
					return journalDir;
				}

				@Override
				public void progress(long done, long total, String message) {
				}

				@Override
				public boolean cancelled() {
					return false;
				}
			});
			JsonObject result = write.result();
			Files.deleteIfExists(running);
			return new Outcome(id, operation, dimension, result.get("status").getAsString(),
					result.get("detail").getAsString(), result.get("regionsDone").getAsInt(),
					result.get("regionsPlanned").getAsInt());
		} catch (Exception e) {
			moveQuietly(file, dir.resolve(id + ".failed"));
			moveQuietly(dir.resolve(id + ".running"), dir.resolve(id + ".failed"));
			String detail = e instanceof WritePreparer.Rejected r ? r.code() : e.getClass().getSimpleName();
			return new Outcome(id, operation, dimension, "failed", detail, 0, 0);
		}
	}

	/** Progress sink that logs at most every {@link #LOG_INTERVAL_NANOS}; a scheduled write is never cancelled. */
	private static JobManager.Progress logging(String id, String phase) {
		return new JobManager.Progress() {
			private long last = System.nanoTime();

			@Override
			public void update(long done, long total, String message) {
				long now = System.nanoTime();
				if (now - last >= LOG_INTERVAL_NANOS) {
					last = now;
					LOGGER.info("MCASeServer: scheduled write {} {}: {} of {} region(s){}", id, phase, done, total,
							message == null || message.isEmpty() ? "" : " (" + message + ")");
				}
			}

			@Override
			public boolean cancelled() {
				return false;
			}
		};
	}

	/** Records the outcome as a finished write job, in the format {@link JobManager} loads at start. */
	private static void storeJob(Path jobsDir, Outcome outcome) {
		try {
			Files.createDirectories(jobsDir);
			JsonObject job = new JsonObject();
			String now = DateTimeFormatter.ISO_INSTANT.format(Instant.now());
			job.addProperty("id", UUID.randomUUID().toString());
			job.addProperty("type", outcome.operation());
			job.addProperty("owner", "Neustart");
			boolean ok = outcome.status().equals(DeleteWrite.Status.COMPLETED.name().toLowerCase(java.util.Locale.ROOT));
			job.addProperty("state", ok ? "succeeded" : "failed");
			job.addProperty("done", outcome.unitsDone());
			job.addProperty("total", outcome.unitsPlanned());
			job.addProperty("message", ok ? "Beim Serverstart ausgeführt" : "Beim Serverstart: " + outcome.detail());
			job.addProperty("created", now);
			job.addProperty("finished", now);
			JsonObject result = new JsonObject();
			result.addProperty("operation", outcome.operation());
			result.addProperty("scheduledId", outcome.id());
			result.addProperty("dimension", outcome.dimension());
			result.addProperty("status", outcome.status());
			result.addProperty("detail", outcome.detail());
			result.addProperty("regionsDone", outcome.unitsDone());
			result.addProperty("regionsPlanned", outcome.unitsPlanned());
			result.addProperty("worldUnchanged", outcome.unitsDone() == 0);
			job.add("result", result);
			Files.writeString(jobsDir.resolve(job.get("id").getAsString() + ".json"), job.toString(),
					StandardCharsets.UTF_8);
		} catch (IOException e) {
			// The outcome is still logged and audited.
		}
	}

	private static JsonObject read(Path file) throws IOException {
		return JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
	}

	private static List<Path> files(Path dir, String suffix) {
		List<Path> files = new ArrayList<>();
		if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
			return files;
		}
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*" + suffix)) {
			for (Path file : stream) {
				String name = file.getFileName().toString();
				if (ID.matcher(name.substring(0, name.length() - suffix.length())).matches()
						&& Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
					files.add(file);
				}
			}
		} catch (IOException e) {
			// Nothing to run.
		}
		files.sort(null);
		return files;
	}

	private static void moveQuietly(Path from, Path to) {
		try {
			if (Files.exists(from)) {
				Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			// Best effort.
		}
	}
}
