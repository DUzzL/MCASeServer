package de.mcaseserver.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.SimpleChunkData;
import de.mcaseserver.core.filter.FilterContext.PlayerPoint;
import de.mcaseserver.core.filter.GroupFilter.Term;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;

/** The region prefilter must never skip a region that holds a matching chunk. */
class RegionPrefilterTest {
	private static final String[] DIMS = {"minecraft:overworld", "minecraft:the_nether"};

	private static GroupFilter parse(String text) {
		try {
			return FilterParser.parse(text);
		} catch (FilterParseException e) {
			throw new AssertionError(text, e);
		}
	}

	private static RegionMatch match(String query, int regionX, int regionZ) {
		return parse(query).matchRegion(new RegionCoord(regionX, regionZ), FilterContext.EMPTY);
	}

	// ---- random model ----

	private static Filter randomLeaf(Random rnd) {
		return switch (rnd.nextInt(7)) {
			case 0, 1 -> {
				FilterType type = rnd.nextBoolean() ? FilterType.X_POS : FilterType.Z_POS;
				yield new NumberFilter(type, RandomFilters.comparator(rnd, type), rnd.nextInt(160) - 70);
			}
			case 2 -> {
				List<CircleFilter.Circle> circles = new ArrayList<>();
				int count = 1 + rnd.nextInt(2);
				for (int i = 0; i < count; i++) {
					circles.add(new CircleFilter.Circle(rnd.nextInt(180) - 70, rnd.nextInt(180) - 70, rnd.nextInt(60)));
				}
				yield new CircleFilter(RandomFilters.comparator(rnd, FilterType.CIRCLE), circles);
			}
			case 3 -> new SelectionFilter(RandomFilters.comparator(rnd, FilterType.SELECTION), "sel");
			case 4 -> {
				FilterType type = rnd.nextBoolean() ? FilterType.PLAYER_LOCATION : FilterType.PLAYER_SPAWN;
				yield new PlayerFilter(type, RandomFilters.comparator(rnd, type), RandomFilters.pick(rnd, DIMS));
			}
			default -> new NumberFilter(FilterType.INHABITED_TIME, Comparator.LARGER, 0);
		};
	}

	private static FilterContext randomContext(Random rnd) {
		Selection selection = new Selection();
		int shapes = rnd.nextInt(6);
		for (int i = 0; i < shapes; i++) {
			int kind = rnd.nextInt(3);
			int x = rnd.nextInt(160) - 70;
			int z = rnd.nextInt(160) - 70;
			if (kind == 0) {
				selection.addChunk(new ChunkCoord(x, z));
			} else if (kind == 1) {
				selection.addRegion(new RegionCoord(rnd.nextInt(5) - 2, rnd.nextInt(5) - 2));
			} else {
				for (int dx = 0; dx < 20; dx++) {
					selection.addChunk(new ChunkCoord(x + dx, z));
				}
			}
		}
		if (rnd.nextInt(4) == 0) {
			selection.invert();
		}
		List<PlayerPoint> locations = new ArrayList<>();
		List<PlayerPoint> spawns = new ArrayList<>();
		int players = rnd.nextInt(6);
		for (int i = 0; i < players; i++) {
			PlayerPoint p = new PlayerPoint(RandomFilters.pick(rnd, DIMS), rnd.nextInt(160) - 70, rnd.nextInt(160) - 70);
			(rnd.nextBoolean() ? locations : spawns).add(p);
		}
		return new FilterContext("minecraft:overworld", locations, spawns, Map.of("sel", selection));
	}

	/** Reference semantics of a group: the OR of the AND runs, every leaf evaluated, no short-circuit. */
	private static boolean reference(Filter filter, Evaluation evaluation) {
		if (!(filter instanceof GroupFilter group)) {
			return filter.matches(evaluation);
		}
		boolean any = false;
		boolean run = true;
		for (int i = 0; i < group.terms().size(); i++) {
			Term term = group.terms().get(i);
			if (i > 0 && term.operator() == Operator.OR) {
				any |= run;
				run = true;
			}
			run &= reference(term.filter(), evaluation);
		}
		any |= run;
		return group.negated() != any;
	}

