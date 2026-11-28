package de.mcaseserver.core.filter;

import de.mcaseserver.core.chunk.ChunkAccessor;
import de.mcaseserver.core.chunk.ChunkData;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Compares a set of names found in a chunk with a list of names: block ids in the palettes ({@code Palette}), biomes
 * ({@code Biome}), entity ids ({@code Entities}) or structure references ({@code Structures}).
 *
 * <ul>
 * <li>{@code contains}: every listed name is present; {@code !contains}: not every listed name is present
 * <li>{@code intersects}: at least one listed name is present
 * <li>{@code =} (Palette only): the chunk has exactly the listed names; {@code !=}: it does not
 * </ul>
 *
 * <p>Block and biome names need palettes in the paletted container format, so they are
 * {@linkplain Evaluation#markUnsupported() unsupported} for chunks older than DataVersion 2834; so are structures.
 *
 * <p>Name forms: block, biome and entity names are namespaced ids; structure names are stored lower case without
 * {@code minecraft:} and compared that way, so {@code Village}, {@code village} and {@code minecraft:village} are the
 * same structure.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.filters.PaletteFilter, BiomeFilter, EntityFilter,
 * StructureFilter), MIT License.
 *
 * @param type       one of PALETTE, BIOME, ENTITIES, STRUCTURES
 * @param comparator how to compare
 * @param names      the names, without duplicates, in the form described above
 */
public record NameListFilter(FilterType type, Comparator comparator, List<String> names) implements Filter {

	public NameListFilter {
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(comparator, "comparator");
		if (type != FilterType.PALETTE && type != FilterType.BIOME && type != FilterType.ENTITIES
				&& type != FilterType.STRUCTURES) {
			throw new IllegalArgumentException("not a name list filter: " + type);
		}
		if (!type.comparators().contains(comparator)) {
			throw new IllegalArgumentException("comparator " + comparator + " not allowed for filter type " + type);
		}
		names = List.copyOf(new LinkedHashSet<>(names));
		if (names.isEmpty()) {
			throw new IllegalArgumentException("at least one name is required");
		}
	}

	/** Canonical form of a structure name: without {@code minecraft:}, lower case. */
	static String canonicalStructure(String name) {
		String bare = name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
		return bare.toLowerCase(Locale.ROOT);
	}

	@Override
	public boolean matches(Evaluation evaluation) {
		ChunkData data = evaluation.data();
		if (type != FilterType.ENTITIES && data.region() == null) {
			return false;
		}
		ChunkAccessor accessor = evaluation.accessor();
		boolean supported = switch (type) {
			case PALETTE, BIOME -> accessor.supportsBlockData();
			case STRUCTURES -> accessor.supportsStructures();
			default -> true;
		};
		if (!supported) {
			evaluation.markUnsupported();
			return false;
		}
		return compare(present(accessor, data));
	}

	private Set<String> present(ChunkAccessor accessor, ChunkData data) {
		return switch (type) {
			case PALETTE -> accessor.blockNames(data);
			case BIOME -> accessor.biomeNames(data);
			case STRUCTURES -> {
				Set<String> ids = new HashSet<>();
				for (String id : accessor.structureReferences(data)) {
					ids.add(canonicalStructure(id));
				}
				yield ids;
			}
			default -> accessor.entityIds(data);
		};
	}

	private boolean compare(Set<String> present) {
		return switch (comparator) {
			case CONTAINS -> present.containsAll(names);
			case CONTAINS_NOT -> !present.containsAll(names);
			case INTERSECTS -> intersects(present);
			case EQUAL -> present.equals(new HashSet<>(names));
			case NOT_EQUAL -> !present.equals(new HashSet<>(names));
			default -> false;
		};
	}

	private boolean intersects(Set<String> present) {
		for (String name : names) {
			if (present.contains(name)) {
				return true;
			}
		}
		return false;
	}

	@Override
	public String toString() {
		NameRegistries registries = NameRegistries.bundled();
		StringBuilder sb = new StringBuilder();
		for (String name : names) {
			if (!sb.isEmpty()) {
				sb.append(',');
			}
			boolean known = switch (type) {
				case PALETTE -> true;
				case BIOME -> registries.isBiome(name);
				case ENTITIES -> registries.isEntity(name);
				default -> registries.isStructure(name);
			};
			sb.append(known ? name : "'" + name + "'");
		}
		return type.queryName() + " " + comparator.query() + " " + FilterText.value(sb.toString());
	}
}
