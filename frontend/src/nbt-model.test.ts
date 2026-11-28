import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  ChunkEdit,
  MAX_BODY_BYTES,
  PLAN_STALE_MARKER,
  UNREADABLE,
  addChildAt,
  appendArrayElement,
  buildEditChunkBody,
  defaultTag,
  duplicateAt,
  emptyCompound,
  formatPath,
  getAt,
  moveAt,
  parseArrayText,
  parseChunkResponse,
  parseFloatText,
  parseIntegerText,
  parseLongText,
  parseScalar,
  parseStringValue,
  parseTag,
  removeArrayElement,
  removeAt,
  renameAt,
  replaceAt,
  searchTags,
  serializeTag,
  setArrayElement,
  utf8Length,
  modifiedUtf8Length,
  type ChunkData,
  type EditResult,
  type Tag,
} from "./nbt-model";
import { buildPlanBody, singleChunk } from "./write-ops";
import { Selection } from "./selection";

function must(raw: unknown): Tag {
  const r = parseTag(raw);
  assert.ok(r.ok, "expected valid NBT");
  return r.tag;
}

function ok(result: EditResult): { root: Tag; path: readonly (string | number)[] } {
  assert.ok(result.ok, "expected a successful edit");
  return result;
}

function cmp(...entries: Array<[string, unknown]>): unknown {
  return { t: 10, v: entries };
}

const SAMPLE = cmp(
  ["DataVersion", { t: 3, v: 3465 }],
  ["xPos", { t: 3, v: -2 }],
  ["LastUpdate", { t: 4, v: "9223372036854775807" }],
  ["InhabitedTime", { t: 4, v: "-9223372036854775808" }],
  ["f", { t: 5, v: "1.5" }],
  ["nan", { t: 5, v: "NaN" }],
  ["inf", { t: 6, v: "-Infinity" }],
  ["negzero", { t: 6, v: "-0.0" }],
  ["big", { t: 6, v: "1.0E-10" }],
  ["Status", { t: 8, v: "minecraft:full" }],
  ["empty", { t: 9, et: 0, v: [] }],
  ["bytes", { t: 7, v: [-128, 0, 127] }],
  ["ints", { t: 11, v: [1, -2, 2147483647] }],
  ["longs", { t: 12, v: ["1", "-9223372036854775808"] }],
  [
    "sections",
    {
      t: 9,
      et: 10,
      v: [cmp(["Y", { t: 1, v: -4 }], ["palette", { t: 9, et: 10, v: [cmp(["Name", { t: 8, v: "minecraft:stone" }])] }])],
    },
  ],
  ["nested", { t: 9, et: 9, v: [{ t: 9, et: 3, v: [{ t: 3, v: 1 }] }, { t: 9, et: 0, v: [] }] }],
);

