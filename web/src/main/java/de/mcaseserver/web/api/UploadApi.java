package de.mcaseserver.web.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.web.ServerBridge;
import de.mcaseserver.web.auth.AuthEventSink;
import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.auth.SecureTokens;
import de.mcaseserver.web.auth.Session;
import de.mcaseserver.web.http.Request;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.http.Router.Access;
import de.mcaseserver.web.jobs.JobManager;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Uploads of world data (ZIP archives as produced by the export) for imports. The browser sends the file in pieces
 * (JSON with base64, so the usual CSRF and content-type rules apply); the finished archive is checked and unpacked by a
 * job into a private folder that can then be used as import source. Nothing in an upload is ever executed or written
 * outside its folder: only region and external chunk files with canonical names are extracted.
 */
public final class UploadApi {
	public static final String CHUNK_PATH = "/api/uploads/chunk";
	/** Decoded bytes per piece; base64 of this fits the 4 MiB large-body limit. */
	public static final int PIECE_BYTES = 3 * 1024 * 1024;
	private static final Pattern UPLOAD_ID = Pattern.compile("^[0-9a-f]{32}$");
	private static final Pattern ENTRY = Pattern.compile(
			"^(?:[A-Za-z0-9_. -]{1,64}/)?(region|entities|poi)/((?:r\\.-?\\d{1,7}\\.-?\\d{1,7}\\.mca)|(?:c\\.-?\\d{1,9}\\.-?\\d{1,9}\\.mcc))$");
	private static final Pattern MCC = Pattern.compile("^c\\.(-?\\d{1,9})\\.(-?\\d{1,9})\\.mcc$");
	private static final int MAX_ACTIVE_PER_ACCOUNT = 2;
	private static final int MAX_KEPT_PER_ACCOUNT = 4;
	private static final int MAX_ENTRIES = 300_000;
	/** Upper bound for one region file (1024 chunks x 255 sectors) plus header. */
	private static final long MAX_ENTRY_BYTES = 1024L * 255 * 4096 + 8192;
	private static final long MIN_FREE_BYTES = 512L << 20;

	/** State of one upload; guarded by the API's monitor. */
	private static final class Upload {
		final String id;
		final UUID account;
		final String name;
		final long size;
		final Instant created;
		long received;
		String state = "receiving";
		String detail = "";
		long files;
		long regions;
		Instant pinnedUntil = Instant.EPOCH;

		Upload(String id, UUID account, String name, long size, Instant created) {
			this.id = id;
			this.account = account;
			this.name = name;
			this.size = size;
			this.created = created;
		}
	}

	private final ServerBridge bridge;
	private final JobManager jobs;
	private final AuthEventSink events;
	private final Path dir;
	private final long maxUploadBytes;
	private final Duration retention;
	private final Clock clock;
	private final Map<String, Upload> uploads = new LinkedHashMap<>();

	public UploadApi(ServerBridge bridge, JobManager jobs, AuthEventSink events, Path dir, long maxUploadBytes,
			Duration retention, Clock clock) {
		this.bridge = bridge;
		this.jobs = jobs;
		this.events = events;
		this.dir = dir;
		this.maxUploadBytes = maxUploadBytes;
		this.retention = retention;
		this.clock = clock;
		// Uploads do not survive a restart: their bookkeeping is in memory.
		deleteTree(dir);
	}

	public void register(Router router) {
		router.post("/api/uploads/begin", Access.SESSION, this::begin);
		router.post(CHUNK_PATH, Access.SESSION, this::piece);
		router.post("/api/uploads/finish", Access.SESSION, this::finish);
		router.post("/api/uploads/delete", Access.SESSION, this::delete);
		router.get("/api/uploads", Access.SESSION, this::list);
	}

	/**
	 * Keeps an upload (no delete, no purge) for the given time from now, e.g. while a plan or write uses it as source.
	 */
	public synchronized void pinUntil(String id, Duration duration) {
		Upload upload = uploads.get(id);
		if (upload != null) {
			Instant until = clock.instant().plus(duration);
			if (until.isAfter(upload.pinnedUntil)) {
				upload.pinnedUntil = until;
			}
		}
	}

	/** Source folders of a ready upload of this account, or null. */
	public synchronized RegionFolders folders(String id, UUID account) {
		purge();
		Upload upload = id == null ? null : uploads.get(id);
		if (upload == null || !upload.account.equals(account) || !upload.state.equals("ready")) {
			return null;
		}
		Path root = dir.resolve(id).resolve("world");
		return new RegionFolders(root.resolve("region"), root.resolve("entities"), root.resolve("poi"));
	}

