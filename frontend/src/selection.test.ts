import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  FULL,
  REGION_LIMIT,
  Selection,
  blockToChunk,
  SelectionDecodeError,
  blockToRegion,
  decodeSelection,
  encodeSelection,
  entryCount,
  keyRegionX,
  keyRegionZ,
  regionKey,
} from "./selection";

function chunks(...cs: Array<[number, number]>): Selection {
  const s = new Selection();
  for (const [x, z] of cs) s.selectChunks(x, z, x, z, true);
  return s;
}

function regions(...rs: Array<[number, number]>): Selection {
  const s = new Selection();
  for (const [x, z] of rs) s.selectRegions(x, z, x, z, true);
  return s;
}

/** Reference semantics: the selected chunk set as strings over a window. */
function selectedIn(s: Selection, lo: number, hi: number): string[] {
  const out: string[] = [];
  for (let x = lo; x <= hi; x++) for (let z = lo; z <= hi; z++) if (s.isChunkSelected(x, z)) out.push(x + "," + z);
  return out;
}

describe("coordinates", () => {
  test("floor division for negative values", () => {
    assert.equal(blockToChunk(-1), -1);
    assert.equal(blockToChunk(-16), -1);
    assert.equal(blockToChunk(-17), -2);
    assert.equal(blockToChunk(15), 0);
    assert.equal(blockToRegion(-1), -1);
    assert.equal(blockToRegion(-512), -1);
    assert.equal(blockToRegion(-513), -2);
    assert.equal(blockToRegion(511), 0);
  });

  test("region keys round trip, also for negative and extreme values", () => {
    for (const [x, z] of [[0, 0], [-1, -1], [5, -7], [REGION_LIMIT, -REGION_LIMIT], [-REGION_LIMIT, REGION_LIMIT]] as const) {
      const key = regionKey(x, z);
      assert.equal(keyRegionX(key), x);
      assert.equal(keyRegionZ(key), z);
    }
  });

  test("chunk -1 lies in region -1 at local index 31", () => {
    const s = chunks([-1, -1]);
    assert.equal(s.regionState(-1, -1), "partial");
    assert.equal(s.regionState(0, 0), "none");
    const entry = s.storedEntry(-1, -1);
    assert.ok(entry !== undefined && entry !== FULL);
    assert.equal(entry[31], (1 << 31) >>> 0);
  });
});

