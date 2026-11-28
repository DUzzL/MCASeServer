import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { DEFAULT_CSV_LIMITS, parseSelectionCsv, readSelectionCsvFile, writeSelectionCsv, type CsvErrorCode } from "./csv";
import { Selection } from "./selection";

/** Same example as the server's SelectionCsvTest. */
function example(): Selection {
  const s = new Selection();
  s.selectChunks(33, 2, 33, 2, true);
  s.selectChunks(-1, -1, -1, -1, true);
  s.selectRegions(0, 0, 0, 0, true);
  s.selectChunks(0, 32, 0, 32, true);
  s.selectChunks(1, 32, 1, 32, true);
  return s;
}

function parseOk(text: string): Selection {
  const result = parseSelectionCsv(text);
  assert.ok(result.ok, "expected success for " + JSON.stringify(text));
  if (!result.ok) throw new Error("unreachable");
  return result.selection;
}

function expectError(text: string, code: CsvErrorCode, line: number, limits = DEFAULT_CSV_LIMITS): void {
  const result = parseSelectionCsv(text, limits);
  assert.ok(!result.ok, "expected failure for " + JSON.stringify(text));
  if (result.ok) return;
  assert.deepEqual(result.error, { code, line }, JSON.stringify(text));
}

describe("writer", () => {
  test("exact text of a known selection", () => {
    assert.equal(writeSelectionCsv(example()), "-1;-1;-1;-1\n0;0\n0;1;0;32\n0;1;1;32\n1;0;33;2\n");
  });

  test("exact text of the inverted example", () => {
    const s = example();
    s.invert();
    assert.equal(writeSelectionCsv(s), "inverted\n-1;-1;-1;-1\n0;0\n0;1;0;32\n0;1;1;32\n1;0;33;2\n");
  });

  test("empty, inverted-empty and single region", () => {
    assert.equal(writeSelectionCsv(new Selection()), "");
    const inv = new Selection();
    inv.invert();
    assert.equal(writeSelectionCsv(inv), "inverted\n");
    const r = new Selection();
    r.selectRegions(-3, 4, -3, 4, true);
    assert.equal(writeSelectionCsv(r), "-3;4\n");
  });

  test("a region with all 1024 chunks is written as one line", () => {
    const s = new Selection();
    s.selectChunks(-64, 64, -33, 95, true);
    assert.equal(writeSelectionCsv(s), "-2;2\n");
  });

  test("chunks are ordered by local index (row by row)", () => {
    const s = new Selection();
    s.selectChunks(0, 1, 0, 1, true);
    s.selectChunks(31, 0, 31, 0, true);
    s.selectChunks(0, 0, 0, 0, true);
    assert.equal(writeSelectionCsv(s), "0;0;0;0\n0;0;31;0\n0;0;0;1\n");
  });
});

