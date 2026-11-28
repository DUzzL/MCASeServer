package de.mcaseserver.web.api;

import com.google.gson.JsonObject;
import de.mcaseserver.core.nbt.NbtJson;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.ops.ChunkView;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.web.http.BadRequestException;
import de.mcaseserver.web.http.Request;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.http.Router.Access;
import de.mcaseserver.web.ops.WriteGate;
import de.mcaseserver.web.world.WorldPaths;
import java.io.IOException;

/**
 * Read side of the chunk/NBT editor: the three parts of one chunk (region, entities, poi) as typed JSON plus the
 * hashes the editor sends back when it saves (so a save never overwrites changes it has not seen). Saving is a normal
 * write plan ({@code type: "edit-chunk"} in {@link OpsApi}).
 */
public final class ChunkApi {
	private final WorldPaths paths;
	private final RegionReadLimits limits;
	private final WriteGate gate;

	public ChunkApi(WorldPaths paths, int maxChunkBytes, WriteGate gate) {
		this.paths = paths;
		this.limits = new RegionReadLimits(64L << 20, maxChunkBytes, NbtLimits.DEFAULT);
		this.gate = gate;
	}

	public void register(Router router) {
		router.get("/api/chunk", Access.SESSION, this::chunk);
	}

	private Response chunk(Request request) throws BadRequestException, IOException {
		String dim = request.query("dim");
		Integer cx = request.queryInt("cx", ChunkCoord.MIN, ChunkCoord.MAX);
		Integer cz = request.queryInt("cz", ChunkCoord.MIN, ChunkCoord.MAX);
		if (!paths.hasDimension(dim) || cx == null || cz == null) {
			return Response.error(400, "bad_chunk_request");
		}
		ChunkCoord chunk = new ChunkCoord(cx, cz);
		if (!gate.tryEnterRead(dim)) {
			return Response.error(503, "busy").header("Retry-After", "5");
		}
		ChunkView view;
		try {
			view = ChunkView.load(paths.folders(dim), chunk, limits);
		} finally {
			gate.exitRead(dim);
		}
		JsonObject json = new JsonObject();
		json.addProperty("dimension", dim);
		json.addProperty("cx", cx);
		json.addProperty("cz", cz);
		JsonObject parts = new JsonObject();
		parts.add("region", part(view.region()));
		parts.add("entities", part(view.entities()));
		parts.add("poi", part(view.poi()));
		json.add("parts", parts);
		return Response.json(200, json).header("Cache-Control", "no-store");
	}

	private static JsonObject part(ChunkView.Part part) {
		JsonObject json = new JsonObject();
		json.addProperty("exists", part.exists());
		json.addProperty("hash", part.hash());
		if (part.exists()) {
			json.addProperty("compression", part.compression() == null ? "" : part.compression().name());
			json.addProperty("external", part.external());
			json.addProperty("timestamp", part.timestamp());
		}
		if (part.problem() != null) {
			json.addProperty("problem", part.problem());
		}
		if (part.root() != null) {
			json.add("nbt", NbtJson.toJson(part.root()));
		}
		return json;
	}
}