describe("rectangles", () => {
  test("single chunk and single chunk deselect", () => {
    const s = chunks([3, 4]);
    assert.ok(s.isChunkSelected(3, 4));
    assert.ok(!s.isChunkSelected(4, 3));
    assert.equal(s.selectChunks(3, 4, 3, 4, false), true);
    assert.ok(s.isEmpty());
    assert.equal(s.selectChunks(3, 4, 3, 4, false), false);
  });

  test("rectangle across the four regions around the origin (negative coordinates)", () => {
    const s = new Selection();
    s.selectChunks(-2, -2, 1, 1, true);
    assert.deepEqual(selectedIn(s, -4, 3).length, 16);
    for (const [x, z] of [[-2, -2], [-1, -1], [0, 0], [1, 1], [-2, 1], [1, -2]] as const) assert.ok(s.isChunkSelected(x, z));
    assert.ok(!s.isChunkSelected(-3, 0));
    assert.ok(!s.isChunkSelected(2, 0));
    assert.equal(s.storedRegionCount, 4);
    assert.deepEqual(s.counts(), { inverted: false, chunks: 16, regions: 4 });
  });

  test("rectangle corners may be given in any order", () => {
    const a = new Selection();
    const b = new Selection();
    a.selectChunks(-5, 7, 40, -3, true);
    b.selectChunks(40, -3, -5, 7, true);
    assert.ok(a.equals(b));
  });

  test("a rectangle covering a whole region collapses to FULL", () => {
    const s = new Selection();
    s.selectChunks(-32, -32, -1, -1, true);
    assert.equal(s.storedEntry(-1, -1), FULL);
    assert.equal(s.regionState(-1, -1), "full");
    assert.deepEqual(s.counts(), { inverted: false, chunks: 1024, regions: 1 });
  });

  test("filling the last chunk collapses to FULL", () => {
    const s = new Selection();
    s.selectChunks(0, 0, 31, 30, true);
    assert.equal(s.regionState(0, 0), "partial");
    s.selectChunks(0, 31, 30, 31, true);
    assert.equal(s.regionState(0, 0), "partial");
    s.selectChunks(31, 31, 31, 31, true);
    assert.equal(s.storedEntry(0, 0), FULL);
  });

  test("deselecting a chunk of a FULL region expands it to 1023 chunks", () => {
    const s = regions([0, 0]);
    assert.equal(s.selectChunks(7, 9, 7, 9, false), true);
    const entry = s.storedEntry(0, 0);
    assert.ok(entry !== undefined && entry !== FULL);
    if (entry !== undefined) assert.equal(entryCount(entry), 1023);
    assert.ok(!s.isChunkSelected(7, 9));
    assert.ok(s.isChunkSelected(7, 8));
  });

  test("deselecting every chunk removes the entry", () => {
    const s = chunks([1, 1], [2, 2]);
    s.selectChunks(0, 0, 31, 31, false);
    assert.equal(s.storedRegionCount, 0);
    assert.ok(s.isEmpty());
  });

  test("region rectangles select and deselect whole regions across the origin", () => {
    const s = new Selection();
    s.selectRegions(-1, -1, 1, 0, true);
    assert.equal(s.storedRegionCount, 6);
    for (let x = -1; x <= 1; x++) for (let z = -1; z <= 0; z++) assert.equal(s.regionState(x, z), "full");
    s.selectRegions(0, -1, 0, 0, false);
    assert.equal(s.storedRegionCount, 4);
    assert.equal(s.regionState(0, 0), "none");
    assert.ok(!s.isChunkSelected(0, 0));
    assert.ok(s.isChunkSelected(-1, -1));
  });

  test("region rectangle over a partial region replaces it with FULL", () => {
    const s = chunks([3, 3]);
    s.selectRegions(0, 0, 0, 0, true);
    assert.equal(s.storedEntry(0, 0), FULL);
  });

  test("coordinates are clamped to the world limits", () => {
    const s = new Selection();
    s.selectRegions(REGION_LIMIT, 0, REGION_LIMIT + 5, 0, true);
    assert.equal(s.storedRegionCount, 1);
    assert.equal(s.selectRegions(REGION_LIMIT + 1, 0, REGION_LIMIT + 9, 0, true), false);
    assert.equal(s.selectChunks(2_000_000, 0, 3_000_000, 0, true), false);
  });

  test("a rectangle with too many regions is ignored", () => {
    const s = new Selection();
    assert.equal(s.selectRegions(-REGION_LIMIT, -REGION_LIMIT, REGION_LIMIT, REGION_LIMIT, true), false);
    assert.ok(s.isEmpty());
  });

  test("change notifications and version", () => {
    const s = new Selection();
    let calls = 0;
    const off = s.subscribe(() => calls++);
    s.selectChunks(0, 0, 0, 0, true);
    s.selectChunks(0, 0, 0, 0, true); // no change
    assert.equal(calls, 1);
    assert.equal(s.version, 1);
    off();
    s.clear();
    assert.equal(calls, 1);
  });
});

