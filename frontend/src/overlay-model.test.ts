import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  DEFAULT_MAX_HUE,
  DEFAULT_MIN_HUE,
  MAX_OVERLAYS,
  OVERLAY_TYPES,
  blockNamesText,
  defaultDef,
  formatPath,
  formatTicks,
  hexToHue,
  hsbToRgb,
  hueAt,
  newOverlayId,
  nextSameTypeId,
  nextTypeId,
  overlayColor,
  overlayParams,
  parseBlockNames,
  parseBound,
  parseOverlaysJson,
  parsePath,
  parseStore,
  paramsKey,
  pathElements,
  rgbToHex,
  roundHue,
  serializeStore,
  validateDef,
  writeOverlaysJson,
  zoneConverter,
  type EpochConverter,
  type OverlayDef,
  type OverlayTypeName,
} from "./overlay-model";

/** Epoch seconds as UTC, independent of the machine's zone. */
const utc: EpochConverter = (y, mo, d, h, mi, s) => Date.UTC(y, mo - 1, d, h, mi, s) / 1000;

function def(type: OverlayTypeName, rawMin: string, rawMax: string, extra: Partial<OverlayDef> = {}): OverlayDef {
  return { id: newOverlayId(), type, active: false, rawMin, rawMax, minHue: DEFAULT_MIN_HUE, maxHue: DEFAULT_MAX_HUE, rawData: "", ...extra };
}

function bound(type: OverlayTypeName, raw: string): number | string {
  const result = parseBound(type, raw, utc);
  return result.ok ? result.value : result.error.code;
}

// ------------------------------------------------------------------ colours (golden values from java.awt.Color)

describe("hsbToRgb", () => {
  // Generated with java.awt.Color.HSBtoRGB(hue, 1, 1) of the JDK.
  const golden: Array<[number, number]> = [
    [0.0, 0xff0000],
    [0.05, 0xff4d00],
    [0.1, 0xff9900],
    [0.1666667, 0xffff00],
    [0.25, 0x80ff00],
    [0.3333333, 0x00ff00],
    [0.4, 0x00ff66],
    [0.5, 0x00ffff],
    [0.6, 0x0066ff],
    [0.6666667, 0x0000ff],
    [0.75, 0x8000ff],
    [0.8333333, 0xff00ff],
    [0.9, 0xff0099],
    [0.99, 0xff000f],
    [1.0, 0xff0000],
    [-0.25, 0x8000ff],
    [1.5, 0x00ffff],
    [0.123456, 0xffbd00],
  ];
  for (const [hue, rgb] of golden) {
    test("hue " + hue, () => assert.equal(hsbToRgb(hue), rgb));
  }

  test("default gradient ends are blue and red", () => {
    assert.equal(hsbToRgb(DEFAULT_MIN_HUE), 0x0000ff);
    assert.equal(hsbToRgb(DEFAULT_MAX_HUE), 0xff0000);
  });
});

