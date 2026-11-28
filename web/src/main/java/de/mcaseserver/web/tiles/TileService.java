package de.mcaseserver.web.tiles;

import de.mcaseserver.core.image.PngEncoder;
import de.mcaseserver.core.overlay.Overlay;
import de.mcaseserver.core.overlay.OverlayColors;
import de.mcaseserver.core.overlay.OverlayValues;
import de.mcaseserver.core.overlay.RegionValues;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionHeader;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.render.RegionRenderer;
import de.mcaseserver.core.render.RenderResult;
import de.mcaseserver.core.render.RenderSettings;
import de.mcaseserver.web.world.WorldPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Renders and caches map tiles. Rendering runs on a small pool of low-priority daemon threads with a bounded queue,
 * identical concurrent requests share one rendering, and work pauses while the server's tick time is above the
 * configured threshold (short spikes only: once the load has stayed high for the whole pause cap, tiles are rendered
 * anyway, at low priority). Files are read live (never flushed per tile); the cache key contains size and modification
 * time of the source file, so tiles refresh when the server rewrites a region.
 */
public final class TileService implements AutoCloseable {
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");
	/** Bumped whenever rendering output changes, so cached tiles of older versions are never served. */
	private static final String RENDERER_VERSION = "r2";
	private static final long WAIT_FOR_RENDER_MS = 20_000;
	private static final long MAX_LOAD_PAUSE_NANOS = TimeUnit.SECONDS.toNanos(10);
	private static final long FAILURE_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
	private static final int LOD_GROUP = 8;

	/** Outcome of a tile request. */
	public sealed interface Tile {
		/** PNG bytes (shared with the cache, read-only) plus a strong ETag. */
		@SuppressWarnings("ArrayRecordComponent")
		record Png(byte[] bytes, String etag) implements Tile {
		}

		/** No region file here. */
		record Absent() implements Tile {
		}

		/** Overloaded; the client should retry later. */
		record Busy() implements Tile {
		}

		/** Rendering failed (unreadable file, renderer error); logged on the server. */
		record Failed() implements Tile {
		}
	}

	private final WorldPaths paths;
	private final RegionRenderer renderer;
	private final RegionReadLimits limits;
	private final DoubleSupplier tickMillis;
	private final double pauseAboveMspt;
	private final ThreadPoolExecutor pool;
	private final ConcurrentHashMap<String, CompletableFuture<byte[]>> inFlight = new ConcurrentHashMap<>();
	private final MemoryCache memory;
	private final de.mcaseserver.web.ops.WriteGate gate;
	/** Since when the server load has been above the threshold without a break, or {@link Long#MIN_VALUE}. */
	private final AtomicLong highLoadSince = new AtomicLong(Long.MIN_VALUE);
	private final AtomicLong nextFailureLog = new AtomicLong(System.nanoTime());
	private final AtomicInteger suppressedFailures = new AtomicInteger();

	public TileService(WorldPaths paths, RegionRenderer renderer, int threads, long memoryCacheBytes, int maxChunkBytes,
			DoubleSupplier tickMillis, double pauseAboveMspt) {
		this(paths, renderer, threads, memoryCacheBytes, maxChunkBytes, tickMillis, pauseAboveMspt,
				new de.mcaseserver.web.ops.WriteGate());
	}