describe("inversion", () => {
  test("invert of an empty selection selects everything, twice restores", () => {
    const s = new Selection();
    s.invert();
    assert.ok(s.inverted);
    assert.ok(s.isChunkSelected(0, 0));
    assert.ok(s.isChunkSelected(-12345, 999));
    assert.equal(s.regionState(3, 3), "full");
    assert.ok(!s.isEmpty());
    s.invert();
    assert.ok(s.isEmpty());
  });

  test("inverting keeps the stored sets and flips every chunk", () => {
    const s = chunks([0, 0], [-1, -1]);
    s.invert();
    assert.ok(!s.isChunkSelected(0, 0));
    assert.ok(!s.isChunkSelected(-1, -1));
    assert.ok(s.isChunkSelected(1, 0));
    assert.deepEqual(s.counts(), { inverted: true, chunks: 2, regions: 2 });
  });

  test("when inverted, select removes from and deselect adds to the stored set", () => {
    const s = new Selection();
    s.invert();
    s.selectChunks(5, 5, 5, 5, false);
    assert.ok(!s.isChunkSelected(5, 5));
    assert.ok(s.isChunkSelected(5, 6));
    assert.deepEqual(s.counts(), { inverted: true, chunks: 1, regions: 1 });
    s.selectChunks(5, 5, 5, 5, true);
    assert.ok(s.isChunkSelected(5, 5));
    assert.deepEqual(s.counts(), { inverted: true, chunks: 0, regions: 0 });
  });

  test("region mode when inverted: deselecting a region excludes it entirely", () => {
    const s = new Selection();
    s.invert();
    s.selectRegions(0, 0, 1, 0, false);
    assert.equal(s.regionState(0, 0), "none");
    assert.equal(s.regionState(1, 0), "none");
    assert.equal(s.regionState(2, 0), "full");
    assert.deepEqual(s.counts(), { inverted: true, chunks: 2048, regions: 2 });
    s.selectRegions(0, 0, 0, 0, true);
    assert.equal(s.regionState(0, 0), "full");
  });

  test("clear removes everything including the inverted flag", () => {
    const s = chunks([1, 1]);
    s.invert();
    s.clear();
    assert.ok(s.isEmpty());
    assert.ok(!s.inverted);
  });

  test("invert regions with selection swaps chunks within regions that have a selection", () => {
    const s = new Selection();
    s.selectChunks(0, 0, 0, 0, true); // partial region (0,0)
    s.selectRegions(1, 0, 1, 0, true); // full region (1,0)
    assert.equal(s.invertRegionsWithSelection(), true);
    assert.ok(!s.isChunkSelected(0, 0));
    assert.ok(s.isChunkSelected(1, 0));
    assert.ok(s.isChunkSelected(31, 31));
    assert.equal(s.regionState(1, 0), "none");
    assert.equal(s.regionState(5, 5), "none");
    assert.deepEqual(s.counts(), { inverted: false, chunks: 1023, regions: 1 });
  });

  test("invert regions with selection twice is the identity for partial regions", () => {
    const s = chunks([0, 0], [33, 2]);
    const before = s.copy();
    s.invertRegionsWithSelection();
    s.invertRegionsWithSelection();
    assert.ok(s.equals(before));
  });

  test("invert regions with selection is refused when inverted or empty", () => {
    const s = chunks([0, 0]);
    s.invert();
    assert.equal(s.invertRegionsWithSelection(), false);
    assert.equal(new Selection().invertRegionsWithSelection(), false);
  });
});

describe("counts", () => {
  test("plain selection", () => {
    const s = new Selection();
    s.selectRegions(0, 0, 1, 1, true);
    s.selectChunks(-1, -1, -1, -1, true);
    assert.deepEqual(s.counts(), { inverted: false, chunks: 4 * 1024 + 1, regions: 5 });
  });
});

describe("merge and subtract (set algebra with inversion)", () => {
  // Plain sets P1 = {a, b}, P2 = {b, c}; inverted sets are stored as excluded sets with the same members.
  const a: [number, number] = [0, 0];
  const b: [number, number] = [1, 0];
  const c: [number, number] = [-1, 0];
  const universe = (s: Selection): string[] => selectedIn(s, -3, 3);

  function make(inverted: boolean, ...cs: Array<[number, number]>): Selection {
    const s = chunks(...cs);
    if (inverted) s.invert();
    return s;
  }

  function expected(op: "merge" | "subtract", x: Selection, y: Selection): string[] {
    const ys = new Set(universe(y));
    const xs = universe(x);
    if (op === "merge") return [...new Set([...xs, ...ys])].sort();
    return xs.filter((v) => !ys.has(v)).sort();
  }

  for (const op of ["merge", "subtract"] as const) {
    for (const ia of [false, true]) {
      for (const ib of [false, true]) {
        test(`${op} ${ia ? "inverted" : "plain"} with ${ib ? "inverted" : "plain"}`, () => {
          const x = make(ia, a, b);
          const y = make(ib, b, c);
          const want = expected(op, x, y);
          const yBefore = y.copy();
          if (op === "merge") x.merge(y);
          else x.subtract(y);
          assert.deepEqual(universe(x).sort(), want);
          assert.ok(y.equals(yBefore), "other selection must not change");
        });
      }
    }
  }

  test("resulting flags and stored sets match the table", () => {
    const e1 = make(true, a, b);
    e1.merge(make(false, b, c));
    assert.ok(e1.inverted);
    assert.deepEqual(e1.counts(), { inverted: true, chunks: 1, regions: 1 }); // E \ S = {a}

    const e2 = make(false, a, b);
    e2.subtract(make(true, b, c));
    assert.ok(!e2.inverted);
    assert.deepEqual(e2.counts(), { inverted: false, chunks: 1, regions: 1 }); // S1 ∩ E2 = {b}
  });

  test("merge with FULL regions and partial regions", () => {
    const x = regions([0, 0]);
    x.merge(chunks([32, 0], [0, 0]));
    assert.equal(x.regionState(0, 0), "full");
    assert.ok(x.isChunkSelected(32, 0));
    const y = regions([0, 0]);
    y.subtract(chunks([3, 3]));
    assert.ok(!y.isChunkSelected(3, 3));
    assert.ok(y.isChunkSelected(3, 4));
    assert.deepEqual(y.counts(), { inverted: false, chunks: 1023, regions: 1 });
  });

  test("replaceWith copies and does not alias", () => {
    const x = chunks([0, 0]);
    const y = chunks([5, 5]);
    x.replaceWith(y);
    y.selectChunks(6, 6, 6, 6, true);
    assert.ok(!x.isChunkSelected(6, 6));
    assert.ok(x.isChunkSelected(5, 5));
  });
});