	private static CompoundTag opaqueChunk(Random hash, int x, int z) {
		CompoundTag root = new CompoundTag();
		root.putInt("DataVersion", 5023);
		root.putLong("InhabitedTime", new Random(hash.nextLong() ^ (x * 31L + z)).nextInt(2));
		return root;
	}

	/** Returns the verdict of the prefilter; asserts soundness on the way. */
	private static RegionMatch check(long seed) {
		Random rnd = new Random(seed);
		GroupFilter filter = RandomFilters.tree(rnd, 2, RegionPrefilterTest::randomLeaf);
		FilterContext context = randomContext(rnd);
		RegionCoord region = new RegionCoord(rnd.nextInt(5) - 2, rnd.nextInt(5) - 2);
		Random hash = new Random(seed * 7919);
		long hashSeed = hash.nextLong();
		int matched = 0;
		for (int i = 0; i < 1024; i++) {
			ChunkCoord c = region.chunk(i);
			SimpleChunkData data = SimpleChunkData.at(c).region(opaqueChunk(new Random(hashSeed), c.x(), c.z())).build();
			boolean result = filter.matches(new Evaluation(data, context));
			assertEquals(reference(filter, new Evaluation(data, context)), result, "group semantics for " + filter);
			if (result) {
				matched++;
			}
		}
		RegionMatch match = filter.matchRegion(region, context);
		assertEquals(match != RegionMatch.NONE, filter.mayMatchRegion(region, context));
		if (match == RegionMatch.NONE) {
			assertEquals(0, matched, "NONE but chunks match: " + filter + " in " + region);
		}
		if (match == RegionMatch.FULL) {
			assertEquals(1024, matched, "FULL but chunks fail: " + filter + " in " + region);
		}
		return match;
	}

	@Property(tries = 3000)
	void neverSkipsARegionWithMatchingChunks(@ForAll long seed) {
		check(seed);
	}

	@Test
	void randomModelReachesAllThreeVerdicts() {
		Map<RegionMatch, Integer> seen = new EnumMap<>(RegionMatch.class);
		for (long seed = 0; seed < 4000; seed++) {
			seen.merge(check(seed), 1, Integer::sum);
		}
		for (RegionMatch verdict : RegionMatch.values()) {
			assertTrue(seen.getOrDefault(verdict, 0) > 100, verdict + " seen " + seen);
		}
	}

	// ---- examples ----

	@Test
	void positionFilters() {
		assertEquals(RegionMatch.NONE, match("xPos >= 32", 0, 0));
		assertEquals(RegionMatch.FULL, match("xPos < 32", 0, 0));
		assertEquals(RegionMatch.PARTIAL, match("xPos = 5", 0, 0));
		assertEquals(RegionMatch.NONE, match("xPos = 32", 0, 0));
		assertEquals(RegionMatch.FULL, match("xPos != 100", 0, 0));
		assertEquals(RegionMatch.FULL, match("xPos < 0", -1, 0));
		assertEquals(RegionMatch.NONE, match("zPos <= -33", -3, -1));
		assertEquals(RegionMatch.PARTIAL, match("zPos = -33", -3, -2));
		assertEquals(RegionMatch.FULL, match("zPos = -33 OR zPos != -33", 0, -1));
		assertEquals(RegionMatch.PARTIAL, match("zPos = -33 OR zPos != -33", 0, -2));
		assertEquals(RegionMatch.FULL, match("!(xPos >= 32)", 0, 0));
		assertEquals(RegionMatch.NONE, match("!(xPos < 32)", 0, 0));
		assertEquals(RegionMatch.PARTIAL, match("!(xPos = 5)", 0, 0));
	}

	@Test
	void groupsCombineWithThreeValuedLogic() {
		assertEquals(RegionMatch.FULL, match("", 0, 0));
		assertEquals(RegionMatch.PARTIAL, match("Palette contains stone", 0, 0));
		assertEquals(RegionMatch.NONE, match("xPos >= 32 AND Palette contains stone", 0, 0));
		assertEquals(RegionMatch.PARTIAL, match("xPos >= 32 OR Palette contains stone", 0, 0));
		assertEquals(RegionMatch.FULL, match("xPos < 32 OR Palette contains stone", 0, 0));
		assertEquals(RegionMatch.PARTIAL, match("xPos < 32 AND Palette contains stone", 0, 0));
		// negating an unknown stays unknown
		assertEquals(RegionMatch.PARTIAL, match("!(Palette contains stone)", 0, 0));
		assertEquals(RegionMatch.NONE, match("xPos >= 32 AND !(Palette contains stone)", 0, 0));
		assertEquals(RegionMatch.FULL, match("!(xPos >= 32 AND Palette contains stone)", 0, 0));
		assertEquals(RegionMatch.NONE, match("!()", 0, 0));
		assertFalse(parse("zPos >= 32").mayMatchRegion(new RegionCoord(0, 0), FilterContext.EMPTY));
	}