	/**
	 * Creates the service.
	 *
	 * @param gate tiles of a dimension that is being written answer "busy" instead of reading its files
	 */
	public TileService(WorldPaths paths, RegionRenderer renderer, int threads, long memoryCacheBytes, int maxChunkBytes,
			DoubleSupplier tickMillis, double pauseAboveMspt, de.mcaseserver.web.ops.WriteGate gate) {
		this.gate = gate;
		this.paths = paths;
		this.renderer = renderer;
		this.limits = new RegionReadLimits(64L << 20, maxChunkBytes, NbtLimits.DEFAULT);
		this.tickMillis = tickMillis;
		this.pauseAboveMspt = pauseAboveMspt;
		AtomicInteger counter = new AtomicInteger();
		this.pool = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128), r -> {
			Thread thread = new Thread(r, "mcase-tiles-" + counter.incrementAndGet());
			thread.setDaemon(true);
			// A hint only; the real protection is the bounded pool and the tick-time pause.
			setLowPriority(thread);
			return thread;
		}, new ThreadPoolExecutor.AbortPolicy());
		this.pool.allowCoreThreadTimeOut(true);
		this.memory = new MemoryCache(memoryCacheBytes);
	}

	/** One region image at 1/scale size (scale 1, 2, 4, 8 or 16). */
	public Tile region(String dimension, int x, int z, int scale, RenderSettings settings) {
		Path file = paths.regionFile(dimension, WorldPaths.Kind.REGION, x, z);
		if (file == null) {
			return new Tile.Absent();
		}
		BasicFileAttributes attributes = stat(file);
		if (attributes == null) {
			return new Tile.Absent();
		}
		String key = String.join("|", RENDERER_VERSION, "region", dimension, Integer.toString(x), Integer.toString(z),
				Integer.toString(scale), settingsKey(settings), Long.toString(attributes.size()),
				Long.toString(attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS)));
		return cachedOrRender(dimension, key, true, () -> renderRegion(file, settings, scale));
	}

	/**
	 * Low-detail overview of an 8x8 group of regions: one pixel per chunk that exists according to the region headers.
	 * Group coordinates are region coordinates divided by 8 (floor).
	 */
	public Tile overview(String dimension, int groupX, int groupZ) {
		StringBuilder key = new StringBuilder(RENDERER_VERSION).append("|lod|").append(dimension).append('|')
				.append(groupX).append('|').append(groupZ);
		Path[] files = new Path[LOD_GROUP * LOD_GROUP];
		boolean any = false;
		for (int dz = 0; dz < LOD_GROUP; dz++) {
			for (int dx = 0; dx < LOD_GROUP; dx++) {
				long rx = (long) groupX * LOD_GROUP + dx;
				long rz = (long) groupZ * LOD_GROUP + dz;
				if (rx != (int) rx || rz != (int) rz) {
					return new Tile.Absent();
				}
				Path file = paths.regionFile(dimension, WorldPaths.Kind.REGION, (int) rx, (int) rz);
				BasicFileAttributes attributes = file == null ? null : stat(file);
				if (attributes != null) {
					files[dz * LOD_GROUP + dx] = file;
					any = true;
					key.append('|').append(dx).append(',').append(dz).append(':').append(attributes.size()).append(':')
							.append(attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS));
				}
			}
		}
		if (!any) {
			return new Tile.Absent();
		}
		// Only the 8 KiB headers are read: cheap enough to never wait for the server load.
		return cachedOrRender(dimension, key.toString(), false, () -> renderOverview(files));
	}

	/**
	 * An overlay tile (MCA Selector overlay: one colored square per chunk) for a region, as large as the region tile at
	 * the same scale. {@code overlayKey} must identify the overlay settings completely.
	 */
	public Tile overlay(String dimension, int x, int z, int scale, Overlay overlay, String overlayKey) {
		StringBuilder key = new StringBuilder(RENDERER_VERSION).append("|overlay|").append(dimension).append('|')
				.append(x).append('|').append(z).append('|').append(scale).append('|').append(overlayKey);
		boolean any = false;
		for (WorldPaths.Kind kind : WorldPaths.Kind.values()) {
			Path file = paths.regionFile(dimension, kind, x, z);
			BasicFileAttributes attributes = file == null ? null : stat(file);
			if (attributes != null) {
				any = true;
				key.append('|').append(kind.folder()).append(':').append(attributes.size()).append(':')
						.append(attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS));
			}
		}
		if (!any) {
			return new Tile.Absent();
		}
		RegionCoord region = new RegionCoord(x, z);
		return cachedOrRender(dimension, key.toString(), true, () -> {
			RegionValues values = OverlayValues.compute(paths.folders(dimension), region, overlay, limits);
			if (values.status() == RegionValues.Status.MISSING || values.valueCount() == 0) {
				return null;
			}
			int size = OverlayColors.regionPixels(scale);
			return PngEncoder.encode(OverlayColors.renderRegion(values, overlay, scale), size, size);
		});
	}

	private Tile cachedOrRender(String dimension, String key, boolean heavy, RenderTask task) {
		byte[] cached = memory.get(key);
		String etag = etag(key);
		if (cached != null) {
			return new Tile.Png(cached, etag);
		}
		if (gate.writing(dimension)) {
			return new Tile.Busy();
		}
		CompletableFuture<byte[]> future = inFlight.computeIfAbsent(key, k -> {
			CompletableFuture<byte[]> f = new CompletableFuture<>();
			try {
				pool.execute(() -> {
					try {
						if (heavy) {
							waitForServerLoad();
						}
						if (!gate.tryEnterRead(dimension)) {
							throw new WriteInProgressException();
						}
						try {
							f.complete(task.render());
						} finally {
							gate.exitRead(dimension);
						}
					} catch (Throwable t) {
						f.completeExceptionally(t);
					}
				});
			} catch (RejectedExecutionException e) {
				f.completeExceptionally(e);
			}
			return f;
		});
		try {
			byte[] png = future.get(WAIT_FOR_RENDER_MS, TimeUnit.MILLISECONDS);
			if (png == null) {
				return new Tile.Absent();
			}
			memory.put(key, png);
			return new Tile.Png(png, etag);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return new Tile.Busy();
		} catch (TimeoutException e) {
			return new Tile.Busy();
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof RejectedExecutionException || cause instanceof WriteInProgressException) {
				return new Tile.Busy();
			}
			// Answering "busy" here would make the client retry forever while nothing is ever logged.
			logFailure(key, cause);
			return new Tile.Failed();
		} finally {
			if (future.isDone()) {
				inFlight.remove(key, future);
			}
		}
	}

	@FunctionalInterface
	private interface RenderTask {
		byte[] render() throws IOException;
	}

	private byte[] renderRegion(Path file, RenderSettings settings, int scale) throws IOException {
		try (RegionFileReader reader = RegionFileReader.open(file, limits)) {
			RenderResult result = renderer.render(reader::read, settings, scale);
			if (!result.corruptedChunks().isEmpty()) {
				// The server may have been writing this region; render once more before reporting corruption.
				pause(200);
				try (RegionFileReader again = RegionFileReader.open(file, limits)) {
					result = renderer.render(again::read, settings, scale);
				}
			}
			return PngEncoder.encode(result.pixels(), result.size(), result.size());
		} catch (NoSuchFileException e) {
			return null;
		}
	}

	private byte[] renderOverview(Path[] files) throws IOException {
		int size = LOD_GROUP * 32;
		int[] pixels = new int[size * size];
		for (int i = 0; i < files.length; i++) {
			if (files[i] == null) {
				continue;
			}
			RegionHeader header;
			try (RegionFileReader reader = RegionFileReader.open(files[i], limits)) {
				header = reader.header();
			} catch (NoSuchFileException e) {
				continue;
			}
			int[] lod = RegionRenderer.renderHeaderOnly(header);
			int ox = (i % LOD_GROUP) * 32;
			int oz = (i / LOD_GROUP) * 32;
			for (int row = 0; row < 32; row++) {
				System.arraycopy(lod, row * 32, pixels, (oz + row) * size + ox, 32);
			}
		}
		return PngEncoder.encode(pixels, size, size);
	}

	/**
	 * Waits out a load spike, at most {@link #MAX_LOAD_PAUSE_NANOS}. If the load has already been high for that long
	 * (a busy modded server can stay above the threshold permanently), it does not wait at all: pausing every queued
	 * tile again would only starve the map (each one timing out as busy) without helping the server.
	 */
	private void waitForServerLoad() {
		long start = System.nanoTime();
		while (tickMillis.getAsDouble() > pauseAboveMspt) {
			long now = System.nanoTime();
			highLoadSince.compareAndSet(Long.MIN_VALUE, now);
			long since = highLoadSince.get();
			if ((since != Long.MIN_VALUE && now - since >= MAX_LOAD_PAUSE_NANOS) || now - start >= MAX_LOAD_PAUSE_NANOS) {
				return;
			}
			pause(250);
		}
		highLoadSince.set(Long.MIN_VALUE);
	}

	/** Logs render failures, at most one message per interval (a broken file is requested again and again). */
	private void logFailure(String key, Throwable cause) {
		long now = System.nanoTime();
		long next = nextFailureLog.get();
		if (now - next >= 0 && nextFailureLog.compareAndSet(next, now + FAILURE_LOG_INTERVAL_NANOS)) {
			int suppressed = suppressedFailures.getAndSet(0);
			LOGGER.warn("MCASeServer: map tile could not be rendered ({}){}", key,
					suppressed == 0 ? "" : "; " + suppressed + " further failure(s) not logged", cause);
		} else {
			suppressedFailures.incrementAndGet();
		}
	}

	/** A write holds the dimension; the tile is retried later. */
	private static final class WriteInProgressException extends IOException {
		private static final long serialVersionUID = 1L;

		WriteInProgressException() {
			super("dimension is being written");
		}
	}

	@SuppressWarnings("ThreadPriorityCheck")
	private static void setLowPriority(Thread thread) {
		thread.setPriority(Thread.MIN_PRIORITY);
	}

	private static void pause(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static BasicFileAttributes stat(Path file) {
		try {
			BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
			return attributes.isRegularFile() ? attributes : null;
		} catch (IOException e) {
			return null;
		}
	}

	private static String settingsKey(RenderSettings s) {
		return s.renderHeight() + "," + s.shade() + "," + s.shadeWater() + "," + s.shadeAltitude() + ","
				+ s.renderCaves() + "," + s.renderLayerOnly();
	}

	private static String etag(String key) {
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
			return "\"" + HexFormat.of().formatHex(hash, 0, 12) + "\"";
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Invalidates all cached tiles (after world writes). */
	public void invalidateAll() {
		memory.clear();
	}

	@Override
	public void close() {
		pool.shutdownNow();
	}

	/** LRU cache bounded by total bytes. */
	private static final class MemoryCache {
		private final long maxBytes;
		private long bytes;
		private final LinkedHashMap<String, byte[]> map = new LinkedHashMap<>(256, 0.75f, true);

		MemoryCache(long maxBytes) {
			this.maxBytes = maxBytes;
		}

		synchronized byte[] get(String key) {
			return map.get(key);
		}

		synchronized void put(String key, byte[] value) {
			if (value.length > maxBytes / 4) {
				return;
			}
			byte[] previous = map.put(key, value);
			bytes += value.length - (previous == null ? 0 : previous.length);
			var it = map.entrySet().iterator();
			while (bytes > maxBytes && it.hasNext()) {
				Map.Entry<String, byte[]> eldest = it.next();
				bytes -= eldest.getValue().length;
				it.remove();
			}
		}

		synchronized void clear() {
			map.clear();
			bytes = 0;
		}
	}
}
