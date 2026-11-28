package de.mcaseserver.core.overlay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class OverlayJsonTest {
	/**
	 * A file as the original writes it (Gson pretty printing of OverlayAdapter): constant names as type, rawMin and
	 * rawMax as entered, null members left out, Path overlays with path/root/size.
	 */
	private static final String ORIGINAL_SAMPLE = """
			[
			  {
			    "type": "INHABITED_TIME",
			    "active": true,
			    "min": 0,
			    "max": 72000,
			    "rawMin": "0",
			    "rawMax": "1 hour",
			    "minHue": 0.6666667,
			    "maxHue": 0.0
			  },
			  {
			    "type": "BLOCK_AMOUNT",
			    "active": false,
			    "min": 0,
			    "max": 4096,
			    "rawMin": "0",
			    "rawMax": "4096",
			    "multiValues": [
			      "minecraft:stone",
			      "minecraft:dirt"
			    ],
			    "rawMultiValues": "stone, minecraft:dirt",
			    "minHue": 0.5,
			    "maxHue": 0.1
			  },
			  {
			    "type": "PATH",
			    "active": true,
			    "min": -5,
			    "max": 100,
			    "rawMin": "-5",
			    "rawMax": "100",
			    "multiValues": [
			      "region",
			      "sections",
			      "[0]",
			      "Y.size"
			    ],
			    "rawMultiValues": "region/sections/[0]/Y.size",
			    "minHue": 0.6666667,
			    "maxHue": 0.0,
			    "path": [
			      "sections",
			      "[0]",
			      "Y"
			    ],
			    "root": "region",
			    "size": true
			  },
			  {
			    "type": "TIMESTAMP",
			    "active": false,
			    "min": 1700000000,
			    "max": 1800000000,
			    "rawMin": "2023-11-14 22:13:20",
			    "rawMax": "1800000000",
			    "minHue": 0.6666667,
			    "maxHue": 0.0
			  },
			  {
			    "type": "DATA_VERSION",
			    "active": false,
			    "rawMin": "",
			    "minHue": 0.0,
			    "maxHue": 0.0
			  }
			]
			""";

	@Test
	void parsesAFileOfTheOriginal() {
		List<Overlay> overlays = OverlayJson.parse(ORIGINAL_SAMPLE);
		assertEquals(5, overlays.size());

		Overlay time = overlays.get(0);
		assertEquals(OverlayType.INHABITED_TIME, time.type());
		assertTrue(time.active());
		assertEquals(0, time.min());
		assertEquals(72000, time.max());
		assertEquals("1 hour", time.rawMax());
		assertEquals(0.6666667f, time.minHue());
		assertEquals(0f, time.maxHue());
		assertTrue(time.isValid());
		assertTrue(time.data().isEmpty());

		Overlay blocks = overlays.get(1);
		assertEquals(List.of("minecraft:stone", "minecraft:dirt"), blocks.data());
		assertEquals("stone, minecraft:dirt", blocks.rawData());
		assertEquals(0.5f, blocks.minHue());
		assertFalse(blocks.active());

		Overlay path = overlays.get(2);
		assertEquals("region", path.path().root());
		assertEquals(List.of(new PathSpec.Name("sections"), new PathSpec.Index(0), new PathSpec.Name("Y")),
				path.path().nodes());
		assertTrue(path.path().size());
		assertEquals(List.of("region", "sections", "[0]", "Y.size"), path.data());
		assertEquals(-5, path.min());

		assertEquals(1700000000, overlays.get(3).min());

		// incomplete definitions are accepted like in the original
		Overlay incomplete = overlays.get(4);
		assertNull(incomplete.min());
		assertNull(incomplete.max());
		assertFalse(incomplete.isValid());
	}

	@Test
	void roundTripKeepsEverything() {
		List<Overlay> overlays = OverlayJson.parse(ORIGINAL_SAMPLE);
		String written = OverlayJson.write(overlays);
		assertEquals(overlays, OverlayJson.parse(written));
	}

	@Test
	void writesTheMembersOfTheOriginalInItsOrder() {
		List<Overlay> overlays = OverlayJson.parse(ORIGINAL_SAMPLE);
		JsonArray array = JsonParser.parseString(OverlayJson.write(overlays)).getAsJsonArray();
		assertEquals(List.of("type", "active", "min", "max", "rawMin", "rawMax", "minHue", "maxHue"),
				new ArrayList<>(array.get(0).getAsJsonObject().keySet()));
		assertEquals(List.of("type", "active", "min", "max", "rawMin", "rawMax", "multiValues", "rawMultiValues",
				"minHue", "maxHue"), new ArrayList<>(array.get(1).getAsJsonObject().keySet()));
		assertEquals(List.of("type", "active", "min", "max", "rawMin", "rawMax", "multiValues", "rawMultiValues",
				"minHue", "maxHue", "path", "root", "size"), new ArrayList<>(array.get(2).getAsJsonObject().keySet()));
		JsonObject path = array.get(2).getAsJsonObject();
		assertEquals("INHABITED_TIME", array.get(0).getAsJsonObject().get("type").getAsString());
		assertEquals("region", path.get("root").getAsString());
		assertTrue(path.get("size").getAsBoolean());
		assertEquals("[0]", path.getAsJsonArray("path").get(1).getAsString());
		// incomplete overlay: no null members
		assertFalse(array.get(4).getAsJsonObject().has("min"));
		assertEquals(0.6666667f, array.get(0).getAsJsonObject().get("minHue").getAsFloat());
	}

	@Test
	void writtenFileIsStandardJsonThatTheOriginalReadsBack() {
		// Everything the original's deserializer needs: type is a valueOf name, hues are numbers, arrays are arrays.
		for (JsonElement element : JsonParser.parseString(OverlayJson.write(OverlayJson.parse(ORIGINAL_SAMPLE)))
				.getAsJsonArray()) {
			JsonObject obj = element.getAsJsonObject();
			assertTrue(OverlayType.byConstantName(obj.get("type").getAsString()) != null);
			assertTrue(obj.get("minHue").getAsJsonPrimitive().isNumber());
		}
	}

	@Test
	void nullDocumentAndEmptyArrayGiveNoOverlays() {
		assertTrue(OverlayJson.parse("null").isEmpty());
		assertTrue(OverlayJson.parse("[]").isEmpty());
		assertEquals("[]", OverlayJson.write(List.of()));
	}

	@Test
	void missingMembersUseTheDefaultsOfTheOriginal() {
		Overlay overlay = OverlayJson.parse("[{\"type\":\"DATA_VERSION\"}]").getFirst();
		assertFalse(overlay.active());
		assertEquals(0f, overlay.minHue());
		assertEquals(0f, overlay.maxHue());
		assertNull(overlay.min());
	}

	@Test
	void unknownMembersAreIgnored() {
		Overlay overlay = OverlayJson.parse("[{\"type\":\"DATA_VERSION\",\"future\":[1,2,{}]}]").getFirst();
		assertEquals(OverlayType.DATA_VERSION, overlay.type());
	}

	@Test
	void refusesScripts() {
		OverlayFormatException e = assertThrows(OverlayFormatException.class,
				() -> OverlayJson.parse("[{\"type\":\"SCRIPT\",\"active\":true,\"min\":0,\"max\":5}]"));
		assertTrue(e.getMessage().contains("scripts disabled"), e.getMessage());
		assertTrue(e.getMessage().contains("overlay 1"), e.getMessage());
		assertThrows(OverlayFormatException.class,
				() -> new Overlay(OverlayType.SCRIPT, true, 0, 1, null, null, 0f, 1f, List.of(), null, null));
	}

	@Test
	void rejectsMalformedDocuments() {
		String[] bad = {
			"", "   ", "{", "[", "[}", "[1]", "{}", "\"x\"", "[{\"type\":\"DATA_VERSION\"},]", "[{\"type\":\"DATA_VERSION\"}] x",
			"[{\"type\":\"DATA_VERSION\"}][]", "[{type:\"DATA_VERSION\"}]", "[{'type':'DATA_VERSION'}]",
			"// c\n[]", "/* c */ []", "[{\"type\":\"NOPE\"}]", "[{\"type\":\"InhabitedTime\"}]", "[{}]", "[{\"type\":5}]",
			"[{\"type\":\"DATA_VERSION\",\"active\":\"true\"}]", "[{\"type\":\"DATA_VERSION\",\"active\":1}]",
			"[{\"type\":\"DATA_VERSION\",\"min\":\"1\"}]", "[{\"type\":\"DATA_VERSION\",\"min\":1.5}]",
			"[{\"type\":\"DATA_VERSION\",\"min\":3000000000}]", "[{\"type\":\"DATA_VERSION\",\"min\":[1]}]",
			"[{\"type\":\"DATA_VERSION\",\"rawMin\":5}]", "[{\"type\":\"DATA_VERSION\",\"minHue\":\"0.5\"}]",
			"[{\"type\":\"DATA_VERSION\",\"minHue\":1e999}]", "[{\"type\":\"BLOCK_AMOUNT\",\"multiValues\":\"stone\"}]",
			"[{\"type\":\"BLOCK_AMOUNT\",\"multiValues\":[1]}]", "[{\"type\":\"BLOCK_AMOUNT\",\"multiValues\":[\"\"]}]",
			"[{\"type\":\"PATH\"}]", "[{\"type\":\"PATH\",\"root\":\"world\",\"path\":[\"a\"]}]",
			"[{\"type\":\"PATH\",\"root\":\"region\",\"path\":[\"\"]}]",
			"[{\"type\":\"PATH\",\"rawMultiValues\":\"region/\"}]", "[null]"
		};
		for (String json : bad) {
			assertThrows(OverlayFormatException.class, () -> OverlayJson.parse(json), json);
		}
	}

	@Test
	void errorsNameTheOverlayAndTheMember() {
		OverlayFormatException e = assertThrows(OverlayFormatException.class, () -> OverlayJson
				.parse("[{\"type\":\"DATA_VERSION\"},{\"type\":\"DATA_VERSION\",\"max\":\"x\"}]"));
		assertTrue(e.getMessage().startsWith("overlay 2:"), e.getMessage());
		assertTrue(e.getMessage().contains("\"max\""), e.getMessage());
	}

	@Test
	void limitsInputAndCounts() {
		assertThrows(OverlayFormatException.class,
				() -> OverlayJson.parse("[" + " ".repeat(OverlayJson.MAX_JSON_CHARS) + "]"));
		String one = "{\"type\":\"DATA_VERSION\"}";
		String tooMany = "[" + String.join(",", java.util.Collections.nCopies(OverlayJson.MAX_OVERLAYS + 1, one)) + "]";
		assertThrows(OverlayFormatException.class, () -> OverlayJson.parse(tooMany));
		String exactly = "[" + String.join(",", java.util.Collections.nCopies(OverlayJson.MAX_OVERLAYS, one)) + "]";
		assertEquals(OverlayJson.MAX_OVERLAYS, OverlayJson.parse(exactly).size());

		StringBuilder names = new StringBuilder("[{\"type\":\"BLOCK_AMOUNT\",\"multiValues\":[");
		for (int i = 0; i <= Overlay.MAX_DATA_ENTRIES; i++) {
			names.append(i == 0 ? "" : ",").append("\"minecraft:b").append(i).append('"');
		}
		names.append("]}]");
		assertThrows(OverlayFormatException.class, () -> OverlayJson.parse(names.toString()));
		String longName = "[{\"type\":\"BLOCK_AMOUNT\",\"multiValues\":[\"" + "a".repeat(Overlay.MAX_DATA_ENTRY_LENGTH + 1)
				+ "\"]}]";
		assertThrows(OverlayFormatException.class, () -> OverlayJson.parse(longName));
		String longRaw = "[{\"type\":\"DATA_VERSION\",\"rawMin\":\"" + "1".repeat(OverlayBounds.MAX_TEXT_LENGTH + 1) + "\"}]";
		assertThrows(OverlayFormatException.class, () -> OverlayJson.parse(longRaw));
		StringBuilder deep = new StringBuilder();
		deep.append("[".repeat(10_000)).append("]".repeat(10_000));
		assertThrows(OverlayFormatException.class, () -> OverlayJson.parse(deep.toString()));
	}

	@Test
	void pathOverlayCanBeReadFromTheRawTextAlone() {
		Overlay overlay = OverlayJson
				.parse("[{\"type\":\"PATH\",\"min\":0,\"max\":9,\"rawMultiValues\":\"region/sections.size\"}]").getFirst();
		assertEquals("region", overlay.path().root());
		assertTrue(overlay.path().size());
	}

	@Test
	void writtenValuesSurviveAnotherRoundTrip() {
		Overlay a = Overlay.parse(OverlayType.BLOCK_AMOUNT, true, "0", "100", 0.25f, 0.75f, "stone, 'mod:thing'",
				java.time.ZoneOffset.UTC);
		Overlay b = Overlay.parse(OverlayType.PATH, false, "-3", "9", 0.1f, 0.9f, "entities/Entities.size",
				java.time.ZoneOffset.UTC);
		Overlay c = Overlay.parse(OverlayType.INHABITED_TIME, true, "1 hour", "1 day", Overlay.DEFAULT_MIN_HUE,
				Overlay.DEFAULT_MAX_HUE, null, java.time.ZoneOffset.UTC);
		List<Overlay> all = List.of(a, b, c);
		assertEquals(all, OverlayJson.parse(OverlayJson.write(all)));
		assertEquals(List.of("minecraft:stone", "mod:thing"), a.data());
		assertEquals(72000, c.min());
		assertEquals(1728000, c.max());
	}
}
