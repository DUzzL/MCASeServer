package de.mcaseserver.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Mixin rejects any class in the mixin package that is not a registered mixin as soon as other code references it
 * (the server then crashes at start-up). Every class there must be listed, and nothing else may live there.
 */
class MixinConfigTest {
	private static final Path MIXIN_SOURCES = Path.of("src/main/java/de/mcaseserver/fabric/mixin");
	private static final Path CONFIG = Path.of("src/main/resources/mcaseserver.mixins.json");

	@Test
	void everyClassInTheMixinPackageIsARegisteredMixin() throws IOException {
		Set<String> sources = new TreeSet<>();
		try (Stream<Path> files = Files.list(MIXIN_SOURCES)) {
			files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".java"))
					.forEach(n -> sources.add(n.substring(0, n.length() - ".java".length())));
		}
		String json = Files.readString(CONFIG, StandardCharsets.UTF_8);
		Matcher block = Pattern.compile("\"mixins\"\\s*:\\s*\\[([^\\]]*)]").matcher(json);
		assertTrue(block.find(), "mixins array missing");
		Set<String> registered = new TreeSet<>();
		Matcher name = Pattern.compile("\"([A-Za-z0-9_.]+)\"").matcher(block.group(1));
		while (name.find()) {
			registered.add(name.group(1));
		}
		assertEquals(sources, registered, "classes in the mixin package must match the registered mixins exactly");
		for (String source : sources) {
			String code = Files.readString(MIXIN_SOURCES.resolve(source + ".java"), StandardCharsets.UTF_8);
			assertTrue(code.contains("@Mixin("), source + " lives in the mixin package but is not a mixin");
		}
	}
}