describe("parse and serialize", () => {
  test("typed JSON survives a round trip unchanged", () => {
    const tag = must(SAMPLE);
    assert.equal(serializeTag(tag), JSON.stringify(SAMPLE));
    assert.deepEqual(JSON.parse(serializeTag(tag)), SAMPLE);
  });

  test("long and float edge strings are kept as sent", () => {
    const tag = must(SAMPLE);
    assert.equal((getAt(tag, ["LastUpdate"]) as { v: string }).v, "9223372036854775807");
    assert.equal((getAt(tag, ["negzero"]) as { v: string }).v, "-0.0");
    assert.equal((getAt(tag, ["nan"]) as { v: string }).v, "NaN");
    assert.equal((getAt(tag, ["big"]) as { v: string }).v, "1.0E-10");
  });

  test("empty lists keep their element type, nested lists keep their own", () => {
    const tag = must(cmp(["a", { t: 9, et: 3, v: [] }], ["u", { t: 9, et: 0, v: [] }], ["b", { t: 9, et: 9, v: [{ t: 9, et: 1, v: [{ t: 1, v: 5 }] }] }]));
    assert.deepEqual(getAt(tag, ["a"]), { t: 9, et: 3, v: [] });
    assert.deepEqual(getAt(tag, ["u"]), { t: 9, et: 0, v: [] });
    assert.equal(parseTag({ t: 9, et: 77, v: [] }).ok, false);
    assert.equal((getAt(tag, ["b", 0]) as { et: number }).et, 1);
  });

  test("rejects malformed trees", () => {
    const bad: unknown[] = [
      null,
      { t: 99, v: 1 },
      { t: 1, v: 128 },
      { t: 1, v: 1.5 },
      { t: 2, v: 40000 },
      { t: 3, v: "5" },
      { t: 4, v: "9223372036854775808" },
      { t: 4, v: 5 },
      { t: 5, v: "1,5" },
      { t: 5, v: 1.5 },
      { t: 5, v: "NaN:0x7fc0" },
      { t: 6, v: "NaN:0x7fc00001" },
      { t: 7, v: [128] },
      { t: 11, v: [1.5] },
      { t: 12, v: [1] },
      { t: 9, et: 3, v: [{ t: 1, v: 1 }] },
      { t: 9, et: 0, v: [{ t: 1, v: 1 }] },
      cmp(["a", { t: 1, v: 1 }], ["a", { t: 1, v: 2 }]),
      { t: 10, v: [["a"]] },
      { t: 10, v: [[1, { t: 1, v: 1 }]] },
    ];
    for (const raw of bad) assert.equal(parseTag(raw).ok, false, JSON.stringify(raw));
  });

  test("reports the path of an error and the error kind", () => {
    const r = parseTag(cmp(["sections", { t: 9, et: 10, v: [cmp(["Y", { t: 1, v: 300 }])] }]));
    assert.ok(!r.ok);
    assert.equal(r.error.code, "bad_value");
    assert.equal(r.error.at, "sections[0].Y");
  });

  test("depth is limited", () => {
    let raw: unknown = { t: 1, v: 1 };
    for (let i = 0; i < 600; i++) raw = cmp(["a", raw]);
    const r = parseTag(raw);
    assert.ok(!r.ok);
    assert.equal(r.error.code, "too_deep");
  });
});

