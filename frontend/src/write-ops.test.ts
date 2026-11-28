import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { MAX_TRANSPORT_BYTES, Selection, decodeSelection } from "./selection";
import { MAX_SCRIPT_TEXT } from "./scripts";
import {
  MAX_FIELDS_TEXT,
  MAX_OFFSET_CHUNKS,
  MAX_PIECE_BYTES,
  blocksAreChunkAligned,
  blocksToChunks,
  buildPlanBody,
  bytesToBase64,
  executeBody,
  maxFieldsText,
  parseWholeNumber,
  pieceRanges,
  restartSupported,
  selectionFields,
  swapPair,
  type PlanBody,
} from "./write-ops";

function chunks(...cs: Array<[number, number]>): Selection {
  const s = new Selection();
  for (const [x, z] of cs) s.selectChunks(x, z, x, z, true);
  return s;
}

function bodyOf(result: PlanBody): Record<string, unknown> {
  assert.ok(result.ok, "expected a body");
  return result.body;
}

describe("buildPlanBody: selection operations", () => {
  test("delete with a selection sends the encoded selection only", () => {
    const sel = chunks([1, 2]);
    const body = bodyOf(buildPlanBody({ op: "delete", dimension: "minecraft:overworld", source: { kind: "selection", selection: sel } }));
    assert.equal(body["type"], "delete");
    assert.equal(body["dimension"], "minecraft:overworld");
    assert.equal(typeof body["selection"], "string");
    assert.equal("filterResultId" in body, false);
    assert.ok(decodeSelection(body["selection"] as string).isChunkSelected(1, 2));
  });

  test("a filter result is sent by id and never as a selection", () => {
    const body = bodyOf(buildPlanBody({ op: "delete", dimension: "d", source: { kind: "filter", resultId: "abc" } }));
    assert.equal(body["filterResultId"], "abc");
    assert.equal("selection" in body, false);
  });

  test("change carries fields and force", () => {
    const body = bodyOf(buildPlanBody({ op: "change", dimension: "d", source: { kind: "filter", resultId: "r1" }, fields: "Status = full", force: true }));
    assert.equal(body["type"], "change");
    assert.equal(body["fields"], "Status = full");
    assert.equal(body["force"], true);
    assert.equal(body["filterResultId"], "r1");
  });

  test("change without text or with a text over 16 KiB is invalid", () => {
    const src = { kind: "filter", resultId: "r" } as const;
    assert.equal(buildPlanBody({ op: "change", dimension: "d", source: src, fields: "  ", force: false }).ok, false);
    assert.equal(buildPlanBody({ op: "change", dimension: "d", source: src, fields: "x".repeat(16 * 1024 + 1), force: false }).ok, false);
    assert.equal(buildPlanBody({ op: "change", dimension: "d", source: src, fields: "x".repeat(16 * 1024), force: false }).ok, true);
  });

  test("defragment sends the selection", () => {
    const body = bodyOf(buildPlanBody({ op: "defragment", dimension: "d", source: { kind: "selection", selection: chunks([0, 0]) } }));
    assert.equal(body["type"], "defragment");
    assert.equal(typeof body["selection"], "string");
  });

  test("a selection over the transport limit is refused before sending", () => {
    // 3 MiB / 137 bytes per partial region: more than 22,000 partial regions are too large.
    const big = new Selection();
    const count = Math.ceil(MAX_TRANSPORT_BYTES / 137) + 10;
    for (let i = 0; i < count; i++) big.selectChunks(i * 32, 0, i * 32, 0, true);
    const result = buildPlanBody({ op: "delete", dimension: "d", source: { kind: "selection", selection: big } });
    assert.deepEqual(result, { ok: false, reason: "too_large" });
    assert.deepEqual(selectionFields({ kind: "selection", selection: big }), { ok: false });
  });
});

describe("buildPlanBody: swap", () => {
  test("coordinates are sent as ax, az, bx, bz", () => {
    const body = bodyOf(buildPlanBody({ op: "swap", dimension: "d", a: { x: -3, z: 4 }, b: { x: 7, z: -9 } }));
    assert.deepEqual(body, { type: "swap", dimension: "d", ax: -3, az: 4, bx: 7, bz: -9 });
  });

  test("the same chunk twice is invalid", () => {
    assert.equal(buildPlanBody({ op: "swap", dimension: "d", a: { x: 1, z: 1 }, b: { x: 1, z: 1 } }).ok, false);
  });

  test("non-integer coordinates are invalid", () => {
    assert.equal(buildPlanBody({ op: "swap", dimension: "d", a: { x: 1.5, z: 1 }, b: { x: 2, z: 1 } }).ok, false);
  });
});

