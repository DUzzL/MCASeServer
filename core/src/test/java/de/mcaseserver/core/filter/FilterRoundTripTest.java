package de.mcaseserver.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;

/** {@code toString} produces canonical text that parses back to an equal filter. */
class FilterRoundTripTest {

	@Property(tries = 1000)
	void randomTreesSurviveTheRoundTrip(@ForAll long seed) throws FilterParseException {
		GroupFilter tree = RandomFilters.tree(new Random(seed), 3, RandomFilters::anyLeaf);
		String text = tree.toString();
		GroupFilter parsed = FilterParser.parse(text);
		assertEquals(tree, parsed, text);
		assertEquals(text, parsed.toString());
	}

	@Property(tries = 1000)
	void everyLeafSurvivesTheRoundTripOnItsOwn(@ForAll long seed) throws FilterParseException {
		Filter leaf = RandomFilters.anyLeaf(new Random(seed));
		GroupFilter parsed = FilterParser.parse(leaf.toString());
		assertEquals(GroupFilter.all(leaf), parsed, leaf.toString());
	}

	/** Arbitrary text never makes the parser throw anything but {@link FilterParseException}. */
	@Property(tries = 3000)
	void garbageNeverThrowsUnexpectedExceptions(@ForAll long seed) {
		Random rnd = new Random(seed);
		String[] pieces = {"xPos", "Palette", "Status", "Circle", "Selection", "Border", "InhabitedTime", "Timestamp",
			"=", "!=", ">=", "contains", "!contains", "intersects", "AND", "OR", "(", ")", "!", "\"", "'", "\\", ",",
			";", " ", "  ", "1", "-5", "stone", "minecraft:stone", "5 minutes", "2024-01-01", "ä", "\n"};
		StringBuilder sb = new StringBuilder();
		int count = rnd.nextInt(14);
		for (int i = 0; i < count; i++) {
			sb.append(RandomFilters.pick(rnd, pieces));
			if (rnd.nextInt(3) > 0) {
				sb.append(' ');
			}
		}
		try {
			assertNotNull(FilterParser.parse(sb.toString()));
		} catch (FilterParseException expected) {
			assertTrue(expected.position() >= 0 && expected.position() <= sb.length());
		}
	}

	@Test
	void awkwardValuesAreQuotedAndEscaped() throws FilterParseException {
		StatusFilter status = new StatusFilter(Comparator.EQUAL, "a\"b\\c d;'e");
		assertEquals("Status = \"'a\\\"b\\\\c d;'e'\"", status.toString());
		assertEquals(GroupFilter.all(status), FilterParser.parse(status.toString()));
		NameListFilter structures = new NameListFilter(FilterType.STRUCTURES, Comparator.CONTAINS,
				List.of("my_mod:the.thing/x", "village"));
		assertEquals("Structures contains \"'my_mod:the.thing/x',village\"", structures.toString());
		assertEquals(GroupFilter.all(structures), FilterParser.parse(structures.toString()));
		NameListFilter legacyEntities = new NameListFilter(FilterType.ENTITIES, Comparator.INTERSECTS,
				List.of("Zombie", "My_Mod:Thing", "minecraft:pig"));
		assertEquals("Entities intersects \"'Zombie','My_Mod:Thing',minecraft:pig\"", legacyEntities.toString());
		assertEquals(GroupFilter.all(legacyEntities), FilterParser.parse(legacyEntities.toString()));
	}
}