describe("value validation", () => {
  test("byte, short and int ranges", () => {
    assert.deepEqual(parseIntegerText(1, "127"), { ok: true, value: 127 });
    assert.deepEqual(parseIntegerText(1, " -128 "), { ok: true, value: -128 });
    assert.deepEqual(parseIntegerText(1, "128"), { ok: false, error: { code: "out_of_range" } });
    assert.deepEqual(parseIntegerText(2, "-32769"), { ok: false, error: { code: "out_of_range" } });
    assert.deepEqual(parseIntegerText(3, "2147483647"), { ok: true, value: 2147483647 });
    assert.deepEqual(parseIntegerText(3, "2147483648"), { ok: false, error: { code: "out_of_range" } });
    assert.deepEqual(parseIntegerText(3, "1.5"), { ok: false, error: { code: "not_integer" } });
    assert.deepEqual(parseIntegerText(3, "1e3"), { ok: false, error: { code: "not_integer" } });
    assert.deepEqual(parseIntegerText(3, ""), { ok: false, error: { code: "empty" } });
    const zero = parseIntegerText(3, "-0");
    assert.ok(zero.ok);
    assert.ok(!Object.is(zero.value, -0));
  });

  test("long uses exact decimal arithmetic", () => {
    assert.deepEqual(parseLongText("9223372036854775807"), { ok: true, value: "9223372036854775807" });
    assert.deepEqual(parseLongText("-9223372036854775808"), { ok: true, value: "-9223372036854775808" });
    assert.deepEqual(parseLongText("9223372036854775808"), { ok: false, error: { code: "out_of_range" } });
    assert.deepEqual(parseLongText("-9223372036854775809"), { ok: false, error: { code: "out_of_range" } });
    assert.deepEqual(parseLongText("+0007"), { ok: true, value: "7" });
    assert.deepEqual(parseLongText("-0"), { ok: true, value: "0" });
    assert.deepEqual(parseLongText("1.0"), { ok: false, error: { code: "not_integer" } });
    assert.deepEqual(parseLongText("0x10"), { ok: false, error: { code: "not_integer" } });
  });

  test("float and double produce canonical Java-style text", () => {
    const f = (text: string): ReturnType<typeof parseFloatText> => parseFloatText(5, text);
    assert.deepEqual(f("1.5"), { ok: true, value: "1.5" });
    assert.deepEqual(f("100"), { ok: true, value: "100.0" });
    assert.deepEqual(f("-0"), { ok: true, value: "-0.0" });
    assert.deepEqual(f("-0.0"), { ok: true, value: "-0.0" });
    assert.deepEqual(f(".5"), { ok: true, value: "0.5" });
    assert.deepEqual(f("5."), { ok: true, value: "5.0" });
    assert.deepEqual(f("+2.50"), { ok: true, value: "2.5" });
    assert.deepEqual(f("1.50"), { ok: true, value: "1.5" });
    assert.deepEqual(f("1e3"), { ok: true, value: "1000.0" });
    assert.deepEqual(f("1e5"), { ok: true, value: "100000.0" });
    assert.deepEqual(f("1e7"), { ok: true, value: "1.0E7" });
    assert.deepEqual(f("1e10"), { ok: true, value: "1.0E10" });
    assert.deepEqual(f("9999999"), { ok: true, value: "9999999.0" });
    assert.deepEqual(f("16777216"), { ok: true, value: "1.6777216E7" });
    assert.deepEqual(f("1.5e-3"), { ok: true, value: "0.0015" });
    assert.deepEqual(f("0.001"), { ok: true, value: "0.001" });
    assert.deepEqual(f("0.0001"), { ok: true, value: "1.0E-4" });
    assert.deepEqual(f("1e-5"), { ok: true, value: "1.0E-5" });
    assert.deepEqual(f("1.5E+3"), { ok: true, value: "1500.0" });
    assert.deepEqual(f("007.5"), { ok: true, value: "7.5" });
    // A float is the shortest text of the float, not of the double that was typed.
    assert.deepEqual(f("0.1"), { ok: true, value: "0.1" });
    assert.deepEqual(f("3.14159265358979"), { ok: true, value: "3.1415927" });
    assert.deepEqual(f("0.30000001192092896"), { ok: true, value: "0.3" });
    assert.deepEqual(parseFloatText(6, "0.1"), { ok: true, value: "0.1" });
    assert.deepEqual(parseFloatText(6, "3.14159265358979"), { ok: true, value: "3.14159265358979" });
    assert.deepEqual(parseFloatText(6, "123456.789e3"), { ok: true, value: "1.23456789E8" });
    assert.deepEqual(parseFloatText(6, "1.7976931348623157e308"), { ok: true, value: "1.7976931348623157E308" });
    assert.deepEqual(parseFloatText(6, "5e-324"), { ok: true, value: "4.9E-324" });
    assert.deepEqual(f("NaN:0x7fc00001"), { ok: true, value: "NaN:0x7fc00001" });
    assert.equal(f("NaN:0x7fc0").ok, false);
    assert.deepEqual(parseFloatText(6, "NaN:0x7ff8000000000001"), { ok: true, value: "NaN:0x7ff8000000000001" });
    assert.equal(parseFloatText(6, "NaN:0x7fc00001").ok, false);
    assert.deepEqual(f("NaN"), { ok: true, value: "NaN" });
    assert.deepEqual(f("Infinity"), { ok: true, value: "Infinity" });
    assert.deepEqual(f("-Infinity"), { ok: true, value: "-Infinity" });
  });

  test("float and double reject bad syntax and overflow", () => {
    for (const text of ["", "abc", "1.5f", "1d", "0x1p3", "nan", "inf", "--1", "1.2.3", ".", "e5", "1e", "1,5"]) {
      assert.equal(parseFloatText(6, text).ok, false, text);
    }
    assert.deepEqual(parseFloatText(5, "1e39"), { ok: false, error: { code: "float_overflow" } });
    assert.deepEqual(parseFloatText(5, "3.4e38"), { ok: true, value: "3.4E38" });
    assert.deepEqual(parseFloatText(5, "3.4028235e38"), { ok: true, value: "3.4028235E38" });
    assert.deepEqual(parseFloatText(6, "1e39"), { ok: true, value: "1.0E39" });
    assert.deepEqual(parseFloatText(6, "1e999"), { ok: false, error: { code: "float_overflow" } });
  });

  test("string length is limited in modified UTF-8", () => {
    assert.ok(parseStringValue("a".repeat(65535)).ok);
    assert.deepEqual(parseStringValue("a".repeat(65536)), { ok: false, error: { code: "too_long" } });
    assert.equal(modifiedUtf8Length("\u0000"), 2);
    assert.equal(modifiedUtf8Length("\u{1F600}"), 6);
    assert.equal(utf8Length("\u{1F600}"), 4);
    assert.ok(!parseStringValue("\u0000".repeat(32768)).ok);
  });

  test("parseScalar builds tags of the right shape", () => {
    assert.deepEqual(parseScalar(4, "12"), { ok: true, value: { t: 4, v: "12" } });
    assert.deepEqual(parseScalar(6, "2"), { ok: true, value: { t: 6, v: "2.0" } });
    assert.deepEqual(parseScalar(8, " x "), { ok: true, value: { t: 8, v: " x " } });
    assert.equal(parseScalar(1, "300").ok, false);
  });

  test("array text and elements are validated per type", () => {
    assert.deepEqual(parseArrayText(7, "1, 2 3;-128"), { ok: true, value: { t: 7, v: [1, 2, 3, -128] } });
    assert.deepEqual(parseArrayText(7, "1 128"), { ok: false, error: { code: "out_of_range", index: 1 } });
    assert.deepEqual(parseArrayText(11, ""), { ok: true, value: { t: 11, v: [] } });
    assert.deepEqual(parseArrayText(12, "9223372036854775807 -1"), { ok: true, value: { t: 12, v: ["9223372036854775807", "-1"] } });
    assert.equal(parseArrayText(12, "9223372036854775808").ok, false);
    const bytes = must({ t: 7, v: [1, 2] });
    assert.ok(bytes.t === 7);
    const set = setArrayElement(bytes, 1, "5");
    assert.deepEqual(set, { ok: true, value: { t: 7, v: [1, 5] } });
    assert.equal(setArrayElement(bytes, 1, "500").ok, false);
    assert.equal(setArrayElement(bytes, 9, "5").ok, false);
    assert.deepEqual(appendArrayElement(bytes), { t: 7, v: [1, 2, 0] });
    assert.deepEqual(removeArrayElement(bytes, 0), { t: 7, v: [2] });
    assert.deepEqual(bytes.v, [1, 2]);
    const longs = must({ t: 12, v: ["1"] });
    assert.ok(longs.t === 12);
    assert.deepEqual(appendArrayElement(longs), { t: 12, v: ["1", "0"] });
  });
});

