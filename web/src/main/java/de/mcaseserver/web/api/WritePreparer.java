package de.mcaseserver.web.api;

import com.google.gson.JsonObject;
import de.mcaseserver.core.change.ChangeParseException;
import de.mcaseserver.core.change.ChangeParser;
import de.mcaseserver.core.change.Changes;
import de.mcaseserver.core.chunk.SectionRange;
import de.mcaseserver.core.filter.ParseOptions;
import de.mcaseserver.core.ops.ChangeOperation;
import de.mcaseserver.core.ops.ChunkEditOperation;
import de.mcaseserver.core.ops.DefragmentOperation;
import de.mcaseserver.core.ops.DeleteOperation;
import de.mcaseserver.core.ops.ImportOperation;
import de.mcaseserver.core.ops.ImportOptions;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.ops.SwapOperation;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.ops.RegionOperation;
import de.mcaseserver.web.ops.SelectionCodec;
import de.mcaseserver.web.ops.WritePlan;
import de.mcaseserver.web.world.WorldPaths;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Turns a write request (plan body) into what {@link WritePlan#compute} needs. Shared by the panel's plan endpoint and
 * by writes applied at the next server start, so both plan exactly the same way.
 */
final class WritePreparer {
	/** The request cannot be planned; {@code code} is the API error code. */
	static final class Rejected extends Exception {
		private static final long serialVersionUID = 1L;
		private final String code;

		Rejected(String code) {
			super(code);
			this.code = code;
		}

		String code() {
			return code;
		}
	}

	/** Deferred unit list; computed in the plan job because it may list or read files. */
	@FunctionalInterface
	interface PlanSpecs {
		List<WritePlan.UnitSpec> get() throws IOException;
	}

	/**
	 * A prepared request.
	 *
	 * @param readDimension second dimension read by the units (import source) or null
	 * @param pinnedUpload  upload used as import source or null (such writes cannot wait for a restart)
	 */
	record Prepared(String description, Supplier<RegionOperation> factory, PlanSpecs specs, String readDimension,
			String pinnedUpload, Map<String, String> audit) {
	}

	private final WorldPaths paths;
	private final RegionReadLimits limits;
	private final SelectionInput selections;
	private final Function<UUID, Function<String, RegionFolders>> uploads;

	/**
	 * Creates a preparer.
	 *
	 * @param uploads resolves an upload id to its folders for an account, or null if uploads are unavailable
	 */
	WritePreparer(WorldPaths paths, RegionReadLimits limits, SelectionInput selections,
			Function<UUID, Function<String, RegionFolders>> uploads) {
		this.paths = paths;
		this.limits = limits;
		this.selections = selections;
		this.uploads = uploads;
	}

	Prepared prepare(String type, String dimension, JsonBody body, UUID account) throws Rejected, JsonBody.Malformed {
		return prepare(type, dimension, body, account, null);
	}

	/**
	 * Prepares a request.
	 *
	 * @param scripts engine for Groovy fields, or null to refuse them ("scripts disabled")
	 */
	Prepared prepare(String type, String dimension, JsonBody body, UUID account,
			de.mcaseserver.core.script.ScriptEngine scripts) throws Rejected, JsonBody.Malformed {
		RegionFolders folders = paths.folders(dimension);
		String description;
		Supplier<RegionOperation> factory;
		PlanSpecs specs;
		String readDimension = null;
		String pinnedUpload = null;
		Map<String, String> auditDetails = new HashMap<>();
		try {
			switch (type) {
				case "delete" -> {
					// Used for writes applied at the next server start (the panel's immediate delete uses DeletePlan).
					Selection selection = selectionOf(body, "selection", account);
					description = "Chunks löschen";
					factory = () -> new DeleteOperation(folders, limits)::changesFor;
					specs = () -> selectionSpecs(selection, dimension);
				}
				case "change" -> {
					String text = body.string("fields", ChangeParser.MAX_LENGTH_WITH_SCRIPTS);
					if (text == null) {
						throw new Rejected("bad_ops_request");
					}
					Changes changes;
					try {
						changes = ChangeParser.parse(text, ParseOptions.defaults().registries(), scripts);
					} catch (ChangeParseException e) {
						if (ScriptAccess.isScriptRefusal(e.detail())) {
							throw new Rejected(ScriptAccess.STEP_UP);
						}
						throw e;
					}
					if (changes.usesScripts()) {
						auditDetails.put("scripts", "true");
					}
					boolean force = body.bool("force");
					Selection selection = selectionOf(body, "selection", account);
					description = "Felder ändern";
					factory = () -> new ChangeOperation(folders, limits, changes, force)::changesFor;
					specs = () -> selectionSpecs(selection, dimension);
					auditDetails.put("fields", changes.toString());
					auditDetails.put("force", Boolean.toString(force));
				}
				case "defragment" -> {
					Selection selection = selectionOf(body, "selection", account);
					description = "Regionen defragmentieren";
					factory = () -> new DefragmentOperation(folders, limits)::changesFor;
					specs = () -> selectionSpecs(selection, dimension);
				}
				case "swap" -> {
										Integer ax = body.integer("ax", ChunkCoord.MIN, ChunkCoord.MAX);
					Integer az = body.integer("az", ChunkCoord.MIN, ChunkCoord.MAX);
					Integer bx = body.integer("bx", ChunkCoord.MIN, ChunkCoord.MAX);
					Integer bz = body.integer("bz", ChunkCoord.MIN, ChunkCoord.MAX);
					if (ax == null || az == null || bx == null || bz == null || (ax.equals(bx) && az.equals(bz))) {
						throw new Rejected("bad_ops_request");
					}
					ChunkCoord a = new ChunkCoord(ax, az);
					ChunkCoord b = new ChunkCoord(bx, bz);
					description = "Chunks tauschen";
					factory = () -> (anchor, chunks) -> new SwapOperation(folders, a, b, limits).changes();
					Set<RegionCoord> touched = new SwapOperation(folders, a, b, limits).regions();
					specs = () -> List.of(new WritePlan.UnitSpec(a.region(), touched, null));
					auditDetails.put("a", ax + "," + az);
					auditDetails.put("b", bx + "," + bz);
				}
				case "import" -> {
					String sourceDimension = body.string("sourceDimension", 128);
					String sourceUpload = body.string("sourceUpload", 64);
					RegionFolders source;
					if (sourceUpload != null) {
						source = uploads == null ? null : uploads.apply(account).apply(sourceUpload);
						sourceDimension = "upload:" + sourceUpload;
					} else if (paths.hasDimension(sourceDimension) && !sourceDimension.equals(dimension)) {
						// Same-folder imports would read chunks that earlier units already changed.
						source = paths.folders(sourceDimension);
					} else {
						source = null;
					}
					if (source == null) {
						throw new Rejected("bad_import_source");
					}
					ImportOptions options = importOptions(body, account);
					description = "Chunks importieren";
					factory = () -> {
						ImportOperation op = new ImportOperation(source, folders, options, limits);
						return (anchor, chunks) -> op.changesFor(anchor);
					};
					specs = () -> {
						List<WritePlan.UnitSpec> list = new ArrayList<>();
						for (RegionCoord target : new ImportOperation(source, folders, options, limits).targetRegions()) {
							list.add(new WritePlan.UnitSpec(target, Set.of(target), null,
									new WritePlan.Source(source, sourceRegionsFor(target, options))));
						}
						return list;
					};
					readDimension = sourceUpload == null ? sourceDimension : null;
					pinnedUpload = sourceUpload;
					auditDetails.put("source", sourceDimension);
					auditDetails.put("offset", options.offsetX() + "," + options.offsetY() + "," + options.offsetZ());
					auditDetails.put("overwrite", Boolean.toString(options.overwrite()));
				}
				case "edit-chunk" -> {
										Integer cx = body.integer("cx", ChunkCoord.MIN, ChunkCoord.MAX);
					Integer cz = body.integer("cz", ChunkCoord.MIN, ChunkCoord.MAX);
					com.google.gson.JsonObject hashes = body.object("hashes");
					if (cx == null || cz == null || hashes == null) {
						throw new Rejected("bad_ops_request");
					}
					ChunkCoord chunk = new ChunkCoord(cx, cz);
					String[] expected = new String[3];
					ChunkEditOperation.PartEdit[] edits = new ChunkEditOperation.PartEdit[3];
					String[] names = {"region", "entities", "poi"};
					StringBuilder changed = new StringBuilder();
					for (int i = 0; i < 3; i++) {
						expected[i] = hashes.has(names[i]) && hashes.get(names[i]).isJsonPrimitive()
								? hashes.get(names[i]).getAsString() : null;
						edits[i] = partEdit(body.object(names[i]));
						if (expected[i] == null || expected[i].length() > 80 || edits[i] == null) {
							throw new Rejected("bad_ops_request");
						}
						if (edits[i].kind() != ChunkEditOperation.Kind.KEEP) {
							changed.append(changed.isEmpty() ? "" : ",").append(names[i]).append(':')
									.append(edits[i].kind().name().toLowerCase(java.util.Locale.ROOT));
						}
					}
					if (changed.isEmpty()) {
						throw new Rejected("nothing_to_change");
					}
					description = "Chunk bearbeiten";
					factory = () -> {
						ChunkEditOperation op = new ChunkEditOperation(folders, limits, chunk, edits[0], edits[1],
								edits[2], expected);
						return (anchor, chunks) -> op.changesFor(anchor);
					};
					RegionCoord region = chunk.region();
					specs = () -> List.of(new WritePlan.UnitSpec(region, Set.of(region), null));
					auditDetails.put("chunk", cx + "," + cz);
					auditDetails.put("parts", changed.toString());
				}
				default -> {
					throw new Rejected("bad_ops_request");
				}
			}
		} catch (de.mcaseserver.core.nbt.NbtJsonException e) {
			throw new Rejected("bad_nbt");
		} catch (ChangeParseException e) {
			throw new Rejected("bad_fields");
		} catch (SelectionCodec.InvalidSelection e) {
			throw new Rejected("bad_selection");
		} catch (EmptySelection e) {
			throw new Rejected("empty_selection");
		} catch (IllegalArgumentException e) {
			throw new Rejected("bad_ops_request");
		}
		return new Prepared(description, factory, specs, readDimension, pinnedUpload, auditDetails);
	}

	/** Source region coordinates whose chunks can land in the target region (at most 2 x 2 with an offset). */
	private static Set<RegionCoord> sourceRegionsFor(RegionCoord target, ImportOptions options) {
		Set<RegionCoord> regions = new java.util.TreeSet<>();
		long minX = (long) target.x() * 32 - options.offsetX();
		long minZ = (long) target.z() * 32 - options.offsetZ();
		for (long cx : new long[] {minX, minX + 31}) {
			for (long cz : new long[] {minZ, minZ + 31}) {
				int rx = (int) Math.floorDiv(cx, 32L);
				int rz = (int) Math.floorDiv(cz, 32L);
				RegionCoord region = new RegionCoord(rx, rz);
				if (region.isInWorld()) {
					regions.add(region);
				}
			}
		}
		return regions;
	}

	/**
	 * One part of an edit-chunk request: {"kind": "keep"|"replace"|"delete", "nbt": typed JSON (as a string, because
	 * the request body itself allows little nesting) for replace}.
	 */
	private static ChunkEditOperation.PartEdit partEdit(com.google.gson.JsonObject json)
			throws de.mcaseserver.core.nbt.NbtJsonException, JsonBody.Malformed {
		if (json == null || !json.has("kind") || !json.get("kind").isJsonPrimitive()) {
			return null;
		}
		return switch (json.get("kind").getAsString()) {
			case "keep" -> new ChunkEditOperation.PartEdit(ChunkEditOperation.Kind.KEEP, null);
			case "delete" -> new ChunkEditOperation.PartEdit(ChunkEditOperation.Kind.DELETE, null);
			case "replace" -> json.has("nbt") && json.get("nbt").isJsonPrimitive()
					? new ChunkEditOperation.PartEdit(ChunkEditOperation.Kind.REPLACE,
							de.mcaseserver.core.nbt.NbtJson.compoundFromJson(JsonBody.parseDeep(json.get("nbt").getAsString()),
									de.mcaseserver.core.nbt.NbtJson.Limits.DEFAULT))
					: null;
			default -> null;
		};
	}


	private Selection selectionOf(JsonBody body, String field, UUID account) throws SelectionCodec.InvalidSelection {
		Selection selection = selections.read(body, field, account);
		if (selection.isEmpty()) {
			throw new EmptySelection();
		}
		return selection;
	}

	/** The request named an empty selection (answered with {@code empty_selection}). */
	private static final class EmptySelection extends IllegalArgumentException {
		private static final long serialVersionUID = 1L;
	}

	/** One unit per region coordinate that holds selected chunks and exists on disk. */
	private List<WritePlan.UnitSpec> selectionSpecs(Selection selection, String dimension) throws IOException {
		Set<RegionCoord> existing = existingRegions(dimension);
		Selection concrete = selection.materialize(existing);
		List<WritePlan.UnitSpec> specs = new ArrayList<>();
		for (RegionCoord region : concrete.storedRegions()) {
			if (existing.contains(region)) {
				specs.add(new WritePlan.UnitSpec(region, Set.of(region), concrete.storedChunks(region).immutableCopy()));
			}
		}
		return specs;
	}

	private ImportOptions importOptions(JsonBody body, UUID account) throws SelectionCodec.InvalidSelection {
		int max = ImportOptions.MAX_OFFSET_CHUNKS;
		int maxY = ImportOptions.MAX_OFFSET_SECTIONS;
		Integer x = body.has("offsetX") ? body.integer("offsetX", -max, max) : Integer.valueOf(0);
		Integer z = body.has("offsetZ") ? body.integer("offsetZ", -max, max) : Integer.valueOf(0);
		Integer y = body.has("offsetY") ? body.integer("offsetY", -maxY, maxY) : Integer.valueOf(0);
		if (x == null || z == null || y == null) {
			throw new IllegalArgumentException("offset out of range");
		}
		Selection target = body.has("targetSelection") ? selectionOf(body, "targetSelection", account) : null;
		Selection source = body.has("sourceSelection") ? selectionOf(body, "sourceSelection", account) : null;
		String sections = body.string("sections", 1024);
		List<SectionRange> ranges = sections == null || sections.isBlank() ? null : SectionRange.parseList(sections);
		return new ImportOptions(x, z, y, body.bool("overwrite"), target == null ? null : target::selectedChunks,
				source == null ? null : source::selectedChunks, ranges);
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
