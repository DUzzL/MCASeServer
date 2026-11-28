package de.mcaseserver.core.ops;

import static de.mcaseserver.core.ops.OpsTestSupport.LIMITS;
import static de.mcaseserver.core.ops.WriteOpsSupport.apply;
import static de.mcaseserver.core.ops.WriteOpsSupport.idx;
import static de.mcaseserver.core.ops.WriteOpsSupport.read;
import static de.mcaseserver.core.ops.WriteOpsSupport.regionFile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.change.ChangeParseException;
import de.mcaseserver.core.change.ChangeParser;
import de.mcaseserver.core.change.Changes;
import de.mcaseserver.core.chunk.WritableChunks;
import de.mcaseserver.core.filter.NameRegistries;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.ops.OpsTestSupport.World;
import de.mcaseserver.core.ops.WriteOpsSupport.Chunk;
import de.mcaseserver.core.script.ScriptEngine;
import de.mcaseserver.core.script.ScriptPolicy;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Custom and Script change fields. */
class ChangeOperationScriptTest {
	private static final RegionCoord R = new RegionCoord(0, 0);
	private static final int DV = WritableChunks.DV_26_3;

	@TempDir
	Path tmp;
	World world;
	ScriptEngine engine = new ScriptEngine(ScriptPolicy.on().withTimeout(Duration.ofMillis(400)));

	@BeforeEach
	void setUp() throws IOException {
		world = World.create(tmp);
		Map<Integer, Chunk> chunks = new HashMap<>();
		chunks.put(idx(0, 0), Chunk.of(DV, 0, 0));
		chunks.put(idx(1, 0), Chunk.of(DV, 1, 0));
		chunks.put(idx(5, 7), Chunk.of(DV, 5, 7));
		WriteOpsSupport.writeRegion(world, 0, 0, chunks);
	}

	private static String quote(String code) {
		return "\"" + code.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
	}

	private Changes parse(String text) throws ChangeParseException {
		return ChangeParser.parse(text, NameRegistries.bundled(), engine);
	}

	private Path regionPath() {
		return regionFile(world.folders().region(), 0, 0);
	}

	private RegionChanges plan(Changes changes) throws IOException {
		return new ChangeOperation(world.folders(), LIMITS, changes, false).changesFor(R, ChunkSet.FULL);
	}

	// ---- disabled ----

	@Test
	void disabledEverywhere() {
		ScriptEngine off = new ScriptEngine(ScriptPolicy.off());
		for (String text : List.of("Custom = true", "Script = " + quote("def apply(c) { }"))) {
			ChangeParseException none = assertThrows(ChangeParseException.class,
					() -> ChangeParser.parse(text, NameRegistries.bundled()));
			assertEquals("scripts disabled", none.detail());
			ChangeParseException disabled = assertThrows(ChangeParseException.class,
					() -> ChangeParser.parse(text, NameRegistries.bundled(), off));
			assertEquals("scripts disabled", disabled.detail());
			assertEquals(0, disabled.position());
			ChangeParseException nullEngine = assertThrows(ChangeParseException.class,
					() -> ChangeParser.parse(text, NameRegistries.bundled(), null));
			assertEquals("scripts disabled", nullEngine.detail());
		}
	}

	// ---- Custom ----

	@Test
	void customFieldEditsEveryChunk() throws Exception {
		Changes changes = parse("Custom = " + quote("region.putLong('InhabitedTime', 4242L); "
				+ "if (entities != null) { entities.putInt('seen', chunkX) }; poi.putInt('seen', chunkZ)"));
		assertTrue(changes.usesScripts());
		RegionChanges rc = plan(changes);
		assertEquals(List.of(), rc.problems());
		assertEquals(3, rc.chunksAffected());
		apply(world, rc);
		for (int[] c : new int[][] {{0, 0}, {1, 0}, {5, 7}}) {
			int i = idx(c[0], c[1]);
			assertEquals(4242L, read(regionPath(), i).getLong("InhabitedTime", 0), "chunk " + i);
			assertEquals(c[0], read(regionFile(world.folders().entities(), 0, 0), i).getInt("seen", -1));
			assertEquals(c[1], read(regionFile(world.folders().poi(), 0, 0), i).getInt("seen", -1));
		}
	}

	@Test
	void customFieldCombinedWithOtherFields() throws Exception {
		Changes changes = parse("InhabitedTime = 1, Custom = "
				+ quote("region.putLong('InhabitedTime', region.getLong('InhabitedTime', 0) + 10)"));
		apply(world, plan(changes));
		assertEquals(11L, read(regionPath(), idx(1, 0)).getLong("InhabitedTime", 0));
	}

