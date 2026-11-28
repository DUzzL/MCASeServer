import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { FIELD_DEFS, SCRIPT_FIELD_DEFS, fieldValue, generateChangeText, renderValue, type FieldDef, type FieldInput } from "./change-fields";

function def(name: string): FieldDef {
  const found = FIELD_DEFS.find((d) => d.name === name);
  assert.ok(found !== undefined, name);
  return found;
}

function on(value = ""): FieldInput {
  return { enabled: true, value };
}

describe("renderValue", () => {
  test("plain values stay bare", () => {
    assert.equal(renderValue("full"), "full");
    assert.equal(renderValue("-4"), "-4");
    assert.equal(renderValue("+5"), "+5");
    assert.equal(renderValue("true"), "true");
  });

  test("everything else is quoted, with quotes and backslashes escaped", () => {
    assert.equal(renderValue("minecraft:plains"), '"minecraft:plains"');
    assert.equal(renderValue("-4:2,5"), '"-4:2,5"');
    assert.equal(renderValue("'custom:thing'"), "\"'custom:thing'\"");
    assert.equal(renderValue('a"b\\c'), '"a\\"b\\\\c"');
    assert.equal(renderValue(""), '""');
  });
});

describe("fieldValue", () => {
  test("integers and ranges", () => {
    assert.deepEqual(fieldValue(def("DataVersion"), " 4325 "), { ok: true, value: "4325" });
    assert.deepEqual(fieldValue(def("DataVersion"), "2833"), { ok: false, reason: "invalid" });
    assert.deepEqual(fieldValue(def("DataVersion"), "5024"), { ok: false, reason: "invalid" });
    assert.deepEqual(fieldValue(def("DataVersion"), "12x"), { ok: false, reason: "invalid" });
    assert.deepEqual(fieldValue(def("DataVersion"), ""), { ok: false, reason: "empty" });
    assert.deepEqual(fieldValue(def("Timestamp"), "-1"), { ok: true, value: "-1" });
    assert.deepEqual(fieldValue(def("Timestamp"), "2147483648"), { ok: false, reason: "invalid" });
  });

  test("longs use the full 64-bit range", () => {
    assert.deepEqual(fieldValue(def("InhabitedTime"), "9223372036854775807"), { ok: true, value: "9223372036854775807" });
    assert.deepEqual(fieldValue(def("InhabitedTime"), "9223372036854775808"), { ok: false, reason: "invalid" });
    assert.deepEqual(fieldValue(def("LastUpdate"), "-9223372036854775808"), { ok: true, value: "-9223372036854775808" });
    assert.deepEqual(fieldValue(def("LastUpdate"), "1.5"), { ok: false, reason: "invalid" });
  });

  test("choices", () => {
    assert.deepEqual(fieldValue(def("Compression"), "lz4"), { ok: true, value: "lz4" });
    assert.deepEqual(fieldValue(def("Compression"), "GZIP_EXT"), { ok: false, reason: "invalid" });
    assert.deepEqual(fieldValue(def("LightPopulated"), "1"), { ok: true, value: "1" });
    assert.deepEqual(fieldValue(def("LightPopulated"), "2"), { ok: false, reason: "invalid" });
  });

  test("names must not contain whitespace", () => {
    assert.deepEqual(fieldValue(def("Biome"), "minecraft:plains"), { ok: true, value: "minecraft:plains" });
    assert.deepEqual(fieldValue(def("Biome"), "two words"), { ok: false, reason: "invalid" });
    assert.deepEqual(fieldValue(def("Status"), "  "), { ok: false, reason: "empty" });
  });

  test("ReplaceBlocks takes one entry per line and joins them with commas", () => {
    assert.deepEqual(fieldValue(def("ReplaceBlocks"), "minecraft:stone=minecraft:dirt\r\n\n  dirt = {Name:\"minecraft:glass\"}  "), {
      ok: true,
      value: 'minecraft:stone=minecraft:dirt,dirt = {Name:"minecraft:glass"}',
    });
    assert.deepEqual(fieldValue(def("ReplaceBlocks"), "stone"), { ok: false, reason: "invalid" });
    assert.deepEqual(fieldValue(def("ReplaceBlocks"), "=dirt"), { ok: false, reason: "invalid" });
    assert.deepEqual(fieldValue(def("ReplaceBlocks"), " \n "), { ok: false, reason: "empty" });
  });

  test("section ranges and name lists", () => {
    assert.deepEqual(fieldValue(def("DeleteSections"), "-4:2, 5"), { ok: true, value: "-4:2, 5" });
    assert.deepEqual(fieldValue(def("DeleteSections"), "true"), { ok: true, value: "true" });
    assert.deepEqual(fieldValue(def("DeleteSections"), "a:b"), { ok: false, reason: "invalid" });
    assert.deepEqual(fieldValue(def("DeleteStructureReference"), "Village ,Mineshaft"), { ok: true, value: "Village,Mineshaft" });
    assert.deepEqual(fieldValue(def("DeleteStructureReference"), "Village,,Mineshaft"), { ok: false, reason: "invalid" });
  });

  test("flags are always true", () => {
    assert.deepEqual(fieldValue(def("DeleteEntities"), ""), { ok: true, value: "true" });
  });
});