describe("encodeSelection", () => {
  function decode(text: string): Uint8Array {
    const raw = atob(text);
    const bytes = new Uint8Array(raw.length);
    for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
    return bytes;
  }

  test("empty selection has count 0 and no flags", () => {
    const bytes = decode(encodeSelection(new Selection()));
    assert.deepEqual(Array.from(bytes), [1, 0, 0, 0, 0, 0]);
  });

  test("inverted flag is bit 0 of the flags byte", () => {
    const s = new Selection();
    s.invert();
    assert.deepEqual(Array.from(decode(encodeSelection(s))), [1, 1, 0, 0, 0, 0]);
  });

  test("partial region with local chunk (3,1) sets bit 3 of byte 4", () => {
    const bytes = decode(encodeSelection(chunks([3, 1])));
    assert.equal(bytes.length, 6 + 9 + 128);
    assert.deepEqual(Array.from(bytes.subarray(0, 6)), [1, 0, 0, 0, 0, 1]);
    assert.deepEqual(Array.from(bytes.subarray(6, 14)), [0, 0, 0, 0, 0, 0, 0, 0]); // region (0,0)
    assert.equal(bytes[14], 1); // kind partial
    const bitmap = bytes.subarray(15);
    assert.equal(bitmap[4], 0x08);
    bitmap.forEach((b, i) => {
      if (i !== 4) assert.equal(b, 0, "byte " + i);
    });
  });

  test("bitmap bit layout for the last chunk of the region and a high column", () => {
    const bytes = decode(encodeSelection(chunks([31, 31], [8, 0])));
    const bitmap = bytes.subarray(15);
    assert.equal(bitmap[127], 0x80); // index 1023
    assert.equal(bitmap[1], 0x01); // index 8
  });

  test("full region (1,-2) is kind 0 with big-endian coordinates", () => {
    const bytes = decode(encodeSelection(regions([1, -2])));
    assert.deepEqual(Array.from(bytes), [1, 0, 0, 0, 0, 1, 0, 0, 0, 1, 0xff, 0xff, 0xff, 0xfe, 0]);
  });

  test("negative chunk coordinates land in the right region and bit", () => {
    // chunk (-1,-1) is local (31,31) of region (-1,-1)
    const bytes = decode(encodeSelection(chunks([-1, -1])));
    assert.deepEqual(Array.from(bytes.subarray(6, 14)), [0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff]);
    assert.equal(bytes[14], 1);
    assert.equal(bytes[15 + 127], 0x80);
  });

  test("mixed selection lists every stored region once", () => {
    const s = regions([0, 0]);
    s.selectChunks(40, 0, 40, 0, true);
    const bytes = decode(encodeSelection(s));
    assert.equal(bytes.length, 6 + 9 + 9 + 128);
    assert.equal(bytes[5], 2);
  });
});