	@Test
	void compileErrorIsReportedAtTheScript() {
		ChangeParseException e = assertThrows(ChangeParseException.class,
				() -> parse("InhabitedTime = 3, Custom = " + quote("def a = 1\n1 +* 2")));
		assertTrue(e.detail().startsWith("invalid Custom script: line 2, column"), e.detail());
		assertEquals("InhabitedTime = 3, Custom = \"".length(), e.position());
	}

	@Test
	void scriptTextRoundTrips() throws Exception {
		for (String text : List.of("Custom = true",
				"Custom = " + quote("def x = \"q\\\\\"\nx.size() > 0"),
				"Status = full, Script = " + quote("def apply(chunk) {\n  chunk.region.putInt('a', 1)\n}"))) {
			Changes changes = parse(text);
			Changes again = parse(changes.toString());
			assertEquals(changes, again, text);
			assertEquals(changes.toString(), again.toString());
		}
	}

	// ---- Script ----

	@Test
	void scriptFieldModifiesNbtAndSeesTheCoordinates() throws Exception {
		Changes changes = parse("Script = " + quote("""
				def apply(chunk) {
				    chunk.region.putInt('seenX', chunk.x)
				    chunk.region.putInt('seenZ', chunk.z)
				    chunk.region.putInt('seenVersion', chunk.dataVersion)
				    chunk.region.putString('part', chunk.entities == null ? 'none' : 'entities')
				}
				"""));
		RegionChanges rc = plan(changes);
		assertEquals(List.of(), rc.problems());
		apply(world, rc);
		for (int[] c : new int[][] {{0, 0}, {1, 0}, {5, 7}}) {
			CompoundTag root = read(regionPath(), idx(c[0], c[1]));
			assertEquals(c[0], root.getInt("seenX", -1));
			assertEquals(c[1], root.getInt("seenZ", -1));
			assertEquals(DV, root.getInt("seenVersion", -1));
			assertEquals("entities", root.getString("part"));
		}
		assertEquals(WritableChunks.region(DV, 1, 0).getInt("xPos", -1), read(regionPath(), idx(1, 0)).getInt("xPos", -2));
	}

	@Test
	void scriptFieldNeedsAnApplyFunction() {
		ChangeParseException e = assertThrows(ChangeParseException.class,
				() -> parse("Script = " + quote("def other(chunk) { }")));
		assertTrue(e.detail().contains("apply(chunk)"), e.detail());
	}

	@Test
	void scriptHooksAreCalledByTheCaller() throws Exception {
		String key = "mcase.change.test.hooks." + System.nanoTime();
		Changes changes = parse("Script = " + quote("""
				total = 0
				def before() { System.setProperty('%1$s', 'before') }
				def apply(chunk) { total++ }
				def after() { System.setProperty('%1$s', System.getProperty('%1$s') + ' after ' + total) }
				""".formatted(key)));
		changes.before();
		RegionChanges rc = plan(changes);
		changes.after();
		assertEquals(List.of(), rc.problems());
		assertEquals("before after 3", System.getProperty(key));
	}

	// ---- failures ----

	@Test
	void failingScriptKeepsTheRegionUnchanged() throws Exception {
		Changes changes = parse("Script = " + quote("""
				def apply(chunk) {
				    if (chunk.x == 1) { throw new IllegalStateException('refuse ' + chunk.x) }
				    chunk.region.putLong('InhabitedTime', 5L)
				}
				"""));
		RegionChanges rc = plan(changes);
		assertFalse(rc.problems().isEmpty());
		assertTrue(rc.problems().getFirst().contains("chunk 1,0"), rc.problems().toString());
		assertTrue(rc.problems().getFirst().contains("refuse 1"), rc.problems().toString());
		assertEquals(List.of(), rc.changes());
		assertEquals(0, rc.chunksAffected());
	}

	@Test
	void endlessScriptEndsThePlanQuickly() throws Exception {
		Changes changes = parse("Custom = " + quote("while (true) { }"));
		long start = System.nanoTime();
		RegionChanges rc = plan(changes);
		assertTrue((System.nanoTime() - start) / 1_000_000 < 3_000, "one timeout, not one per chunk");
		assertEquals(1, rc.problems().size(), rc.problems().toString());
		assertTrue(rc.problems().getFirst().contains("timed out"), rc.problems().toString());
		assertEquals(List.of(), rc.changes());
	}

	@Test
	void textLimitDependsOnScripts() {
		String text = "Custom = " + quote("true" + " ".repeat(ChangeParser.MAX_LENGTH));
		ChangeParseException e = assertThrows(ChangeParseException.class,
				() -> ChangeParser.parse(text, NameRegistries.bundled()));
		assertTrue(e.detail().contains("longer than"), e.detail());
		ChangeParseException size = assertThrows(ChangeParseException.class, () -> parse(text));
		assertTrue(size.detail().contains("larger than"), size.detail());
	}
}