describe("overlayColor", () => {
  // [value, min, max, minHue, maxHue, rgb] generated with the original's getColorGrade and java.awt.Color.
  const golden: Array<[number, number, number, number, number, number]> = [
    [50, 0, 100, 0.6666667, 0.0, 0x00ff00],
    [50, 0, 100, 0.5, 0.1, 0x33ff00],
    [50, 0, 100, 0.0, 0.5, 0x80ff00],
    [50, 0, 100, 0.25, 0.9, 0x008cff],
    [1, 0, 100, 0.6666667, 0.0, 0x000aff],
    [1, 0, 100, 0.5, 0.1, 0x00fff9],
    [1, 0, 100, 0.0, 0.5, 0xff0800],
    [1, 0, 100, 0.25, 0.9, 0x76ff00],
    [99, 0, 100, 0.6666667, 0.0, 0xff0a00],
    [99, 0, 100, 0.5, 0.1, 0xff9f00],
    [99, 0, 100, 0.0, 0.5, 0x00fff7],
    [99, 0, 100, 0.25, 0.9, 0xff00a3],
    [33333, 0, 100000, 0.6666667, 0.0, 0x00ffaa],
    [33333, 0, 100000, 0.5, 0.1, 0x00ff33],
    [33333, 0, 100000, 0.0, 0.5, 0xffff00],
    [33333, 0, 100000, 0.25, 0.9, 0x00ffcc],
    [-10, -100, 100, 0.6666667, 0.0, 0x00ff33],
    [-10, -100, 100, 0.5, 0.1, 0x14ff00],
    [-10, -100, 100, 0.0, 0.5, 0xa6ff00],
    [-10, -100, 100, 0.25, 0.9, 0x00beff],
    [7, 3, 11, 0.6666667, 0.0, 0x00ff00],
    [7, 3, 11, 0.25, 0.9, 0x008cff],
    [1234567, 0, 2000000, 0.6666667, 0.0, 0x78ff00],
    [1234567, 0, 2000000, 0.5, 0.1, 0x7bff00],
    [1234567, 0, 2000000, 0.0, 0.5, 0x26ff00],
    [1234567, 0, 2000000, 0.25, 0.9, 0x0018ff],
    [1700000000, 1600000000, 1800000000, 0.6666667, 0.0, 0x00ff00],
    [1700000000, 1600000000, 1800000000, 0.5, 0.1, 0x33ff00],
    [1700000000, 1600000000, 1800000000, 0.25, 0.9, 0x008cff],
  ];
  for (const [value, min, max, minHue, maxHue, rgb] of golden) {
    test(`${value} in ${min}..${max}, hues ${minHue}..${maxHue}`, () => {
      assert.equal(overlayColor(value, min, max, minHue, maxHue), rgb);
      assert.equal(overlayColor(BigInt(value), min, max, minHue, maxHue), rgb);
    });
  }

  test("values outside the bounds use the end colours, also 64 bit ones", () => {
    assert.equal(overlayColor(0, 0, 100, DEFAULT_MIN_HUE, DEFAULT_MAX_HUE), 0x0000ff);
    assert.equal(overlayColor(-50, 0, 100, DEFAULT_MIN_HUE, DEFAULT_MAX_HUE), 0x0000ff);
    assert.equal(overlayColor(100, 0, 100, DEFAULT_MIN_HUE, DEFAULT_MAX_HUE), 0xff0000);
    assert.equal(overlayColor(9223372036854775807n, 0, 100, DEFAULT_MIN_HUE, DEFAULT_MAX_HUE), 0xff0000);
    assert.equal(overlayColor(-9223372036854775808n, 0, 100, DEFAULT_MIN_HUE, DEFAULT_MAX_HUE), 0x0000ff);
  });

  test("a range wider than 32 bits does not overflow (server uses long)", () => {
    assert.equal(overlayColor(0, -2147483648, 2147483647, 0, 0.5), hsbToRgb(0.25));
  });

  test("the preview gradient is the formula of the server", () => {
    // The legend draws hueAt(minHue, maxHue, share); the server colours the value at the same share identically.
    for (const [value, min, max, minHue, maxHue] of golden) {
      const share = Math.fround(Math.fround(value - min) / Math.fround(max - min));
      assert.equal(hsbToRgb(hueAt(minHue, maxHue, share)), overlayColor(value, min, max, minHue, maxHue));
    }
    assert.equal(hsbToRgb(hueAt(0.5, 0.1, 0)), hsbToRgb(0.5));
    assert.equal(hsbToRgb(hueAt(0.5, 0.1, 1)), hsbToRgb(0.1));
  });
});

describe("colour pickers", () => {
  test("hex of a colour", () => assert.equal(rgbToHex(0x00ff66), "#00ff66"));

  test("hue of a colour round trips within one colour step", () => {
    for (let hue = 0; hue < 1; hue += 0.037) {
      const back = hexToHue(rgbToHex(hsbToRgb(hue)));
      assert.ok(back !== null);
      const diff = Math.abs(back - hue);
      assert.ok(Math.min(diff, 1 - diff) < 0.005, `hue ${hue} came back as ${back}`);
    }
    assert.equal(hexToHue("#ff0000"), 0);
    assert.equal(hexToHue("#0000ff"), Math.fround(2 / 3));
    assert.equal(hexToHue("#808080"), 0);
    assert.equal(hexToHue("red"), null);
  });

  test("stored hues have seven digits", () => {
    assert.equal(roundHue(0.666666666), 0.6666667);
    assert.equal(roundHue(0), 0);
  });
});

// ------------------------------------------------------------------ bounds (cases of the server's OverlayModelTest)