describe("decodeSelection", () => {
  function encodeBytes(bytes: number[]): string {
    return btoa(String.fromCharCode(...bytes));
  }

  function code(text: string): string {
    try {
      decodeSelection(text);
    } catch (e) {
      assert.ok(e instanceof SelectionDecodeError);
      return e.code;
    }
    return "none";
  }

  test("known byte vector: full region (1,-2)", () => {
    const s = decodeSelection(encodeBytes([1, 0, 0, 0, 0, 1, 0, 0, 0, 1, 0xff, 0xff, 0xff, 0xfe, 0]));
    assert.equal(s.inverted, false);
    assert.equal(s.regionState(1, -2), "full");
    assert.equal(s.storedRegionCount, 1);
  });

  test("known byte vector: inverted flag and chunk (3,1) of region (0,0)", () => {
    const bitmap = new Array<number>(128).fill(0);
    bitmap[4] = 0x08;
    const s = decodeSelection(encodeBytes([1, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, ...bitmap]));
    assert.equal(s.inverted, true);
    // inverted: the stored chunk is excluded, everything else is selected
    assert.equal(s.isChunkSelected(3, 1), false);
    assert.equal(s.isChunkSelected(4, 1), true);
    assert.equal(s.isChunkSelected(100, 100), true);
  });

  test("empty selection", () => {
    const s = decodeSelection(encodeBytes([1, 0, 0, 0, 0, 0]));
    assert.ok(s.isEmpty());
  });

  test("round trip of mixed selections", () => {
    const cases: Selection[] = [new Selection(), chunks([3, 1]), chunks([-1, -1], [31, 31], [8, 0]), regions([1, -2], [-5, 7]), regions([0, 0])];
    const mixed = regions([0, 0], [2, 2]);
    mixed.selectChunks(-40, 64, -35, 70, true);
    cases.push(mixed);
    const inverted = chunks([5, 5], [-70, 3]);
    inverted.invert();
    cases.push(inverted);
    const extreme = regions([REGION_LIMIT, -REGION_LIMIT], [-REGION_LIMIT, REGION_LIMIT]);
    cases.push(extreme);
    for (const original of cases) {
      const decoded = decodeSelection(encodeSelection(original));
      assert.ok(decoded.equals(original));
      assert.equal(encodeSelection(decoded), encodeSelection(original));
    }
  });

  test("rejects invalid base64", () => {
    assert.equal(code("!!!"), "base64");
  });

  test("rejects unknown version and flag bits", () => {
    assert.equal(code(encodeBytes([2, 0, 0, 0, 0, 0])), "version");
    assert.equal(code(encodeBytes([1, 2, 0, 0, 0, 0])), "flags");
    assert.equal(code(encodeBytes([1, 0x81, 0, 0, 0, 0])), "flags");
  });

  test("rejects truncated data", () => {
    assert.equal(code(""), "truncated");
    assert.equal(code(encodeBytes([1])), "truncated");
    assert.equal(code(encodeBytes([1, 0, 0, 0, 0])), "truncated");
    assert.equal(code(encodeBytes([1, 0, 0, 0, 0, 1, 0, 0, 0, 1])), "truncated");
    const full = Array.from(atob(encodeSelection(chunks([3, 1])))).map((c) => c.charCodeAt(0));
    assert.equal(code(encodeBytes(full.slice(0, full.length - 1))), "truncated");
  });

  test("rejects trailing bytes", () => {
    assert.equal(code(encodeBytes([1, 0, 0, 0, 0, 0, 0])), "trailing_bytes");
  });

  test("rejects bad region counts, regions and kinds", () => {
    assert.equal(code(encodeBytes([1, 0, 0xff, 0xff, 0xff, 0xff])), "too_many_regions");
    assert.equal(code(encodeBytes([1, 0, 0, 1, 0x86, 0xa1])), "too_many_regions"); // 100001
    // region x = 58595 (0xE4E3) is outside the world
    assert.equal(code(encodeBytes([1, 0, 0, 0, 0, 1, 0, 0, 0xe4, 0xe3, 0, 0, 0, 0, 0])), "region");
    // the same region twice
    assert.equal(code(encodeBytes([1, 0, 0, 0, 0, 2, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 1, 0])), "region");
    assert.equal(code(encodeBytes([1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 2])), "region_kind");
  });

  test("rejects empty and complete partial regions", () => {
    const empty = new Array<number>(128).fill(0);
    const complete = new Array<number>(128).fill(0xff);
    assert.equal(code(encodeBytes([1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, ...empty])), "partial_region");
    assert.equal(code(encodeBytes([1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, ...complete])), "partial_region");
  });
});