describe("reader", () => {
  test("round trip", () => {
    const s = example();
    assert.ok(parseOk(writeSelectionCsv(s)).equals(s));
    s.invert();
    const back = parseOk(writeSelectionCsv(s));
    assert.ok(back.equals(s));
    assert.ok(back.inverted);
  });

  test("round trip of negative coordinates and partial regions", () => {
    const s = new Selection();
    s.selectChunks(-70, -3, -31, 9, true);
    s.selectRegions(-58594, 58594, -58594, 58594, true);
    assert.ok(parseOk(writeSelectionCsv(s)).equals(s));
  });

  test("whole region line equals 1024 chunk lines", () => {
    const lines: string[] = [];
    for (let z = 0; z < 32; z++) for (let x = 0; x < 32; x++) lines.push(`0;0;${x};${z}`);
    const a = parseOk(lines.join("\n"));
    assert.ok(a.equals(parseOk("0;0\n")));
  });

  test("terminators \\n, \\r and \\r\\n, empty lines and surrounding whitespace", () => {
    const expected = parseOk("0;0\n1;1\n");
    assert.ok(parseOk("0;0\r\n1;1\r\n").equals(expected));
    assert.ok(parseOk("0;0\r1;1\r").equals(expected));
    assert.ok(parseOk("0;0\n\n  1;1  \n\n").equals(expected));
    assert.ok(parseOk("0;0\n1;1").equals(expected));
    assert.ok(parseOk("").isEmpty());
    assert.ok(parseOk("inverted").inverted);
  });

  test("inverted flag is applied last, the lines are the stored sets", () => {
    const s = parseOk("inverted\n0;0;5;5\n");
    assert.ok(s.inverted);
    assert.ok(!s.isChunkSelected(5, 5));
    assert.ok(s.isChunkSelected(6, 5));
  });

  test("parse of the chunk coordinates uses floor division for negatives", () => {
    parseOk("-1;-1;-1;-1\n-1;-1;-32;-32\n0;0;0;0\n");
    expectError("-1;-1;0;0\n", "chunk_not_in_region", 1);
    expectError("0;0;-1;0\n", "chunk_not_in_region", 1);
    expectError("0;0;32;0\n", "chunk_not_in_region", 1);
  });

  test("errors carry the line number", () => {
    expectError("0;0\nabc\n", "field_count", 2);
    expectError("0;0\n1;1\n1;2;3\n", "field_count", 3);
    expectError("0;0\n\n\n1;x\n", "not_integer", 4);
    expectError("inverted\ninverted\n", "field_count", 2);
    expectError("\ninverted\n", "field_count", 2); // only the very first line may be "inverted"
  });

  test("field count: 1, 3 and 5 fields and trailing separators", () => {
    expectError("5\n", "field_count", 1);
    expectError("1;2;3\n", "field_count", 1);
    expectError("1;2;3;4;5\n", "field_count", 1);
    expectError("1;2;\n", "field_count", 1);
    expectError(";1\n", "not_integer", 1);
  });

  test("strict integers", () => {
    for (const bad of ["+1;0", "1.5;0", "1e3;0", "0x10;0", "1 2;0", "--1;0", "-;0", ";", "１;0", "1;٣"]) {
      const result = parseSelectionCsv(bad + "\n");
      assert.ok(!result.ok, bad);
      if (!result.ok) assert.ok(result.error.code === "not_integer" || result.error.code === "field_count", bad);
    }
    expectError("0;999999999999\n", "not_integer", 1); // more than 11 characters
    expectError("0;99999999999\n", "integer_range", 1); // 11 characters, but larger than an int
    expectError("0;3000000000\n", "integer_range", 1);
    expectError("-2147483649;0\n", "integer_range", 1);
  });

  test("world limits", () => {
    parseOk("58594;-58594\n");
    expectError("58595;0\n", "region_out_of_world", 1);
    expectError("0;-58595\n", "region_out_of_world", 1);
    expectError("2147483647;0\n", "region_out_of_world", 1);
    parseOk("58594;58594;1875039;1875039\n");
    parseOk("-58594;-58594;-1875008;-1875008\n");
  });

  test("line length limit", () => {
    const ok = "0;0" + " ".repeat(DEFAULT_CSV_LIMITS.maxLineLength - 3);
    parseOk(ok + "\n");
    expectError("0;0\n" + ok + " \n", "line_too_long", 2);
  });

  test("line count limit counts empty lines too", () => {
    const limits = { ...DEFAULT_CSV_LIMITS, maxLines: 3 };
    assert.ok(parseSelectionCsv("0;0\n1;1\n2;2\n", limits).ok);
    expectError("0;0\n\n1;1\n2;2\n", "too_many_lines", 4, limits);
    const big = "0;0\n".repeat(DEFAULT_CSV_LIMITS.maxLines + 1);
    expectError(big, "too_many_lines", DEFAULT_CSV_LIMITS.maxLines + 1);
    assert.ok(parseSelectionCsv("0;0\n".repeat(DEFAULT_CSV_LIMITS.maxLines)).ok);
  });

  test("byte size limit counts UTF-8 bytes", () => {
    const limits = { ...DEFAULT_CSV_LIMITS, maxBytes: 8 };
    assert.ok(parseSelectionCsv("0;0\n1;1\n", limits).ok); // exactly 8 bytes
    expectError("0;0\n1;1\n2", "too_large", 0, limits);
    // Two characters, six bytes in UTF-8: still within 8 bytes, but then a non-integer.
    expectError("€€", "field_count", 1, { ...limits, maxBytes: 6 });
    expectError("€€€", "too_large", 0, { ...limits, maxBytes: 8 });
  });

  test("region count limit", () => {
    const limits = { ...DEFAULT_CSV_LIMITS, maxRegions: 2 };
    assert.ok(parseSelectionCsv("0;0\n1;1\n", limits).ok);
    expectError("0;0\n1;1\n2;2\n", "too_many_regions", 3, limits);
  });

  test("a byte order mark is reported, not silently dropped", () => {
    expectError("﻿0;0\n", "bom", 1);
    expectError("﻿inverted\n", "bom", 1);
  });

  test("negative zero and leading zeros are accepted, like the server reader", () => {
    assert.ok(parseOk("-0;-0\n").equals(parseOk("0;0\n")));
    assert.ok(parseOk("007;00\n").equals(parseOk("7;0\n")));
    assert.ok(parseOk("0;0;000;-0\n").isChunkSelected(0, 0));
  });

  test("first error wins and later lines are not looked at", () => {
    expectError("0;0\nbad\nworse;\n", "field_count", 2);
  });
});

describe("file reader", () => {
  const bytes = (...values: number[]): File => new File([new Uint8Array(values)], "x.csv");

  test("reads a valid file", async () => {
    const result = await readSelectionCsvFile(new File(["0;0\n"], "x.csv"));
    assert.ok(result.ok);
  });

  test("invalid UTF-8 is rejected without a line number", async () => {
    const result = await readSelectionCsvFile(bytes(0x30, 0x3b, 0xff));
    assert.ok(!result.ok);
    if (!result.ok) assert.deepEqual(result.error, { code: "invalid_utf8", line: 0 });
  });

  test("the size limit is checked before reading", async () => {
    const result = await readSelectionCsvFile(new File(["0;0\n1;1\n"], "x.csv"), { ...DEFAULT_CSV_LIMITS, maxBytes: 4 });
    assert.ok(!result.ok);
    if (!result.ok) assert.deepEqual(result.error, { code: "too_large", line: 0 });
  });

  test("a UTF-8 byte order mark is kept and reported", async () => {
    const result = await readSelectionCsvFile(bytes(0xef, 0xbb, 0xbf, 0x30, 0x3b, 0x30, 0x0a));
    assert.ok(!result.ok);
    if (!result.ok) assert.deepEqual(result.error, { code: "bom", line: 1 });
  });
});
