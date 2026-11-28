package de.mcaseserver.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.filter.GroupFilter.Term;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FilterParserTest {
	private static final ParseOptions UTC = ParseOptions.defaults().withZone(ZoneOffset.UTC);

	private static GroupFilter parse(String text) throws FilterParseException {
		return FilterParser.parse(text);
	}

	private static Filter single(String text) throws FilterParseException {
		GroupFilter group = parse(text);
		assertEquals(1, group.terms().size(), text);
		return group.terms().get(0).filter();
	}

	private static FilterParseException error(String text) {
		return assertThrows(FilterParseException.class, () -> FilterParser.parse(text), text);
	}

	@Test
	void emptyTextGivesEmptyGroupThatMatchesEverything() throws FilterParseException {
		GroupFilter group = parse("");
		assertTrue(group.isEmpty());
		assertEquals("", group.toString());
		assertEquals(group, parse("   \t "));
	}

	@Test
	void andBindsTighterThanOrAndTermsKeepOrder() throws FilterParseException {
		GroupFilter group = parse("xPos = 1 OR xPos = 2 AND zPos = 3 OR zPos = 4");
		List<Term> terms = group.terms();
		assertEquals(4, terms.size());
		assertEquals(List.of(Operator.AND, Operator.OR, Operator.AND, Operator.OR),
				terms.stream().map(Term::operator).toList());
		assertEquals("xPos = 1 OR xPos = 2 AND zPos = 3 OR zPos = 4", group.toString());
	}

	@Test
	void groupsNestAndAreNegatedOnlyWithBang() throws FilterParseException {
		GroupFilter group = parse("xPos = 1 AND !(zPos = 2 OR (zPos = 3)) OR ( xPos = 4 )");
		assertEquals(3, group.terms().size());
		GroupFilter negated = assertInstanceOf(GroupFilter.class, group.terms().get(1).filter());
		assertTrue(negated.negated());
		assertEquals(FilterType.NOT_GROUP, negated.type());
		assertEquals(2, negated.terms().size());
		GroupFilter plain = assertInstanceOf(GroupFilter.class, group.terms().get(2).filter());
		assertFalse(plain.negated());
		assertEquals("xPos = 1 AND !(zPos = 2 OR (zPos = 3)) OR (xPos = 4)", group.toString());
	}

	@Test
	void emptyGroupsSurviveRoundTrip() throws FilterParseException {
		GroupFilter group = parse("() AND !()");
		assertEquals("() AND !()", group.toString());
		assertEquals(group, parse(group.toString()));
	}

	@Test
	void whitespaceIsFlexible() throws FilterParseException {
		assertEquals(parse("xPos = 1 AND zPos = 2"), parse("  xPos\t=\n1   AND\n\nzPos   =   2  "));
		assertEquals(parse("(xPos = 1)"), parse("( xPos = 1 )"));
		assertEquals(parse("!(xPos = 1)"), parse("! (xPos = 1)"));
	}

	@Test
	void everyFilterTypeParsesToCanonicalText() throws FilterParseException {
		String[][] cases = {
			{"DataVersion >= 4000", "DataVersion >= 4000"},
			{"DataVersion != \"4 000\"", "DataVersion != 4000"},
			{"InhabitedTime > 100", "InhabitedTime > 100"},
			{"InhabitedTime > \"5 minutes\"", "InhabitedTime > 6000"},
			{"InhabitedTime <= \"1 hour 30 min\"", "InhabitedTime <= 108000"},
			{"InhabitedTime = \"2 days\"", "InhabitedTime = 3456000"},
			{"LastUpdate < \"10 seconds\"", "LastUpdate < 200"},
			{"xPos = -5", "xPos = -5"},
			{"xPos = +5", "xPos = 5"},
			{"zPos >= 10", "zPos >= 10"},
			{"yPos = -4", "yPos = -4"},
			{"Timestamp > 1700000000", "Timestamp > 1700000000"},
			{"LightPopulated = 1", "LightPopulated = 1"},
			{"LightPopulated != 0", "LightPopulated != 0"},
			{"#Entities > 3", "#Entities > 3"},
			{"#ProtoEntities = 0", "#ProtoEntities = 0"},
			{"#TileEntities <= 7", "#TileEntities <= 7"},
			{"Border > 0", "Border > 0"},
			{"Border = 8", "Border = 8"},
			{"Compression = zlib", "Compression = ZLIB"},
			{"Compression != 4", "Compression != LZ4"},
			{"Compression = \"gzip_ext\"", "Compression = \"GZIP_EXT\""},
			{"Compression = -125", "Compression = \"UNCOMPRESSED_EXT\""},
			{"Status = full", "Status = full"},
			{"Status != \"minecraft:structure_starts\"", "Status != \"structure_starts\""},
			{"Status = \"'custom_status'\"", "Status = \"'custom_status'\""},
			{"Palette contains stone", "Palette contains minecraft:stone"},
			{"Palette !contains \"stone,minecraft:dirt\"", "Palette !contains minecraft:stone,minecraft:dirt"},
			{"Palette intersects \"minecraft:grass_block\"", "Palette intersects \"minecraft:grass_block\""},
			{"Palette = stone", "Palette = minecraft:stone"},
			{"Palette != stone", "Palette != minecraft:stone"},
			{"Biome contains plains", "Biome contains minecraft:plains"},
			{"Biome intersects \"1,minecraft:desert\"", "Biome intersects minecraft:plains,minecraft:desert"},
			{"Biome !contains \"minecraft:snowy_plains\"", "Biome !contains \"minecraft:snowy_plains\""},
			{"Entities contains zombie", "Entities contains minecraft:zombie"},
			{"Entities intersects \"zombie,pig\"", "Entities intersects minecraft:zombie,minecraft:pig"},
			{"Structures contains village", "Structures contains village"},
			{"Structures contains Village", "Structures contains village"},
			{"Structures contains minecraft:igloo", "Structures contains igloo"},
			{"Circle contains \"0;0;10\"", "Circle contains \"0;0;10\""},
			{"Circle !contains \"-5;7;0,3;4;12\"", "Circle !contains \"-5;7;0,3;4;12\""},
			{"PlayerLocation contains minecraft:overworld", "PlayerLocation contains minecraft:overworld"},
			{"PlayerLocation !contains -1", "PlayerLocation !contains \"minecraft:the_nether\""},
			{"PlayerSpawn contains \"the_end\"", "PlayerSpawn contains \"minecraft:the_end\""},
			{"Selection = \"my_area\"", "Selection = \"my_area\""},
			{"Selection != spawn", "Selection != spawn"},
		};
		for (String[] c : cases) {
			GroupFilter group = parse(c[0]);
			assertEquals(c[1], group.toString(), c[0]);
			assertEquals(group, parse(group.toString()), c[0]);
		}
	}

	@Test
	void filterTypeNamesAreExactlyTheOriginals() {
		List<String> names = List.of("DataVersion", "InhabitedTime", "xPos", "zPos", "yPos", "Timestamp", "Compression",
				"LastUpdate", "Palette", "Biome", "Status", "PlayerLocation", "PlayerSpawn", "Selection",
				"LightPopulated", "Entities", "Structures", "#Entities", "#ProtoEntities", "#TileEntities", "Circle",
				"Border");
		for (String name : names) {
			FilterType type = FilterType.fromQueryName(name);
			assertEquals(name, type.queryName());
		}
		// group types are not queryable and names are case sensitive
		assertNull(FilterType.fromQueryName("Group"));
		assertNull(FilterType.fromQueryName("datavversion"));
		assertNull(FilterType.fromQueryName("xpos"));
	}

	@Test
	void durationsAndTimestamps() throws FilterParseException {
		ParsedFilter parsed = FilterParser.parseWithWarnings(
				"Timestamp > 2024-01-01 AND Timestamp < \"2024-01-01 12:30:15\" AND Timestamp = \"2024-01-01 12\"", UTC);
		List<Term> terms = parsed.filter().terms();
		assertEquals(1704067200L, ((NumberFilter) terms.get(0).filter()).value());
		assertEquals(1704112215L, ((NumberFilter) terms.get(1).filter()).value());
		assertEquals(1704110400L, ((NumberFilter) terms.get(2).filter()).value());
		assertEquals("Timestamp > 1704067200 AND Timestamp < 1704112215 AND Timestamp = 1704110400",
				parsed.filter().toString());
	}

	@Test
	void timestampZoneIsAnOption() throws FilterParseException {
		ParseOptions berlin = ParseOptions.defaults().withZone(java.time.ZoneId.of("Europe/Berlin"));
		NumberFilter filter = (NumberFilter) FilterParser.parseWithWarnings("Timestamp > 2024-01-01", berlin).filter()
				.terms().get(0).filter();
		assertEquals(1704067200L - 3600, filter.value());
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"InhabitedTime > \"5 parsecs\"", "InhabitedTime > \"5 minutes junk\"", "InhabitedTime > \"minutes\"",
		"InhabitedTime > \"9999999999999999999 days\"", "LastUpdate > \"99999999999999 years\"",
		"InhabitedTime > abc", "Timestamp > 2024-02-30", "Timestamp > 2024-13-01", "Timestamp > \"2024-01-01 25:00\"",
		"Timestamp > yesterday",
	})
	void invalidDurationsAndTimestampsAreRejected(String query) {
		FilterParseException e = error(query);
		assertTrue(e.detail().contains("invalid value"), e.detail());
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"DataVersion = -1", "DataVersion = abc", "DataVersion = \"1.5\"", "#Entities < -1", "#TileEntities = -3",
		"#ProtoEntities = x", "LightPopulated = 2", "LightPopulated = -1", "Border = 9", "Border = -1",
		"Border = 3000000000", "xPos = 3000000000", "yPos = x", "Timestamp = 99999999999",
	})
	void numbersOutOfRangeAreRejected(String query) {
		assertTrue(error(query).detail().contains("invalid value"));
	}

	@Test
	void borderAcceptsZeroToEight() throws FilterParseException {
		for (int i = 0; i <= 8; i++) {
			assertEquals(i, ((NumberFilter) single("Border = " + i)).value());
		}
	}

	@Test
	void errorPositionsAndMessages() {
		record Case(String text, int position, String message) {
		}
		List<Case> cases = List.of(
				new Case("xPos = ", 7, "invalid value: empty"),
				new Case("!xPos = 1", 0, "only groups can be negated"),
				new Case("xPos = 1 AND !yPos = 1", 13, "only groups can be negated"),
				new Case("xPos = 1 XOR xPos = 2", 9, "invalid operator \"XOR\""),
				new Case("xPos = 1 and xPos = 2", 9, "invalid operator \"and\""),
				new Case("Foo = 1", 0, "invalid filter type \"Foo\""),
				new Case("xPos >> 1", 5, "invalid comparator \">>\""),
				new Case("xPos >=5", 5, "invalid comparator \">=5\""),
				new Case("xPos>=5", 0, "invalid filter type \"xPos>=5\""),
				new Case("Palette < 3", 8, "comparator < not allowed for filter type Palette"),
				new Case("xPos contains 3", 5, "comparator contains not allowed for filter type xPos"),
				new Case("Status contains full", 7, "comparator contains not allowed for filter type Status"),
				new Case("Circle intersects \"0;0;1\"", 7, "comparator intersects not allowed"),
				new Case("(xPos = 1", 9, "expected ')' but got end of input"),
				new Case("(xPos = 1 xPos = 2)", 10, "invalid operator \"xPos\""),
				new Case("xPos = 1)", 8, "unexpected ')'"),
				new Case("xPos = 1 AND", 12, "unexpected end of input"),
				new Case("xPos = 1 AND !", 14, "unexpected end of input"),
				new Case("Palette contains \"abc", 17, "missing end quote"),
				new Case("Palette contains \"a\\nb\"", 20, "invalid escape of 'n'"),
				new Case("DataVersion = abc", 14, "invalid value \"abc\""),
				new Case("xPos = 1 AND DataVersion = abc", 27, "invalid value \"abc\""),
				new Case("xPos = 1 AND (zPos = abc)", 21, "invalid value \"abc\""));
		for (Case c : cases) {
			FilterParseException e = error(c.text());
			assertEquals(c.position(), e.position(), c.text() + " -> " + e.detail());
			assertTrue(e.detail().contains(c.message()), c.text() + " -> " + e.detail());
			assertTrue(e.getMessage().contains("position " + c.position()));
		}
	}

	@Test
	void scriptFiltersAreRejectedAsDisabled() {
		for (String text : List.of("Custom contains \"1+1\"", "xPos = 1 AND Script = \"a.groovy\"",
				"Custom = \"x\"")) {
			FilterParseException e = error(text);
			assertTrue(e.detail().contains("scripts disabled"), e.detail());
		}
		assertEquals(0, error("Custom contains \"1+1\"").position());
		assertEquals(13, error("xPos = 1 AND Script = \"a.groovy\"").position());
	}

	@Test
	void quotingAndEscapes() throws FilterParseException {
		// \" and \\ are the only escapes; they are decoded before the value is checked
		FilterParseException e = error("Palette contains \"a\\\"b\"");
		assertTrue(e.detail().contains("a\"b"), e.detail());
		FilterParseException e2 = error("Palette contains \"a\\\\b\"");
		assertTrue(e2.detail().contains("a\\b"), e2.detail());
		// quoted values may contain spaces and characters that are not allowed unquoted
		assertEquals(List.of("minecraft:grass_block"),
				((NameListFilter) single("Palette contains \"  grass_block \"")).names());
		// unquoted values stop at the first character that is not allowed
		FilterParseException unquoted = error("Palette contains minecraft:grass_block");
		assertTrue(unquoted.detail().contains("invalid operator \"_block\""), unquoted.detail());
		assertEquals(32, unquoted.position());
	}

	@Test
	void paletteNamesAndWarnings() throws FilterParseException {
		ParsedFilter parsed = FilterParser.parseWithWarnings(
				"Palette contains \"stone, minecraft:dirt,stone,modid:thing,'other:block'\"", ParseOptions.defaults());
		NameListFilter filter = (NameListFilter) parsed.filter().terms().get(0).filter();
		assertEquals(List.of("minecraft:stone", "minecraft:dirt", "modid:thing", "other:block"), filter.names());
		// unknown names are reported, not dropped and not errors; quoted names are trusted
		assertEquals(1, parsed.warnings().size());
		assertTrue(parsed.warnings().get(0).message().contains("modid:thing"));
		assertEquals(17, parsed.warnings().get(0).position());
		assertTrue(FilterParser.parseWithWarnings("Palette contains stone", ParseOptions.defaults()).warnings()
				.isEmpty());
		assertTrue(FilterParser.parseWithWarnings("Palette contains \"cave_air\"", ParseOptions.defaults()).warnings()
				.isEmpty());
		assertEquals(1, FilterParser.parseWithWarnings("Palette contains \"not_a_block\"", ParseOptions.defaults())
				.warnings().size());
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"Palette contains \"Stone\"", "Palette contains \"stone,,dirt\"", "Palette contains \"stone,\"",
		"Palette contains \"a b\"", "Palette contains \"a:b:c\"", "Palette contains \"C:\\\\dir\"",
		"Palette contains \"stone;dirt\"",
	})
	void invalidBlockNamesAreErrors(String query) {
		assertTrue(error(query).detail().contains("invalid"), query);
	}

	@Test
	void biomeValues() throws FilterParseException {
		assertEquals(List.of("minecraft:plains"), ((NameListFilter) single("Biome contains 1")).names());
		assertEquals(List.of("minecraft:plains", "minecraft:desert"),
				((NameListFilter) single("Biome intersects \"plains, minecraft:desert\"")).names());
		assertEquals(List.of("mod:biome"), ((NameListFilter) single("Biome contains \"'mod:biome'\"")).names());
		assertTrue(error("Biome contains nonexistent").detail().contains("unknown biome"));
		assertTrue(error("Biome contains 99999").detail().contains("unknown biome id"));
		assertTrue(error("Biome contains 99999999999").detail().contains("unknown biome"));
		assertTrue(error("Biome contains \"mod:biome\"").detail().contains("unknown biome"));
	}

	@Test
	void entityAndStructureValues() throws FilterParseException {
		assertEquals(List.of("minecraft:zombie", "mod:thing"),
				((NameListFilter) single("Entities contains \"zombie,'mod:thing'\"")).names());
		assertTrue(error("Entities contains mod:thing").detail().contains("unknown entity"));
		assertTrue(error("Entities contains Zombie").detail().contains("invalid entity name"));
		// quoted names are taken verbatim when they are not lower case ids (pre-1.11 chunks store 'Zombie')
		assertEquals(List.of("Zombie", "My_Mod:Thing", "minecraft:pig"),
				((NameListFilter) single("Entities contains \"'Zombie','My_Mod:Thing',pig\"")).names());
		assertTrue(error("Entities contains \"'bad name'\"").detail().contains("invalid entity name"));
		assertEquals(List.of("village", "mineshaft", "custom:structure"),
				((NameListFilter) single("Structures contains \"Village,minecraft:mineshaft,'Custom:Structure'\""))
						.names());
		assertTrue(error("Structures contains nonsense").detail().contains("unknown structure"));
		assertTrue(error("Structures contains \"'bad name'\"").detail().contains("invalid structure name"));
	}

	@Test
	void statusValues() throws FilterParseException {
		assertEquals("full", ((StatusFilter) single("Status = minecraft:full")).status());
		assertEquals("terrain", ((StatusFilter) single("Status = terrain")).status());
		assertEquals("my_status", ((StatusFilter) single("Status = \"'my_status'\"")).status());
		assertTrue(error("Status = bogus").detail().contains("unknown status"));
	}

	@Test
	void compressionValues() throws FilterParseException {
		assertEquals(CompressionFilter.Kind.GZIP, ((CompressionFilter) single("Compression = 1")).kind());
		assertEquals(CompressionFilter.Kind.UNCOMPRESSED, ((CompressionFilter) single("Compression = 3")).kind());
		assertEquals(CompressionFilter.Kind.LZ4_EXT, ((CompressionFilter) single("Compression = -124")).kind());
		assertEquals(CompressionFilter.Kind.ZLIB, ((CompressionFilter) single("Compression = ZlIb")).kind());
		assertTrue(error("Compression = NONE").detail().contains("invalid value"));
		assertTrue(error("Compression = 0").detail().contains("invalid value"));
		assertTrue(error("Compression = 127").detail().contains("invalid value"));
	}

	@Test
	void circleValues() throws FilterParseException {
		CircleFilter filter = (CircleFilter) single("Circle contains \"1;2;3, -4;5;0\"");
		assertEquals(List.of(new CircleFilter.Circle(1, 2, 3), new CircleFilter.Circle(-4, 5, 0)), filter.circles());
		for (String bad : List.of("1;2", "1;2;3;4", "a;b;c", "1;2;-3", "1,2,3", "1;2;99999999999", "1;2;3,")) {
			assertTrue(error("Circle contains \"" + bad + "\"").detail().contains("invalid value"), bad);
		}
		// without quotes the semicolon ends the value
		assertTrue(error("Circle contains 1;2;3").detail().contains("invalid value"));
	}

	@Test
	void referenceValuesRejectPaths() throws FilterParseException {
		assertEquals("minecraft:the_nether", ((PlayerFilter) single("PlayerLocation contains -1")).dimension());
		assertEquals("minecraft:overworld", ((PlayerFilter) single("PlayerSpawn contains 0")).dimension());
		assertEquals("ns:a/b", ((PlayerFilter) single("PlayerLocation contains \"ns:a/b\"")).dimension());
		for (String bad : List.of("C:\\\\worlds\\\\w;minecraft:overworld", "/home/x;0", "..;0", "players/data;0", "Over World",
				"2")) {
			assertTrue(error("PlayerLocation contains \"" + bad + "\"").detail().contains("invalid dimension id"),
					bad);
		}
		assertTrue(error("Selection = \"../a.csv\"").detail().contains("invalid selection name"));
		assertTrue(error("Selection = \"C:\\\\a.csv\"").detail().contains("invalid selection name"));
		assertTrue(error("Selection = \"a/b\"").detail().contains("invalid selection name"));
		assertTrue(error("Selection = \"" + "a".repeat(65) + "\"").detail().contains("invalid selection name"));
		assertEquals("a".repeat(64), ((SelectionFilter) single("Selection = \"" + "a".repeat(64) + "\"")).name());
	}

	@Test
	void knownSelectionsAreChecked() throws FilterParseException {
		ParseOptions options = ParseOptions.defaults().withKnownSelections(Set.of("alpha"));
		assertEquals(Set.of("alpha"), FilterParser.parseWithWarnings("Selection = alpha", options).filter()
				.referencedSelections());
		FilterParseException e = assertThrows(FilterParseException.class,
				() -> FilterParser.parseWithWarnings("Selection = beta", options));
		assertTrue(e.detail().contains("unknown selection"));
	}

	@Test
	void limits() {
		assertTrue(error("(".repeat(FilterParser.MAX_DEPTH + 2) + ")".repeat(FilterParser.MAX_DEPTH + 2)).detail()
				.contains("nested too deeply"));
		assertTrue(error("xPos = 1 ".repeat(FilterParser.MAX_LENGTH)).detail().contains("too long"));
		assertTrue(error("Palette contains \"" + "stone,".repeat(300) + "dirt\"").detail().contains("too many"));
		// nesting at the limit still parses
		String ok = "(".repeat(FilterParser.MAX_DEPTH) + ")".repeat(FilterParser.MAX_DEPTH);
		assertEquals(ok.length(), assertDoesNotThrowParse(ok).toString().length());
	}

	private static GroupFilter assertDoesNotThrowParse(String text) {
		try {
			return parse(text);
		} catch (FilterParseException e) {
			throw new AssertionError(text, e);
		}
	}

	@Test
	void selectionOnlyAndReferencedSelections() throws FilterParseException {
		assertFalse(parse("xPos = 1").selectionOnly());
		assertTrue(parse("xPos = 1 AND (Border > 0)").selectionOnly());
		assertEquals(Set.of("a", "b"), parse("Selection = a OR !(Selection != b)").referencedSelections());
	}
}
