package de.mcaseserver.core.overlay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.script.ScriptEngine;
import de.mcaseserver.core.script.ScriptPolicy;
import de.mcaseserver.core.selection.RegionCoord;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Script overlay. */
class OverlayScriptTest {
	private static final RegionCoord REGION = new RegionCoord(-1, 0);

	@TempDir
	Path tmp;

	private static ScriptEngine engine() {
		return new ScriptEngine(ScriptPolicy.on().withTimeout(Duration.ofMillis(400)));
	}

	private static Overlay overlay(String script, ScriptEngine engine) {
		return Overlay.parse(OverlayType.SCRIPT, true, "-40", "40", 0.66f, 0f, script, ZoneOffset.UTC, engine);
	}

	private RegionFolders folders() throws Exception {
		Path region = Path.of(Objects.requireNonNull(
				OverlayScriptTest.class.getResource("/fixtures/world26_3/deflate")).toURI());
		return new RegionFolders(region, Files.createDirectories(tmp.resolve("entities")),
				Files.createDirectories(tmp.resolve("poi")));
	}

	private RegionValues compute(Overlay overlay, ScriptEngine engine) throws Exception {
		return OverlayValues.compute(folders(), REGION, overlay, RegionReadLimits.DEFAULT, () -> false, engine);
	}

	// ---- disabled ----

	@Test
	void disabledEverywhere() {
		ScriptEngine off = new ScriptEngine(ScriptPolicy.off());
		for (ScriptEngine engine : new ScriptEngine[] {null, off}) {
			OverlayFormatException e = assertThrows(OverlayFormatException.class,
					() -> overlay("def get(chunk) { 1 }", engine));
			assertTrue(e.getMessage().contains("scripts disabled"), e.getMessage());
			OverlayFormatException json = assertThrows(OverlayFormatException.class, () -> OverlayJson.parse(
					"[{\"type\":\"SCRIPT\",\"active\":true,\"script\":\"def get(chunk) { 1 }\"}]", engine));
			assertTrue(json.getMessage().contains("scripts disabled"), json.getMessage());
		}
		OverlayFormatException plain = assertThrows(OverlayFormatException.class, () -> Overlay.parse(
				OverlayType.SCRIPT, true, "0", "1", 0f, 1f, "def get(chunk) { 1 }", ZoneOffset.UTC));
		assertTrue(plain.getMessage().contains("scripts disabled"), plain.getMessage());
		assertThrows(OverlayFormatException.class, () -> new Overlay(OverlayType.SCRIPT, true, 0, 1, null, null, 0f, 1f,
				List.of(), null, null));
	}