describe("parseBound", () => {
  test("integers for every type, whitespace is trimmed", () => {
    for (const type of OVERLAY_TYPES) assert.equal(bound(type.name, " 42 "), 42);
    assert.equal(bound("AVERAGE_HEIGHT", "-5"), -5);
    assert.equal(bound("PATH", "-5"), -5);
    assert.equal(bound("PATH", "+7"), 7);
  });

  test("amount and version overlays do not allow negative values", () => {
    for (const type of ["ENTITY_AMOUNT", "TILE_ENTITY_AMOUNT", "DATA_VERSION", "BLOCK_AMOUNT"] as const) {
      assert.equal(bound(type, "-1"), "bound_negative");
    }
  });

  test("durations become ticks", () => {
    assert.equal(bound("INHABITED_TIME", "1s"), 20);
    assert.equal(bound("INHABITED_TIME", "1 hour"), 72000);
    assert.equal(bound("LAST_UPDATE", "1 day 2 hours 1 min"), (86400 + 7200 + 60) * 20);
    assert.equal(bound("INHABITED_TIME", "5 minutes"), 6000);
    assert.equal(bound("INHABITED_TIME", "2Hours"), 144000);
  });

  test("bad durations", () => {
    assert.equal(bound("INHABITED_TIME", "5 parsecs"), "bound_unit");
    assert.equal(bound("INHABITED_TIME", "1 hour x"), "bound_invalid");
    assert.equal(bound("INHABITED_TIME", "999999999 years"), "bound_range");
    assert.equal(bound("ENTITY_AMOUNT", "1 hour"), "bound_invalid");
    assert.equal(bound("INHABITED_TIME", ""), "bound_empty");
    assert.equal(bound("INHABITED_TIME", "   "), "bound_empty");
    assert.equal(bound("INHABITED_TIME", "9".repeat(300)), "bound_too_long");
    assert.equal(bound("DATA_VERSION", "99999999999"), "bound_invalid");
  });

  test("dates are read in the given zone", () => {
    assert.equal(bound("TIMESTAMP", "2023-11-14 22:13:20"), 1_700_000_000);
    assert.equal(bound("TIMESTAMP", "2023-11-14 22:13"), 1_700_000_000 - 20);
    assert.equal(bound("TIMESTAMP", "2023-11-14"), Date.UTC(2023, 10, 14) / 1000);
    assert.equal(bound("TIMESTAMP", "2023-11-14 22"), Date.UTC(2023, 10, 14, 22) / 1000);
    assert.equal(bound("TIMESTAMP", "1700000000"), 1_700_000_000);
  });

  test("bad dates", () => {
    assert.equal(bound("TIMESTAMP", "2023-02-30"), "bound_invalid");
    assert.equal(bound("TIMESTAMP", "2023-13-01"), "bound_invalid");
    assert.equal(bound("TIMESTAMP", "2023-01-01 24:00"), "bound_invalid");
    assert.equal(bound("TIMESTAMP", "yesterday"), "bound_invalid");
    assert.equal(bound("TIMESTAMP", "9999-01-01"), "bound_range");
    assert.equal(bound("TIMESTAMP", "2024-02-29"), Date.UTC(2024, 1, 29) / 1000);
    assert.equal(bound("TIMESTAMP", "2023-02-29"), "bound_invalid");
  });
});

describe("zoneConverter", () => {
  test("UTC and unknown zones", () => {
    assert.equal(zoneConverter("UTC")(2023, 11, 14, 22, 13, 20), 1_700_000_000);
    assert.equal(zoneConverter(undefined)(2023, 11, 14, 22, 13, 20), 1_700_000_000);
    assert.equal(zoneConverter("Not/AZone")(2023, 11, 14, 22, 13, 20), 1_700_000_000);
  });

  test("Europe/Berlin follows daylight saving time (values of java.time)", () => {
    const berlin = zoneConverter("Europe/Berlin");
    assert.equal(berlin(2024, 1, 1, 0, 0, 0), 1_704_063_600); // 2023-12-31T23:00:00Z
    assert.equal(berlin(2024, 7, 1, 12, 0, 0), Date.UTC(2024, 6, 1, 10, 0, 0) / 1000);
  });

  test("a time that does not exist is moved forward, an ambiguous one takes the earlier instant", () => {
    const berlin = zoneConverter("Europe/Berlin");
    // 2024-03-31 02:30 does not exist (clocks jump from 02:00 to 03:00): java gives 03:30 CEST = 01:30Z.
    assert.equal(berlin(2024, 3, 31, 2, 30, 0), Date.UTC(2024, 2, 31, 1, 30, 0) / 1000);
    // 2024-10-27 02:30 happens twice: the first one is CEST = 00:30Z.
    assert.equal(berlin(2024, 10, 27, 2, 30, 0), Date.UTC(2024, 9, 27, 0, 30, 0) / 1000);
  });

  test("a bound of a Timestamp overlay uses the converter", () => {
    const berlin = zoneConverter("Europe/Berlin");
    const result = parseBound("TIMESTAMP", "2024-01-01", berlin);
    assert.ok(result.ok);
    assert.equal(result.value, 1_704_063_600);
  });
});

// ------------------------------------------------------------------ block names and paths (cases of OverlayModelTest)

describe("block names", () => {
  test("namespace is added, quotes keep the text", () => {
    const result = parseBlockNames("stone, minecraft:oak_log ,'mod:thing', 'Odd Name'");
    assert.deepEqual(result, { ok: true, names: ["minecraft:stone", "minecraft:oak_log", "mod:thing", "Odd Name"] });
  });

  test("invalid lists", () => {
    for (const text of ["", "  ", "stone,,dirt", "Stone", "sto ne"]) assert.equal(parseBlockNames(text).ok, false, JSON.stringify(text));
    assert.equal(parseBlockNames("x,".repeat(300)).ok, false);
    assert.equal(parseBlockNames("'" + "x".repeat(257) + "'").ok, false);
    const error = parseBlockNames("sto ne");
    assert.ok(!error.ok);
    assert.equal(error.error.code, "blocks_invalid");
    assert.equal(error.error.detail, "sto ne");
  });

  test("names are written back with quotes where needed", () => {
    assert.equal(blockNamesText(["minecraft:stone", "mod:thing", "Odd Name"]), "minecraft:stone, mod:thing, 'Odd Name'");
  });
});