describe("structural edits", () => {
  const base = (): Tag => must(SAMPLE);

  test("replaceAt changes one value and shares unchanged subtrees", () => {
    const root = base();
    const r = ok(replaceAt(root, ["sections", 0, "Y"], { t: 1, v: 7 }));
    assert.equal((getAt(r.root, ["sections", 0, "Y"]) as { v: number }).v, 7);
    assert.equal((getAt(root, ["sections", 0, "Y"]) as { v: number }).v, -4);
    assert.equal(getAt(r.root, ["bytes"]), getAt(root, ["bytes"]));
    assert.equal(getAt(r.root, ["sections", 0, "palette"]), getAt(root, ["sections", 0, "palette"]));
  });

  test("replaceAt refuses a different type and a missing path", () => {
    assert.deepEqual(replaceAt(base(), ["xPos"], { t: 4, v: "1" }), { ok: false, error: "wrong_type" });
    assert.deepEqual(replaceAt(base(), ["nope"], { t: 1, v: 1 }), { ok: false, error: "not_found" });
  });

  test("rename keeps order, refuses duplicates and long names", () => {
    const root = base();
    const r = ok(renameAt(root, ["xPos"], "zPos2"));
    assert.deepEqual(r.path, ["zPos2"]);
    assert.equal(getAt(r.root, ["xPos"]), undefined);
    assert.ok(getAt(r.root, ["zPos2"]) !== undefined);
    if (r.root.t !== 10 || root.t !== 10) throw new Error("compound expected");
    assert.deepEqual(r.root.v.map((e) => e[0]), root.v.map((e) => (e[0] === "xPos" ? "zPos2" : e[0])));
    assert.deepEqual(renameAt(root, ["xPos"], "DataVersion"), { ok: false, error: "duplicate_key" });
    assert.deepEqual(renameAt(root, ["xPos"], "a".repeat(65536)), { ok: false, error: "bad_name" });
    assert.deepEqual(renameAt(root, ["sections", 0], "x"), { ok: false, error: "bad_parent" });
    assert.deepEqual(renameAt(root, [], "x"), { ok: false, error: "is_root" });
    assert.ok(renameAt(root, ["xPos"], "xPos").ok);
    assert.ok(renameAt(root, ["xPos"], "").ok);
  });

  test("add to a compound needs a new name", () => {
    const root = base();
    const r = ok(addChildAt(root, [], "added", { t: 3, v: 5 }));
    assert.deepEqual(r.path, ["added"]);
    assert.deepEqual(getAt(r.root, ["added"]), { t: 3, v: 5 });
    assert.deepEqual(addChildAt(root, [], "xPos", { t: 3, v: 5 }), { ok: false, error: "duplicate_key" });
    assert.deepEqual(addChildAt(root, [], null, { t: 3, v: 5 }), { ok: false, error: "bad_name" });
    assert.deepEqual(addChildAt(root, ["xPos"], "x", { t: 3, v: 5 }), { ok: false, error: "bad_parent" });
  });

  test("a list only accepts its element type; an empty list takes the first", () => {
    const root = base();
    assert.deepEqual(addChildAt(root, ["sections"], null, { t: 3, v: 1 }), { ok: false, error: "wrong_type" });
    const added = ok(addChildAt(root, ["sections"], null, emptyCompound()));
    assert.deepEqual(added.path, ["sections", 1]);
    const first = ok(addChildAt(root, ["empty"], null, { t: 8, v: "x" }));
    assert.deepEqual(getAt(first.root, ["empty"]), { t: 9, et: 8, v: [{ t: 8, v: "x" }] });
    assert.deepEqual(addChildAt(first.root, ["empty"], null, { t: 3, v: 1 }), { ok: false, error: "wrong_type" });
    const again = ok(addChildAt(first.root, ["empty"], null, { t: 8, v: "y" }));
    assert.equal((getAt(again.root, ["empty"]) as unknown as { v: unknown[] }).v.length, 2);
  });

  test("removing the last list element keeps the element type", () => {
    const root = base();
    const r = ok(removeAt(root, ["sections", 0]));
    assert.deepEqual(getAt(r.root, ["sections"]), { t: 9, et: 10, v: [] });
    assert.deepEqual(addChildAt(r.root, ["sections"], null, { t: 3, v: 1 }), { ok: false, error: "wrong_type" });
    assert.ok(addChildAt(r.root, ["sections"], null, emptyCompound()).ok);
    const gone = ok(removeAt(root, ["xPos"]));
    assert.equal(getAt(gone.root, ["xPos"]), undefined);
    assert.deepEqual(removeAt(root, []), { ok: false, error: "is_root" });
    assert.deepEqual(removeAt(root, ["missing"]), { ok: false, error: "not_found" });
    assert.ok(parseTag(JSON.parse(serializeTag(r.root))).ok);
  });

  test("duplicate a compound entry gets a unique name, a list element goes behind the original", () => {
    const root = base();
    const a = ok(duplicateAt(root, ["Status"]));
    assert.deepEqual(a.path, ["Status_copy"]);
    assert.deepEqual(getAt(a.root, ["Status_copy"]), getAt(root, ["Status"]));
    if (a.root.t !== 10) throw new Error("compound expected");
    assert.equal(a.root.v.findIndex((e) => e[0] === "Status_copy"), a.root.v.findIndex((e) => e[0] === "Status") + 1);
    const b = ok(duplicateAt(a.root, ["Status"]));
    assert.deepEqual(b.path, ["Status_copy2"]);
    const list = ok(duplicateAt(root, ["sections", 0]));
    assert.deepEqual(list.path, ["sections", 1]);
    assert.equal((getAt(list.root, ["sections"]) as unknown as { v: unknown[] }).v.length, 2);
    assert.deepEqual(duplicateAt(root, []), { ok: false, error: "is_root" });
  });

  test("move reorders list entries and clamps at the ends", () => {
    let root: Tag = must({ t: 9, et: 3, v: [{ t: 3, v: 0 }, { t: 3, v: 1 }, { t: 3, v: 2 }] });
    const down = ok(moveAt(root, [0], 1));
    assert.deepEqual(down.path, [1]);
    root = down.root;
    assert.deepEqual((root as unknown as { v: Array<{ v: number }> }).v.map((x) => x.v), [1, 0, 2]);
    const up = ok(moveAt(root, [2], -5));
    assert.deepEqual(up.path, [0]);
    assert.deepEqual((up.root as unknown as { v: Array<{ v: number }> }).v.map((x) => x.v), [2, 1, 0]);
    const same = ok(moveAt(root, [0], -1));
    assert.equal(same.root, root);
    const cmpRoot = base();
    const m = ok(moveAt(cmpRoot, ["xPos"], 1));
    assert.deepEqual(m.path, ["xPos"]);
    if (m.root.t !== 10) throw new Error("compound expected");
    assert.deepEqual(m.root.v.slice(0, 3).map((e) => e[0]), ["DataVersion", "LastUpdate", "xPos"]);
  });

  test("a new list can be created with its element type", () => {
    assert.deepEqual(defaultTag(9, 8), { t: 9, et: 8, v: [] });
    assert.deepEqual(defaultTag(9), { t: 9, et: 0, v: [] });
    const added = ok(addChildAt(base(), [], "typed", defaultTag(9, 8)));
    assert.deepEqual(getAt(added.root, ["typed"]), { t: 9, et: 8, v: [] });
    assert.deepEqual(addChildAt(added.root, ["typed"], null, { t: 3, v: 1 }), { ok: false, error: "wrong_type" });
    assert.ok(addChildAt(added.root, ["typed"], null, { t: 8, v: "x" }).ok);
  });

  test("defaults per type are valid and an array/list/compound add works", () => {
    for (let type = 1; type <= 12; type++) {
      const tag = defaultTag(type as 1);
      assert.ok(parseTag(JSON.parse(serializeTag(tag))).ok, "type " + String(type));
    }
  });
});

