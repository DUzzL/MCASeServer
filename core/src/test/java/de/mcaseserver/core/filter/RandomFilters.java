package de.mcaseserver.core.filter;

import de.mcaseserver.core.filter.CircleFilter.Circle;
import de.mcaseserver.core.filter.GroupFilter.Term;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Function;

/** Random filter trees for property tests. All randomness comes from the given {@link Random}. */
final class RandomFilters {
	private static final String[] KNOWN_BLOCKS = {"minecraft:stone", "minecraft:grass_block", "minecraft:air",
		"minecraft:deepslate_diamond_ore"};
	private static final String[] KNOWN_BIOMES = {"minecraft:plains", "minecraft:desert", "minecraft:snowy_taiga"};
	private static final String[] KNOWN_ENTITIES = {"minecraft:zombie", "minecraft:item", "minecraft:pig"};
	private static final String[] KNOWN_STRUCTURES = {"village", "igloo", "mineshaft", "village_plains"};
	private static final String[] KNOWN_STATUSES = {"full", "empty", "structure_starts", "initialize_light"};
	private static final String[] DIMENSIONS = {"minecraft:overworld", "minecraft:the_nether", "ns:a/b", "custom"};
	private static final String ID_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789_.-";
	private static final String PATH_CHARS = ID_CHARS + "/";
	private static final String STATUS_CHARS = "abcXYZ019_.-:;'\"\\ ,";

	private RandomFilters() {
	}

	static <T> T pick(Random rnd, T[] values) {
		return values[rnd.nextInt(values.length)];
	}

	static String chars(Random rnd, String alphabet, int min, int max) {
		int length = min + rnd.nextInt(max - min + 1);
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < length; i++) {
			sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
		}
		return sb.toString();
	}

	static String namespacedId(Random rnd) {
		return chars(rnd, ID_CHARS, 1, 6) + ":" + chars(rnd, PATH_CHARS, 1, 6);
	}

	static Comparator comparator(Random rnd, FilterType type) {
		List<Comparator> all = new ArrayList<>(type.comparators());
		all.sort(null);
		return all.get(rnd.nextInt(all.size()));
	}

	private static <T> List<T> list(Random rnd, int max, Function<Random, T> element) {
		int size = 1 + rnd.nextInt(max);
		List<T> result = new ArrayList<>();
		for (int i = 0; i < size; i++) {
			result.add(element.apply(rnd));
		}
		return result;
	}

	static NumberFilter number(Random rnd) {
		FilterType[] types = {FilterType.DATA_VERSION, FilterType.INHABITED_TIME, FilterType.X_POS, FilterType.Y_POS,
			FilterType.Z_POS, FilterType.TIMESTAMP, FilterType.LAST_UPDATE, FilterType.LIGHT_POPULATED,
			FilterType.ENTITY_AMOUNT, FilterType.PROTO_ENTITY_AMOUNT, FilterType.TILE_ENTITY_AMOUNT,
			FilterType.BORDER};
		FilterType type = pick(rnd, types);
		long value = switch (type) {
			case DATA_VERSION -> rnd.nextInt(6000);
			case INHABITED_TIME, LAST_UPDATE -> rnd.nextLong() >> rnd.nextInt(64);
			case X_POS, Y_POS, Z_POS -> rnd.nextInt(200) - 100;
			case TIMESTAMP -> rnd.nextInt();
			case LIGHT_POPULATED -> rnd.nextInt(2);
			case BORDER -> rnd.nextInt(9);
			default -> rnd.nextInt(10);
		};
		return new NumberFilter(type, comparator(rnd, type), value);
	}

	static NameListFilter names(Random rnd) {
		FilterType[] types = {FilterType.PALETTE, FilterType.BIOME, FilterType.ENTITIES, FilterType.STRUCTURES};
		FilterType type = pick(rnd, types);
		List<String> names = switch (type) {
			case PALETTE -> list(rnd, 4, r -> r.nextBoolean() ? pick(r, KNOWN_BLOCKS) : namespacedId(r));
			case BIOME -> list(rnd, 3, r -> r.nextBoolean() ? pick(r, KNOWN_BIOMES) : namespacedId(r));
			case ENTITIES -> list(rnd, 3, r -> r.nextBoolean() ? pick(r, KNOWN_ENTITIES) : namespacedId(r));
			default -> list(rnd, 3, r -> r.nextBoolean() ? pick(r, KNOWN_STRUCTURES)
					: chars(r, PATH_CHARS, 1, 8) + ":" + chars(r, PATH_CHARS, 1, 8));
		};
		return new NameListFilter(type, comparator(rnd, type), names);
	}

	static StatusFilter status(Random rnd) {
		String status;
		if (rnd.nextBoolean()) {
			status = pick(rnd, KNOWN_STATUSES);
		} else {
			do {
				status = chars(rnd, STATUS_CHARS, 1, 8);
			} while (status.startsWith("minecraft:") || status.isBlank());
		}
		return new StatusFilter(comparator(rnd, FilterType.STATUS), status);
	}

	static CircleFilter circle(Random rnd) {
		List<Circle> circles = list(rnd, 3,
				r -> new Circle(r.nextInt(200_001) - 100_000, r.nextInt(200_001) - 100_000, r.nextInt(500)));
		return new CircleFilter(comparator(rnd, FilterType.CIRCLE), circles);
	}

	static PlayerFilter player(Random rnd) {
		FilterType type = rnd.nextBoolean() ? FilterType.PLAYER_LOCATION : FilterType.PLAYER_SPAWN;
		return new PlayerFilter(type, comparator(rnd, type), pick(rnd, DIMENSIONS));
	}

	static SelectionFilter selection(Random rnd) {
		return new SelectionFilter(comparator(rnd, FilterType.SELECTION),
				chars(rnd, "abcXYZ019_.-", 1, 12));
	}

	static CompressionFilter compression(Random rnd) {
		CompressionFilter.Kind[] kinds = CompressionFilter.Kind.values();
		return new CompressionFilter(comparator(rnd, FilterType.COMPRESSION), pick(rnd, kinds));
	}

	/** Any filter type, with values that exercise quoting. */
	static Filter anyLeaf(Random rnd) {
		return switch (rnd.nextInt(8)) {
			case 0 -> number(rnd);
			case 1 -> names(rnd);
			case 2 -> status(rnd);
			case 3 -> circle(rnd);
			case 4 -> player(rnd);
			case 5 -> selection(rnd);
			case 6 -> compression(rnd);
			default -> number(rnd);
		};
	}

	/** A group tree; the root is never negated (parsing never produces a negated root). */
	static GroupFilter tree(Random rnd, int depth, Function<Random, Filter> leaf) {
		return group(rnd, depth, leaf, false);
	}

	private static GroupFilter group(Random rnd, int depth, Function<Random, Filter> leaf, boolean mayNegate) {
		int count = rnd.nextInt(5);
		List<Term> terms = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			Operator op = rnd.nextBoolean() ? Operator.AND : Operator.OR;
			Filter child = depth > 0 && rnd.nextInt(4) == 0 ? group(rnd, depth - 1, leaf, true) : leaf.apply(rnd);
			terms.add(new Term(op, child));
		}
		return new GroupFilter(mayNegate && rnd.nextInt(3) == 0, terms);
	}
}
