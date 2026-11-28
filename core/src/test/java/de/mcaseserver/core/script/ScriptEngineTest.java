package de.mcaseserver.core.script;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.SimpleChunkData;
import de.mcaseserver.core.nbt.CompoundTag;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class ScriptEngineTest {
	private static final Duration SHORT = Duration.ofMillis(300);

	static ScriptEngine engine() {
		return new ScriptEngine(ScriptPolicy.on().withTimeout(SHORT));
	}

	static Map<String, java.util.function.Supplier<Object>> chunkVariables(CompoundTag region) {
		return ScriptChunk.of(SimpleChunkData.at(3, -4).region(region).timestamp(77).build()).variables();
	}

	@Test
	void disabledEngineRefusesEverything() {
		ScriptEngine disabled = new ScriptEngine(ScriptPolicy.off());
		assertFalse(disabled.enabled());
		assertThrows(ScriptsDisabledException.class, () -> disabled.compile("1 + 1"));
		assertEquals("scripts disabled", new ScriptsDisabledException().getMessage());
	}

	@Test
	void bodyReturnsLastExpressionAndSeesChunkVariables() throws Exception {
		CompoundTag region = new CompoundTag();
		region.putInt("DataVersion", 4000);
		CompiledScript script = engine().compile("region.getInt('DataVersion', 0) > 3000 && chunk.x == 3");
		assertEquals(true, script.evaluate(chunkVariables(region)));
		CompiledScript viaChunk = engine().compile("chunk.region.getInt('DataVersion', 0) > 3000 && chunkZ == -4");
		assertEquals(true, viaChunk.evaluate(chunkVariables(region)));
		assertEquals(77, engine().compile("timestamp").evaluate(chunkVariables(region)));
		assertEquals(4000, engine().compile("dataVersion").evaluate(chunkVariables(region)));
	}

	@Test
	void absentPartsAreNull() throws Exception {
		Object result = engine().compile("entities == null && poi == null && region != null")
				.evaluate(chunkVariables(new CompoundTag()));
		assertEquals(true, result);
	}

	@Test
	void scriptsCanUseTheNbtClassesByType() throws Exception {
		// proves that the Groovy class reader copes with our class files (major version 69) when it resolves a type
		CompiledScript script = engine().compile("""
				CompoundTag tag = new CompoundTag()
				tag.putInt('a', 5)
				CompoundTag typed = region
				typed.putString('seen', 'yes')
				tag.getInt('a', 0) + 1
				""");
		CompoundTag region = new CompoundTag();
		assertEquals(6, script.evaluate(chunkVariables(region)));
		assertEquals("yes", region.getString("seen"));
	}

	@Test
	void tagSubtypesAreImportedByDefault() throws Exception {
		Object value = engine().compile("def t = new Tag.IntTag(4); t.value()").evaluate(Map.of());
		assertEquals(4, value);
	}

	@Test
	void sameTextIsCompiledOnce() throws Exception {
		ScriptEngine engine = engine();
		assertSame(engine.compile("1 + 2"), engine.compile("1 + 2"));
		assertNotSame(engine.compile("1 + 2"), engine.compile("1 + 3"));
	}

	@Test
	void compileErrorHasLineAndColumn() {
		ScriptCompileException e = assertThrows(ScriptCompileException.class,
				() -> engine().compile("def a = 1\ndef b = (2 +\ndef c = 3"));
		assertTrue(e.line() >= 2, "line " + e.line());
		assertTrue(e.column() >= 1, "column " + e.column());
		assertTrue(e.getMessage().startsWith("line "), e.getMessage());
	}

	@Test
	void compileErrorOnFirstLine() {
		ScriptCompileException e = assertThrows(ScriptCompileException.class, () -> engine().compile("1 +* 2"));
		assertEquals(1, e.line());
		assertTrue(e.column() > 1);
	}

	@Test
	void compilingDoesNotRunTheScript() throws Exception {
		String marker = "de.mcaseserver.test.compile." + System.nanoTime();
		engine().compile("System.setProperty('" + marker + "', 'ran')");
		assertNull(System.getProperty(marker));
	}

	@Test
	void sizeAndEmptyLimits() {
		ScriptEngine engine = engine();
		String atLimit = "1" + " ".repeat(ScriptPolicy.MAX_SCRIPT_BYTES - 1);
		assertDoesNotThrowCompile(engine, atLimit);
		ScriptCompileException tooLarge = assertThrows(ScriptCompileException.class,
				() -> engine.compile(atLimit + " "));
		assertTrue(tooLarge.detail().contains("larger than"), tooLarge.detail());
		// the limit counts bytes, not chars: 3 bytes per character
		String multibyte = "'" + "€".repeat(ScriptPolicy.MAX_SCRIPT_BYTES / 3) + "'";
		assertThrows(ScriptCompileException.class, () -> engine.compile(multibyte));
		assertThrows(ScriptCompileException.class, () -> engine.compile("   "));
	}

	private static void assertDoesNotThrowCompile(ScriptEngine engine, String text) {
		try {
			engine.compile(text);
		} catch (ScriptCompileException e) {
			throw new AssertionError(e);
		}
	}

	@Test
	void infiniteLoopIsInterrupted() throws Exception {
		CompiledScript script = engine().compile("while (true) { }");
		long start = System.nanoTime();
		ScriptTimeoutException e = assertThrows(ScriptTimeoutException.class, () -> script.evaluate(Map.of()));
		long ms = (System.nanoTime() - start) / 1_000_000;
		assertTrue(ms < 5_000, "took " + ms + " ms");
		assertTrue(e.getMessage().contains("timed out"), e.getMessage());
	}

	@Test
	void infiniteRecursionAndMethodLoopsAreStopped() throws Exception {
		ScriptEngine engine = engine();
		ScriptExecutionException recursion = assertThrows(ScriptExecutionException.class,
				() -> engine.compile("def f(n) { f(n + 1) }; f(0)").evaluate(Map.of()));
		assertNotNullMessage(recursion);
		assertThrows(ScriptTimeoutException.class,
				() -> engine.compile("def spin() { while (true) { Math.abs(1) } }; spin()").evaluate(Map.of()));
		assertThrows(ScriptTimeoutException.class,
				() -> engine.compile("(1..Integer.MAX_VALUE).each { it * 2 }").evaluate(Map.of()));
	}

	private static void assertNotNullMessage(Throwable t) {
		assertTrue(t.getMessage() != null && !t.getMessage().isEmpty());
	}

	@Test
	void manyCheapCallsSpanningMoreThanTheTimeoutAllSucceed() throws Exception {
		// TimedInterrupt starts its clock when the script object is created; a reused object would fail here
		ScriptEngine engine = new ScriptEngine(ScriptPolicy.on().withTimeout(Duration.ofMillis(200)));
		CompiledScript body = engine.compile("region != null");
		ScriptSession session = engine.compile("def filter(c) { true }").newSession();
		long end = System.nanoTime() + Duration.ofMillis(700).toNanos();
		int calls = 0;
		while (System.nanoTime() < end) {
			assertEquals(true, body.evaluate(chunkVariables(new CompoundTag())));
			assertEquals(true, session.call("filter", new Object[] {null}));
			calls++;
			Thread.sleep(5);
		}
		assertTrue(calls > 10);
	}

	@Test
	void interruptedThreadStopsTheScript() throws Exception {
		CompiledScript script = new ScriptEngine(ScriptPolicy.on().withTimeout(Duration.ofMinutes(5)))
				.compile("while (true) { }");
		Thread.currentThread().interrupt();
		try {
			ScriptExecutionException e = assertThrows(ScriptExecutionException.class,
					() -> script.evaluate(Map.of()));
			assertTrue(e.getMessage().contains("interrupted"), e.getMessage());
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			assertTrue(Thread.interrupted());
		}
	}

	@Test
	void runtimeErrorMentionsTheScriptLine() throws Exception {
		CompiledScript script = engine().compile("def a = 1\ndef b = a.nothing()\nb");
		ScriptExecutionException e = assertThrows(ScriptExecutionException.class, () -> script.evaluate(Map.of()));
		assertTrue(e.getMessage().contains("script line 2"), e.getMessage());
		assertEquals(ScriptExecutionException.class, e.getClass());
	}

	@Test
	void assertionAndThrownErrorsAreWrapped() throws Exception {
		ScriptEngine engine = engine();
		assertInstanceOf(ScriptExecutionException.class, assertThrows(ScriptExecutionException.class,
				() -> engine.compile("assert 1 == 2").evaluate(Map.of())));
		ScriptExecutionException checked = assertThrows(ScriptExecutionException.class,
				() -> engine.compile("throw new java.io.IOException('boom')").evaluate(Map.of()));
		assertTrue(checked.getMessage().contains("boom"), checked.getMessage());
	}

	@Test
	void sessionKeepsStateInUndeclaredVariables() throws Exception {
		ScriptSession session = engine().compile("""
				count = 0
				def before() { count = 0 }
				def filter(c) { count++; count }
				def after() { count }
				""").newSession();
		assertTrue(session.defines("filter", 1));
		assertTrue(session.defines("before", 0));
		assertFalse(session.defines("matchesRegion", 2));
		session.call("before");
		assertEquals(1, session.call("filter", new Object[] {null}));
		assertEquals(2, session.call("filter", new Object[] {null}));
		assertEquals(2, session.call("after"));
		assertNull(session.callIfDefined("matchesRegion", 1, 2));
	}

	@Test
	void sessionsDoNotShareState() throws Exception {
		CompiledScript script = engine().compile("n = 0\ndef bump() { n++; n }");
		ScriptSession a = script.newSession();
		ScriptSession b = script.newSession();
		a.call("bump");
		a.call("bump");
		assertEquals(1, b.call("bump"));
	}

	@Test
	void sessionRunsTopLevelOnceAndUnderTheTimeLimit() throws Exception {
		ScriptSession looping = engine().compile("while (true) { }\ndef f() { 1 }").newSession();
		assertThrows(ScriptTimeoutException.class, () -> looping.call("f"));
		// the failure is remembered instead of burning the time limit again
		long start = System.nanoTime();
		assertThrows(ScriptExecutionException.class, () -> looping.call("f"));
		assertTrue((System.nanoTime() - start) / 1_000_000 < 200);
	}

	@Test
	void requireFunction() throws Exception {
		CompiledScript script = engine().compile("def filter(chunk) { true }");
		script.requireFunction("filter", 1, "filter(chunk)");
		ScriptCompileException e = assertThrows(ScriptCompileException.class,
				() -> script.requireFunction("get", 1, "get(chunk)"));
		assertEquals("script must define the function get(chunk)", e.getMessage());
	}

	@Test
	void evaluateIsSafeInParallel() throws Exception {
		ScriptEngine engine = new ScriptEngine(ScriptPolicy.on().withTimeout(Duration.ofSeconds(5)));
		CompiledScript script = engine.compile("region.getInt('n', -1) * 2");
		ExecutorService pool = Executors.newFixedThreadPool(8);
		try {
			List<Callable<Boolean>> tasks = new java.util.ArrayList<>();
			for (int i = 0; i < 200; i++) {
				int n = i;
				tasks.add(() -> {
					CompoundTag region = new CompoundTag();
					region.putInt("n", n);
					return ((Integer) script.evaluate(chunkVariables(region))) == n * 2;
				});
			}
			for (Future<Boolean> f : pool.invokeAll(tasks)) {
				assertTrue(f.get());
			}
		} finally {
			pool.shutdownNow();
		}
	}
}