describe("paths", () => {
  test("parse, elements and format", () => {
    const parsed = parsePath("region/sections/[12]/block_states/palette.size");
    assert.ok(parsed.ok);
    assert.equal(parsed.spec.root, "region");
    assert.equal(parsed.spec.size, true);
    assert.deepEqual(parsed.spec.nodes, [
      { kind: "name", name: "sections" },
      { kind: "index", index: 12 },
      { kind: "name", name: "block_states" },
      { kind: "name", name: "palette" },
    ]);
    assert.deepEqual(pathElements(parsed.spec), ["region", "sections", "[12]", "block_states", "palette.size"]);
    assert.equal(formatPath(parsed.spec), "region/sections/[12]/block_states/palette.size");
  });

  test("a one character last element is fine", () => {
    const parsed = parsePath("region/Y");
    assert.ok(parsed.ok);
    assert.deepEqual(parsed.spec.nodes, [{ kind: "name", name: "Y" }]);
  });

  test("escapes", () => {
    const parsed = parsePath("region/a\\/b/c\\\\d/[3]");
    assert.ok(parsed.ok);
    assert.deepEqual(parsed.spec.nodes, [
      { kind: "name", name: "a/b" },
      { kind: "name", name: "c\\d" },
      { kind: "index", index: 3 },
    ]);
    assert.equal(formatPath(parsed.spec), "region/a\\/b/c\\\\d/[3]");
    assert.deepEqual(parsePath(formatPath(parsed.spec)), parsed);
  });

  test("invalid paths", () => {
    for (const text of ["", "region", "world/x", "region//x", "region/x/", "region/a\\x", "region/.size", "region/[1234567890]", "/x", "region/" + "n".repeat(257)]) {
      assert.equal(parsePath(text).ok, false, JSON.stringify(text));
    }
    assert.equal(parsePath("region/" + "n/".repeat(33) + "n").ok, false);
  });
});

// ------------------------------------------------------------------ validation and request parameters

describe("validateDef", () => {
  test("a complete definition resolves", () => {
    const result = validateDef(def("INHABITED_TIME", "0", "1 hour"), utc);
    assert.ok(result.ok);
    assert.equal(result.value.min, 0);
    assert.equal(result.value.max, 72000);
  });

  test("min must be smaller than max", () => {
    const result = validateDef(def("ENTITY_AMOUNT", "5", "5"), utc);
    assert.ok(!result.ok);
    assert.deepEqual(result.errors, [{ field: "max", code: "order" }]);
    assert.ok(!validateDef(def("ENTITY_AMOUNT", "9", "3"), utc).ok);
  });

  test("errors name the field", () => {
    const result = validateDef(def("ENTITY_AMOUNT", "", "x"), utc);
    assert.ok(!result.ok);
    assert.deepEqual(
      result.errors.map((e) => e.field + ":" + e.code),
      ["min:bound_empty", "max:bound_invalid"],
    );
  });

  test("#Blocks and Path need their data", () => {
    assert.ok(!validateDef(def("BLOCK_AMOUNT", "0", "10"), utc).ok);
    const blocks = validateDef(def("BLOCK_AMOUNT", "0", "10", { rawData: "stone, dirt" }), utc);
    assert.ok(blocks.ok);
    assert.deepEqual(blocks.value.names, ["minecraft:stone", "minecraft:dirt"]);
    assert.ok(!validateDef(def("PATH", "0", "10", { rawData: "region" }), utc).ok);
    const path = validateDef(def("PATH", "-5", "10", { rawData: "region/sections/[0]/Y" }), utc);
    assert.ok(path.ok);
    assert.equal(path.value.path?.root, "region");
  });

  test("hues outside 0 to 1 are invalid, not wrapped", () => {
    const result = validateDef(def("DATA_VERSION", "0", "5000", { maxHue: 1.5 }), utc);
    assert.ok(!result.ok);
    assert.deepEqual(result.errors, [{ field: "hue", code: "hue_range" }]);
    assert.ok(validateDef(def("DATA_VERSION", "0", "5000", { minHue: 0, maxHue: 1 }), utc).ok);
    assert.ok(!validateDef(def("DATA_VERSION", "0", "5000", { minHue: Number.NaN }), utc).ok);
  });

  test("a default definition of every type is valid", () => {
    for (const type of OVERLAY_TYPES) assert.ok(validateDef(defaultDef(type.name), utc).ok, type.name);
  });
});