	private Response begin(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String name = body.string("name", 200);
		Long size = body.longValue("size", 1, Long.MAX_VALUE);
		if (size == null) {
			return Response.error(400, "bad_upload_request");
		}
		if (size > maxUploadBytes) {
			return Response.error(413, "upload_too_large");
		}
		Session session = request.session();
		String id = HexFormat.of().formatHex(SecureTokens.randomBytes(16));
		synchronized (this) {
			purge();
			long active = uploads.values().stream()
					.filter(u -> u.account.equals(session.account()) && !u.state.equals("ready")
							&& !u.state.equals("failed"))
					.count();
			long kept = uploads.values().stream().filter(u -> u.account.equals(session.account())).count();
			// Finished uploads stay on disk until they expire; they count too, so one operator cannot fill the disk.
			if (active >= MAX_ACTIVE_PER_ACCOUNT || kept >= MAX_KEPT_PER_ACCOUNT) {
				return Response.error(429, "too_many_uploads");
			}
			try {
				Files.createDirectories(dir.resolve(id));
				if (Files.getFileStore(dir).getUsableSpace() < MIN_FREE_BYTES + 4 * size) {
					deleteTree(dir.resolve(id));
					return Response.error(507, "insufficient_storage");
				}
				Files.createFile(part(id));
			} catch (IOException e) {
				return Response.error(500, "upload_failed");
			}
			uploads.put(id, new Upload(id, session.account(), name == null ? "" : sanitize(name), size, clock.instant()));
		}
		JsonObject json = new JsonObject();
		json.addProperty("uploadId", id);
		json.addProperty("pieceBytes", PIECE_BYTES);
		return Response.json(200, json);
	}

	private Response piece(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String id = body.string("uploadId", 64);
		Long offset = body.longValue("offset", 0, Long.MAX_VALUE);
		String data = body.string("data", PIECE_BYTES / 3 * 4 + 8);
		if (id == null || offset == null || data == null) {
			return Response.error(400, "bad_upload_request");
		}
		byte[] bytes;
		try {
			bytes = Base64.getDecoder().decode(data);
		} catch (IllegalArgumentException e) {
			return Response.error(400, "bad_upload_request");
		}
		synchronized (this) {
			Upload upload = own(id, request.session());
			if (upload == null || !upload.state.equals("receiving")) {
				return Response.error(404, "upload_not_found");
			}
			if (bytes.length > PIECE_BYTES) {
				return Response.error(400, "bad_upload_request");
			}
			if (offset != upload.received || bytes.length == 0 || upload.received + bytes.length > upload.size) {
				return Response.error(409, "upload_out_of_order");
			}
			try (FileChannel channel = FileChannel.open(part(id), StandardOpenOption.WRITE,
					StandardOpenOption.APPEND)) {
				channel.write(java.nio.ByteBuffer.wrap(bytes));
			} catch (IOException e) {
				upload.state = "failed";
				upload.detail = "Schreiben fehlgeschlagen";
				return Response.error(500, "upload_failed");
			}
			upload.received += bytes.length;
			JsonObject json = new JsonObject();
			json.addProperty("received", upload.received);
			return Response.json(200, json);
		}
	}

	private Response finish(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String id = body.string("uploadId", 64);
		Session session = request.session();
		Upload upload;
		synchronized (this) {
			upload = id == null ? null : own(id, session);
			if (upload == null || !upload.state.equals("receiving")) {
				return Response.error(404, "upload_not_found");
			}
			if (upload.received != upload.size) {
				return Response.error(409, "upload_incomplete");
			}
			upload.state = "checking";
		}
		OpSnapshot.Op op = bridge.ops().get(session.account());
		String name = op == null ? "" : op.name();
		JobManager.Snapshot job = jobs.submit("upload", session.account(), name, progress -> {
			try {
				extract(upload, progress);
			} catch (Exception e) {
				synchronized (this) {
					upload.state = "failed";
					upload.detail = e instanceof IOException
							? de.mcaseserver.web.ops.Messages.redactPaths(e.getMessage()) : e.getClass().getSimpleName();
				}
				deleteTree(dir.resolve(upload.id).resolve("world"));
				throw new JobManager.Failure("Archiv ungültig: " + upload.detail, null);
			}
			synchronized (this) {
				upload.state = "ready";
			}
			events.emit("upload.ready", session.account(), name, null, session.logTag(), Map.of("uploadId",
					upload.id, "bytes", Long.toString(upload.size), "files", Long.toString(upload.files)));
			return toJson(upload);
		});
		if (job == null) {
			synchronized (this) {
				upload.state = "receiving";
			}
			return Response.error(429, "too_many_jobs");
		}
		return Response.json(202, JobManager.toJson(job));
	}