describe("path and search", () => {
  test("formats paths", () => {
    assert.equal(formatPath(["sections", 3, "block_states", "palette", 0, "Name"]), "sections[3].block_states.palette[0].Name");
    assert.equal(formatPath([]), "");
    assert.equal(formatPath([0, "a"]), "[0].a");
    assert.equal(formatPath(["a.b", "c d", "", "x\"y", "e[0]"]), '["a.b"]["c d"][""]["x\\"y"]["e[0]"]');
    assert.equal(formatPath(["minecraft:chest", "x-y"]), "minecraft:chest.x-y");
  });

  test("search by key and value in document order, case-insensitive", () => {
    const root = base();
    const byKey = searchTags(root, "name");
    assert.deepEqual(byKey.matches, [["sections", 0, "palette", 0, "Name"]]);
    const byValue = searchTags(root, "MINECRAFT:");
    assert.deepEqual(byValue.matches, [["Status"], ["sections", 0, "palette", 0, "Name"]]);
    assert.deepEqual(searchTags(root, "3465").matches, [["DataVersion"]]);
    assert.deepEqual(searchTags(root, "  ").matches, []);
    assert.deepEqual(searchTags(root, "zzz").matches, []);
  });

  test("search stops at the limit", () => {
    const entries = Array.from({ length: 50 }, (_, i): [string, unknown] => ["k" + String(i), { t: 1, v: 1 }]);
    const r = searchTags(must(cmp(...entries)), "k", 10);
    assert.equal(r.matches.length, 10);
    assert.equal(r.truncated, true);
  });

  function base(): Tag {
    return must(SAMPLE);
  }
});

