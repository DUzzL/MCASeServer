import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { FILTER_TYPES, MAX_DEPTH, emptyGroup, errorSnippet, formatValue, generateFilter, newCondition, parseFilter, tokenEnd, typeInfo, type GroupNode } from "./filter-syntax";

function parsed(text: string): GroupNode {
  const result = parseFilter(text);
  assert.ok(result.ok, "expected " + JSON.stringify(text) + " to parse");
  return result.root;
}

/** Text -> tree -> text. */
function roundTrip(text: string): string {
  return generateFilter(parsed(text));
}

describe("formatValue", () => {
  test("bare when only unquoted characters are used", () => {
    assert.equal(formatValue("4000"), "4000");
    assert.equal(formatValue("minecraft:stone"), "minecraft:stone");
    assert.equal(formatValue("a,b+c-d"), "a,b+c-d");
  });

  test("quotes empty values, spaces and other characters", () => {
    assert.equal(formatValue(""), '""');
    assert.equal(formatValue("5 minutes"), '"5 minutes"');
    assert.equal(formatValue("minecraft:stone_bricks"), '"minecraft:stone_bricks"');
    assert.equal(formatValue("0;0;10"), '"0;0;10"');
  });

  test("escapes quotes and backslashes", () => {
    assert.equal(formatValue('a"b\\c'), '"a\\"b\\\\c"');
  });
});

describe("filter text round trip", () => {
  const canonical = [
    "",
    "xPos >= 5",
    "InhabitedTime > 0",
    'InhabitedTime > "5 minutes"',
    'Palette contains "minecraft:stone_bricks"',
    "DataVersion >= 4000 AND Status = full",
    'DataVersion >= 4000 AND (Status = full OR Palette contains "minecraft:grass_block")',
    'InhabitedTime > "5 minutes" AND !(Circle contains "0;0;10")',
    "xPos < 0 OR zPos < 0 AND yPos = -4",
    "(xPos < 0 OR zPos < 0) AND yPos = -4",
    "!(xPos = 1 OR xPos = 2) AND Selection = current",
    "((xPos = 1))",
    "()",
    "#Entities > 100 OR #TileEntities != 0",
    'Timestamp < "2024-01-31 12:30"',
    'Biome intersects "minecraft:plains, minecraft:forest"',
    'Compression = "LZ4_EXT"',
  ];

  for (const text of canonical) {
    test("canonical text is unchanged: " + (text === "" ? "(empty)" : text), () => {
      assert.equal(roundTrip(text), text);
    });
  }

  test("non-canonical spelling is normalised and then stable", () => {
    const text = '  xPos   >=   "5"   AND\n\t( zPos < 0 OR zPos > "10" )';
    const normalised = generateFilter(parsed(text));
    assert.equal(normalised, "xPos >= 5 AND (zPos < 0 OR zPos > 10)");
    assert.equal(generateFilter(parsed(normalised)), normalised);
  });

  test("a comparator glued to the type is not representable", () => {
    assert.ok(!parseFilter("xPos>=5").ok);
  });

  test("tree structure of a nested filter", () => {
    const root = parsed("xPos > 1 AND !(Status = full OR Status = empty) OR zPos = 3");
    assert.equal(root.terms.length, 3);
    assert.equal(root.terms[0]?.operator, "AND");
    assert.equal(root.terms[1]?.operator, "AND");
    assert.equal(root.terms[2]?.operator, "OR");
    const group = root.terms[1]?.node;
    assert.ok(group !== undefined && group.kind === "group");
    assert.equal(group.negated, true);
    assert.equal(group.terms.length, 2);
    assert.equal(group.terms[1]?.operator, "OR");
    const last = root.terms[2]?.node;
    assert.ok(last !== undefined && last.kind === "condition");
    assert.equal(last.type, "zPos");
    assert.equal(last.comparator, "=");
    assert.equal(last.value, "3");
  });

  test("quoted values are unescaped", () => {
    const root = parsed('Palette = "a\\"b\\\\c"');
    const node = root.terms[0]?.node;
    assert.ok(node !== undefined && node.kind === "condition");
    assert.equal(node.value, 'a"b\\c');
    assert.equal(generateFilter(root), 'Palette = "a\\"b\\\\c"');
  });

  test("generator output of every type parses back to the same tree", () => {
    for (const info of FILTER_TYPES) {
      for (const comparator of info.comparators) {
        const root = emptyGroup();
        root.terms.push({ operator: "AND", node: { kind: "condition", type: info.name, comparator, value: "some value; 1" } });
        const text = generateFilter(root);
        assert.deepEqual(parsed(text), root, text);
      }
    }
  });
});

