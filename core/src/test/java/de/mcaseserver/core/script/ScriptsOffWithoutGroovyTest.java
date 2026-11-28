package de.mcaseserver.core.script;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.change.ChangeParseException;
import de.mcaseserver.core.change.ChangeParser;
import de.mcaseserver.core.filter.FilterParseException;
import de.mcaseserver.core.filter.FilterParser;
import de.mcaseserver.core.filter.NameRegistries;
import de.mcaseserver.core.filter.ParseOptions;
import de.mcaseserver.core.overlay.Overlay;
import de.mcaseserver.core.overlay.OverlayFormatException;
import de.mcaseserver.core.overlay.OverlayType;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * With scripts off nothing may touch Groovy: the server must work, and refuse scripts, even if the Groovy jar were
 * missing. Runs the parsers in a separate JVM whose class path has no Groovy.
 */
class ScriptsOffWithoutGroovyTest {

	/** Entry point of the child JVM. */
	public static void main(String[] args) throws Exception {
		ScriptEngine off = new ScriptEngine(ScriptPolicy.off());
		check(!off.enabled());
		for (ParseOptions options : List.of(ParseOptions.defaults(), ParseOptions.defaults().withScripts(off))) {
			try {
				FilterParser.parseWithWarnings("xPos > 1 AND Custom = true", options);
				throw new AssertionError("filter accepted");
			} catch (FilterParseException e) {
				check(e.detail().contains("scripts disabled"));
			}
		}
		try {
			ChangeParser.parse("Script = \"x\"", NameRegistries.bundled(), off);
			throw new AssertionError("change accepted");
		} catch (ChangeParseException e) {
			check(e.detail().equals("scripts disabled"));
		}
		try {
			Overlay.parse(OverlayType.SCRIPT, true, "0", "1", 0f, 1f, "x", ZoneOffset.UTC, off);
			throw new AssertionError("overlay accepted");
		} catch (OverlayFormatException e) {
			check(e.getMessage().contains("scripts disabled"));
		}
		try {
			off.compile("1");
			throw new AssertionError("compiled");
		} catch (ScriptsDisabledException e) {
			check(e.getMessage().equals("scripts disabled"));
		}
		check(FilterParser.parse("xPos > 1").toString().equals("xPos > 1"));
		System.out.println("OK");
	}

	private static void check(boolean condition) {
		if (!condition) {
			throw new AssertionError("check failed");
		}
	}

	@Test
	void parsersRefuseScriptsWithoutLoadingGroovy() throws Exception {
		List<String> entries = new ArrayList<>();
		for (String entry : System.getProperty("java.class.path").split(File.pathSeparator, -1)) {
			if (!Path.of(entry).getFileName().toString().toLowerCase(java.util.Locale.ROOT).contains("groovy")) {
				entries.add(entry);
			}
		}
		Path java = Path.of(System.getProperty("java.home"), "bin", "java");
		Process process = new ProcessBuilder(java.toString(), "-cp", String.join(File.pathSeparator, entries),
				ScriptsOffWithoutGroovyTest.class.getName()).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assertTrue(process.waitFor(60, TimeUnit.SECONDS));
		assertEquals(0, process.exitValue(), output);
		assertTrue(output.contains("OK"), output);
	}
}