function chunkData(overrides: { region?: unknown; entities?: unknown; poi?: unknown } = {}): ChunkData {
  const parsed = parseChunkResponse({
    dimension: "minecraft:overworld",
    cx: -3,
    cz: 7,
    parts: {
      region: overrides.region ?? { exists: true, hash: "h-region", compression: "zlib", timestamp: 1700000000, nbt: SAMPLE },
      entities: overrides.entities ?? { exists: false },
      poi: overrides.poi ?? { exists: true, hash: "h-poi", problem: "unreadable" },
    },
  });
  assert.ok(parsed !== null);
  return parsed;
}

describe("chunk response", () => {
  test("parses parts, hashes and unreadable parts", () => {
    const c = chunkData();
    assert.equal(c.cx, -3);
    assert.equal(c.parts.region.hash, "h-region");
    assert.equal(c.parts.region.compression, "zlib");
    assert.equal(c.parts.region.timestamp, 1700000000);
    assert.equal(c.parts.entities.hash, "absent");
    assert.equal(c.parts.entities.original, null);
    assert.equal(c.parts.poi.unreadable, true);
    assert.equal(c.parts.poi.original, UNREADABLE);
    const slot = chunkData({ poi: { exists: false, hash: "unreadable:decode:bad", problem: "cannot decode" } });
    assert.equal(slot.parts.poi.unreadable, true);
    assert.equal(slot.parts.poi.hash, "unreadable:decode:bad");
  });

  test("rejects bad shapes; bad NBT makes the part unreadable with a problem", () => {
    assert.equal(parseChunkResponse(null), null);
    assert.equal(parseChunkResponse({ dimension: "d", cx: 1, cz: 1.5, parts: {} }), null);
    assert.equal(parseChunkResponse({ dimension: "d", cx: 1, cz: 1, parts: { region: { exists: true }, entities: {}, poi: {} } }), null);
    const c = chunkData({ region: { exists: true, hash: "h", nbt: { t: 1, v: 999 } } });
    assert.equal(c.parts.region.unreadable, true);
    assert.ok(c.parts.region.problem.startsWith("nbt:bad_value"));
  });
});