	@Test
	void computeRefusesScriptOverlaysWithoutAnEnabledEngine() throws Exception {
		Overlay overlay = overlay("def get(chunk) { 1 }", engine());
		for (ScriptEngine engine : new ScriptEngine[] {null, new ScriptEngine(ScriptPolicy.off())}) {
			IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> compute(overlay, engine));
			assertEquals("scripts disabled", e.getMessage());
		}
		// the four argument form has no engine at all
		assertThrows(IllegalArgumentException.class, () -> OverlayValues.compute(folders(), REGION, overlay,
				RegionReadLimits.DEFAULT));
	}

	// ---- enabled ----

	@Test
	void scriptOverlayReturnsValuesPerChunk() throws Exception {
		ScriptEngine engine = engine();
		Overlay overlay = overlay("def get(chunk) { chunk.x + chunk.z * 100 }", engine);
		assertEquals(OverlayType.SCRIPT, overlay.type());
		assertTrue(overlay.isValid());
		RegionValues values = compute(overlay, engine);
		assertEquals(RegionValues.Status.OK, values.status());
		assertEquals(List.of(), values.problems());
		int seen = 0;
		for (int i = 0; i < 1024; i++) {
			if (values.hasValue(i)) {
				int x = -32 + (i & 31);
				int z = i >> 5;
				assertEquals(x + z * 100L, values.value(i), "chunk " + i);
				seen++;
			}
		}
		assertEquals(18, seen);
	}

	@Test
	void scriptOverlayReadsRegionTags() throws Exception {
		ScriptEngine engine = engine();
		RegionValues values = compute(overlay("def get(chunk) { chunk.region.getInt('DataVersion', 0) - 5000 }",
				engine), engine);
		long count = 0;
		for (int i = 0; i < 1024; i++) {
			if (values.hasValue(i)) {
				assertEquals(23L, values.value(i));
				count++;
			}
		}
		assertEquals(18, count);
	}

	@Test
	void anyNumberIsAValueAndNullIsZero() throws Exception {
		ScriptEngine engine = engine();
		for (String result : List.of("2.9d", "2L", "(short) 2", "new BigDecimal('2.5')")) {
			RegionValues values = compute(overlay("def get(chunk) { " + result + " }", engine), engine);
			assertEquals(2L, values.value(values.has().stream().min().getAsInt()), result);
		}
		RegionValues zero = compute(overlay("def get(chunk) { null }", engine), engine);
		assertEquals(18, zero.valueCount());
		assertEquals(0L, zero.value(zero.has().stream().min().getAsInt()));
	}

	@Test
	void aScriptThatReturnsSomethingElseMakesTheChunkUnreadable() throws Exception {
		ScriptEngine engine = engine();
		RegionValues values = compute(overlay("def get(chunk) { 'many' }", engine), engine);
		assertEquals(18, values.unreadable());
		assertEquals(0, values.valueCount());
		assertTrue(values.problems().getFirst().contains("must return a number"), values.problems().toString());
		RegionValues failing = compute(overlay("def get(chunk) { throw new IllegalStateException('nope') }", engine),
				engine);
		assertEquals(18, failing.unreadable());
		assertTrue(failing.problems().getFirst().contains("nope"), failing.problems().toString());
	}

	@Test
	void endlessScriptEndsTheRegion() throws Exception {
		ScriptEngine engine = engine();
		long start = System.nanoTime();
		RegionValues values = compute(overlay("def get(chunk) { while (true) { } }", engine), engine);
		assertEquals(RegionValues.Status.UNREADABLE, values.status());
		assertTrue(values.problems().getFirst().contains("timed out"), values.problems().toString());
		assertTrue((System.nanoTime() - start) / 1_000_000 < 3_000);
	}

	@Test
	void scriptStateIsPerCompute() throws Exception {
		ScriptEngine engine = engine();
		Overlay overlay = overlay("n = 0\ndef get(chunk) { n++; n }", engine);
		RegionValues first = compute(overlay, engine);
		RegionValues second = compute(overlay, engine);
		assertEquals(18L, first.value(first.has().stream().max().getAsInt()));
		assertEquals(18L, second.value(second.has().stream().max().getAsInt()));
	}

	// ---- creation and exchange format ----

	@Test
	void compileErrorsAndMissingFunction() {
		ScriptEngine engine = engine();
		OverlayFormatException syntax = assertThrows(OverlayFormatException.class,
				() -> overlay("def get(chunk) {\n 1 +* 2 }", engine));
		assertTrue(syntax.getMessage().startsWith("invalid script: line 2, column"), syntax.getMessage());
		OverlayFormatException missing = assertThrows(OverlayFormatException.class,
				() -> overlay("def other(chunk) { 1 }", engine));
		assertTrue(missing.getMessage().contains("get(chunk)"), missing.getMessage());
		OverlayFormatException big = assertThrows(OverlayFormatException.class,
				() -> overlay("def get(c) { 1 }" + " ".repeat(ScriptPolicy.MAX_SCRIPT_BYTES), engine));
		assertTrue(big.getMessage().contains("larger than"), big.getMessage());
	}

	@Test
	void boundsAreStillChecked() {
		assertThrows(OverlayFormatException.class, () -> Overlay.parse(OverlayType.SCRIPT, true, "5", "5", 0f, 1f,
				"def get(chunk) { 1 }", ZoneOffset.UTC, engine()));
	}

	@Test
	void jsonRoundTripCarriesTheScriptText() {
		ScriptEngine engine = engine();
		Overlay overlay = overlay("def get(chunk) {\n  chunk.x\n}", engine);
		String json = OverlayJson.write(List.of(overlay));
		assertTrue(json.contains("\"script\""), json);
		assertFalse(json.contains("multiValues"), json);
		List<Overlay> again = OverlayJson.parse(json, engine);
		assertEquals(List.of(overlay), again);
		assertEquals(overlay.script(), again.getFirst().script());
	}

	@Test
	void jsonFromTheOriginalNamesAFileInsteadOfCarryingCode() {
		String original = "[{\"type\":\"SCRIPT\",\"active\":true,\"min\":0,\"max\":5,\"multiValues\":[\"C:/x/a.groovy\"],"
				+ "\"rawMultiValues\":\"C:/x/a.groovy\",\"minHue\":0.1,\"maxHue\":0.9}]";
		OverlayFormatException e = assertThrows(OverlayFormatException.class,
				() -> OverlayJson.parse(original, engine()));
		assertTrue(e.getMessage().contains("script files are not read"), e.getMessage());
	}

	@Test
	void withActiveKeepsTheScript() {
		Overlay overlay = overlay("def get(chunk) { 1 }", engine());
		assertEquals("def get(chunk) { 1 }", overlay.withActive(false).script());
		assertFalse(overlay.withActive(false).active());
	}
}
