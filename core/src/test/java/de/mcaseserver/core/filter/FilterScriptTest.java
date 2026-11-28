package de.mcaseserver.core.filter;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.SimpleChunkData;
import de.mcaseserver.core.filter.FilterRunner.Action;
import de.mcaseserver.core.filter.FilterRunner.RegionResult;
import de.mcaseserver.core.filter.FilterRunner.RegionStatus;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.script.ScriptEngine;
import de.mcaseserver.core.script.ScriptPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Custom and Script filters: refused while scripts are off, working on real 26.3 chunks when they are on. */
class FilterScriptTest {
	@TempDir
	Path tmp;

	private static ScriptEngine engine() {
		return new ScriptEngine(ScriptPolicy.on().withTimeout(Duration.ofMillis(400)));
	}

	private static ParseOptions options() {
		return ParseOptions.defaults().withScripts(engine());
	}

	private static String quote(String code) {
		return "\"" + code.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
	}

	private FilterRunner runner(String query, ParseOptions options) throws Exception {
		Path region = Path.of(Objects.requireNonNull(
				FilterScriptTest.class.getResource("/fixtures/world26_3/deflate")).toURI());
		RegionFolders folders = new RegionFolders(region, Files.createDirectories(tmp.resolve("entities")),
				Files.createDirectories(tmp.resolve("poi")));
		return new FilterRunner(folders, FilterParser.parseWithWarnings(query, options).filter(),
				FilterContext.EMPTY, RegionReadLimits.DEFAULT, Action.SELECT);
	}

	private FilterRunner.Result run(String query) throws Exception {
		return runner(query, options()).run(null, null, FilterRunner.Listener.NONE);
	}

	private FilterRunner.Totals scan(String query) throws Exception {
		return run(query).totals();
	}

	// ---- disabled ----

	@Test
	void disabledEverywhere() {
		ParseOptions off = ParseOptions.defaults().withScripts(new ScriptEngine(ScriptPolicy.off()));
		for (ParseOptions options : List.of(ParseOptions.defaults(), off)) {
			for (String query : List.of("Custom = true", "Custom != \"1\"", "Script = \"def filter(c) { true }\"")) {
				FilterParseException e = assertThrows(FilterParseException.class,
						() -> FilterParser.parseWithWarnings(query, options), query);
				assertTrue(e.detail().contains("scripts disabled"), e.detail());
			}
		}
		assertFalse(off.scriptsEnabled());
		assertFalse(ParseOptions.defaults().scriptsEnabled());
	}

	@Test
	void theLongerTextLimitOnlyAppliesWhenScriptsAreOn() {
		String longQuery = "Custom = " + quote("true" + " ".repeat(FilterParser.MAX_LENGTH));
		FilterParseException e = assertThrows(FilterParseException.class,
				() -> FilterParser.parseWithWarnings(longQuery, ParseOptions.defaults()));
		assertTrue(e.detail().contains("too long"), e.detail());
		assertDoesNotThrow(() -> FilterParser.parseWithWarnings(longQuery, options()));
	}

	// ---- Custom ----

	@Test
	void customFilterOnRealChunks() throws Exception {
		assertEquals(18, scan("Custom = " + quote("chunk.region.getInt('DataVersion', 0) > 3000")).chunksMatched());
		assertEquals(18, scan("Custom = " + quote("region.getInt('DataVersion', 0) > 3000")).chunksMatched());
		assertEquals(0, scan("Custom = " + quote("region.getInt('DataVersion', 0) > 9000")).chunksMatched());
		assertEquals(18, scan("Custom != " + quote("region.getInt('DataVersion', 0) > 9000")).chunksMatched());
		assertEquals(0, scan("Custom = " + quote("region.getInt('DataVersion', 0) > 3000")
				+ " AND DataVersion < 100").chunksMatched());
		// typed access to the NBT classes
		assertEquals(18, scan("Custom = " + quote("CompoundTag t = region; t.getInt('xPos', 0) < 0 && chunkX < 0 "
				+ "&& chunkZ >= 0 && dataVersion == 5023")).chunksMatched());
		// other results than true do not match
		assertEquals(0, scan("Custom = " + quote("'yes'")).chunksMatched());
		assertEquals(0, scan("Custom = " + quote("null")).chunksMatched());
	}

	@Test
	void customFilterIsParsedWithoutRunningIt() throws Exception {
		String key = "mcase.filter.test.parse." + System.nanoTime();
		FilterParser.parseWithWarnings("Custom = " + quote("System.setProperty('" + key + "', 'ran'); true"),
				options());
		assertNull(System.getProperty(key));
	}

	@Test
	void customFilterCannotBreakOutOfAWrapper() {
		// the original wraps the text in "def test() {...}"; here a stray brace is just a syntax error
		FilterParseException e = assertThrows(FilterParseException.class,
				() -> FilterParser.parseWithWarnings("Custom = " + quote("} ; System.exit(1); def x() {"), options()));
		assertTrue(e.detail().startsWith("invalid Custom script: line 1"), e.detail());
	}

	@Test
	void compileErrorsHaveLineAndColumnAndValuePosition() {
		String query = "xPos < 5 AND Custom = " + quote("def a = 1\nvoid b() {\n 1 +* 2\n}");
		FilterParseException e = assertThrows(FilterParseException.class,
				() -> FilterParser.parseWithWarnings(query, options()));
		assertTrue(e.detail().contains("invalid Custom script: line 3, column"), e.detail());
		assertEquals(query.indexOf('"'), e.position());
	}