describe("edit session", () => {
  test("starts clean; edits make a part dirty; undo and redo restore", () => {
    const edit = new ChunkEdit(chunkData());
    assert.equal(edit.dirty, false);
    assert.equal(edit.canUndo, false);
    const region = edit.get("region");
    assert.ok(region !== null);
    const r = ok(replaceAt(region, ["xPos"], { t: 3, v: 9 }));
    assert.ok(edit.set("region", r.root));
    assert.equal(edit.isDirty("region"), true);
    assert.equal(edit.kind("region"), "replace");
    assert.equal(edit.kind("poi"), "keep");
    assert.equal(edit.canUndo, true);
    assert.deepEqual(edit.undo(), ["region"]);
    assert.equal(edit.get("region"), region);
    assert.equal(edit.dirty, false);
    assert.equal(edit.canRedo, true);
    assert.deepEqual(edit.redo(), ["region"]);
    assert.equal(edit.kind("region"), "replace");
    assert.deepEqual(edit.undo().concat(edit.undo()), ["region"]);
  });

  test("a new edit clears the redo stack; the same value is no step", () => {
    const edit = new ChunkEdit(chunkData());
    const region = edit.get("region") as Tag;
    assert.equal(edit.set("region", region), false);
    edit.set("region", ok(replaceAt(region, ["xPos"], { t: 3, v: 1 })).root);
    edit.undo();
    assert.equal(edit.canRedo, true);
    edit.set("region", ok(replaceAt(region, ["xPos"], { t: 3, v: 2 })).root);
    assert.equal(edit.canRedo, false);
  });

  test("manually reverting the content counts as clean, so the part is kept", () => {
    const edit = new ChunkEdit(chunkData());
    const region = edit.get("region") as Tag;
    edit.set("region", ok(replaceAt(region, ["xPos"], { t: 3, v: 1 })).root);
    const again = ok(replaceAt(edit.get("region") as Tag, ["xPos"], { t: 3, v: -2 })).root;
    edit.set("region", again);
    assert.equal(serializeTag(again), serializeTag(region));
    assert.equal(edit.kind("region"), "keep");
    assert.equal(edit.dirty, false);
  });

  test("delete, create and the combinations of both", () => {
    const edit = new ChunkEdit(chunkData());
    edit.set("region", null);
    assert.equal(edit.kind("region"), "delete");
    edit.set("region", edit.chunk.parts.region.original);
    assert.equal(edit.kind("region"), "keep");
    // Absent part: create is a replace, deleting it again is a keep, deleting an absent part is no change.
    assert.equal(edit.set("entities", null), false);
    edit.set("entities", emptyCompound());
    assert.equal(edit.kind("entities"), "replace");
    edit.set("entities", null);
    assert.equal(edit.kind("entities"), "keep");
    assert.equal(edit.isUnreadable("poi"), true);
    edit.set("poi", null);
    assert.equal(edit.isUnreadable("poi"), false);
    assert.equal(edit.kind("poi"), "delete");
    edit.set("poi", emptyCompound());
    assert.equal(edit.kind("poi"), "replace");
  });

  test("discard reverts everything in one undoable step", () => {
    const edit = new ChunkEdit(chunkData());
    edit.set("region", null);
    edit.set("entities", emptyCompound());
    assert.ok(edit.discard());
    assert.equal(edit.dirty, false);
    assert.equal(edit.discard(), false);
    edit.undo();
    assert.equal(edit.kind("region"), "delete");
    assert.equal(edit.kind("entities"), "replace");
  });

  test("history is capped", () => {
    const edit = new ChunkEdit(chunkData());
    let root = edit.get("region") as Tag;
    for (let i = 0; i < 300; i++) {
      root = ok(replaceAt(root, ["xPos"], { t: 3, v: i })).root;
      edit.set("region", root);
    }
    let steps = 0;
    while (edit.canUndo) {
      edit.undo();
      steps++;
    }
    assert.equal(steps, 200);
  });

  test("export lists only changed parts", () => {
    const edit = new ChunkEdit(chunkData());
    edit.set("region", null);
    edit.set("entities", emptyCompound());
    const out = JSON.parse(edit.exportJson()) as Record<string, unknown>;
    assert.deepEqual(out["parts"], { region: { deleted: true }, entities: { nbt: { t: 10, v: [] } } });
    assert.equal(out["cx"], -3);
  });
});