	/**
	 * Unpacks region-format files into {@code <id>/world/{region,entities,poi}}. Entry names are matched against a
	 * strict pattern and the target path is built from the parsed parts only, so no entry can escape the folder.
	 */
	private void extract(Upload upload, JobManager.Progress progress) throws IOException, InterruptedException {
		Path root = dir.resolve(upload.id).resolve("world");
		for (String folder : new String[] {"region", "entities", "poi"}) {
			Files.createDirectories(root.resolve(folder));
		}
		long total = 0;
		int entries = 0;
		long limit = Math.max(maxUploadBytes, 1L << 30) * 8;
		try (InputStream file = Files.newInputStream(part(upload.id));
				ZipInputStream zip = new ZipInputStream(file)) {
			ZipEntry entry;
			while ((entry = zip.getNextEntry()) != null) {
				if (progress.cancelled()) {
					throw new InterruptedException("cancelled");
				}
				if (++entries > MAX_ENTRIES) {
					throw new IOException("zu viele Einträge");
				}
				Matcher m = ENTRY.matcher(entry.getName());
				if (entry.isDirectory() || !m.matches() || !canonical(m.group(2))) {
					continue;
				}
				if (Files.getFileStore(root).getUsableSpace() < MIN_FREE_BYTES) {
					throw new IOException("zu wenig freier Speicherplatz zum Entpacken");
				}
				Path target = root.resolve(m.group(1)).resolve(m.group(2));
				if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
					throw new IOException("doppelter Eintrag " + m.group(1) + "/" + m.group(2));
				}
				long written = 0;
				try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
					byte[] buffer = new byte[64 * 1024];
					int read;
					while ((read = zip.read(buffer)) > 0) {
						written += read;
						total += read;
						if (written > MAX_ENTRY_BYTES || total > limit) {
							throw new IOException("entpackte Größe überschreitet das Limit");
						}
						out.write(buffer, 0, read);
					}
				}
				synchronized (this) {
					upload.files++;
					if (m.group(1).equals("region") && m.group(2).endsWith(".mca")) {
						upload.regions++;
					}
				}
				progress.update(entries, 0, "");
			}
		}
		if (upload.files == 0) {
			throw new IOException("keine Region-Dateien gefunden (erwartet: region/, entities/, poi/)");
		}
		Files.deleteIfExists(part(upload.id));
	}

	/** Only canonical file names (no leading zeros, coordinates in range) are accepted. */
	private static boolean canonical(String fileName) {
		if (fileName.endsWith(".mca")) {
			return RegionFormat.parseRegionFileName(fileName) != null;
		}
		Matcher m = MCC.matcher(fileName);
		if (!m.matches()) {
			return false;
		}
		try {
			int x = Integer.parseInt(m.group(1));
			int z = Integer.parseInt(m.group(2));
			return RegionFormat.externalFileName(x, z).equals(fileName);
		} catch (NumberFormatException e) {
			return false;
		}
	}

	private Response delete(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String id = body.string("uploadId", 64);
		synchronized (this) {
			Upload upload = id == null ? null : own(id, request.session());
			if (upload == null || upload.state.equals("checking")) {
				return Response.error(404, "upload_not_found");
			}
			if (upload.pinnedUntil.isAfter(clock.instant())) {
				return Response.error(409, "upload_in_use");
			}
			uploads.remove(id);
		}
		deleteTree(dir.resolve(id));
		return Response.noContent();
	}

	private Response list(Request request) {
		JsonArray list = new JsonArray();
		synchronized (this) {
			purge();
			for (Upload upload : uploads.values()) {
				if (upload.account.equals(request.session().account())) {
					list.add(toJson(upload));
				}
			}
		}
		JsonObject json = new JsonObject();
		json.add("uploads", list);
		return Response.json(200, json);
	}

	private synchronized JsonObject toJson(Upload upload) {
		JsonObject json = new JsonObject();
		json.addProperty("uploadId", upload.id);
		json.addProperty("name", upload.name);
		json.addProperty("size", upload.size);
		json.addProperty("received", upload.received);
		json.addProperty("state", upload.state);
		json.addProperty("detail", upload.detail);
		json.addProperty("files", upload.files);
		json.addProperty("regions", upload.regions);
		json.addProperty("created", DateTimeFormatter.ISO_INSTANT.format(upload.created));
		return json;
	}

	private Upload own(String id, Session session) {
		if (!UPLOAD_ID.matcher(id).matches()) {
			return null;
		}
		Upload upload = uploads.get(id);
		return upload != null && upload.account.equals(session.account()) ? upload : null;
	}

	private Path part(String id) {
		return dir.resolve(id).resolve("upload.zip.part");
	}

	/** Drops expired uploads (and their files); also uploads stuck receiving for more than an hour. */
	private void purge() {
		Instant cutoff = clock.instant().minus(retention);
		Instant stale = clock.instant().minus(Duration.ofHours(1));
		uploads.values().removeIf(upload -> {
			boolean expired = upload.created.isBefore(cutoff)
					|| (upload.state.equals("receiving") && upload.created.isBefore(stale));
			if (expired && !upload.state.equals("checking") && !upload.pinnedUntil.isAfter(clock.instant())) {
				deleteTree(dir.resolve(upload.id));
				return true;
			}
			return false;
		});
	}

	private static String sanitize(String name) {
		return name.replaceAll("[^A-Za-z0-9_. -]", "_");
	}

	private static void deleteTree(Path root) {
		if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		try (Stream<Path> walk = Files.walk(root)) {
			walk.sorted(Comparator.reverseOrder()).forEach(path -> {
				try {
					Files.deleteIfExists(path);
				} catch (IOException e) {
					// Best effort; retried by the next purge or start.
				}
			});
		} catch (IOException e) {
			// Best effort.
		}
	}
}