describe("parser limits", () => {
  test("unknown filter type is rejected", () => {
    const result = parseFilter("Nope = 1");
    assert.ok(!result.ok);
    assert.equal(result.reason, "type");
    assert.equal(result.position, 0);
  });

  test("scripts are not representable", () => {
    assert.ok(!parseFilter('Script = "x"').ok);
    assert.ok(!parseFilter('Custom = "x"').ok);
  });

  test("comparator that the type does not allow is rejected with its position", () => {
    const result = parseFilter("Biome > 5");
    assert.ok(!result.ok);
    assert.equal(result.reason, "comparator");
    assert.equal(result.position, 6);
  });

  test("syntax errors", () => {
    for (const text of ["xPos >=", "xPos >= 5 AND", "xPos >= 5 xPos = 1", "xPos >= 5)", "(xPos >= 5", "!xPos = 1", 'xPos = "5', 'xPos = "\\n"', "xPos>=5", "xPos = 1 and xPos = 2"]) {
      assert.ok(!parseFilter(text).ok, text);
    }
  });

  test("nesting depth is limited like on the server", () => {
    const ok = "(".repeat(MAX_DEPTH) + ")".repeat(MAX_DEPTH);
    assert.ok(parseFilter(ok).ok);
    const tooDeep = "(".repeat(MAX_DEPTH + 1) + ")".repeat(MAX_DEPTH + 1);
    const result = parseFilter(tooDeep);
    assert.ok(!result.ok);
    assert.equal(result.reason, "depth");
  });

  test("a non-breaking space is not a separator (as in Java)", () => {
    assert.ok(!parseFilter("xPos >= 5").ok);
  });
});

describe("builder helpers", () => {
  test("a new condition has an allowed comparator and an empty value", () => {
    for (const info of FILTER_TYPES) {
      const c = newCondition(info.name);
      assert.equal(c.type, info.name);
      assert.ok(info.comparators.includes(c.comparator));
      assert.equal(c.value, "");
    }
  });

  test("an empty value is written as quotes so the server can reject it", () => {
    const root = emptyGroup();
    root.terms.push({ operator: "AND", node: newCondition("xPos") });
    assert.equal(generateFilter(root), 'xPos = ""');
  });

  test("an empty condition value can be parsed back", () => {
    const root = parsed('xPos = ""');
    assert.equal((root.terms[0]?.node as { value: string }).value, "");
  });

  test("type lookup", () => {
    assert.equal(typeInfo("Palette")?.format, "text");
    assert.equal(typeInfo("Selection")?.format, "reference");
    assert.equal(typeInfo("Group"), undefined);
  });
});

describe("error display", () => {
  test("snippet of a short text keeps it whole and points at the position", () => {
    const s = errorSnippet("xPos >= abc", 8);
    assert.equal(s.line, "xPos >= abc");
    assert.equal(s.caret, 8);
  });

  test("snippet of a long text is cut with ellipses and the caret is shifted", () => {
    const text = "a".repeat(100) + "X" + "b".repeat(100);
    const s = errorSnippet(text, 100);
    assert.ok(s.line.startsWith("…") && s.line.endsWith("…"));
    assert.equal(s.line.charAt(s.caret), "X");
  });

  test("snippet replaces line breaks and clamps the position", () => {
    const s = errorSnippet("a\nb", 99);
    assert.equal(s.line, "a b");
    assert.equal(s.caret, 3);
  });

  test("token end", () => {
    assert.equal(tokenEnd("xPos >= abc def", 8), 11);
    assert.equal(tokenEnd("xPos", 4), 4);
    assert.equal(tokenEnd("a b", 1), 2);
  });
});