describe("buildPlanBody: import", () => {
  const base = { op: "import", dimension: "minecraft:overworld", offsetX: 0, offsetZ: 0, offsetY: 0, overwrite: false, targetSelection: null, sections: "" } as const;

  test("dimension source sends sourceDimension only", () => {
    const body = bodyOf(buildPlanBody({ ...base, from: { kind: "dimension", dimension: "minecraft:the_nether" }, offsetX: 3, offsetZ: -5, offsetY: 2, overwrite: true }));
    assert.equal(body["type"], "import");
    assert.equal(body["sourceDimension"], "minecraft:the_nether");
    assert.equal("sourceUpload" in body, false);
    assert.equal(body["offsetX"], 3);
    assert.equal(body["offsetZ"], -5);
    assert.equal(body["offsetY"], 2);
    assert.equal(body["overwrite"], true);
    assert.equal("targetSelection" in body, false);
    assert.equal("sections" in body, false);
  });

  test("upload source sends sourceUpload only", () => {
    const body = bodyOf(buildPlanBody({ ...base, from: { kind: "upload", uploadId: "0123abcd" } }));
    assert.equal(body["sourceUpload"], "0123abcd");
    assert.equal("sourceDimension" in body, false);
  });

  test("target selection and trimmed section ranges are included only when given", () => {
    const body = bodyOf(buildPlanBody({ ...base, from: { kind: "dimension", dimension: "x" }, targetSelection: chunks([4, 4]), sections: " -4:2,5 " }));
    assert.equal(typeof body["targetSelection"], "string");
    assert.ok(decodeSelection(body["targetSelection"] as string).isChunkSelected(4, 4));
    assert.equal(body["sections"], "-4:2,5");
  });

  test("offset ranges are enforced", () => {
    const from = { kind: "dimension", dimension: "x" } as const;
    assert.equal(buildPlanBody({ ...base, from, offsetX: MAX_OFFSET_CHUNKS }).ok, true);
    assert.equal(buildPlanBody({ ...base, from, offsetX: MAX_OFFSET_CHUNKS + 1 }).ok, false);
    assert.equal(buildPlanBody({ ...base, from, offsetZ: -MAX_OFFSET_CHUNKS - 1 }).ok, false);
    assert.equal(buildPlanBody({ ...base, from, offsetY: 24 }).ok, true);
    assert.equal(buildPlanBody({ ...base, from, offsetY: -25 }).ok, false);
    assert.equal(buildPlanBody({ ...base, from, offsetX: 1.5 }).ok, false);
  });
});

describe("swapPair", () => {
  test("exactly two chunks in one region", () => {
    assert.deepEqual(swapPair(chunks([5, 6], [1, 2])), [
      { x: 1, z: 2 },
      { x: 5, z: 6 },
    ]);
  });

  test("two chunks in different regions, negative coordinates", () => {
    const pair = swapPair(chunks([-1, -1], [32, 0]));
    assert.deepEqual(pair, [
      { x: -1, z: -1 },
      { x: 32, z: 0 },
    ]);
  });

  test("not enabled for zero, one or three chunks", () => {
    assert.equal(swapPair(new Selection()), null);
    assert.equal(swapPair(chunks([0, 0])), null);
    assert.equal(swapPair(chunks([0, 0], [1, 0], [2, 0])), null);
  });

  test("not enabled for a whole region or an inverted selection", () => {
    const region = new Selection();
    region.selectRegions(0, 0, 0, 0, true);
    assert.equal(swapPair(region), null);
    // Inverted selection with exactly two excluded chunks: the stored chunks are the excluded ones.
    const inverted = chunks([0, 0], [1, 1]);
    inverted.invert();
    assert.equal(inverted.counts().chunks, 2);
    assert.equal(swapPair(inverted), null);
  });
});

describe("offsets", () => {
  test("block to chunk conversion is a floor division", () => {
    assert.equal(blocksToChunks(0), 0);
    assert.equal(blocksToChunks(16), 1);
    assert.equal(blocksToChunks(31), 1);
    assert.equal(blocksToChunks(-1), -1);
    assert.equal(blocksToChunks(-16), -1);
    assert.equal(blocksToChunks(-17), -2);
    assert.equal(Object.is(blocksToChunks(-0), 0), true);
  });

  test("alignment check", () => {
    assert.equal(blocksAreChunkAligned(32), true);
    assert.equal(blocksAreChunkAligned(-48), true);
    assert.equal(blocksAreChunkAligned(5), false);
  });

  test("parseWholeNumber", () => {
    assert.equal(parseWholeNumber(" 12 ", -100, 100), 12);
    assert.equal(parseWholeNumber("-7", -100, 100), -7);
    assert.equal(parseWholeNumber("+7", -100, 100), 7);
    assert.equal(parseWholeNumber("101", -100, 100), null);
    assert.equal(parseWholeNumber("", -100, 100), null);
    assert.equal(parseWholeNumber("1e3", -10000, 10000), null);
    assert.equal(parseWholeNumber("1.5", -100, 100), null);
    assert.equal(parseWholeNumber("0x10", -100, 100), null);
    assert.equal(Object.is(parseWholeNumber("-0", -100, 100), 0), true);
  });
});