describe("generateChangeText", () => {
  test("nothing selected gives an empty text", () => {
    assert.deepEqual(generateChangeText({}), { text: "", invalid: [], count: 0 });
    assert.equal(generateChangeText({ Status: { enabled: false, value: "full" } }).text, "");
  });

  test("fields come out in the fixed field order, joined with commas", () => {
    const result = generateChangeText({ DeleteEntities: on(), Biome: on("minecraft:plains"), DataVersion: on("4325"), Status: on("full") });
    assert.equal(result.text, 'DataVersion = 4325, Status = full, Biome = "minecraft:plains", DeleteEntities = true');
    assert.equal(result.count, 4);
    assert.deepEqual(result.invalid, []);
  });

  test("quoted values", () => {
    const result = generateChangeText({ DeleteSections: on("-4:2,5"), ReplaceBlocks: on("minecraft:stone=minecraft:dirt\nminecraft:sand=minecraft:glass"), Status: on("'mod:custom'") });
    assert.equal(
      result.text,
      "Status = \"'mod:custom'\", ReplaceBlocks = \"minecraft:stone=minecraft:dirt,minecraft:sand=minecraft:glass\", DeleteSections = \"-4:2,5\"",
    );
  });

  test("enabled fields without a usable value are reported and left out", () => {
    const result = generateChangeText({ DataVersion: on("abc"), Status: on("full"), Biome: on("") });
    assert.equal(result.text, "Status = full");
    assert.deepEqual(result.invalid, ["DataVersion", "Biome"]);
    assert.equal(result.count, 1);
  });

  test("the field list follows FieldType and covers every field once", () => {
    const names = FIELD_DEFS.map((d) => d.name);
    assert.equal(new Set(names).size, names.length);
    assert.equal(names.length, 18);
    assert.equal(names[0], "DataVersion");
    assert.equal(names[7], "ReplaceBlocks");
    assert.equal(names[17], "FixStructureReferences");
  });
});

describe("script fields", () => {
  test("they are separate from the regular field list", () => {
    assert.deepEqual(SCRIPT_FIELD_DEFS.map((d) => d.name), ["Custom", "Script"]);
    assert.ok(SCRIPT_FIELD_DEFS.every((d) => d.kind === "script"));
    for (const d of SCRIPT_FIELD_DEFS) assert.ok(!FIELD_DEFS.some((f) => f.name === d.name));
  });

  test("code is required but otherwise kept as typed", () => {
    const script = SCRIPT_FIELD_DEFS[1];
    assert.ok(script !== undefined);
    assert.deepEqual(fieldValue(script, "  \n "), { ok: false, reason: "empty" });
    assert.deepEqual(fieldValue(script, "\n def apply(chunk) {\n  1\n}\n"), { ok: true, value: "def apply(chunk) {\n  1\n}" });
  });

  test("enabled script fields come after the regular ones, with the code quoted", () => {
    const code = 'def apply(chunk) {\n  println("x\\y")\n}';
    const generated = generateChangeText({ Script: on(code), DataVersion: on("4325") });
    assert.equal(generated.count, 2);
    assert.equal(generated.text, 'DataVersion = 4325, Script = "def apply(chunk) {\n  println(\\"x\\\\y\\")\n}"');
    assert.deepEqual(generateChangeText({ Custom: on("") }).invalid, ["Custom"]);
    assert.equal(generateChangeText({ Custom: { enabled: false, value: "x" } }).text, "");
  });
});
