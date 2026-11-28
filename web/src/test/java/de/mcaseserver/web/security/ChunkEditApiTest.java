package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.EXECUTE;
import static de.mcaseserver.web.security.ApiHarness.PLAN;
import static de.mcaseserver.web.security.ApiHarness.planBody;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NbtJson;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFileWriter.Slot;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.web.api.ChunkApi;
import de.mcaseserver.web.ops.RegionWrite;
import de.mcaseserver.web.ops.WorldWrite;
import de.mcaseserver.web.security.SecurityHarness.Event;
import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.testsupport.ChunkRegions;
import de.mcaseserver.web.testsupport.RegionFiles;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The {@code edit-chunk} write plan of the chunk editor, end to end: load a chunk with {@code GET /api/chunk}, send
 * the edited typed JSON with the hashes, plan, execute through the fake maintenance bridge, read the files back.
 *
 * <p>Nether: r.0.0 chunks x 0..5 (region, entities and poi, marker 1000 + index), r.1.0 chunks x 32..34.
 */
@Timeout(180)
class ChunkEditApiTest {
	private static final int DV = ChunkRegions.DV_26_3;
	private static final String[] PARTS = {"region", "entities", "poi"};

	@TempDir
	Path dir;
	ApiHarness a;

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, 1L << 30);
		new ChunkApi(a.w.paths, 32 << 20, a.gate).register(a.h.router);
		ChunkRegions.write(a.dimDir, 0, 0, DV, 1000, 0, 1, 2, 3, 4, 5);
		ChunkRegions.write(a.dimDir, 1, 0, DV, 2000, 0, 1, 2);
	}

	@AfterEach
	void tearDown() {
		a.close();
	}

	// ------------------------------------------------------------------ helpers

	/** The whole response of {@code GET /api/chunk} in the nether (deeply nested JSON is allowed). */
	private JsonObject loaded(int cx, int cz) {
		Result r = a.h.getQ(a.alice, "/api/chunk?dim=" + DIM + "&cx=" + cx + "&cz=" + cz);
		assertEquals(200, r.status(), r.toString());
		return ChunkTestJson.parseDeep(r.bodyText());
	}

	private static JsonObject partOf(JsonObject chunk, String part) {
		return chunk.getAsJsonObject("parts").getAsJsonObject(part);
	}

	private static CompoundTag rootOf(JsonObject chunk, String part) {
		return ChunkTestJson.compound(partOf(chunk, part).getAsJsonObject("nbt"));
	}

	private static JsonObject keep() {
		JsonObject json = new JsonObject();
		json.addProperty("kind", "keep");
		return json;
	}

	private static JsonObject delete() {
		JsonObject json = new JsonObject();
		json.addProperty("kind", "delete");
		return json;
	}

	/** Replace with the typed JSON of a root, sent as a string like the editor does. */
	private static JsonObject replace(CompoundTag root) {
		JsonObject json = new JsonObject();
		json.addProperty("kind", "replace");
		json.addProperty("nbt", NbtJson.toJson(root).toString());
		return json;
	}

	private static JsonObject replaceText(String nbt) {
		JsonObject json = new JsonObject();
		json.addProperty("kind", "replace");
		json.addProperty("nbt", nbt);
		return json;
	}

	/** Body with the hashes of the loaded chunk. */
	private static JsonObject edit(int cx, int cz, JsonObject loaded, JsonObject region, JsonObject entities,
			JsonObject poi) {
		JsonObject body = planBody("edit-chunk", DIM);
		body.addProperty("cx", cx);
		body.addProperty("cz", cz);
		JsonObject hashes = new JsonObject();
		for (String part : PARTS) {
			hashes.addProperty(part, partOf(loaded, part).get("hash").getAsString());
		}
		body.add("hashes", hashes);
		body.add("region", region);
		body.add("entities", entities);
		body.add("poi", poi);
		return body;
	}

	/** Body that replaces only the region part. */
	private JsonObject regionEdit(int cx, int cz, CompoundTag root) {
		return edit(cx, cz, loaded(cx, cz), replace(root), keep(), keep());
	}

	/** The region root of chunk {@code (index, 0)} with a different marker. */
	private CompoundTag modifiedRegion(int index, long marker) {
		CompoundTag root = ChunkRegions.read(a.region(0, 0), index);
		assertTrue(root.containsKey("InhabitedTime"));
		root.putLong("InhabitedTime", marker);
		return root;
	}

	private JsonObject planOk(JsonObject body) {
		JsonObject plan = a.plan(a.alice, body);
		assertEquals(0, plan.get("problemCount").getAsInt(), plan.toString());
		assertFalse(plan.get("planId").getAsString().isEmpty(), plan.toString());
		return plan;
	}

	private JsonObject planWithProblems(JsonObject body) {
		JsonObject plan = a.plan(a.alice, body);
		assertTrue(plan.get("problemCount").getAsInt() >= 1, plan.toString());
		assertEquals("", plan.get("planId").getAsString(), "a plan with problems cannot be executed");
		assertEquals(0, plan.get("units").getAsInt());
		assertTrue(a.h.bridge.writes.isEmpty());
		return plan;
	}

	private JsonObject executeOk(String planId) {
		JsonObject job = a.execute(planId);
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		return job.getAsJsonObject("result");
	}

	private Result planRaw(JsonObject body) {
		return a.h.post(a.alice, PLAN, body.toString());
	}

	private void assertRefused(JsonObject body, String error) {
		Result r = planRaw(body);
		assertEquals(400, r.status(), r.toString());
		assertEquals(error, r.error(), r.toString());
		assertEquals(0, a.w.jobs.list().size(), "no job was started");
	}

	private static void assertOtherSlotsIdentical(ChunkReadResult[] before, Path file, int... changed) {
		ChunkReadResult[] after = RegionFiles.readAll(file);
		Set<Integer> skip = new java.util.HashSet<>();
		for (int index : changed) {
			skip.add(index);
		}
		for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
			if (skip.contains(i)) {
				continue;
			}
			if (before[i] instanceof ChunkReadResult.Raw want) {
				ChunkReadResult.Raw got = assertInstanceOf(ChunkReadResult.Raw.class, after[i], "slot " + i);
				assertEquals(want.compression(), got.compression(), "slot " + i);
				assertEquals(want.timestamp(), got.timestamp(), "slot " + i);
				assertArrayEquals(want.data(), got.data(), "slot " + i);
			} else {
				assertInstanceOf(ChunkReadResult.Absent.class, after[i], "slot " + i + " was empty");
			}
		}
	}

	/** Every file below the nether folder except the named ones is byte-identical. */
	private static void assertFilesUnchanged(Map<String, byte[]> before, Path root, String... except) {
		Map<String, byte[]> after = RegionFiles.snapshot(root);
		Set<String> skip = Set.of(except);
		for (Map.Entry<String, byte[]> entry : before.entrySet()) {
			if (!skip.contains(entry.getKey())) {
				assertArrayEquals(entry.getValue(), after.get(entry.getKey()), entry.getKey());
			}
		}
		for (String name : after.keySet()) {
			assertTrue(before.containsKey(name) || skip.contains(name), "unexpected new file " + name);
		}
	}

	private Event onlyEvent(String type) {
		java.util.List<Event> events = a.h.events.ofType(type);
		assertEquals(1, events.size(), type + " " + events);
		return events.get(0);
	}

	// ------------------------------------------------------------------ request validation

	@Test
	void keepingEverythingIsNothingToChange() {
		JsonObject chunk = loaded(3, 0);
		assertRefused(edit(3, 0, chunk, keep(), keep(), keep()), "nothing_to_change");
	}

	@Test
	void deletingAnAbsentPartOnlyPlansNothing() {
		JsonObject chunk = loaded(6, 0);
		JsonObject plan = a.plan(a.alice, edit(6, 0, chunk, delete(), delete(), delete()));
		assertEquals(0, plan.get("units").getAsInt());
		assertEquals("", plan.get("planId").getAsString());
		assertEquals(0, plan.get("problemCount").getAsInt());
	}

	@Test
	void missingHashesAreRefused() {
		JsonObject chunk = loaded(3, 0);
		JsonObject none = edit(3, 0, chunk, replace(modifiedRegion(3, 1)), keep(), keep());
		none.remove("hashes");
		assertRefused(none, "bad_ops_request");
		for (String part : PARTS) {
			JsonObject body = edit(3, 0, chunk, replace(modifiedRegion(3, 1)), keep(), keep());
			body.getAsJsonObject("hashes").remove(part);
			assertRefused(body, "bad_ops_request");
		}
		JsonObject notObject = edit(3, 0, chunk, replace(modifiedRegion(3, 1)), keep(), keep());
		notObject.addProperty("hashes", "abc");
		assertRefused(notObject, "bad_ops_request");
		JsonObject nested = edit(3, 0, chunk, replace(modifiedRegion(3, 1)), keep(), keep());
		nested.getAsJsonObject("hashes").add("poi", new JsonObject());
		assertRefused(nested, "bad_ops_request");
	}

	@Test
	void anOverlongHashIsRefused() {
		JsonObject chunk = loaded(3, 0);
		JsonObject body = edit(3, 0, chunk, replace(modifiedRegion(3, 1)), keep(), keep());
		body.getAsJsonObject("hashes").addProperty("region", "a".repeat(81));
		assertRefused(body, "bad_ops_request");
	}

	@Test
	void missingOrUnknownKindsAreRefused() {
		JsonObject chunk = loaded(3, 0);
		JsonObject unknown = new JsonObject();
		unknown.addProperty("kind", "merge");
		JsonObject noKind = new JsonObject();
		JsonObject kindNumber = new JsonObject();
		kindNumber.addProperty("kind", 1);
		JsonObject upper = new JsonObject();
		upper.addProperty("kind", "REPLACE");
		for (JsonObject bad : new JsonObject[] {unknown, noKind, kindNumber, upper}) {
			assertRefused(edit(3, 0, chunk, bad, keep(), keep()), "bad_ops_request");
			assertRefused(edit(3, 0, chunk, keep(), bad, keep()), "bad_ops_request");
			assertRefused(edit(3, 0, chunk, keep(), keep(), bad), "bad_ops_request");
		}
		for (String part : PARTS) {
			JsonObject body = edit(3, 0, chunk, replace(modifiedRegion(3, 1)), keep(), keep());
			body.remove(part);
			assertRefused(body, "bad_ops_request");
		}
	}

	@Test
	void replaceNeedsTheNbtAsAString() {
		JsonObject chunk = loaded(3, 0);
		JsonObject noNbt = new JsonObject();
		noNbt.addProperty("kind", "replace");
		assertRefused(edit(3, 0, chunk, noNbt, keep(), keep()), "bad_ops_request");
		JsonObject asObject = new JsonObject();
		asObject.addProperty("kind", "replace");
		asObject.add("nbt", NbtJson.toJson(new CompoundTag()));
		assertRefused(edit(3, 0, chunk, asObject, keep(), keep()), "bad_ops_request");
	}

	@Test
	void missingOrBadCoordinatesAreRefused() {
		JsonObject chunk = loaded(3, 0);
		JsonObject base = edit(3, 0, chunk, replace(modifiedRegion(3, 1)), keep(), keep());
		for (String key : new String[] {"cx", "cz"}) {
			JsonObject missing = base.deepCopy();
			missing.remove(key);
			assertRefused(missing, "bad_ops_request");
			JsonObject text = base.deepCopy();
			text.addProperty(key, "3");
			assertRefused(text, "bad_ops_request");
			JsonObject fraction = base.deepCopy();
			fraction.addProperty(key, 3.5);
			assertRefused(fraction, "bad_ops_request");
			JsonObject huge = base.deepCopy();
			huge.addProperty(key, 4_000_000);
			assertRefused(huge, "bad_ops_request");
		}
	}

	@Test
	void aChunkBeyondTheWorldLimitIsRefusedByThePlanRequest() {
		JsonObject chunk = loaded(3, 0);
		for (String key : new String[] {"cx", "cz"}) {
			JsonObject body = edit(3, 0, chunk, replace(modifiedRegion(3, 1)), keep(), keep());
			body.addProperty(key, ChunkCoord.MIN - 1);
			Result r = planRaw(body);
			assertEquals(400, r.status(), key + " " + r);
		}
	}

	@Test
	void anUnknownDimensionIsRefused() {
		JsonObject chunk = loaded(3, 0);
		JsonObject body = edit(3, 0, chunk, replace(modifiedRegion(3, 1)), keep(), keep());
		body.addProperty("dimension", "minecraft:the_end");
		assertRefused(body, "bad_ops_request");
	}

	@ParameterizedTest
	@ValueSource(strings = {"{\"t\":10,\"v\":\"x\"}", "{\"t\":3,\"v\":1}", "{\"t\":10,\"v\":[],\"extra\":1}", "{}", "[]",
			"{\"t\":10,\"v\":[[\"a\",{\"t\":1,\"v\":300}]]}", "{\"t\":10,\"v\":[[\"a\",{\"t\":4,\"v\":5}]]}",
			"{\"t\":10,\"v\":[[\"a\",{\"t\":6,\"v\":\"1\"}]]}",
			"{\"t\":10,\"v\":[[\"a\",{\"t\":1,\"v\":1}],[\"a\",{\"t\":1,\"v\":2}]]}",
			"{\"t\":10,\"v\":[[\"a\",{\"t\":9,\"et\":3,\"v\":[{\"t\":1,\"v\":1}]}]]}", "{\"t\":99,\"v\":1}"})
	void invalidTypedJsonIsRefusedAsBadNbt(String nbt) {
		JsonObject chunk = loaded(3, 0);
		assertRefused(edit(3, 0, chunk, replaceText(nbt), keep(), keep()), "bad_nbt");
		assertRefused(edit(3, 0, chunk, keep(), replaceText(nbt), keep()), "bad_nbt");
		assertRefused(edit(3, 0, chunk, keep(), keep(), replaceText(nbt)), "bad_nbt");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "not json", "{\"t\":10,\"v\":[]} trailing", "{\"t\":10,\"v\":[]", "{'t':10,'v':[]}",
			"{\"t\":10,\"v\":[],}"})
	void textThatIsNotJsonIsRefused(String nbt) {
		JsonObject chunk = loaded(3, 0);
		Result r = planRaw(edit(3, 0, chunk, replaceText(nbt), keep(), keep()));
		assertEquals(400, r.status(), r.toString());
		// Malformed JSON text is rejected by the strict parser before the NBT decoder sees it.
		assertTrue(r.error().equals("bad_nbt") || r.error().equals("bad_request"), r.toString());
		assertEquals(0, a.w.jobs.list().size());
	}

	// ------------------------------------------------------------------ nesting

	@Test
	void deeplyNestedNbtOfMoreThanOneHundredLevelsIsAccepted() throws IOException {
		CompoundTag root = modifiedRegion(3, 4242);
		root.put("Deep", ChunkTestJson.chain(150));
		String text = NbtJson.toJson(root).toString();
		assertTrue(text.length() > 3000);

		JsonObject plan = planOk(edit(3, 0, loaded(3, 0), replaceText(text), keep(), keep()));
		executeOk(plan.get("planId").getAsString());

		CompoundTag stored = ChunkRegions.read(a.region(0, 0), 3);
		assertEquals(root, stored);
		assertEquals(150, ChunkTestJson.chainDepth((CompoundTag) stored.get("Deep")));
		// The editor reads it back through the API again.
		assertEquals(root, rootOf(loaded(3, 0), "region"));
	}

	@Test
	void theDeepestNbtThatFitsTheNbtLimitIsAccepted() throws IOException {
		CompoundTag root = modifiedRegion(3, 1);
		// The root is level 1 and "Deep" starts at level 2: 511 levels of chain reach the limit of 512.
		root.put("Deep", ChunkTestJson.chain(511));
		JsonObject plan = planOk(edit(3, 0, loaded(3, 0), replace(root), keep(), keep()));
		executeOk(plan.get("planId").getAsString());
		assertEquals(root, ChunkRegions.read(a.region(0, 0), 3));
		assertEquals(root, rootOf(loaded(3, 0), "region"));
	}

	@Test
	void nbtDeeperThanTheNbtLimitIsRefused() {
		CompoundTag root = modifiedRegion(3, 1);
		root.put("Deep", ChunkTestJson.chain(520));
		// Written by hand: the NbtJson encoder is fine with any depth, the decoder of the API refuses 513 levels.
		assertRefused(edit(3, 0, loaded(3, 0), replaceText(NbtJson.toJson(root).toString()), keep(), keep()), "bad_nbt");
	}

	@Test
	void jsonNestingBeyondTheParserLimitIsRefusedWithoutAnError() {
		CompoundTag root = modifiedRegion(3, 1);
		root.put("Deep", ChunkTestJson.chain(1400));
		Result r = planRaw(edit(3, 0, loaded(3, 0), replaceText(NbtJson.toJson(root).toString()), keep(), keep()));
		assertEquals(400, r.status(), r.toString());
		assertEquals(0, a.w.jobs.list().size());
	}

	// ------------------------------------------------------------------ replace

	@Test
	void replacingTheRegionPartWritesTheNewNbtAndLeavesEverythingElseUntouched() {
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);
		ChunkReadResult[] slots = RegionFiles.readAll(a.region(0, 0));
		JsonObject before = loaded(3, 0);
		CompoundTag changed = modifiedRegion(3, 777_777);
		assertNotEquals(rootOf(before, "region"), changed);

		JsonObject plan = a.plan(a.alice, regionEdit(3, 0, changed));

		assertEquals("edit-chunk", plan.get("operation").getAsString());
		assertEquals(DIM, plan.get("dimension").getAsString());
		assertEquals(0, plan.get("problemCount").getAsInt(), plan.toString());
		assertEquals(1, plan.get("units").getAsInt());
		assertEquals(1, plan.get("chunks").getAsLong());
		assertEquals(1, plan.get("filesRewritten").getAsInt());
		assertEquals(0, plan.get("filesDeleted").getAsInt());
		assertFalse(plan.get("planId").getAsString().isEmpty());
		RegionFiles.assertSameFiles(files, RegionFiles.snapshot(a.dimDir));
		assertTrue(a.h.bridge.writes.isEmpty(), "planning never reaches the maintenance bridge");

		JsonObject result = executeOk(plan.get("planId").getAsString());

		assertEquals("completed", result.get("status").getAsString());
		assertEquals("edit-chunk", result.get("operation").getAsString());
		assertEquals(1, result.get("regionsDone").getAsInt());
		assertEquals(1, result.get("chunksAffected").getAsLong());
		assertFalse(result.get("worldUnchanged").getAsBoolean());
		assertEquals(1, a.h.bridge.writes.size());
		WorldWrite write = a.h.bridge.writes.get(0);
		assertInstanceOf(RegionWrite.class, write);
		assertEquals(DIM, write.dimension());
		assertEquals("Alice", write.actor());
		assertEquals(Set.of(new RegionCoord(0, 0)), write.regions());

		assertEquals(changed, ChunkRegions.read(a.region(0, 0), 3));
		assertEquals(777_777L, ChunkRegions.marker(a.region(0, 0), 3));
		assertOtherSlotsIdentical(slots, a.region(0, 0), 3);
		assertFilesUnchanged(files, a.dimDir, "region/r.0.0.mca");
		ChunkReadResult.Raw raw = assertInstanceOf(ChunkReadResult.Raw.class, RegionFiles.readAll(a.region(0, 0))[3]);
		assertEquals(CompressionType.ZLIB, raw.compression(), "the part keeps its compression");
		assertEquals(ChunkRegions.TIMESTAMP_BASE + 3, raw.timestamp(), "and its timestamp");

		JsonObject after = loaded(3, 0);
		assertEquals(changed, rootOf(after, "region"));
		assertNotEquals(partOf(before, "region").get("hash").getAsString(), partOf(after, "region").get("hash").getAsString());
		assertEquals(partOf(before, "entities").get("hash").getAsString(), partOf(after, "entities").get("hash").getAsString());
		assertEquals(partOf(before, "poi").get("hash").getAsString(), partOf(after, "poi").get("hash").getAsString());
	}

	@Test
	void anEditOfTheSecondRegionFileTouchesOnlyThatFile() {
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);
		CompoundTag root = ChunkRegions.read(a.region(1, 0), 1);
		root.putLong("InhabitedTime", 31337);
		JsonObject plan = planOk(regionEdit(33, 0, root));
		executeOk(plan.get("planId").getAsString());
		assertEquals(Set.of(new RegionCoord(1, 0)), a.h.bridge.writes.get(0).regions());
		assertEquals(31337L, ChunkRegions.marker(a.region(1, 0), 1));
		assertFilesUnchanged(files, a.dimDir, "region/r.1.0.mca");
	}

	@Test
	void replacingEntitiesAndPoiWritesTheirFiles() {
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);
		CompoundTag entities = ChunkRegions.read(a.entities(0, 0), 2);
		entities.putString("Marker", "edited");
		CompoundTag poi = ChunkRegions.read(a.poi(0, 0), 2);
		poi.putString("Marker", "edited");
		ChunkReadResult[] entitySlots = RegionFiles.readAll(a.entities(0, 0));
		ChunkReadResult[] poiSlots = RegionFiles.readAll(a.poi(0, 0));

		JsonObject plan = planOk(edit(2, 0, loaded(2, 0), keep(), replace(entities), replace(poi)));
		assertEquals(2, plan.get("filesRewritten").getAsInt());
		executeOk(plan.get("planId").getAsString());

		assertEquals(entities, ChunkRegions.read(a.entities(0, 0), 2));
		assertEquals(poi, ChunkRegions.read(a.poi(0, 0), 2));
		assertOtherSlotsIdentical(entitySlots, a.entities(0, 0), 2);
		assertOtherSlotsIdentical(poiSlots, a.poi(0, 0), 2);
		assertFilesUnchanged(files, a.dimDir, "entities/r.0.0.mca", "poi/r.0.0.mca");
	}

	@Test
	void replaceAndDeleteInOneRequest() {
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);
		CompoundTag newRoot = modifiedRegion(1, 555);
		JsonObject plan = planOk(edit(1, 0, loaded(1, 0), replace(newRoot), delete(), keep()));
		executeOk(plan.get("planId").getAsString());
		assertEquals(newRoot, ChunkRegions.read(a.region(0, 0), 1));
		assertNull(ChunkRegions.read(a.entities(0, 0), 1));
		assertEquals(ChunkRegions.read(a.entities(0, 0), 2), rootOf(loaded(2, 0), "entities"));
		assertFilesUnchanged(files, a.dimDir, "region/r.0.0.mca", "entities/r.0.0.mca");
		Event plan1 = onlyEvent("ops.plan");
		assertEquals("region:replace,entities:delete", plan1.details().get("parts"));
	}

	@Test
	void aCreatedPartForAMissingPoiFile() {
		ChunkRegions.writeRegionOnly(a.dimDir, 2, 0, DV, 3000, 0);
		assertFalse(Files.exists(a.poi(2, 0)));
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);
		JsonObject chunk = loaded(64, 0);
		assertEquals("absent", partOf(chunk, "poi").get("hash").getAsString());
		assertFalse(partOf(chunk, "poi").get("exists").getAsBoolean());
		CompoundTag poi = ChunkRegions.poiChunk(DV, 64, 0);

		JsonObject plan = planOk(edit(64, 0, chunk, keep(), keep(), replace(poi)));
		assertEquals(1, plan.get("filesRewritten").getAsInt());
		executeOk(plan.get("planId").getAsString());

		assertTrue(Files.isRegularFile(a.poi(2, 0)), "the file is created, also if the folder did not exist");
		assertEquals(poi, ChunkRegions.read(a.poi(2, 0), 0));
		assertEquals(1, ChunkRegions.count(a.poi(2, 0)));
		ChunkReadResult.Raw raw = assertInstanceOf(ChunkReadResult.Raw.class, RegionFiles.readAll(a.poi(2, 0))[0]);
		assertEquals(CompressionType.ZLIB, raw.compression());
		assertEquals(0, raw.timestamp(), "a new part has timestamp 0");
		assertFilesUnchanged(files, a.dimDir, "poi/r.2.0.mca");
		assertEquals(poi, rootOf(loaded(64, 0), "poi"));
	}

	@Test
	void aWholeNewChunkIsCreatedInExistingFiles() {
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);
		ChunkReadResult[] region = RegionFiles.readAll(a.region(0, 0));
		ChunkReadResult[] entities = RegionFiles.readAll(a.entities(0, 0));
		ChunkReadResult[] poi = RegionFiles.readAll(a.poi(0, 0));
		JsonObject chunk = loaded(7, 0);
		for (String part : PARTS) {
			assertEquals("absent", partOf(chunk, part).get("hash").getAsString());
		}
		CompoundTag newRegion = ChunkRegions.regionChunk(DV, 7, 0, 424_242);
		CompoundTag newEntities = ChunkRegions.entitiesChunk(DV, 7, 0);
		CompoundTag newPoi = ChunkRegions.poiChunk(DV, 7, 0);

		JsonObject plan = planOk(edit(7, 0, chunk, replace(newRegion), replace(newEntities), replace(newPoi)));
		assertEquals(3, plan.get("filesRewritten").getAsInt());
		executeOk(plan.get("planId").getAsString());

		assertEquals(newRegion, ChunkRegions.read(a.region(0, 0), 7));
		assertEquals(newEntities, ChunkRegions.read(a.entities(0, 0), 7));
		assertEquals(newPoi, ChunkRegions.read(a.poi(0, 0), 7));
		assertOtherSlotsIdentical(region, a.region(0, 0), 7);
		assertOtherSlotsIdentical(entities, a.entities(0, 0), 7);
		assertOtherSlotsIdentical(poi, a.poi(0, 0), 7);
		assertFilesUnchanged(files, a.dimDir, "region/r.0.0.mca", "entities/r.0.0.mca", "poi/r.0.0.mca");
		assertEquals(7, ChunkRegions.count(a.region(0, 0)));
	}

	// ------------------------------------------------------------------ delete

	@Test
	void deletingTheEntitiesPartRemovesOnlyThatSlot() {
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);
		ChunkReadResult[] slots = RegionFiles.readAll(a.entities(0, 0));

		JsonObject plan = planOk(edit(4, 0, loaded(4, 0), keep(), delete(), keep()));
		assertEquals(1, plan.get("filesRewritten").getAsInt());
		assertEquals(0, plan.get("filesDeleted").getAsInt());
		executeOk(plan.get("planId").getAsString());

		assertNull(ChunkRegions.read(a.entities(0, 0), 4));
		assertEquals(5, ChunkRegions.count(a.entities(0, 0)));
		RegionFiles.assertDeleted(slots, a.entities(0, 0), 4);
		assertFilesUnchanged(files, a.dimDir, "entities/r.0.0.mca");
		JsonObject after = loaded(4, 0);
		assertFalse(partOf(after, "entities").get("exists").getAsBoolean());
		assertEquals("absent", partOf(after, "entities").get("hash").getAsString());
		assertTrue(partOf(after, "region").get("exists").getAsBoolean());
	}

	@Test
	void deletingTheLastChunkOfAFileDeletesTheFile() {
		ChunkRegions.write(a.dimDir, 2, 0, DV, 3000, 5);
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);

		JsonObject plan = planOk(edit(69, 0, loaded(69, 0), keep(), delete(), delete()));
		assertEquals(2, plan.get("filesDeleted").getAsInt());
		assertEquals(0, plan.get("filesRewritten").getAsInt());
		executeOk(plan.get("planId").getAsString());

		assertFalse(Files.exists(a.entities(2, 0)));
		assertFalse(Files.exists(a.poi(2, 0)));
		assertTrue(Files.exists(a.region(2, 0)));
		assertFilesUnchanged(files, a.dimDir, "entities/r.2.0.mca", "poi/r.2.0.mca");
	}

	// ------------------------------------------------------------------ stale hashes

	private void changeFileOf(String part) {
		switch (part) {
			case "region" -> ChunkRegions.writeRoots(a.dimDir.resolve("region"), 0, 0,
					Map.of(3, ChunkRegions.regionChunk(DV, 3, 0, 31337)));
			case "entities" -> {
				CompoundTag root = ChunkRegions.entitiesChunk(DV, 3, 0);
				root.putString("Touched", "by the server");
				ChunkRegions.writeRoots(a.dimDir.resolve("entities"), 0, 0, Map.of(3, root));
			}
			default -> {
				CompoundTag root = ChunkRegions.poiChunk(DV, 3, 0);
				root.putString("Touched", "by the server");
				ChunkRegions.writeRoots(a.dimDir.resolve("poi"), 0, 0, Map.of(3, root));
			}
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"region", "entities", "poi"})
	void aPartChangedAfterLoadingMakesThePlanFail(String changedPart) {
		JsonObject chunk = loaded(3, 0);
		CompoundTag edited = modifiedRegion(3, 1);
		changeFileOf(changedPart);
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);

		// The edit only touches the region part, but a change of any part of the chunk is refused.
		JsonObject plan = planWithProblems(edit(3, 0, chunk, replace(edited), keep(), keep()));

		assertTrue(plan.getAsJsonArray("problems").get(0).getAsString().contains("Chunk wurde seit dem Laden geändert"),
				plan.toString());
		assertEquals(0, plan.get("chunks").getAsLong());
		RegionFiles.assertSameFiles(files, RegionFiles.snapshot(a.dimDir));
	}

	@Test
	void aPartThatAppearedAfterLoadingMakesThePlanFail() {
		ChunkRegions.writeRegionOnly(a.dimDir, 2, 0, DV, 3000, 0);
		JsonObject chunk = loaded(64, 0);
		ChunkRegions.write(a.dimDir, 2, 0, DV, 3000, 0);
		CompoundTag poi = ChunkRegions.poiChunk(DV, 64, 0);
		JsonObject plan = planWithProblems(edit(64, 0, chunk, keep(), keep(), replace(poi)));
		assertTrue(plan.getAsJsonArray("problems").get(0).getAsString().contains("seit dem Laden"), plan.toString());
	}

	@Test
	void aPartThatVanishedAfterLoadingMakesThePlanFail() throws IOException {
		JsonObject chunk = loaded(3, 0);
		Files.delete(a.entities(0, 0));
		JsonObject plan = planWithProblems(edit(3, 0, chunk, keep(), delete(), keep()));
		assertTrue(plan.getAsJsonArray("problems").get(0).getAsString().contains("seit dem Laden"), plan.toString());
	}

	@Test
	void aWrongHashFailsThePlan() {
		JsonObject body = regionEdit(3, 0, modifiedRegion(3, 1));
		body.getAsJsonObject("hashes").addProperty("region", "0".repeat(64));
		JsonObject plan = planWithProblems(body);
		assertTrue(plan.getAsJsonArray("problems").get(0).getAsString().contains("Chunk wurde seit dem Laden geändert"));
		JsonObject absent = regionEdit(3, 0, modifiedRegion(3, 1));
		absent.getAsJsonObject("hashes").addProperty("poi", "absent");
		planWithProblems(absent);
	}

	// ------------------------------------------------------------------ validation of the replacement

	@Test
	void aRegionRootForAnotherChunkIsAProblem() {
		for (String key : new String[] {"xPos", "zPos"}) {
			CompoundTag root = modifiedRegion(3, 1);
			assertTrue(root.containsKey(key), "the 26.3 layout keeps the position at the top level");
			root.putInt(key, 99);
			JsonObject plan = planWithProblems(regionEdit(3, 0, root));
			String problem = plan.getAsJsonArray("problems").get(0).getAsString();
			assertTrue(problem.contains(key) && problem.contains("99"), problem);
		}
	}

	@Test
	void aRegionRootWithoutPositionIsAProblem() {
		CompoundTag root = modifiedRegion(3, 1);
		root.remove("xPos");
		assertTrue(planWithProblems(regionEdit(3, 0, root)).getAsJsonArray("problems").get(0).getAsString()
				.contains("xPos fehlt"));
	}

	@ParameterizedTest
	@ValueSource(ints = {5024, 99999, 2833, 0, -1})
	void aDataVersionOutsideTheSupportedRangeIsAProblem(int dataVersion) {
		CompoundTag root = modifiedRegion(3, 1);
		root.putInt("DataVersion", dataVersion);
		JsonObject plan = planWithProblems(regionEdit(3, 0, root));
		assertTrue(plan.getAsJsonArray("problems").get(0).getAsString().contains("DataVersion " + dataVersion),
				plan.toString());
	}

	@Test
	void aRegionRootWithoutDataVersionIsAProblem() {
		CompoundTag root = modifiedRegion(3, 1);
		root.remove("DataVersion");
		JsonObject plan = planWithProblems(regionEdit(3, 0, root));
		assertTrue(plan.getAsJsonArray("problems").get(0).getAsString().contains("DataVersion fehlt"));
	}

	@Test
	void theNewestSupportedDataVersionIsAccepted() {
		CompoundTag root = modifiedRegion(3, 1);
		root.putInt("DataVersion", 5023);
		planOk(regionEdit(3, 0, root));
	}

	@Test
	void entitiesAndPoiWithADataVersionAboveTheTestedOneAreAProblem() {
		CompoundTag entities = ChunkRegions.read(a.entities(0, 0), 3);
		entities.putInt("DataVersion", 5024);
		planWithProblems(edit(3, 0, loaded(3, 0), keep(), replace(entities), keep()));
		CompoundTag poi = ChunkRegions.read(a.poi(0, 0), 3);
		poi.putInt("DataVersion", 5024);
		planWithProblems(edit(3, 0, loaded(3, 0), keep(), keep(), replace(poi)));
	}

	@Test
	void entitiesForAnotherPositionAreAProblem() {
		CompoundTag entities = ChunkRegions.read(a.entities(0, 0), 3);
		entities.putIntArray("Position", new int[] {9, 9});
		JsonObject plan = planWithProblems(edit(3, 0, loaded(3, 0), keep(), replace(entities), keep()));
		assertTrue(plan.getAsJsonArray("problems").get(0).getAsString().contains("Position"), plan.toString());
		entities.putIntArray("Position", new int[] {3});
		planWithProblems(edit(3, 0, loaded(3, 0), keep(), replace(entities), keep()));
		entities.putIntArray("Position", new int[] {3, 0});
		planOk(edit(3, 0, loaded(3, 0), keep(), replace(entities), keep()));
	}

	@Test
	void aProblemInOnePartPreventsTheWholeEdit() {
		CompoundTag region = modifiedRegion(3, 1);
		CompoundTag entities = ChunkRegions.read(a.entities(0, 0), 3);
		entities.putIntArray("Position", new int[] {9, 9});
		JsonObject plan = planWithProblems(edit(3, 0, loaded(3, 0), replace(region), replace(entities), keep()));
		assertEquals(0, plan.get("filesRewritten").getAsInt());
	}

	@Test
	void aProblemPlanWritesNothingAndExecuteHasNothingToRun() {
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);
		CompoundTag root = modifiedRegion(3, 1);
		root.putInt("xPos", 9);
		JsonObject plan = planWithProblems(regionEdit(3, 0, root));
		assertTrue(plan.get("planId").getAsString().isEmpty());
		RegionFiles.assertSameFiles(files, RegionFiles.snapshot(a.dimDir));
		Result r = a.h.post(a.alice, EXECUTE, ApiHarness.executeBody("", SecurityHarness.ALICE_PASSWORD).toString());
		assertEquals(404, r.status());
		assertEquals("plan_not_found", r.error());
	}

	// ------------------------------------------------------------------ plan lifecycle

	@Test
	void aPlanCanBeExecutedOnlyOnce() {
		JsonObject plan = planOk(regionEdit(3, 0, modifiedRegion(3, 1234)));
		String id = plan.get("planId").getAsString();
		executeOk(id);
		Result again = a.h.post(a.alice, EXECUTE, ApiHarness.executeBody(id, SecurityHarness.ALICE_PASSWORD).toString());
		assertEquals(404, again.status());
		assertEquals("plan_not_found", again.error());
		assertEquals(1, a.h.bridge.writes.size());
	}

	@Test
	void aPlanBelongsToItsSession() {
		JsonObject plan = planOk(regionEdit(3, 0, modifiedRegion(3, 1234)));
		Result r = a.h.post(a.bob, EXECUTE, ApiHarness.executeBody(plan.get("planId").getAsString(),
				SecurityHarness.BOB_PASSWORD).toString());
		assertEquals(404, r.status());
		assertEquals("plan_not_found", r.error());
		assertTrue(a.h.bridge.writes.isEmpty());
		assertEquals(1000 + 3, ChunkRegions.marker(a.region(0, 0), 3));
	}

	@Test
	void aChangeOfAnotherPartBetweenPlanAndExecuteIsReported() {
		JsonObject plan = planOk(regionEdit(3, 0, modifiedRegion(3, 1234)));
		changeFileOf("entities");
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);

		JsonObject job = a.execute(plan.get("planId").getAsString());

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertTrue(job.get("message").getAsString().contains("Welt hat sich"), job.get("message").getAsString());
		JsonObject result = job.getAsJsonObject("result");
		assertEquals("changed_since_plan", result.get("status").getAsString());
		assertEquals(0, result.get("regionsDone").getAsInt());
		assertTrue(result.get("worldUnchanged").getAsBoolean());
		RegionFiles.assertSameFiles(files, RegionFiles.snapshot(a.dimDir));
		assertEquals("changed_since_plan", onlyEvent("ops.result").details().get("status"));
		assertTrue(a.h.get(a.alice, "/api/ops/status").json().get("writesEnabled").getAsBoolean());
	}

	@Test
	void aChangeOfTheEditedPartBetweenPlanAndExecuteIsReported() {
		JsonObject plan = planOk(regionEdit(3, 0, modifiedRegion(3, 1234)));
		changeFileOf("region");
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);

		JsonObject job = a.execute(plan.get("planId").getAsString());

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertEquals("changed_since_plan", job.getAsJsonObject("result").get("status").getAsString());
		RegionFiles.assertSameFiles(files, RegionFiles.snapshot(a.dimDir));
		assertEquals(31337L, ChunkRegions.marker(a.region(0, 0), 3), "the newer content survives");
	}

	@Test
	void aChangeOfAnotherChunkOfTheRegionDoesNotBlockTheEditButKeepsItsContent() {
		// The files differ from the plan, but the edited chunk is unchanged: the edit still applies (re-planned).
		JsonObject plan = planOk(regionEdit(3, 0, modifiedRegion(3, 1234)));
		CompoundTag other = ChunkRegions.read(a.region(0, 0), 4);
		other.putLong("InhabitedTime", 4444);
		Map<Integer, CompoundTag> roots = new java.util.TreeMap<>();
		for (int i = 0; i < 6; i++) {
			roots.put(i, i == 4 ? other : ChunkRegions.read(a.region(0, 0), i));
		}
		ChunkRegions.writeRoots(a.dimDir.resolve("region"), 0, 0, roots);
		// Re-encoding with the same codec gives the same stream for the unchanged chunks, so the hash of chunk 3 is equal.
		JsonObject job = a.execute(plan.get("planId").getAsString());
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());
		assertEquals(1234L, ChunkRegions.marker(a.region(0, 0), 3));
		assertEquals(4444L, ChunkRegions.marker(a.region(0, 0), 4));
	}

	// ------------------------------------------------------------------ audit

	@Test
	void theAuditEventsNameTheChunkAndThePartsButNotTheContent() {
		CompoundTag root = modifiedRegion(3, 987_654_321L);
		root.putString("Secret", "do-not-log-this");
		JsonObject plan = planOk(edit(3, 0, loaded(3, 0), replace(root), keep(), delete()));

		Event planned = onlyEvent("ops.plan");
		assertEquals("edit-chunk", planned.details().get("operation"));
		assertEquals(DIM, planned.details().get("dimension"));
		assertEquals("3,0", planned.details().get("chunk"));
		assertEquals("region:replace,poi:delete", planned.details().get("parts"));
		assertEquals("1", planned.details().get("units"));
		assertEquals("Alice", planned.name());

		JsonObject result = executeOk(plan.get("planId").getAsString());

		Event execute = onlyEvent("ops.execute");
		assertEquals("edit-chunk", execute.details().get("operation"));
		assertEquals(result.get("opId").getAsString(), execute.details().get("opId"));
		assertTrue(result.get("opId").getAsString().startsWith("edit-c"));
		Event done = onlyEvent("ops.result");
		assertEquals("completed", done.details().get("status"));
		assertEquals("edit-chunk", done.details().get("operation"));
		assertEquals("false", done.details().get("worldUnchanged"));

		for (Event event : a.h.events.ofType("ops.plan")) {
			for (String text : event.strings()) {
				assertFalse(text.contains("do-not-log-this") || text.contains("987654321"), text);
			}
		}
		for (String type : new String[] {"ops.execute", "ops.result"}) {
			for (Event event : a.h.events.ofType(type)) {
				for (String text : event.strings()) {
					assertFalse(text.contains("do-not-log-this") || text.contains("987654321"), text);
				}
			}
		}
	}

	@Test
	void theAuditPartsListsOnlyTheChangedPartsInFixedOrder() {
		ChunkRegions.writeRegionOnly(a.dimDir, 2, 0, DV, 3000, 0);
		JsonObject chunk = loaded(64, 0);
		planOk(edit(64, 0, chunk, keep(), replace(ChunkRegions.entitiesChunk(DV, 64, 0)),
				replace(ChunkRegions.poiChunk(DV, 64, 0))));
		assertEquals("entities:replace,poi:replace", onlyEvent("ops.plan").details().get("parts"));
	}

	// ------------------------------------------------------------------ neighbouring slots

	/** Replaces the stream of one chunk of the region file 0,0 by random bytes (still a readable slot). */
	private void garbageSlot(int index) {
		Slot[] slots = new Slot[RegionFormat.CHUNKS_PER_REGION];
		try (RegionFileReader reader = RegionFileReader.open(a.region(0, 0), RegionReadLimits.DEFAULT)) {
			for (int i = 0; i < slots.length; i++) {
				if (reader.readRaw(i) instanceof ChunkReadResult.Raw raw) {
					slots[i] = new Slot(raw.compression(), raw.data(), raw.timestamp());
				}
			}
		} catch (IOException e) {
			throw new AssertionError(e);
		}
		slots[index] = RegionFiles.slot(99, 200, ChunkRegions.TIMESTAMP_BASE + index);
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			RegionFileWriter.write(slots, out, null);
			Files.write(a.region(0, 0), out.toByteArray());
		} catch (IOException e) {
			throw new AssertionError(e);
		}
	}

	@Test
	void anUndecodableNeighbourSlotIsCopiedByteForByte() {
		garbageSlot(5);
		ChunkReadResult[] slots = RegionFiles.readAll(a.region(0, 0));
		JsonObject plan = planOk(regionEdit(3, 0, modifiedRegion(3, 5)));
		executeOk(plan.get("planId").getAsString());
		assertEquals(5L, ChunkRegions.marker(a.region(0, 0), 3));
		assertOtherSlotsIdentical(slots, a.region(0, 0), 3);
	}

	@Test
	void anUnreadableNeighbourSlotBlocksTheEditInsteadOfBeingDropped() throws IOException {
		byte[] bytes = Files.readAllBytes(a.region(0, 0));
		// The last sector belongs to the last chunk (index 5); cutting it off makes that slot unreadable.
		Files.write(a.region(0, 0), java.util.Arrays.copyOf(bytes, bytes.length - RegionFormat.SECTOR_BYTES));
		JsonObject chunk = loaded(3, 0);
		assertTrue(partOf(chunk, "region").has("nbt"), "the edited chunk itself is fine");
		Map<String, byte[]> files = RegionFiles.snapshot(a.dimDir);

		planWithProblems(edit(3, 0, chunk, replace(modifiedRegion(3, 5)), keep(), keep()));

		RegionFiles.assertSameFiles(files, RegionFiles.snapshot(a.dimDir));
	}
}