describe("upload pieces", () => {
  test("pieces are consecutive and cover the file exactly", () => {
    const ranges = pieceRanges(10, 4);
    assert.deepEqual(ranges, [
      { offset: 0, length: 4 },
      { offset: 4, length: 4 },
      { offset: 8, length: 2 },
    ]);
  });

  test("a file that is an exact multiple has no short last piece", () => {
    assert.deepEqual(pieceRanges(8, 4), [
      { offset: 0, length: 4 },
      { offset: 4, length: 4 },
    ]);
  });

  test("a small file is one piece", () => {
    assert.deepEqual(pieceRanges(1, MAX_PIECE_BYTES), [{ offset: 0, length: 1 }]);
  });

  test("the piece size is capped at 3 MiB even if the server names more", () => {
    const ranges = pieceRanges(MAX_PIECE_BYTES * 2 + 5, MAX_PIECE_BYTES * 10);
    assert.equal(ranges.length, 3);
    assert.equal(ranges[0]?.length, MAX_PIECE_BYTES);
    assert.equal(ranges[2]?.offset, MAX_PIECE_BYTES * 2);
    assert.equal(ranges[2]?.length, 5);
  });

  test("offsets always continue where the previous piece ended", () => {
    const size = 12_345_678;
    let expected = 0;
    for (const r of pieceRanges(size, 3 * 1024 * 1024)) {
      assert.equal(r.offset, expected);
      expected += r.length;
    }
    assert.equal(expected, size);
  });

  test("unusable sizes give no pieces", () => {
    assert.deepEqual(pieceRanges(0, 4), []);
    assert.deepEqual(pieceRanges(10, 0), []);
    assert.deepEqual(pieceRanges(10, Number.NaN), []);
    assert.deepEqual(pieceRanges(-1, 4), []);
  });
});

describe("bytesToBase64", () => {
  test("known vectors with padding", () => {
    const enc = (text: string): string => bytesToBase64(Uint8Array.from(text, (c) => c.charCodeAt(0)));
    assert.equal(enc(""), "");
    assert.equal(enc("M"), "TQ==");
    assert.equal(enc("Ma"), "TWE=");
    assert.equal(enc("Man"), "TWFu");
    assert.equal(enc("Hello, world!"), "SGVsbG8sIHdvcmxkIQ==");
  });

  test("all byte values and a length above one conversion step round-trip", () => {
    const bytes = new Uint8Array(0x6000 * 2 + 17);
    for (let i = 0; i < bytes.length; i++) bytes[i] = (i * 31 + 7) & 0xff;
    const text = atob(bytesToBase64(bytes));
    assert.equal(text.length, bytes.length);
    for (let i = 0; i < bytes.length; i++) assert.equal(text.charCodeAt(i), bytes[i]);
  });
});

describe("restart choice", () => {
  test("an immediate write sends no mode, exactly like before the choice existed", () => {
    assert.deepEqual(executeBody("p1", "secret", "123456", "now"), { planId: "p1", backupConfirmed: true, password: "secret", totp: "123456" });
    assert.ok(!("mode" in executeBody("p1", "pw", "", "now")));
  });

  test("a write for the next server start sends mode restart", () => {
    const body = executeBody("p1", "secret", "", "restart");
    assert.equal(body["mode"], "restart");
    assert.equal(body["planId"], "p1");
    assert.equal(body["backupConfirmed"], true);
    assert.equal(body["password"], "secret");
  });

  test("only an import from an upload cannot wait for a restart", () => {
    const selection = chunks([0, 0]);
    assert.equal(restartSupported({ op: "delete", dimension: "d", source: { kind: "selection", selection } }), true);
    assert.equal(restartSupported({ op: "delete", dimension: "d", source: { kind: "filter", resultId: "r" } }), true);
    assert.equal(restartSupported({ op: "swap", dimension: "d", a: { x: 0, z: 0 }, b: { x: 1, z: 1 } }), true);
    const base = { op: "import", dimension: "d", offsetX: 0, offsetZ: 0, offsetY: 0, overwrite: false, targetSelection: null, sections: "" } as const;
    assert.equal(restartSupported({ ...base, from: { kind: "dimension", dimension: "minecraft:the_nether" } }), true);
    assert.equal(restartSupported({ ...base, from: { kind: "upload", uploadId: "u1" } }), false);
  });
});

describe("field text limit with scripts", () => {
  test("a script field raises the limit to the one of the server", () => {
    assert.equal(maxFieldsText("DataVersion = 4325"), MAX_FIELDS_TEXT);
    assert.equal(maxFieldsText('DataVersion = 4325, Script = "def apply(chunk) {}"'), MAX_SCRIPT_TEXT);
    const code = "x".repeat(MAX_FIELDS_TEXT + 10);
    const withoutScript = buildPlanBody({ op: "change", dimension: "d", source: { kind: "filter", resultId: "r" }, fields: "Biome = " + code, force: false });
    assert.deepEqual(withoutScript, { ok: false, reason: "invalid" });
    const withScript = buildPlanBody({ op: "change", dimension: "d", source: { kind: "filter", resultId: "r" }, fields: 'Custom = "' + code + '"', force: false });
    assert.ok(withScript.ok);
  });
});