describe("overlayParams", () => {
  test("uses the display name, the raw texts and no empty members", () => {
    assert.deepEqual(overlayParams(def("INHABITED_TIME", "0", "5 minutes"), "Europe/Berlin"), {
      type: "InhabitedTime",
      min: "0",
      max: "5 minutes",
      minHue: "0.6666667",
      maxHue: "0",
    });
    assert.deepEqual(overlayParams(def("BLOCK_AMOUNT", "0", "9", { rawData: "stone" }), undefined), {
      type: "#Blocks",
      min: "0",
      max: "9",
      minHue: "0.6666667",
      maxHue: "0",
      data: "stone",
    });
  });

  test("the zone is sent for dates only", () => {
    assert.equal(overlayParams(def("TIMESTAMP", "2024-01-01", "2025-01-01"), "Europe/Berlin")["zone"], "Europe/Berlin");
    assert.equal(overlayParams(def("TIMESTAMP", "2024-01-01", "2025-01-01"), undefined)["zone"], undefined);
    assert.equal(overlayParams(def("DATA_VERSION", "0", "9"), "Europe/Berlin")["zone"], undefined);
  });

  test("query building: a URL carries exactly the parameters", () => {
    const params = overlayParams(def("PATH", "0", "9", { rawData: "region/sections.size" }), undefined);
    const url = new URL("http://localhost/api/overlay");
    for (const [key, value] of Object.entries({ dim: "minecraft:overworld", x: "1", z: "-2", scale: "4", ...params })) url.searchParams.set(key, value);
    assert.equal(url.searchParams.get("type"), "Path");
    assert.equal(url.searchParams.get("data"), "region/sections.size");
    assert.equal(url.searchParams.get("minHue"), "0.6666667");
    assert.equal(url.searchParams.get("scale"), "4");
    const blocks = overlayParams(def("BLOCK_AMOUNT", "0", "9", { rawData: "stone" }), undefined);
    const hash = new URL("http://localhost/api/overlay?type=" + encodeURIComponent(blocks["type"] ?? ""));
    assert.equal(hash.searchParams.get("type"), "#Blocks");
  });

  test("the key changes with every member and is order independent", () => {
    const a = def("DATA_VERSION", "0", "5000");
    const key = paramsKey(overlayParams(a, undefined));
    assert.equal(key, paramsKey(overlayParams({ ...a }, undefined)));
    assert.notEqual(key, paramsKey(overlayParams({ ...a, rawMax: "6000" }, undefined)));
    assert.notEqual(key, paramsKey(overlayParams({ ...a, maxHue: 0.5 }, undefined)));
    assert.equal(paramsKey({ b: "2", a: "1" }), paramsKey({ a: "1", b: "2" }));
  });
});

// ------------------------------------------------------------------ overlays.json

/** A file as the original writes it; the same sample as the server's OverlayJsonTest. */
const ORIGINAL_SAMPLE = `[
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
`;

function imported(text: string) {
  const result = parseOverlaysJson(text, utc);
  assert.ok(result.ok, "expected the document to be accepted");
  return result;
}

function failure(text: string) {
  const result = parseOverlaysJson(text, utc);
  assert.ok(!result.ok, "expected the document to be refused: " + text.slice(0, 80));
  return result.error;
}

/** The definitions without their local ids. */
function plain(defs: readonly OverlayDef[]): unknown[] {
  return defs.map(({ id: _id, ...rest }) => rest);
}