	@Test
	void customFilterTextRoundTrips() throws Exception {
		ParseOptions options = options();
		for (String query : List.of("Custom = true", "Custom != " + quote("region != null && chunk.x > 0"),
				"Custom = " + quote("def x = \"a\\\\b\"\nx.size() > 0"))) {
			GroupFilter filter = FilterParser.parseWithWarnings(query, options).filter();
			GroupFilter again = FilterParser.parseWithWarnings(filter.toString(), options).filter();
			assertEquals(filter, again, query);
			assertEquals(filter.toString(), again.toString());
			assertTrue(filter.usesScripts());
		}
		assertFalse(FilterParser.parse("xPos > 0").usesScripts());
	}

	@Test
	void scriptSizeLimitCountsBytes() {
		String big = "true" + " ".repeat(ScriptPolicy.MAX_SCRIPT_BYTES);
		FilterParseException e = assertThrows(FilterParseException.class,
				() -> FilterParser.parseWithWarnings("Custom = " + quote(big), options()));
		assertTrue(e.detail().contains("larger than"), e.detail());
	}

	@Test
	void customFilterOnSyntheticChunks() throws Exception {
		GroupFilter filter = FilterParser.parseWithWarnings("Custom = " + quote("entities != null && poi == null"),
				options()).filter();
		CompoundTag tag = new CompoundTag();
		FilterContext context = FilterContext.EMPTY;
		assertTrue(filter.evaluate(SimpleChunkData.at(0, 0).region(tag).entities(new CompoundTag()).build(), context)
				.matched());
		assertFalse(filter.evaluate(SimpleChunkData.at(0, 0).region(tag).build(), context).matched());
	}

	// ---- Script ----

	@Test
	void scriptFilterWithHooks() throws Exception {
		String key = "mcase.filter.test.hooks." + System.nanoTime();
		String code = """
				count = 0
				def before() { count = 0; System.setProperty('%1$s.before', 'yes') }
				def filter(chunk) { count++; chunk.region.getInt('xPos', 0) < 0 }
				def after() { System.setProperty('%1$s.count', String.valueOf(count)) }
				""".formatted(key);
		FilterRunner.Result result = run("Script = " + quote(code));
		assertEquals(18, result.totals().chunksMatched());
		assertEquals("yes", System.getProperty(key + ".before"));
		assertEquals("18", System.getProperty(key + ".count"));
	}

	@Test
	void scriptFilterHooksAreCalledByTheCaller() throws Exception {
		String key = "mcase.filter.test.caller." + System.nanoTime();
		String code = "def filter(c) { true }\ndef before() { System.setProperty('" + key + "', 'b') }\n"
				+ "def after() { System.setProperty('" + key + "', System.getProperty('" + key + "') + 'a') }";
		GroupFilter filter = FilterParser.parseWithWarnings("Script = " + quote(code), options()).filter();
		filter.before();
		filter.after();
		assertEquals("ba", System.getProperty(key));
	}

	@Test
	void scriptFilterNeedsAFilterFunction() {
		FilterParseException e = assertThrows(FilterParseException.class,
				() -> FilterParser.parseWithWarnings("Script = " + quote("def other(c) { true }"), options()));
		assertTrue(e.detail().contains("filter(chunk)"), e.detail());
		assertThrows(FilterParseException.class,
				() -> FilterParser.parseWithWarnings("Script != " + quote("def filter(c) { true }"), options()));
	}

	@Test
	void scriptFilterMatchesRegion() throws Exception {
		String code = "def filter(c) { true }\ndef matchesRegion(x, z) { x != -1 }";
		RegionResult skipped = run("Script = " + quote(code)).regions().get(0);
		assertEquals(RegionStatus.SKIPPED, skipped.status());
		String all = "def filter(c) { true }\ndef matchesRegion(x, z) { x == -1 && z == 0 }";
		assertEquals(18, scan("Script = " + quote(all)).chunksMatched());
	}

	@Test
	void failingScriptMakesTheChunkUnreadableNotMatched() throws Exception {
		FilterRunner.Result result = run("Script = "
				+ quote("def filter(c) { throw new IllegalStateException('bad chunk') }"));
		assertEquals(18, result.totals().chunksUnreadable());
		assertEquals(0, result.totals().chunksMatched());
		assertTrue(result.regions().get(0).problems().getFirst().contains("bad chunk"),
				result.regions().get(0).problems().toString());
		// a negated group does not turn the failure into a match
		FilterRunner.Result negated = run("!(Script = "
				+ quote("def filter(c) { throw new IllegalStateException('x') }") + ")");
		assertEquals(0, negated.totals().chunksMatched());
	}

	@Test
	void endlessScriptEndsTheRegionQuickly() throws Exception {
		long start = System.nanoTime();
		RegionResult result = run("Script = " + quote("def filter(c) { while (true) { } }")).regions().get(0);
		assertEquals(RegionStatus.UNREADABLE, result.status());
		assertTrue(result.problems().getFirst().contains("timed out"), result.problems().toString());
		assertTrue((System.nanoTime() - start) / 1_000_000 < 3_000, "one timeout, not one per chunk");
	}

	@Test
	void scriptFiltersDoNotShareState() throws Exception {
		String code = "n = 0\ndef filter(c) { n++; n == 1 }";
		ParseOptions options = options();
		GroupFilter a = FilterParser.parseWithWarnings("Script = " + quote(code), options).filter();
		GroupFilter b = FilterParser.parseWithWarnings("Script = " + quote(code), options).filter();
		assertEquals(a, b);
		var chunk = SimpleChunkData.at(0, 0).region(new CompoundTag()).build();
		assertTrue(a.evaluate(chunk, FilterContext.EMPTY).matched());
		assertFalse(a.evaluate(chunk, FilterContext.EMPTY).matched());
		assertTrue(b.evaluate(chunk, FilterContext.EMPTY).matched());
	}
}
