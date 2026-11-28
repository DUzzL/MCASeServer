package de.mcaseserver.web.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.ops.ExportOperation;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.render.RenderSettings;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.ServerBridge;
import de.mcaseserver.web.auth.AuthEventSink;
import de.mcaseserver.web.auth.ClientInfo;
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
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.function.DoubleSupplier;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Export of selected chunks as a ZIP download (MCA Selector's "Export selected chunks", without a server-side target
 * path). The archive is built by a read job in {@code mcaseserver/exports/} and kept for a limited time.
 */
public final class ExportApi {
	public static final String EXPORT_PATH = "/api/export";
	public static final String IMAGE_PATH = "/api/image-export";
	/** Largest exported image (pixels); MCA Selector's limit is 2^31. */
	private static final long MAX_IMAGE_PIXELS = 1L << 30;
	private static final Pattern EXPORT_ID = Pattern.compile("^[0-9a-f]{32}$");
	private static final long MIN_FREE_BYTES = 512L << 20;

	private final ServerBridge bridge;
	private final WorldPaths paths;
	private final JobManager jobs;
	private final AuthEventSink events;
	private final Path exportDir;
	private final Duration retention;
	private final long maxExportBytes;
	private final RegionReadLimits limits;
	private final DoubleSupplier tickMillis;
	private final double pauseAboveMspt;
	private final WriteGate gate;
	private final Clock clock;
	private final Set<String> running = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private final SelectionInput selections = new SelectionInput();
	/** Exports accepted but not yet on disk (queued or running), per export id; they count towards the quota. */
	private final Map<String, Queued> queued = new java.util.HashMap<>();

	private record Queued(java.util.UUID owner, String jobId) {
	}

	/** Lets requests name a filter result ({@code filterResultId}) instead of sending the selection. */
	public void useFilterResults(FilterApi filterApi) {
		selections.useFilterResults(filterApi);
	}

	public ExportApi(ServerBridge bridge, WorldPaths paths, JobManager jobs, AuthEventSink events, Path exportDir,
			Duration retention, long maxExportBytes, int maxChunkBytes, double pauseAboveMspt, WriteGate gate,
			Clock clock) {
		this.bridge = bridge;
		this.paths = paths;
		this.jobs = jobs;
		this.events = events;
		this.exportDir = exportDir;
		this.retention = retention;
		this.maxExportBytes = maxExportBytes;
		this.limits = new RegionReadLimits(64L << 20, maxChunkBytes, NbtLimits.DEFAULT);
		this.tickMillis = bridge::averageTickMillis;
		this.pauseAboveMspt = pauseAboveMspt;
		this.gate = gate;
		this.clock = clock;
		purge();
	}

	public void register(Router router) {
		router.post(EXPORT_PATH, Access.SESSION, this::export);
		router.post(IMAGE_PATH, Access.SESSION, this::exportImage);
		router.get("/api/exports/download", Access.SESSION, this::download);
	}