describe("overlays.json import", () => {
  test("reads a file of the original", () => {
    const { overlays, warnings } = imported(ORIGINAL_SAMPLE);
    assert.deepEqual(warnings, []);
    assert.equal(overlays.length, 5);
    assert.deepEqual(plain(overlays), [
      { type: "INHABITED_TIME", active: true, rawMin: "0", rawMax: "1 hour", minHue: 0.6666667, maxHue: 0, rawData: "" },
      { type: "BLOCK_AMOUNT", active: false, rawMin: "0", rawMax: "4096", minHue: 0.5, maxHue: 0.1, rawData: "stone, minecraft:dirt" },
      { type: "PATH", active: false, rawMin: "-5", rawMax: "100", minHue: 0.6666667, maxHue: 0, rawData: "region/sections/[0]/Y.size" },
      { type: "TIMESTAMP", active: false, rawMin: "2023-11-14 22:13:20", rawMax: "1800000000", minHue: 0.6666667, maxHue: 0, rawData: "" },
      { type: "DATA_VERSION", active: false, rawMin: "", rawMax: "", minHue: 0, maxHue: 0, rawData: "" },
    ]);
  });

  test("only the first active overlay stays active", () => {
    // INHABITED_TIME and PATH are active in the file.
    const { overlays } = imported(ORIGINAL_SAMPLE);
    assert.deepEqual(
      overlays.map((o) => o.active),
      [true, false, false, false, false],
    );
  });

  test("the definitions of the file are valid, the incomplete one is not", () => {
    const { overlays } = imported(ORIGINAL_SAMPLE);
    assert.deepEqual(
      overlays.map((o) => validateDef(o, utc).ok),
      [true, true, true, true, false],
    );
    const timestamp = validateDef(overlays[3] as OverlayDef, utc);
    assert.ok(timestamp.ok);
    assert.equal(timestamp.value.min, 1_700_000_000);
    assert.equal(timestamp.value.max, 1_800_000_000);
  });

  test("round trip keeps every definition", () => {
    const first = imported(ORIGINAL_SAMPLE).overlays;
    const written = writeOverlaysJson(first, utc);
    const second = imported(written).overlays;
    assert.deepEqual(plain(second), plain(first));
    assert.equal(writeOverlaysJson(second, utc), written);
  });

  test("written members are the ones of the original, in its order", () => {
    const written = JSON.parse(writeOverlaysJson(imported(ORIGINAL_SAMPLE).overlays, utc)) as Array<Record<string, unknown>>;
    assert.deepEqual(Object.keys(written[0] ?? {}), ["type", "active", "min", "max", "rawMin", "rawMax", "minHue", "maxHue"]);
    assert.deepEqual(Object.keys(written[1] ?? {}), ["type", "active", "min", "max", "rawMin", "rawMax", "multiValues", "rawMultiValues", "minHue", "maxHue"]);
    assert.deepEqual(Object.keys(written[2] ?? {}), ["type", "active", "min", "max", "rawMin", "rawMax", "multiValues", "rawMultiValues", "minHue", "maxHue", "path", "root", "size"]);
    assert.deepEqual(Object.keys(written[4] ?? {}), ["type", "active", "minHue", "maxHue"]);
    assert.equal(written[0]?.["type"], "INHABITED_TIME");
    assert.equal(written[0]?.["max"], 72000);
    assert.deepEqual(written[1]?.["multiValues"], ["minecraft:stone", "minecraft:dirt"]);
    assert.deepEqual(written[2]?.["multiValues"], ["region", "sections", "[0]", "Y.size"]);
    assert.deepEqual(written[2]?.["path"], ["sections", "[0]", "Y"]);
    assert.equal(written[2]?.["root"], "region");
    assert.equal(written[2]?.["size"], true);
    assert.equal(written[3]?.["min"], 1_700_000_000);
  });

  test("the written file is pretty printed JSON with an array at the top", () => {
    const text = writeOverlaysJson(imported(ORIGINAL_SAMPLE).overlays, utc);
    assert.ok(text.startsWith("[\n  {\n    \"type\": \"INHABITED_TIME\""));
    assert.equal(writeOverlaysJson([], utc), "[]\n");
  });

  test("a new definition is written with canonical block names and a path split into parts", () => {
    const written = JSON.parse(
      writeOverlaysJson(
        [def("BLOCK_AMOUNT", "0", "100", { rawData: "stone, 'mod:thing'" }), def("PATH", "-3", "9", { rawData: "entities/Entities.size" }), def("INHABITED_TIME", "1 hour", "1 day")],
        utc,
      ),
    ) as Array<Record<string, unknown>>;
    assert.deepEqual(written[0]?.["multiValues"], ["minecraft:stone", "mod:thing"]);
    assert.equal(written[0]?.["rawMultiValues"], "stone, 'mod:thing'");
    assert.deepEqual(written[1]?.["path"], ["Entities"]);
    assert.equal(written[1]?.["root"], "entities");
    assert.equal(written[1]?.["size"], true);
    assert.equal(written[2]?.["min"], 72000);
    assert.equal(written[2]?.["max"], 1_728_000);
  });

  test("null is an empty list, empty array too", () => {
    assert.deepEqual(imported("null").overlays, []);
    assert.deepEqual(imported("[]").overlays, []);
  });

  test("missing members take the defaults of the original", () => {
    const { overlays } = imported('[{"type":"DATA_VERSION"}]');
    assert.deepEqual(plain(overlays), [{ type: "DATA_VERSION", active: false, rawMin: "", rawMax: "", minHue: 0, maxHue: 0, rawData: "" }]);
  });

  test("unknown members are ignored", () => {
    assert.equal(imported('[{"type":"DATA_VERSION","future":[1,2,{}]}]').overlays.length, 1);
  });

  test("a stored integer stands in for a raw text that cannot be read here", () => {
    const { overlays } = imported('[{"type":"INHABITED_TIME","min":6000,"max":72000,"rawMin":"five minutes please","rawMax":"1 hour"}]');
    assert.equal(overlays[0]?.rawMin, "6000");
    assert.equal(overlays[0]?.rawMax, "1 hour");
    assert.equal(imported('[{"type":"DATA_VERSION","min":0,"max":50}]').overlays[0]?.rawMax, "50");
  });

  test("#Blocks without raw text takes the list, quoting what needs it", () => {
    const { overlays } = imported('[{"type":"BLOCK_AMOUNT","min":0,"max":9,"multiValues":["minecraft:stone","Odd Name"]}]');
    assert.equal(overlays[0]?.rawData, "minecraft:stone, 'Odd Name'");
  });

  test("a Path overlay can be read from its raw text alone", () => {
    const { overlays } = imported('[{"type":"PATH","min":0,"max":9,"rawMultiValues":"region/sections.size"}]');
    assert.equal(overlays[0]?.rawData, "region/sections.size");
  });

  test("Java float output is accepted", () => {
    const { overlays } = imported('[{"type":"DATA_VERSION","minHue":0.6666667,"maxHue":1.0E-4}]');
    assert.equal(overlays[0]?.minHue, 0.6666667);
    assert.equal(overlays[0]?.maxHue, 0.0001);
  });

  test("script overlays are skipped with a warning", () => {
    const text = '[{"type":"SCRIPT","active":true,"min":0,"max":5},{"type":"DATA_VERSION","min":0,"max":5},{"type":"SCRIPT"}]';
    const { overlays, warnings } = imported(text);
    assert.equal(overlays.length, 1);
    assert.equal(overlays[0]?.type, "DATA_VERSION");
    assert.deepEqual(warnings, [
      { entry: 1, code: "script_skipped" },
      { entry: 3, code: "script_skipped" },
    ]);
  });

  test("out of range hues are kept so that the definition shows as invalid", () => {
    const { overlays } = imported('[{"type":"DATA_VERSION","min":0,"max":5,"minHue":1.5}]');
    assert.equal(overlays[0]?.minHue, 1.5);
    assert.ok(!validateDef(overlays[0] as OverlayDef, utc).ok);
  });

  test("malformed documents", () => {
    const bad = [
      "", "   ", "{", "[", "[}", "{}", '"x"', "5", '[{"type":"DATA_VERSION"},]', '[{"type":"DATA_VERSION"}] x', "[{type:\"DATA_VERSION\"}]",
      "[{'type':'DATA_VERSION'}]", "// c\n[]", "/* c */ []",
    ];
    for (const text of bad) failure(text);
    assert.equal(failure("{}").code, "not_array");
    assert.equal(failure("[").code, "invalid_json");
  });

  test("malformed entries name the entry and the member", () => {
    const cases: Array<[string, string, string?]> = [
      ["[1]", "not_object"],
      ["[null]", "not_object"],
      ["[{}]", "type_missing"],
      ['[{"type":5}]', "member_string", "type"],
      ['[{"type":"NOPE"}]', "type_invalid"],
      ['[{"type":"InhabitedTime"}]', "type_invalid"],
      ['[{"type":"DATA_VERSION","active":"true"}]', "member_bool", "active"],
      ['[{"type":"DATA_VERSION","active":1}]', "member_bool", "active"],
      ['[{"type":"DATA_VERSION","min":"1"}]', "member_int", "min"],
      ['[{"type":"DATA_VERSION","min":1.5}]', "member_int", "min"],
      ['[{"type":"DATA_VERSION","max":3000000000}]', "member_int", "max"],
      ['[{"type":"DATA_VERSION","min":[1]}]', "member_int", "min"],
      ['[{"type":"DATA_VERSION","rawMin":5}]', "member_string", "rawMin"],
      ['[{"type":"DATA_VERSION","minHue":"0.5"}]', "member_number", "minHue"],
      ['[{"type":"DATA_VERSION","minHue":1e999}]', "member_number", "minHue"],
      ['[{"type":"BLOCK_AMOUNT","multiValues":"stone"}]', "member_array", "multiValues"],
      ['[{"type":"BLOCK_AMOUNT","multiValues":[1]}]', "member_strings", "multiValues"],
      ['[{"type":"BLOCK_AMOUNT","multiValues":[""]}]', "data_invalid", "multiValues"],
      ['[{"type":"PATH"}]', "data_invalid", "path"],
      ['[{"type":"PATH","root":"world","path":["a"]}]', "data_invalid", "path"],
      ['[{"type":"PATH","root":"region","path":[""]}]', "data_invalid", "path"],
      ['[{"type":"PATH","rawMultiValues":"region/"}]', "data_invalid", "path"],
    ];
    for (const [text, problem, member] of cases) {
      const error = failure(text);
      assert.equal(error.code, "entry", text);
      if (error.code !== "entry") continue;
      assert.equal(error.problem, problem, text);
      assert.equal(error.entry, 1, text);
      if (member !== undefined) assert.equal(error.member, member, text);
    }
    const second = failure('[{"type":"DATA_VERSION"},{"type":"DATA_VERSION","max":"x"}]');
    assert.ok(second.code === "entry" && second.entry === 2 && second.member === "max");
  });

  test("limits", () => {
    assert.equal(failure("[" + " ".repeat(1 << 20) + "]").code, "too_large");
    const one = '{"type":"DATA_VERSION"}';
    assert.equal(failure("[" + Array.from({ length: MAX_OVERLAYS + 1 }, () => one).join(",") + "]").code, "too_many");
    assert.equal(imported("[" + Array.from({ length: MAX_OVERLAYS }, () => one).join(",") + "]").overlays.length, MAX_OVERLAYS);
    const names = Array.from({ length: 257 }, (_, i) => '"minecraft:b' + i + '"').join(",");
    assert.equal(failure('[{"type":"BLOCK_AMOUNT","multiValues":[' + names + "]}]").code, "entry");
    assert.equal(failure('[{"type":"BLOCK_AMOUNT","multiValues":["' + "a".repeat(257) + '"]}]').code, "entry");
    assert.equal(failure('[{"type":"DATA_VERSION","rawMin":"' + "1".repeat(257) + '"}]').code, "entry");
    failure("[".repeat(10_000) + "]".repeat(10_000));
  });
});

