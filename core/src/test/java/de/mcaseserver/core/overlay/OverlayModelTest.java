package de.mcaseserver.core.overlay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class OverlayModelTest {
	@Test
	void typesUseTheNamesOfTheOriginal() {
		assertEquals(List.of("InhabitedTime", "Timestamp", "LastUpdate", "#Entities", "#TileEntities", "DataVersion",
				"AverageHeight", "#Blocks", "Path", "Script"),
				java.util.Arrays.stream(OverlayType.values()).map(OverlayType::displayName).toList());
		assertEquals(List.of("INHABITED_TIME", "TIMESTAMP", "LAST_UPDATE", "ENTITY_AMOUNT", "TILE_ENTITY_AMOUNT",
				"DATA_VERSION", "AVERAGE_HEIGHT", "BLOCK_AMOUNT", "PATH", "SCRIPT"),
				java.util.Arrays.stream(OverlayType.values()).map(Enum::name).toList());
		assertSame(OverlayType.ENTITY_AMOUNT, OverlayType.byDisplayName("#Entities"));
		assertNull(OverlayType.byDisplayName("entities"));
		assertSame(OverlayType.BLOCK_AMOUNT, OverlayType.byConstantName("BLOCK_AMOUNT"));
		assertNull(OverlayType.byConstantName("#Blocks"));
		assertSame(OverlayType.BLOCK_AMOUNT, OverlayType.lookup("#blocks"));
		assertSame(OverlayType.LAST_UPDATE, OverlayType.lookup("lastupdate"));
		assertFalse(OverlayType.SCRIPT.supported());
	}

	@Test
	void scriptOverlaysAreRefusedWhenBuiltFromText() {
		OverlayFormatException e = assertThrows(OverlayFormatException.class, () -> Overlay.parse(OverlayType.SCRIPT, true,
				"0", "5", 0f, 1f, "evil.groovy", ZoneOffset.UTC));
		assertTrue(e.getMessage().contains("scripts disabled"));
	}

	// ---- bounds -----------------------------------------------------------------------------------------------------

	@Test
	void boundsAcceptIntegersEverywhere() {
		for (OverlayType type : List.of(OverlayType.INHABITED_TIME, OverlayType.TIMESTAMP, OverlayType.AVERAGE_HEIGHT,
				OverlayType.PATH, OverlayType.DATA_VERSION)) {
			assertEquals(42, OverlayBounds.parse(type, " 42 ", ZoneOffset.UTC));
		}
		assertEquals(-5, OverlayBounds.parse(OverlayType.AVERAGE_HEIGHT, "-5", ZoneOffset.UTC));
		assertEquals(-5, OverlayBounds.parse(OverlayType.PATH, "-5", ZoneOffset.UTC));
	}

	@Test
	void amountOverlaysRejectNegativeBounds() {
		for (OverlayType type : List.of(OverlayType.ENTITY_AMOUNT, OverlayType.TILE_ENTITY_AMOUNT,
				OverlayType.DATA_VERSION, OverlayType.BLOCK_AMOUNT)) {
			assertThrows(OverlayFormatException.class, () -> OverlayBounds.parse(type, "-1", ZoneOffset.UTC));
		}
	}

	@Test
	void durationsAreConvertedToTicks() {
		assertEquals(20, OverlayBounds.parse(OverlayType.INHABITED_TIME, "1s", ZoneOffset.UTC));
		assertEquals(72000, OverlayBounds.parse(OverlayType.INHABITED_TIME, "1 hour", ZoneOffset.UTC));
		assertEquals((86400 + 7200 + 60) * 20, OverlayBounds.parse(OverlayType.LAST_UPDATE, "1 day 2 hours 1 min",
				ZoneOffset.UTC));
		assertThrows(OverlayFormatException.class,
				() -> OverlayBounds.parse(OverlayType.INHABITED_TIME, "5 parsecs", ZoneOffset.UTC));
		assertThrows(OverlayFormatException.class,
				() -> OverlayBounds.parse(OverlayType.INHABITED_TIME, "1 hour x", ZoneOffset.UTC));
		assertThrows(OverlayFormatException.class,
				() -> OverlayBounds.parse(OverlayType.INHABITED_TIME, "999999999 years", ZoneOffset.UTC));
		assertThrows(OverlayFormatException.class,
				() -> OverlayBounds.parse(OverlayType.ENTITY_AMOUNT, "1 hour", ZoneOffset.UTC));
	}

	@Test
	void timestampsAreDatesInTheGivenZone() {
		int utc = OverlayBounds.parse(OverlayType.TIMESTAMP, "2023-11-14 22:13:20", ZoneOffset.UTC);
		assertEquals(1_700_000_000, utc);
		ZoneId berlin = ZoneId.of("Europe/Berlin");
		assertEquals(LocalDateTime.of(2024, 1, 1, 0, 0).atZone(berlin).toEpochSecond(),
				OverlayBounds.parse(OverlayType.TIMESTAMP, "2024-01-01", berlin));
		assertEquals(utc - 20, OverlayBounds.parse(OverlayType.TIMESTAMP, "2023-11-14 22:13", ZoneOffset.UTC));
		assertThrows(OverlayFormatException.class, () -> OverlayBounds.parse(OverlayType.TIMESTAMP, "2023-02-30",
				ZoneOffset.UTC));
		assertThrows(OverlayFormatException.class, () -> OverlayBounds.parse(OverlayType.TIMESTAMP, "yesterday",
				ZoneOffset.UTC));
		assertThrows(OverlayFormatException.class, () -> OverlayBounds.parse(OverlayType.TIMESTAMP, "9999-01-01",
				ZoneOffset.UTC));
		assertThrows(OverlayFormatException.class, () -> OverlayBounds.parse(OverlayType.INHABITED_TIME, "",
				ZoneOffset.UTC));
		assertThrows(OverlayFormatException.class, () -> OverlayBounds.parse(OverlayType.INHABITED_TIME, "9".repeat(300),
				ZoneOffset.UTC));
	}

	@Test
	void overlayParseNeedsOrderedBounds() {
		Overlay ok = Overlay.parse(OverlayType.ENTITY_AMOUNT, true, "0", "50", 0f, 1f, null, ZoneOffset.UTC);
		assertTrue(ok.isValid());
		assertEquals("0", ok.rawMin());
		OverlayFormatException equal = assertThrows(OverlayFormatException.class,
				() -> Overlay.parse(OverlayType.ENTITY_AMOUNT, true, "5", "5", 0f, 1f, null, ZoneOffset.UTC));
		assertTrue(equal.getMessage().contains("smaller"));
		OverlayFormatException bad = assertThrows(OverlayFormatException.class,
				() -> Overlay.parse(OverlayType.ENTITY_AMOUNT, true, "0", "x", 0f, 1f, null, ZoneOffset.UTC));
		assertTrue(bad.getMessage().startsWith("maximum"), bad.getMessage());
		assertThrows(OverlayFormatException.class,
				() -> Overlay.parse(OverlayType.ENTITY_AMOUNT, true, null, "5", 0f, 1f, null, ZoneOffset.UTC));
		assertThrows(OverlayFormatException.class, () -> Overlay.parse(OverlayType.ENTITY_AMOUNT, true, "0", "5",
				Float.NaN, 1f, null, ZoneOffset.UTC));
	}

	// ---- block names ------------------------------------------------------------------------------------------------

	@Test
	void blockNamesGetTheDefaultNamespaceAndKeepQuotedNames() {
		assertEquals(List.of("minecraft:stone", "minecraft:oak_log", "mod:thing", "Odd Name"),
				Overlay.parseBlockNames("stone, minecraft:oak_log ,'mod:thing', 'Odd Name'"));
		assertThrows(OverlayFormatException.class, () -> Overlay.parseBlockNames(""));
		assertThrows(OverlayFormatException.class, () -> Overlay.parseBlockNames("  "));
		assertThrows(OverlayFormatException.class, () -> Overlay.parseBlockNames("stone,,dirt"));
		assertThrows(OverlayFormatException.class, () -> Overlay.parseBlockNames("Stone"));
		assertThrows(OverlayFormatException.class, () -> Overlay.parseBlockNames("sto ne"));
		assertThrows(OverlayFormatException.class, () -> Overlay.parseBlockNames(null));
		String many = String.join(",", java.util.Collections.nCopies(Overlay.MAX_DATA_ENTRIES + 1, "stone"));
		assertThrows(OverlayFormatException.class, () -> Overlay.parseBlockNames(many));
		assertThrows(OverlayFormatException.class,
				() -> Overlay.parseBlockNames("'" + "x".repeat(Overlay.MAX_DATA_ENTRY_LENGTH + 1) + "'"));
	}

	// ---- path -------------------------------------------------------------------------------------------------------

	@Test
	void parsesPaths() {
		PathSpec spec = PathSpec.parse("region/sections/[12]/block_states/palette.size");
		assertEquals("region", spec.root());
		assertTrue(spec.size());
		assertEquals(List.of(new PathSpec.Name("sections"), new PathSpec.Index(12), new PathSpec.Name("block_states"),
				new PathSpec.Name("palette")), spec.nodes());
		assertEquals(List.of("region", "sections", "[12]", "block_states", "palette.size"), spec.elements());
		assertEquals("region/sections/[12]/block_states/palette.size", spec.format());
	}

	@Test
	void aOneCharacterLastElementIsKept() {
		// the original drops it while splitting and then rejects the path
		PathSpec spec = PathSpec.parse("region/Y");
		assertEquals(List.of(new PathSpec.Name("Y")), spec.nodes());
	}

	@Test
	void escapesAndRoundTrip() {
		PathSpec spec = PathSpec.parse("region/a\\/b/c\\\\d/[3]");
		assertEquals(List.of(new PathSpec.Name("a/b"), new PathSpec.Name("c\\d"), new PathSpec.Index(3)), spec.nodes());
		assertEquals(spec, PathSpec.parse(spec.format()));
		assertEquals("region/a\\/b/c\\\\d/[3]", spec.format());
	}

	@Test
	void rejectsInvalidPaths() {
		String[] bad = {
			"", "region", "region/", "/region/x", "region//x", "world/x", "REGION/x", "region/x\\", "region/x\\n",
			"region/.size", "region/[99999999999]", "region/x/" + "y/".repeat(PathSpec.MAX_NODES) + "z"
		};
		for (String path : bad) {
			assertThrows(OverlayFormatException.class, () -> PathSpec.parse(path), path);
		}
		assertThrows(OverlayFormatException.class, () -> PathSpec.parse("region/" + "n".repeat(PathSpec.MAX_NAME_LENGTH + 1)));
		assertThrows(OverlayFormatException.class, () -> PathSpec.parse("region/" + "n".repeat(PathSpec.MAX_TEXT_LENGTH)));
		assertThrows(OverlayFormatException.class, () -> PathSpec.parse(null));
	}

	private static CompoundTag sample() {
		CompoundTag root = new CompoundTag();
		root.putInt("DataVersion", 5023);
		root.putLong("InhabitedTime", 1L << 40);
		root.putDouble("Pi", 3.99);
		ListTag sections = new ListTag();
		for (int y = -4; y < 2; y++) {
			CompoundTag section = new CompoundTag();
			section.putByte("Y", (byte) y);
			section.putLongArray("data", new long[7]);
			sections.add(section);
		}
		root.put("sections", sections);
		CompoundTag nested = new CompoundTag();
		nested.putString("a", "x");
		nested.putString("b", "y");
		root.put("nested", nested);
		root.putIntArray("ints", new int[5]);
		root.putByteArray("bytes", new byte[3]);
		root.putString("text", "hello");
		return root;
	}

	@Test
	void evaluatesLikeTheOriginal() {
		CompoundTag root = sample();
		assertEquals(5023, PathSpec.parse("region/DataVersion").evaluate(root));
		// 64-bit values are not truncated
		assertEquals(1L << 40, PathSpec.parse("region/InhabitedTime").evaluate(root));
		assertEquals(3, PathSpec.parse("region/Pi").evaluate(root));
		assertEquals(-4, PathSpec.parse("region/sections/[0]/Y").evaluate(root));
		assertEquals(1, PathSpec.parse("region/sections/[5]/Y").evaluate(root));
		assertEquals(6, PathSpec.parse("region/sections.size").evaluate(root));
		assertEquals(7, PathSpec.parse("region/sections/[0]/data.size").evaluate(root));
		assertEquals(2, PathSpec.parse("region/nested.size").evaluate(root));
		assertEquals(5, PathSpec.parse("region/ints.size").evaluate(root));
		assertEquals(3, PathSpec.parse("region/bytes.size").evaluate(root));
		// everything else gives 0: missing, out of range, wrong container, string, size of a number
		assertEquals(0, PathSpec.parse("region/nothing").evaluate(root));
		assertEquals(0, PathSpec.parse("region/sections/[6]/Y").evaluate(root));
		assertEquals(0, PathSpec.parse("region/nested/[0]").evaluate(root));
		assertEquals(0, PathSpec.parse("region/sections/Y").evaluate(root));
		assertEquals(0, PathSpec.parse("region/text").evaluate(root));
		assertEquals(0, PathSpec.parse("region/text.size").evaluate(root));
		assertEquals(0, PathSpec.parse("region/DataVersion.size").evaluate(root));
		assertEquals(0, PathSpec.parse("region/sections").evaluate(root));
		assertEquals(0, PathSpec.parse("region/DataVersion/x/y/z").evaluate(root));
	}
}
