package de.mcaseserver.core.change;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.chunk.BlockReplacement;
import de.mcaseserver.core.chunk.SectionRange;
import de.mcaseserver.core.filter.NameRegistries;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.CompressionType;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ChangeParserTest {
	private static final NameRegistries REGISTRIES = NameRegistries.bundled();

	private static Changes parse(String text) throws ChangeParseException {
		return ChangeParser.parse(text, REGISTRIES);
	}

	private static Field single(String text) throws ChangeParseException {
		Changes changes = parse(text);
		assertEquals(1, changes.fields().size(), text);
		return changes.fields().getFirst();
	}

	private static ChangeParseException error(String text) {
		return assertThrows(ChangeParseException.class, () -> parse(text), text);
	}

	/** Parsing the canonical text gives the same changes, and that text is stable. */
	private static void assertRoundTrip(String text) throws ChangeParseException {
		Changes parsed = parse(text);
		String canonical = parsed.toString();
		Changes again = parse(canonical);
		assertEquals(parsed, again, canonical);
		assertEquals(canonical, again.toString());
	}

	// ---- every field ----

	@Test
	void dataVersion() throws ChangeParseException {
		assertEquals(new Field.DataVersion(3465), single("DataVersion = 3465"));
		assertEquals("DataVersion = 3465", single("DataVersion=3465").toText());
		assertRoundTrip("DataVersion = 5023");
		assertEquals(2834, ((Field.DataVersion) single("DataVersion = 2834")).value());
		error("DataVersion = 2833");
		error("DataVersion = 5024");
		error("DataVersion = -1");
		error("DataVersion = abc");
		error("DataVersion = 99999999999");
	}

	@Test
	void inhabitedTimeAndLastUpdate() throws ChangeParseException {
		assertEquals(new Field.InhabitedTime(72000), single("InhabitedTime = 72000"));
		assertEquals(new Field.LastUpdate(-5), single("LastUpdate = -5"));
		assertEquals(new Field.InhabitedTime(Long.MAX_VALUE), single("InhabitedTime = " + Long.MAX_VALUE));
		assertRoundTrip("InhabitedTime = -9223372036854775808, LastUpdate = 0");
		error("InhabitedTime = 1.5");
		error("LastUpdate = 99999999999999999999");
	}

	@Test
	void timestamp() throws ChangeParseException {
		assertEquals(new Field.Timestamp(1_700_000_000), single("Timestamp = 1700000000"));
		assertRoundTrip("Timestamp = 0");
		error("Timestamp = 3000000000");
		error("Timestamp = yesterday");
	}

	@Test
	void compression() throws ChangeParseException {
		assertEquals(new Field.Compression(CompressionType.GZIP), single("Compression = gzip"));
		assertEquals(new Field.Compression(CompressionType.ZLIB), single("Compression = ZLIB"));
		assertEquals(new Field.Compression(CompressionType.ZLIB), single("Compression = 2"));
		assertEquals(new Field.Compression(CompressionType.NONE), single("Compression = none"));
		assertEquals(new Field.Compression(CompressionType.LZ4), single("Compression = lz4"));
		assertRoundTrip("Compression = lz4");
		assertEquals("Compression = lz4", single("Compression = 4").toText());
		error("Compression = 127");
		error("Compression = custom");
		error("Compression = zstd");
	}

	@Test
	void status() throws ChangeParseException {
		assertEquals(new Field.Status("full", false), single("Status = full"));
		assertEquals(new Field.Status("full", false), single("Status = minecraft:full"));
		assertEquals(new Field.Status("full", false), single("Status = \"minecraft:full\""));
		assertEquals(new Field.Status("my_mod:custom", true), single("Status = \"'my_mod:custom'\""));
		assertEquals("Status = full", single("Status = minecraft:full").toText());
		assertRoundTrip("Status = features");
		assertRoundTrip("Status = \"'my_mod:custom'\"");
		error("Status = nonsense");
		error("Status = \"''\"");
	}

	@Test
	void biome() throws ChangeParseException {
		assertEquals(new Field.Biome("minecraft:plains", false), single("Biome = plains"));
		assertEquals(new Field.Biome("minecraft:dark_forest", false), single("Biome = dark_forest"));
		assertEquals(new Field.Biome("minecraft:plains", false), single("Biome = \"minecraft:plains\""));
		assertEquals(new Field.Biome("minecraft:plains", false), single("Biome = PLAINS"));
		assertEquals(new Field.Biome("mod:biome", true), single("Biome = \"'mod:biome'\""));
		assertEquals(new Field.Biome("minecraft:plains", false), single("Biome = 1"), "legacy numeric id");
		assertRoundTrip("Biome = plains");
		assertRoundTrip("Biome = \"'mod:biome'\"");
		assertEquals("Biome = \"minecraft:plains\"", single("Biome = plains").toText());
		error("Biome = notabiome");
		error("Biome = 99999");
		error("Biome = \"'nonamespace'\"");
	}

	@Test
	void replaceBlocksForms() throws ChangeParseException {
		Field.ReplaceBlocks plain = assertInstanceOf(Field.ReplaceBlocks.class,
				single("ReplaceBlocks = \"stone=gold_block, minecraft:dirt=minecraft:sand\""));
		assertEquals(List.of("minecraft:stone", "minecraft:dirt"), List.copyOf(plain.replacements().keySet()));
		assertEquals("minecraft:gold_block", plain.replacements().get("minecraft:stone").name());

		Field.ReplaceBlocks custom = assertInstanceOf(Field.ReplaceBlocks.class,
				single("ReplaceBlocks = \"'mod:thing'='other:thing'\""));
		assertEquals("other:thing", custom.replacements().get("mod:thing").name());

		Field.ReplaceBlocks state = assertInstanceOf(Field.ReplaceBlocks.class, single(
				"ReplaceBlocks = \"stone={Name:\\\"minecraft:oak_log\\\",Properties:{axis:\\\"x\\\"}}\""));
		BlockReplacement log = state.replacements().get("minecraft:stone");
		assertEquals("minecraft:oak_log", log.state().getString("Name"));
		assertEquals("x", log.state().getCompound("Properties").getString("axis"));

		Field.ReplaceBlocks tile = assertInstanceOf(Field.ReplaceBlocks.class,
				single("ReplaceBlocks = \"chest=barrel;{Items:[],CustomName:\\\"x\\\"}, dirt=sand\""));
		CompoundTag tileData = tile.replacements().get("minecraft:chest").tile();
		assertEquals("x", tileData.getString("CustomName"));
		assertEquals(2, tile.replacements().size());

		Field.ReplaceBlocks stateAndTile = assertInstanceOf(Field.ReplaceBlocks.class, single(
				"ReplaceBlocks = \"stone={Name:\\\"minecraft:chest\\\"};{id:\\\"minecraft:chest\\\"}\""));
		assertEquals("minecraft:chest", stateAndTile.replacements().get("minecraft:stone").tile().getString("id"));

		assertRoundTrip("ReplaceBlocks = \"stone=gold_block, minecraft:dirt=minecraft:sand\"");
		assertRoundTrip("ReplaceBlocks = \"'mod:thing'='other:thing'\"");
		assertRoundTrip("ReplaceBlocks = \"stone={Name:\\\"minecraft:oak_log\\\",Properties:{axis:\\\"x\\\"}}\"");
		assertRoundTrip("ReplaceBlocks = \"chest=barrel;{Items:[],CustomName:\\\"x\\\"}, dirt=sand\"");
		assertRoundTrip("ReplaceBlocks = \"stone={id:\\\"minecraft:chest\\\"};{id:\\\"minecraft:chest\\\"}\"");
	}

	@Test
	void replaceBlocksErrors() {
		error("ReplaceBlocks = stone");
		error("ReplaceBlocks = \"stone=\"");
		error("ReplaceBlocks = \"=stone\"");
		error("ReplaceBlocks = \"notablock=stone\"");
		error("ReplaceBlocks = \"stone=notablock\"");
		error("ReplaceBlocks = \"'nonamespace'=stone\"");
		error("ReplaceBlocks = \"stone=''\"");
		error("ReplaceBlocks = \"stone={Name:\\\"minecraft:stone\\\"\"");
		error("ReplaceBlocks = \"stone={}\"");
		error("ReplaceBlocks = \"stone={Name:\\\"minecraft:stone\\\",Properties:{a:1}}\"");
		error("ReplaceBlocks = \"stone=sand;\"");
		error("ReplaceBlocks = \"stone=sand;{a:1} x\"");
		error("ReplaceBlocks = \"stone=sand,\"");
		error("ReplaceBlocks = \"stone=sand, stone=dirt\"");
		error("ReplaceBlocks = \"stone=sand;[1]\"");
	}

	@Test
	void booleanFieldsAcceptOneAndTrue() throws ChangeParseException {
		for (String name : List.of("DeleteEntities", "FixStatus", "FixHeightmaps", "PreventRetrogen", "ForceBlend",
				"RemoveLightingInfo", "FixStructureReferences")) {
			assertEquals(parse(name + " = true"), parse(name + " = 1"), name);
			assertEquals(name + " = true", single(name + " = true").toText());
			assertRoundTrip(name + "=true");
			error(name + " = false");
			error(name + " = 0");
			error(name + " = yes");
		}
	}

	@Test
	void deleteSections() throws ChangeParseException {
		assertEquals(new Field.DeleteSections(List.of(SectionRange.ALL)), single("DeleteSections = true"));
		assertEquals(new Field.DeleteSections(List.of(new SectionRange(-4, 0), new SectionRange(5, 5),
				new SectionRange(10, Integer.MAX_VALUE), new SectionRange(Integer.MIN_VALUE, -8))),
				single("DeleteSections = \"-4:0, 5, 10:, :-8\""));
		assertEquals("DeleteSections = true", single("DeleteSections = true").toText());
		assertEquals("DeleteSections = \"-4:0, 5, 10:, :-8\"", single("DeleteSections = \"-4:0,5,10:,:-8\"").toText());
		assertRoundTrip("DeleteSections = \"-4:0, 5, 10:, :-8\"");
		assertRoundTrip("DeleteSections = 3");
		assertEquals(new Field.DeleteSections(List.of(new SectionRange(-3, -3))), single("DeleteSections = -3"));
		error("DeleteSections = abc");
		error("DeleteSections = \"1,,2\"");
		error("DeleteSections = \"1:2:3\"");
		error("DeleteSections = false");
	}

	@Test
	void deleteStructureReference() throws ChangeParseException {
		assertEquals(new Field.DeleteStructureReference(List.of("village")), single("DeleteStructureReference = village"));
		assertEquals(new Field.DeleteStructureReference(List.of("village", "minecraft:mineshaft", "'mod:thing'")),
				single("DeleteStructureReference = \"village, minecraft:mineshaft, 'mod:thing'\""));
		assertRoundTrip("DeleteStructureReference = \"village, minecraft:mineshaft, 'mod:thing'\"");
		assertRoundTrip("DeleteStructureReference = Village");
		error("DeleteStructureReference = notastructure");
		error("DeleteStructureReference = \"village,\"");
		error("DeleteStructureReference = \"'bad name!'\"");
	}

	@Test
	void lightPopulated() throws ChangeParseException {
		assertEquals(new Field.LightPopulated((byte) 1), single("LightPopulated = 1"));
		assertEquals(new Field.LightPopulated((byte) 0), single("LightPopulated = 0"));
		assertRoundTrip("LightPopulated = 0");
		error("LightPopulated = 2");
		error("LightPopulated = true");
	}

	// ---- syntax ----

	@Test
	void severalFieldsAndWhitespace() throws ChangeParseException {
		Changes changes = parse("  InhabitedTime=1 ,Status =  full,\n DeleteEntities = true  ");
		assertEquals(3, changes.fields().size());
		assertEquals("InhabitedTime = 1, Status = full, DeleteEntities = true", changes.toString());
		assertTrue(parse("").isEmpty());
		assertTrue(parse("   ").isEmpty());
		assertEquals("", parse("").toString());
		assertNotEquals(parse("InhabitedTime = 1, LastUpdate = 2"), parse("LastUpdate = 2, InhabitedTime = 1"),
				"order matters, fields are applied in order");
	}

	@Test
	void fieldsOfTheSameTypeMayRepeat() throws ChangeParseException {
		assertEquals(2, parse("Status = full, Status = features").fields().size());
	}

	@Test
	void scriptFieldsAreRefused() {
		ChangeParseException custom = error("Custom = \"x\"");
		assertEquals("scripts disabled", custom.detail());
		assertEquals(0, custom.position());
		ChangeParseException script = error("InhabitedTime = 1, Script = \"/tmp/x.groovy\"");
		assertEquals("scripts disabled", script.detail());
		assertEquals(19, script.position());
	}

	@Test
	void reportsPositions() {
		assertEquals(0, error("Bogus = 1").position());
		assertEquals(19, error("InhabitedTime = 1, Bogus = 1").position());
		assertEquals(14, error("InhabitedTime 1").position());
		assertEquals(16, error("InhabitedTime = ").position());
		assertEquals(18, error("InhabitedTime = 1 2").position());
		assertEquals(22, error("Status = \"unterminated").position());
		assertEquals(14, error("DataVersion = 2833").position());
		error("Status = \"bad\\x\"");
		error("= 5");
		error("InhabitedTime = 1,, LastUpdate = 2");
	}

	@Test
	void limits() {
		assertThrows(ChangeParseException.class, () -> parse("Status = full, ".repeat(70) + "Status = full"));
		assertThrows(ChangeParseException.class, () -> parse("InhabitedTime = " + "1".repeat(70_000)));
	}

	@ParameterizedTest
	@ValueSource(strings = {"datAversion = 1", "dataversion = 3000", "DATAVERSION = 3000"})
	void fieldNamesAreCaseSensitive(String text) {
		error(text);
	}

	@Test
	void everyCanonicalTextIsAcceptedByTheOriginalAlphabet() throws ChangeParseException {
		// canonical text only uses unquoted values made of letters, digits, '+' and '-'
		String text = parse("Status = minecraft:full, Biome = minecraft:plains, DataVersion = 3000").toString();
		assertEquals("Status = full, Biome = \"minecraft:plains\", DataVersion = 3000", text);
	}
}