// ------------------------------------------------------------------ cycling and storage

describe("cycling with N and O", () => {
  const a = def("INHABITED_TIME", "0", "1", { id: "a" });
  const b = def("INHABITED_TIME", "0", "2", { id: "b" });
  const c = def("DATA_VERSION", "0", "3", { id: "c" });
  const d = def("TIMESTAMP", "2020-01-01", "2021-01-01", { id: "d" });
  const broken = def("ENTITY_AMOUNT", "5", "5", { id: "x" });
  const all = [a, b, broken, c, d];
  const usable = (o: OverlayDef): boolean => o.id !== "x";

  test("N goes to the next type, in the order of the types", () => {
    assert.equal(nextTypeId(all, "a", usable), "d"); // INHABITED_TIME -> TIMESTAMP
    assert.equal(nextTypeId(all, "d", usable), "c"); // TIMESTAMP -> DATA_VERSION
    assert.equal(nextTypeId(all, "c", usable), "a"); // wraps
    assert.equal(nextTypeId(all, "b", usable), "d");
  });

  test("O goes to the next overlay of the same type", () => {
    assert.equal(nextSameTypeId(all, "a", usable), "b");
    assert.equal(nextSameTypeId(all, "b", usable), "a");
    assert.equal(nextSameTypeId(all, "c", usable), "c");
  });

  test("nothing active starts with the first usable one; nothing usable gives null", () => {
    assert.equal(nextTypeId(all, null, usable), "a");
    assert.equal(nextSameTypeId(all, null, usable), "a");
    assert.equal(nextTypeId([broken], null, usable), null);
    assert.equal(nextTypeId([], null, usable), null);
    assert.equal(nextTypeId([a, b], "a", usable), "a");
  });
});

