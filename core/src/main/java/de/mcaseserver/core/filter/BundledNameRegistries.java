package de.mcaseserver.core.filter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Name lists from the class path ({@code /mcaseserver/registry/*.txt}, one name per line), loaded on first use.
 *
 * <p>The lists are taken from MCA Selector (net.querz.mcaselector, resources {@code mapping/registry}), MIT License.
 */
final class BundledNameRegistries implements NameRegistries {
	static final BundledNameRegistries INSTANCE = new BundledNameRegistries();

	private static final class Lists {
		static final Set<String> BLOCKS = load("blocks.txt");
		static final Set<String> ENTITIES = load("entities.txt");
		static final Set<String> BIOMES = load("biomes.txt");
		static final Set<String> STATUSES = load("status.txt");
		static final Set<String> STRUCTURES = load("structures.txt");
		static final Map<Integer, String> BIOME_IDS = loadBiomeIds();
	}

	private BundledNameRegistries() {
	}

	@Override
	public boolean isBlock(String id) {
		return inNamespace(Lists.BLOCKS, id);
	}

	@Override
	public boolean isEntity(String id) {
		return inNamespace(Lists.ENTITIES, id);
	}

	@Override
	public boolean isBiome(String id) {
		return Lists.BIOMES.contains(id);
	}

	@Override
	public Optional<String> biomeOfLegacyId(int legacyId) {
		return Optional.ofNullable(Lists.BIOME_IDS.get(legacyId));
	}

	@Override
	public boolean isStatus(String name) {
		return Lists.STATUSES.contains(name);
	}

	@Override
	public boolean isStructure(String name) {
		return Lists.STRUCTURES.contains(name);
	}

	/** The lists store bare vanilla names; only {@code minecraft:} ids are looked up. */
	private static boolean inNamespace(Set<String> bare, String id) {
		return id.startsWith("minecraft:") && bare.contains(id.substring("minecraft:".length()));
	}

	private static Set<String> load(String file) {
		Set<String> result = new HashSet<>();
		for (String line : lines(file)) {
			result.add(line);
		}
		return Set.copyOf(result);
	}

	private static Map<Integer, String> loadBiomeIds() {
		Map<Integer, String> result = new HashMap<>();
		for (String line : lines("biome_ids.txt")) {
			int space = line.indexOf(' ');
			if (space < 1) {
				throw new IllegalStateException("bad line in biome_ids.txt: " + line);
			}
			result.put(Integer.parseInt(line.substring(0, space)), line.substring(space + 1));
		}
		return Map.copyOf(result);
	}

	private static List<String> lines(String file) {
		String path = "/mcaseserver/registry/" + file;
		try (InputStream in = BundledNameRegistries.class.getResourceAsStream(path)) {
			if (in == null) {
				throw new IllegalStateException("missing resource " + path);
			}
			List<String> lines = new ArrayList<>();
			try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
				String line;
				while ((line = reader.readLine()) != null) {
					String trimmed = line.trim();
					if (!trimmed.isEmpty()) {
						lines.add(trimmed);
					}
				}
			}
			return lines;
		} catch (IOException e) {
			throw new UncheckedIOException("cannot read " + path, e);
		}
	}
}
