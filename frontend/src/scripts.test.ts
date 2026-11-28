import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { renderValue } from "./change-fields";
import { parseFilterValidation } from "./ops";
import {
  MAX_SCRIPT_TEXT,
  SCRIPT_FIELDS,
  SCRIPT_FILTERS,
  appendFilterTerm,
  scriptFilterTerm,
  scriptRefusal,
  usesScriptField,
  usesScriptFilter,
} from "./scripts";

/** Reads a double-quoted value the way the server's parsers do (only \ and \" are escapes). */
function unquote(quoted: string): string {
  assert.ok(quoted.startsWith('"') && quoted.endsWith('"'), quoted);
  let out = "";
  for (let i = 1; i < quoted.length - 1; i++) {
    const c = quoted.charAt(i);
    if (c === "\\") {
      const next = quoted.charAt(++i);
      assert.ok(next === "\\" || next === '"', "invalid escape " + next);
      out += next;
    } else {
      assert.notEqual(c, '"', "unescaped quote");
      out += c;
    }
  }
  return out;
}

const NASTY = 'def filter(chunk) {\n  def s = "a\\b\\"c"\r\n  return chunk.dataVersion >= 4000 // "x"\n}';

describe("scriptRefusal", () => {
  test("maps the two refusal codes of the server", () => {
    assert.equal(scriptRefusal("scripts_disabled"), "disabled");
    assert.equal(scriptRefusal("scripts_require_step_up"), "step-up");
  });

  test("every other code is not a script refusal", () => {
    for (const code of ["bad_filter", "bad_fields", "step_up_failed", "rate_limited", "", "http_403", "scripts", "scripts_disabled "]) {
      assert.equal(scriptRefusal(code), null, code);
    }
  });

  test("the validation answer carries the code through to the mapping", () => {
    const refused = parseFilterValidation({ ok: false, position: 0, message: "filter type \"Custom\" is not available: scripts disabled", code: "scripts_require_step_up" });
    assert.ok(refused !== null && !refused.ok);
    assert.equal(scriptRefusal(refused.code), "step-up");
    const disabled = parseFilterValidation({ ok: false, position: 0, message: "x", code: "scripts_disabled" });
    assert.ok(disabled !== null && !disabled.ok);
    assert.equal(scriptRefusal(disabled.code), "disabled");
    const syntax = parseFilterValidation({ ok: false, position: 4, message: "invalid value" });
    assert.ok(syntax !== null && !syntax.ok);
    assert.equal(scriptRefusal(syntax.code), null);
  });
});

describe("script detection", () => {
  test("filter conditions", () => {
    assert.equal(usesScriptFilter('Custom = "chunkX > 0"'), true);
    assert.equal(usesScriptFilter('xPos > 0 AND Script != "x"'), true);
    assert.equal(usesScriptFilter('!(Custom = true)'), true);
    assert.equal(usesScriptFilter("xPos > 0 AND Biome contains minecraft:plains"), false);
    assert.equal(usesScriptFilter("Palette contains minecraft:custom"), false);
    assert.equal(usesScriptFilter(""), false);
  });

  test("change fields", () => {
    assert.equal(usesScriptField('Script = "def apply(chunk) {}"'), true);
    assert.equal(usesScriptField('DataVersion = 4325, Custom = "x"'), true);
    assert.equal(usesScriptField("DataVersion = 4325, Biome = minecraft:plains"), false);
    assert.equal(usesScriptField(""), false);
  });

  test("tables follow the server: Custom may be negated, Script only has =", () => {
    assert.deepEqual(SCRIPT_FILTERS.map((f) => [f.name, f.comparators]), [["Custom", ["=", "!="]], ["Script", ["="]]]);
    assert.deepEqual(SCRIPT_FIELDS, ["Custom", "Script"]);
    assert.ok(MAX_SCRIPT_TEXT > 16 * 1024);
  });
});

describe("script terms", () => {
  test("filter term quotes the code and escapes backslashes and quotes (multi-line code survives)", () => {
    const term = scriptFilterTerm("Script", "=", NASTY);
    assert.ok(term.startsWith("Script = "));
    assert.equal(unquote(term.slice("Script = ".length)), NASTY);
  });

  test("a comparator the type does not allow falls back to the first one", () => {
    assert.ok(scriptFilterTerm("Script", "!=", "x").startsWith("Script = "));
    assert.ok(scriptFilterTerm("Custom", "!=", "chunkX > 0").startsWith("Custom != "));
  });

  test("change field values use the same quoting", () => {
    assert.equal(unquote(renderValue(NASTY)), NASTY);
  });

  test("appending to a filter text keeps the whole text as one operand", () => {
    const term = 'Custom = "chunkX > 0"';
    assert.equal(appendFilterTerm("", term), term);
    assert.equal(appendFilterTerm("   ", term), term);
    assert.equal(appendFilterTerm("xPos > 0", term), "xPos > 0 AND " + term);
    assert.equal(appendFilterTerm("xPos > 0 OR zPos > 0", term), "(xPos > 0 OR zPos > 0) AND " + term);
    // text that the tree cannot show (an existing script) is wrapped as well
    assert.equal(appendFilterTerm('Custom = "a" OR xPos = 1', term), '(Custom = "a" OR xPos = 1) AND ' + term);
  });
});