describe("browser storage format", () => {
  test("round trip", () => {
    const defs = [def("INHABITED_TIME", "0", "1 hour", { active: true }), def("BLOCK_AMOUNT", "0", "9", { rawData: "stone" })];
    assert.deepEqual(parseStore(serializeStore(defs)), defs);
  });

  test("garbage is dropped", () => {
    assert.deepEqual(parseStore(null), []);
    assert.deepEqual(parseStore("not json"), []);
    assert.deepEqual(parseStore('{"a":1}'), []);
    assert.deepEqual(parseStore('[1,null,{"type":"SCRIPT"},{"type":"NOPE"}]'), []);
    const [only] = parseStore('[{"type":"DATA_VERSION","active":"yes","rawMin":5,"minHue":"x"}]');
    assert.ok(only !== undefined);
    assert.equal(only.active, false);
    assert.equal(only.rawMin, "");
    assert.equal(only.minHue, DEFAULT_MIN_HUE);
  });

  test("ids stay unique and only one overlay is active", () => {
    const parsed = parseStore('[{"id":"same","type":"DATA_VERSION","active":true},{"id":"same","type":"DATA_VERSION","active":true}]');
    assert.equal(new Set(parsed.map((p) => p.id)).size, 2);
    assert.deepEqual(
      parsed.map((p) => p.active),
      [true, false],
    );
  });
});

describe("value display", () => {
  test("ticks as a duration", () => {
    assert.equal(formatTicks(0n), "0 s");
    assert.equal(formatTicks(20n), "1 s");
    assert.equal(formatTicks(72000n), "1 h");
    assert.equal(formatTicks(BigInt((86400 + 7200 + 180 + 4) * 20)), "1 d 2 h 3 min 4 s");
    assert.equal(formatTicks(-1200n), "-1 min");
  });
});
