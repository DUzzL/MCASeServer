package de.mcaseserver.web.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.overlay.Overlay;
import de.mcaseserver.core.overlay.OverlayFormatException;
import de.mcaseserver.core.overlay.OverlayType;
import de.mcaseserver.core.overlay.OverlayValues;
import de.mcaseserver.core.overlay.RegionValues;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.web.http.BadRequestException;
import de.mcaseserver.web.http.Request;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.http.Router.Access;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.tiles.TileService;
import de.mcaseserver.web.world.WorldPaths;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * Overlays (MCA Selector "Overlays"): per-chunk values drawn as colored tiles over the map, and the raw values of a
 * region for tooltips. Overlay definitions live in the browser; every request carries the full definition.
 */
public final class OverlayApi {
	private final WorldPaths paths;
	private final TileService tiles;
	private final RegionReadLimits limits;
	private final WriteGate gate;

	public OverlayApi(WorldPaths paths, TileService tiles, int maxChunkBytes, WriteGate gate) {
		this.paths = paths;
		this.tiles = tiles;
		this.limits = new RegionReadLimits(64L << 20, maxChunkBytes, NbtLimits.DEFAULT);
		this.gate = gate;
	}

	public void register(Router router) {
		router.get("/api/overlay", Access.SESSION, this::tile);
		router.get("/api/overlay/values", Access.SESSION, this::values);
	}

	/** Overlay from query parameters type, min, max, minHue, maxHue, data, zone; throws for invalid definitions. */
	static Overlay overlayOf(Request request) throws BadRequestException {
		String typeName = request.query("type");
		OverlayType type = typeName == null ? null : OverlayType.lookup(typeName);
		if (type == null) {
			throw new BadRequestException("bad_overlay");
		}
		float minHue = hue(request.query("minHue"), Overlay.DEFAULT_MIN_HUE);
		float maxHue = hue(request.query("maxHue"), Overlay.DEFAULT_MAX_HUE);
		ZoneId zone = ZoneOffset.UTC;
		String zoneText = request.query("zone");
		if (zoneText != null) {
			try {
				zone = ZoneId.of(zoneText);
			} catch (RuntimeException e) {
				throw new BadRequestException("bad_overlay");
			}
		}
		try {
			Overlay overlay = Overlay.parse(type, true, request.query("min"), request.query("max"), minHue, maxHue,
					request.query("data"), zone);
			if (!overlay.isValid()) {
				throw new BadRequestException("bad_overlay");
			}
			return overlay;
		} catch (OverlayFormatException e) {
			throw new BadRequestException("bad_overlay");
		}
	}

	private static float hue(String text, float fallback) throws BadRequestException {
		if (text == null) {
			return fallback;
		}
		try {
			float value = Float.parseFloat(text);
			if (!Float.isFinite(value) || value < 0 || value > 1) {
				throw new BadRequestException("bad_overlay");
			}
			return value;
		} catch (NumberFormatException e) {
			throw new BadRequestException("bad_overlay");
		}
	}

	/** Canonical text of a request's overlay definition, used as cache key. */
	private static String key(Request request) throws BadRequestException {
		StringBuilder key = new StringBuilder();
		for (String name : new String[] {"type", "min", "max", "minHue", "maxHue", "data", "zone"}) {
			String value = request.query(name);
			key.append(name).append('=').append(value == null ? "" : value.replace("|", "%7C")).append(';');
		}
		return key.toString();
	}

	private Response tile(Request request) throws Exception {
		try {
			String dim = request.query("dim");
			Integer x = request.queryInt("x", -RegionFormat.MAX_REGION_COORD, RegionFormat.MAX_REGION_COORD);
			Integer z = request.queryInt("z", -RegionFormat.MAX_REGION_COORD, RegionFormat.MAX_REGION_COORD);
			Integer scale = request.queryInt("scale", 1, 16);
			if (!paths.hasDimension(dim) || x == null || z == null || scale == null || Integer.bitCount(scale) != 1) {
				return Response.error(400, "bad_overlay");
			}
			TileService.Tile tile = tiles.overlay(dim, x, z, scale, overlayOf(request), key(request));
			return switch (tile) {
				case TileService.Tile.Absent absent -> new Response(204, null, new byte[0]);
				case TileService.Tile.Busy busy -> Response.error(503, "busy").header("Retry-After", "2");
				case TileService.Tile.Failed failed -> Response.error(500, "render_failed");
				case TileService.Tile.Png png -> png.etag().equals(request.header("if-none-match"))
						? new Response(304, null, new byte[0]).header("ETag", png.etag())
								.header("Cache-Control", "private, no-cache")
						: new Response(200, "image/png", png.bytes()).header("ETag", png.etag())
								.header("Cache-Control", "private, no-cache");
			};
		} catch (BadRequestException e) {
			return Response.error(400, "bad_overlay");
		}
	}

	/** Values of one region: {@code values} has 1024 entries (index x + z * 32), null where a chunk has no value. */
	private Response values(Request request) throws Exception {
		Overlay overlay;
		String dim;
		Integer x;
		Integer z;
		try {
			dim = request.query("dim");
			x = request.queryInt("x", -RegionFormat.MAX_REGION_COORD, RegionFormat.MAX_REGION_COORD);
			z = request.queryInt("z", -RegionFormat.MAX_REGION_COORD, RegionFormat.MAX_REGION_COORD);
			overlay = overlayOf(request);
		} catch (BadRequestException e) {
			return Response.error(400, "bad_overlay");
		}
		if (!paths.hasDimension(dim) || x == null || z == null) {
			return Response.error(400, "bad_overlay");
		}
		if (!gate.tryEnterRead(dim)) {
			return Response.error(503, "busy").header("Retry-After", "5");
		}
		RegionValues values;
		try {
			values = OverlayValues.compute(paths.folders(dim), new RegionCoord(x, z), overlay, limits);
		} finally {
			gate.exitRead(dim);
		}
		JsonArray list = new JsonArray();
		for (int i = 0; i < 1024; i++) {
			if (values.hasValue(i)) {
				list.add(Long.toString(values.value(i)));
			} else {
				list.add(JsonNull.INSTANCE);
			}
		}
		JsonObject json = new JsonObject();
		json.addProperty("status", values.status().name().toLowerCase(java.util.Locale.ROOT));
		json.add("values", list);
		json.addProperty("unreadable", values.unreadable());
		json.addProperty("unsupported", values.unsupported());
		return Response.json(200, json).header("Cache-Control", "no-store");
	}
}