	@Test
	void circlesAreExactAtTheEdges() {
		// region (0,0) covers chunks 0..31
		assertEquals(RegionMatch.NONE, match("Circle contains \"100;100;10\"", 0, 0));
		assertEquals(RegionMatch.FULL, match("Circle contains \"16;16;30\"", 0, 0));
		assertEquals(RegionMatch.PARTIAL, match("Circle contains \"16;16;5\"", 0, 0));
		// crosses the west edge without containing a corner or the centre: the original heuristic is not exact here
		assertEquals(RegionMatch.PARTIAL, match("Circle contains \"-1;15;3\"", 0, 0));
		assertEquals(RegionMatch.NONE, match("Circle contains \"-1;15;3\"", 1, 0));
		// just out of reach: nearest chunk (0,15) is 10.0 away, the radius limit is 9.3
		assertEquals(RegionMatch.NONE, match("Circle contains \"-10;15;9\"", 0, 0));
		assertEquals(RegionMatch.PARTIAL, match("Circle contains \"-10;15;10\"", 0, 0));
		assertEquals(RegionMatch.NONE, match("Circle !contains \"16;16;30\"", 0, 0));
		assertEquals(RegionMatch.FULL, match("Circle !contains \"100;100;10\"", 0, 0));
		assertEquals(RegionMatch.PARTIAL, match("Circle !contains \"16;16;5\"", 0, 0));
		assertEquals(RegionMatch.FULL, match("Circle contains \"16;16;30,100;100;1\"", 0, 0));
		assertEquals(RegionMatch.PARTIAL, match("Circle contains \"-2000;2000;3,16;16;5\"", 0, 0));
	}

	@Test
	void selectionsAndPlayers() {
		Selection selection = new Selection();
		selection.addRegion(new RegionCoord(0, 0));
		selection.addChunk(new ChunkCoord(40, 0));
		FilterContext context = new FilterContext("minecraft:overworld",
				List.of(PlayerPoint.ofBlock("minecraft:overworld", 16 * 70, 0)),
				List.of(PlayerPoint.ofBlock("minecraft:overworld", 0, 0)), Map.of("s", selection));
		GroupFilter inside = parse("Selection = s");
		assertEquals(RegionMatch.FULL, inside.matchRegion(new RegionCoord(0, 0), context));
		assertEquals(RegionMatch.PARTIAL, inside.matchRegion(new RegionCoord(1, 0), context));
		assertEquals(RegionMatch.NONE, inside.matchRegion(new RegionCoord(2, 2), context));
		GroupFilter outside = parse("Selection != s");
		assertEquals(RegionMatch.NONE, outside.matchRegion(new RegionCoord(0, 0), context));
		assertEquals(RegionMatch.PARTIAL, outside.matchRegion(new RegionCoord(1, 0), context));
		assertEquals(RegionMatch.FULL, outside.matchRegion(new RegionCoord(2, 2), context));

		GroupFilter player = parse("PlayerLocation contains minecraft:overworld");
		assertEquals(RegionMatch.PARTIAL, player.matchRegion(new RegionCoord(2, 0), context));
		assertEquals(RegionMatch.NONE, player.matchRegion(new RegionCoord(0, 0), context));
		assertEquals(RegionMatch.NONE, parse("PlayerLocation contains -1").matchRegion(new RegionCoord(2, 0), context));
		assertEquals(RegionMatch.FULL,
				parse("PlayerLocation !contains minecraft:overworld").matchRegion(new RegionCoord(0, 0), context));
		assertEquals(RegionMatch.PARTIAL,
				parse("PlayerSpawn contains minecraft:overworld").matchRegion(new RegionCoord(0, 0), context));
	}
}