describe("edit-chunk plan body", () => {
  test("keep for untouched parts, replace with a stringified tree, delete without nbt", () => {
    const edit = new ChunkEdit(chunkData());
    const region = edit.get("region") as Tag;
    const changed = ok(replaceAt(region, ["xPos"], { t: 3, v: 9 })).root;
    edit.set("region", changed);
    edit.set("poi", null);
    edit.set("entities", emptyCompound());
    const built = buildPlanBody({ op: "edit-chunk", ...edit.spec() });
    assert.ok(built.ok);
    const body = built.body;
    assert.equal(body["type"], "edit-chunk");
    assert.equal(body["dimension"], "minecraft:overworld");
    assert.equal(body["cx"], -3);
    assert.equal(body["cz"], 7);
    assert.deepEqual(body["hashes"], { region: "h-region", entities: "absent", poi: "h-poi" });
    const regionPart = body["region"] as { kind: string; nbt: unknown };
    assert.equal(regionPart.kind, "replace");
    assert.equal(typeof regionPart.nbt, "string");
    assert.deepEqual(JSON.parse(regionPart.nbt as string), JSON.parse(serializeTag(changed)));
    assert.deepEqual(body["entities"], { kind: "replace", nbt: '{"t":10,"v":[]}' });
    assert.deepEqual(body["poi"], { kind: "delete" });
  });

  test("an untouched part is sent as keep without nbt", () => {
    const edit = new ChunkEdit(chunkData());
    edit.set("entities", emptyCompound());
    const built = buildEditChunkBody(edit.spec());
    assert.ok(built.ok);
    assert.deepEqual(built.body["region"], { kind: "keep" });
    assert.deepEqual(built.body["poi"], { kind: "keep" });
    // The body is JSON all the way: nbt is a string, not an object.
    assert.equal(typeof (built.body["entities"] as { nbt: unknown }).nbt, "string");
  });

  test("nothing to change and bad coordinates are refused", () => {
    const edit = new ChunkEdit(chunkData());
    assert.deepEqual(buildEditChunkBody(edit.spec()), { ok: false, reason: "invalid" });
    edit.set("entities", emptyCompound());
    assert.deepEqual(buildEditChunkBody({ ...edit.spec(), cx: 1.5 }), { ok: false, reason: "invalid" });
  });

  test("a body above the limit is too large", () => {
    const edit = new ChunkEdit(chunkData());
    const big: Tag = { t: 10, v: [["s", { t: 8, v: "x".repeat(MAX_BODY_BYTES) }]] };
    edit.set("entities", big);
    assert.deepEqual(buildEditChunkBody(edit.spec()), { ok: false, reason: "too_large" });
    assert.deepEqual(buildPlanBody({ op: "edit-chunk", ...edit.spec() }), { ok: false, reason: "too_large" });
  });

  test("the stale marker matches the server problem text", () => {
    assert.ok("Chunk wurde seit dem Laden geändert".includes(PLAN_STALE_MARKER));
  });
});

describe("singleChunk", () => {
  test("returns the chunk of a one-chunk selection only", () => {
    const one = new Selection();
    one.selectChunks(-3, 7, -3, 7, true);
    assert.deepEqual(singleChunk(one), { x: -3, z: 7 });
    const two = new Selection();
    two.selectChunks(0, 0, 1, 0, true);
    assert.equal(singleChunk(two), null);
    assert.equal(singleChunk(new Selection()), null);
    const inverted = new Selection();
    inverted.selectChunks(0, 0, 0, 0, true);
    inverted.invert();
    assert.equal(singleChunk(inverted), null);
  });
});