	private Response export(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String dimension = body.string("dimension", 128);
		if (!paths.hasDimension(dimension)) {
			return Response.error(400, "unknown_dimension");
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
		OpSnapshot.Op op = bridge.ops().get(session.account());
		String name = op == null ? "" : op.name();
		ClientInfo client = request.client();
		RegionFolders folders = paths.folders(dimension);
		String exportId = HexFormat.of().formatHex(SecureTokens.randomBytes(16));
		purge();
		if (exportQuotaReached(session.account())) {
			return Response.error(429, "too_many_exports");
		}
		JobManager.Snapshot job = jobs.submit("export", session.account(), name, progress -> {
			JsonObject result;
			running.add(exportId);
			try {
				result = build(exportId, dimension, folders, selection, progress, session.account());
			} finally {
				running.remove(exportId);
			}
			events.emit("export.created", session.account(), name, client, session.logTag(), Map.of("dimension",
					dimension, "chunks", result.get("chunks").getAsString(), "bytes", result.get("bytes").getAsString()));
			return result;
		});
		if (job != null) {
			synchronized (queued) {
				queued.put(exportId, new Queued(session.account(), job.id()));
			}
		}
		if (job == null) {
			return Response.error(429, "too_many_jobs");
		}
		return Response.json(202, JobManager.toJson(job));
	}

	private JsonObject build(String exportId, String dimension, RegionFolders folders, Selection selection,
			JobManager.Progress progress, java.util.UUID owner) throws Exception {
		purge();
		progress.update(0, 0, "Speichere Welt");
		bridge.flushForRead(dimension);
		Files.createDirectories(exportDir);
		Selection concrete = selection.materialize(existingRegions(dimension));
		var regions = concrete.storedRegions();
		Path tmp = exportDir.resolve(exportId + ".zip.tmp");
		Path target = exportDir.resolve(exportId + ".zip");
		ExportOperation operation = new ExportOperation(folders, limits);
		ExportOperation.Stats stats = new ExportOperation.Stats();
		boolean done = false;
		try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(tmp));
				ZipOutputStream zip = new ZipOutputStream(file)) {
			// Region data is already compressed; spend little CPU on the archive.
			zip.setLevel(Deflater.BEST_SPEED);
			int index = 0;
			for (RegionCoord region : regions) {
				if (progress.cancelled()) {
					throw new InterruptedException("cancelled");
				}
				while (tickMillis.getAsDouble() > pauseAboveMspt && !progress.cancelled()) {
					progress.update(index, regions.size(), "paused: server under load");
					Thread.sleep(500);
				}
				if (Files.getFileStore(exportDir).getUsableSpace() < MIN_FREE_BYTES) {
					throw new JobManager.Failure("Zu wenig freier Speicherplatz für den Export", null);
				}
				progress.update(index++, regions.size(), "");
				if (!gate.enterRead(dimension, progress::cancelled)) {
					throw new InterruptedException("cancelled");
				}
				try {
					operation.exportRegion(region, concrete.storedChunks(region), zip, stats);
				} finally {
					gate.exitRead(dimension);
				}
				if (stats.bytes() > maxExportBytes) {
					throw new JobManager.Failure("Export größer als limits.maxExportBytes", null);
				}
			}
			if (progress.cancelled()) {
				throw new InterruptedException("cancelled");
			}
			JsonObject info = summary(exportId, dimension, stats);
			zip.putNextEntry(new ZipEntry("mcaseserver-export.json"));
			zip.write(info.toString().getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
			zip.finish();
			done = true;
		} finally {
			if (!done) {
				Files.deleteIfExists(tmp);
			}
		}
		// Downloads are bound to the account that created the export.
		Files.writeString(ownerFile(exportId), owner.toString(), StandardCharsets.UTF_8);
		Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
		progress.update(regions.size(), regions.size(), "");
		JsonObject result = summary(exportId, dimension, stats);
		result.addProperty("archiveBytes", Files.size(target));
		result.addProperty("expires", DateTimeFormatter.ISO_INSTANT.format(clock.instant().plus(retention)));
		return result;
	}

	/**
	 * Export of the selection as one PNG image (MCA Selector "Export selection as image"), rendered with the given map
	 * settings and optionally an overlay at 50 % opacity. Written row band by row band, never as one pixel buffer.
	 */
	private Response exportImage(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		String dimension = body.string("dimension", 128);
		Integer scale = body.integer("scale", 1, 16);
		if (!paths.hasDimension(dimension) || scale == null || Integer.bitCount(scale) != 1) {
			return Response.error(400, "bad_image_request");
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
		Integer height = body.has("height")
				? body.integer("height", RenderSettings.MIN_RENDER_HEIGHT, RenderSettings.MAX_RENDER_HEIGHT)
				: Integer.valueOf(RenderSettings.DEFAULT_RENDER_HEIGHT);
		String mode = body.string("mode", 16);
		if (height == null || (body.has("mode") && mode == null)
				|| (mode != null && !mode.equals("default") && !mode.equals("caves") && !mode.equals("layer"))) {
			return Response.error(400, "bad_image_request");
		}
		RenderSettings settings = new RenderSettings(height, flag(body, "shade"), flag(body, "water"),
				flag(body, "altitude"), "caves".equals(mode), "layer".equals(mode));
		de.mcaseserver.core.overlay.Overlay overlay = null;
		com.google.gson.JsonObject overlayJson = body.object("overlay");
		if (body.has("overlay") && overlayJson == null) {
			return Response.error(400, "bad_overlay");
		}
		if (overlayJson != null) {
			try {
				overlay = overlayFromJson(overlayJson);
			} catch (RuntimeException e) {
				return Response.error(400, "bad_overlay");
			}
		}
		Session session = request.session();
		OpSnapshot.Op op = bridge.ops().get(session.account());
		String name = op == null ? "" : op.name();
		ClientInfo client = request.client();
		RegionFolders folders = paths.folders(dimension);
		String exportId = HexFormat.of().formatHex(SecureTokens.randomBytes(16));
		de.mcaseserver.core.overlay.Overlay finalOverlay = overlay;
		purge();
		if (exportQuotaReached(session.account())) {
			return Response.error(429, "too_many_exports");
		}
		JobManager.Snapshot job = jobs.submit("image", session.account(), name, progress -> {
			running.add(exportId);
			try {
				JsonObject result = buildImage(exportId, dimension, folders, selection, scale, settings, finalOverlay,
						progress, session.account());
				events.emit("export.created", session.account(), name, client, session.logTag(), Map.of("dimension",
						dimension, "kind", "image", "bytes", result.get("archiveBytes").getAsString()));
				return result;
			} finally {
				running.remove(exportId);
			}
		});
		if (job != null) {
			synchronized (queued) {
				queued.put(exportId, new Queued(session.account(), job.id()));
			}
		}
		if (job == null) {
			return Response.error(429, "too_many_jobs");
		}
		return Response.json(202, JobManager.toJson(job));
	}

	private static boolean flag(JsonBody body, String name) {
		return !body.has(name) || body.bool(name);
	}

	private static de.mcaseserver.core.overlay.Overlay overlayFromJson(com.google.gson.JsonObject json) {
		String typeName = json.has("type") ? json.get("type").getAsString() : null;
		de.mcaseserver.core.overlay.OverlayType type = typeName == null ? null
				: de.mcaseserver.core.overlay.OverlayType.lookup(typeName);
		if (type == null) {
			throw new IllegalArgumentException("unknown overlay type");
		}
		java.time.ZoneId zone = json.has("zone") ? java.time.ZoneId.of(json.get("zone").getAsString())
				: ZoneOffset.UTC;
		float minHue = json.has("minHue") ? json.get("minHue").getAsFloat()
				: de.mcaseserver.core.overlay.Overlay.DEFAULT_MIN_HUE;
		float maxHue = json.has("maxHue") ? json.get("maxHue").getAsFloat()
				: de.mcaseserver.core.overlay.Overlay.DEFAULT_MAX_HUE;
		if (!(minHue >= 0 && minHue <= 1 && maxHue >= 0 && maxHue <= 1)) {
			throw new IllegalArgumentException("hue out of range");
		}
		de.mcaseserver.core.overlay.Overlay overlay = de.mcaseserver.core.overlay.Overlay.parse(type, true,
				json.has("min") ? json.get("min").getAsString() : null,
				json.has("max") ? json.get("max").getAsString() : null, minHue, maxHue,
				json.has("data") ? json.get("data").getAsString() : null, zone);
		if (!overlay.isValid()) {
			throw new IllegalArgumentException("invalid overlay");
		}
		return overlay;
	}

	private JsonObject buildImage(String exportId, String dimension, RegionFolders folders, Selection selection, int scale,
			RenderSettings settings, de.mcaseserver.core.overlay.Overlay overlay, JobManager.Progress progress,
			java.util.UUID owner) throws Exception {
		purge();
		progress.update(0, 0, "Speichere Welt");
		bridge.flushForRead(dimension);
		Files.createDirectories(exportDir);
		Selection concrete = selection.materialize(existingRegions(dimension));
		de.mcaseserver.core.image.SelectionImage.Options options = de.mcaseserver.core.image.SelectionImage.Options
				.of(scale).withMaxPixels(MAX_IMAGE_PIXELS);
		try {
			de.mcaseserver.core.image.SelectionImage.plan(concrete, options);
		} catch (IllegalArgumentException e) {
			throw new JobManager.Failure("Bild zu groß oder Auswahl ungültig: " + e.getMessage(), null);
		}
		de.mcaseserver.core.render.RegionRenderer renderer = new de.mcaseserver.core.render.RegionRenderer();
		de.mcaseserver.core.image.SelectionImage.RegionImageSource base = region -> {
			if (Files.getFileStore(exportDir).getUsableSpace() < MIN_FREE_BYTES) {
				throw new TooLarge("Zu wenig freier Speicherplatz für den Export");
			}
			Path file = folders.region().resolve(de.mcaseserver.core.region.RegionFormat.regionFileName(region.x(),
					region.z()));
			if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
				return null;
			}
			return readGated(dimension, progress, () -> {
				try (de.mcaseserver.core.region.RegionFileReader reader =
						de.mcaseserver.core.region.RegionFileReader.open(file, limits)) {
					return renderer.render(reader::read, settings, scale).pixels();
				} catch (java.nio.file.NoSuchFileException e) {
					return null;
				}
			});
		};
		de.mcaseserver.core.image.SelectionImage.RegionImageSource overlaySource = overlay == null ? null
				: region -> readGated(dimension, progress, () -> {
					de.mcaseserver.core.overlay.RegionValues values = de.mcaseserver.core.overlay.OverlayValues
							.compute(folders, region, overlay, limits);
					return values.status() == de.mcaseserver.core.overlay.RegionValues.Status.MISSING ? null
							: de.mcaseserver.core.overlay.OverlayColors.renderRegion(values, overlay, scale);
				});
		Path tmp = exportDir.resolve(exportId + ".png.tmp");
		Path target = exportDir.resolve(exportId + ".png");
		de.mcaseserver.core.image.SelectionImage.Result result;
		boolean done = false;
		try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(tmp));
				OutputStream limited = new LimitedOutputStream(file, maxExportBytes)) {
			result = de.mcaseserver.core.image.SelectionImage.write(concrete, options, base, overlaySource, limited,
					new de.mcaseserver.core.image.SelectionImage.Listener() {
						@Override
						public void progress(int rowsDone, int rowsTotal) {
							progress.update(rowsDone, rowsTotal, "");
						}

						@Override
						public boolean isCancelled() {
							return progress.cancelled();
						}
					});
			if (result.cancelled() || progress.cancelled()) {
				throw new InterruptedException("cancelled");
			}
			done = true;
		} catch (TooLarge e) {
			throw new JobManager.Failure(e.getMessage(), null);
		} finally {
			if (!done) {
				Files.deleteIfExists(tmp);
			}
		}
		Files.writeString(ownerFile(exportId), owner.toString(), StandardCharsets.UTF_8);
		Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
		JsonObject json = new JsonObject();
		json.addProperty("operation", "image");
		json.addProperty("exportId", exportId);
		json.addProperty("dimension", dimension);
		json.addProperty("width", result.plan().width());
		json.addProperty("height", result.plan().height());
		json.addProperty("regionsDrawn", result.regionsDrawn());
		json.addProperty("archiveBytes", Files.size(target));
		json.addProperty("expires", DateTimeFormatter.ISO_INSTANT.format(clock.instant().plus(retention)));
		return json;
	}

	/** Reads one region inside the dimension's read gate (waits while the dimension is being written). */
	private <T> T readGated(String dimension, JobManager.Progress progress, IoSupplier<T> read) throws IOException {
		try {
			if (!gate.enterRead(dimension, progress::cancelled)) {
				return null;
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new java.io.InterruptedIOException("interrupted");
		}
		try {
			return read.get();
		} finally {
			gate.exitRead(dimension);
		}
	}

	@FunctionalInterface
	private interface IoSupplier<T> {
		T get() throws IOException;
	}

	/** The export exceeded {@code limits.maxExportBytes}. */
	private static final class TooLarge extends IOException {
		private static final long serialVersionUID = 1L;

		TooLarge() {
			this("Export größer als limits.maxExportBytes");
		}

		TooLarge(String message) {
			super(message);
		}
	}

	/** Fails the write once more than the allowed bytes were written (export size limit). */
	private static final class LimitedOutputStream extends java.io.FilterOutputStream {
		private final long limit;
		private long written;

		LimitedOutputStream(OutputStream out, long limit) {
			super(out);
			this.limit = limit;
		}

		@Override
		public void write(int b) throws IOException {
			count(1);
			out.write(b);
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			count(len);
			out.write(b, off, len);
		}

		private void count(int bytes) throws IOException {
			written += bytes;
			if (written > limit) {
				throw new TooLarge();
			}
		}
	}

	private JsonObject summary(String exportId, String dimension, ExportOperation.Stats stats) {
		JsonObject json = new JsonObject();
		json.addProperty("operation", "export");
		json.addProperty("exportId", exportId);
		json.addProperty("dimension", dimension);
		json.addProperty("chunks", stats.chunks());
		json.addProperty("files", stats.files());
		json.addProperty("bytes", stats.bytes());
		json.addProperty("problemCount", stats.problemCount());
		JsonArray problems = new JsonArray();
		stats.problems().forEach(problems::add);
		json.add("problems", problems);
		json.addProperty("created", DateTimeFormatter.ISO_INSTANT.format(clock.instant()));
		return json;
	}

	private Response download(Request request) throws BadRequestException {
		String id = request.query("id");
		if (id == null || !EXPORT_ID.matcher(id).matches()) {
			return Response.error(404, "not_found");
		}
		Path zip = exportDir.resolve(id + ".zip");
		Path png = exportDir.resolve(id + ".png");
		boolean image = !Files.isRegularFile(zip, LinkOption.NOFOLLOW_LINKS);
		Path file = image ? png : zip;
		Session session = request.session();
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || expired(file)
				|| !session.account().toString().equals(owner(id))) {
			return Response.error(404, "not_found");
		}
		OpSnapshot.Op op = bridge.ops().get(session.account());
		events.emit("export.download", session.account(), op == null ? "" : op.name(), request.client(),
				session.logTag(), Map.of("exportId", id));
		String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(clock.instant());
		String extension = image ? ".png" : ".zip";
		return Response.file(image ? "image/png" : "application/zip", file)
				.header("Content-Disposition", "attachment; filename=\"mcaseserver-export-" + stamp + extension + "\"")
				.header("Cache-Control", "no-store");
	}

	/** Exports kept per account (archives and images); older ones must expire or be removed first. */
	private static final int MAX_EXPORTS_PER_ACCOUNT = 8;

	private boolean exportQuotaReached(java.util.UUID account) {
		int count = 0;
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(exportDir, "*.owner")) {
			for (Path file : stream) {
				if (account.toString().equals(Files.readString(file, StandardCharsets.UTF_8).trim())) {
					count++;
				}
			}
		} catch (IOException e) {
			return false;
		}
		synchronized (queued) {
			queued.values().removeIf(q -> {
				JobManager.Snapshot job = jobs.get(q.jobId());
				return job == null || job.finished() != null;
			});
			for (Queued q : queued.values()) {
				if (q.owner().equals(account)) {
					count++;
				}
			}
		}
		return count >= MAX_EXPORTS_PER_ACCOUNT;
	}

	private Path ownerFile(String exportId) {
		return exportDir.resolve(exportId + ".owner");
	}

	private String owner(String exportId) {
		try {
			return Files.readString(ownerFile(exportId), StandardCharsets.UTF_8).trim();
		} catch (IOException e) {
			return "";
		}
	}

	private boolean expired(Path file) {
		try {
			return Files.getLastModifiedTime(file).toInstant().isBefore(clock.instant().minus(retention));
		} catch (IOException e) {
			return true;
		}
	}

	/** Deletes expired archives and left-over temp files of interrupted exports. */
	private void purge() {
		if (!Files.isDirectory(exportDir)) {
			return;
		}
		Instant cutoff = clock.instant().minus(retention);
		Instant tmpCutoff = clock.instant().minus(Duration.ofHours(1));
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(exportDir)) {
			for (Path file : stream) {
				String fileName = file.getFileName().toString();
				Instant modified;
				try {
					modified = Files.getLastModifiedTime(file).toInstant();
				} catch (NoSuchFileException e) {
					// Already removed in this pass (the .owner of a purged archive) or by a concurrent purge. Listing
					// order is arbitrary on most file systems, so this must not end the whole pass.
					continue;
				}
				boolean zip = (fileName.endsWith(".zip") || fileName.endsWith(".png")) && modified.isBefore(cutoff);
				if (zip) {
					Files.deleteIfExists(exportDir.resolve(fileName.substring(0, fileName.length() - 4) + ".owner"));
				}
				String base = fileName.endsWith(".owner") ? fileName.substring(0, fileName.length() - ".owner".length()) : "";
				if (fileName.endsWith(".owner") && modified.isBefore(tmpCutoff)
						&& !Files.exists(exportDir.resolve(base + ".zip")) && !Files.exists(exportDir.resolve(base + ".png"))) {
					Files.deleteIfExists(file);
				}
				boolean tmp = (fileName.endsWith(".zip.tmp") || fileName.endsWith(".png.tmp"))
						&& modified.isBefore(tmpCutoff)
						&& !running.contains(fileName.substring(0, fileName.length() - ".zip.tmp".length()));
				if (zip || tmp) {
					Files.deleteIfExists(file);
				}
			}
		} catch (IOException e) {
			// Retried with the next export.
		}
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
}
