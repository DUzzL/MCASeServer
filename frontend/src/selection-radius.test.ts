import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { CHUNK_MAX, CHUNK_MIN, MAX_RADIUS, Selection, applySelectionResult } from "./selection";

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

/** Reference for addRadius: every selected chunk adds all chunks of its circle (no boundary shortcut). */
function radiusReference(selected: Array<[number, number]>, radius: number): Set<string> {
  const result = new Set<string>();
  const limit = (radius + 0.3) * (radius + 0.3);
  for (const [x, z] of selected) {
    for (let dz = -radius; dz <= radius; dz++) {
      for (let dx = -radius; dx <= radius; dx++) {
        if (dx * dx + dz * dz > limit) continue;
        const cx = x + dx;
        const cz = z + dz;
        if (cx < CHUNK_MIN || cx > CHUNK_MAX || cz < CHUNK_MIN || cz > CHUNK_MAX) continue;
        result.add(cx + "," + cz);
      }
    }
  }
  return result;
}

function selectedList(s: Selection, x0: number, z0: number, x1: number, z1: number): string[] {
  const out: string[] = [];
  for (let z = z0; z <= z1; z++) for (let x = x0; x <= x1; x++) if (s.isChunkSelected(x, z)) out.push(x + "," + z);
  return out;
}

function sorted(values: Iterable<string>): string[] {
  return [...values].sort();
}

describe("addRadius", () => {
  test("one chunk with radius 1 gives a plus shape, with radius 2 the 21 chunks of the circle", () => {
    const one = chunks([5, 5]);
    assert.deepEqual(one.addRadius(1), { status: "ok", added: 4 });
    assert.deepEqual(sorted(selectedList(one, 0, 0, 10, 10)), sorted(["5,5", "4,5", "6,5", "5,4", "5,6"]));
    const two = chunks([5, 5]);
    assert.deepEqual(two.addRadius(2), { status: "ok", added: 20 });
    assert.equal(two.counts().chunks, 21);
    // the corners of the 5x5 square are outside the circle (distance squared 8 > 5.29)
    assert.ok(!two.isChunkSelected(3, 3) && !two.isChunkSelected(7, 7));
    assert.ok(two.isChunkSelected(3, 4) && two.isChunkSelected(7, 6));
  });

  test("radius 0 and an empty selection change nothing", () => {
    const s = chunks([1, 1]);
    assert.deepEqual(s.addRadius(0), { status: "unchanged", added: 0 });
    assert.equal(s.counts().chunks, 1);
    assert.deepEqual(new Selection().addRadius(5), { status: "unchanged", added: 0 });
  });

  test("a chunk on a region border grows into the neighbouring regions", () => {
    const east = chunks([31, 0]);
    east.addRadius(1);
    assert.deepEqual(sorted(selectedList(east, 29, -2, 34, 2)), sorted(["31,0", "30,0", "32,0", "31,1", "31,-1"]));
    assert.ok(east.storedEntry(1, 0) !== undefined);
    assert.ok(east.storedEntry(0, -1) !== undefined);
    const west = chunks([0, 0]);
    west.addRadius(1);
    assert.ok(west.isChunkSelected(-1, 0) && west.isChunkSelected(0, -1));
    assert.equal(west.regionState(-1, 0), "partial");
    assert.equal(west.regionState(0, -1), "partial");
    assert.equal(west.regionState(-1, -1), "none");
  });

  test("a span that crosses several regions is split at every border", () => {
    const wide = chunks([0, 0]);
    wide.addRadius(40);
    assert.deepEqual(sorted(selectedList(wide, -45, -45, 45, 45)), sorted(radiusReference([[0, 0]], 40)));
    assert.equal(wide.regionState(-1, -1), "partial");
    assert.equal(wide.regionState(1, 0), "partial");
    assert.equal(wide.regionState(1, 1), "none"); // chunk (32, 32) is outside the circle
  });

  test("a full region only grows by a ring (no corners)", () => {
    const r = regions([0, 0]);
    assert.deepEqual(r.addRadius(1), { status: "ok", added: 128 });
    assert.equal(r.counts().chunks, 1024 + 128);
    assert.ok(!r.isChunkSelected(-1, -1) && !r.isChunkSelected(32, 32));
    assert.ok(r.isChunkSelected(-1, 0) && r.isChunkSelected(32, 31) && r.isChunkSelected(0, -1) && r.isChunkSelected(31, 32));
  });

  test("a block across the region border equals the brute-force reference", () => {
    const block: Array<[number, number]> = [];
    const s = new Selection();
    s.selectChunks(-3, -2, 1, 2, true);
    for (let x = -3; x <= 1; x++) for (let z = -2; z <= 2; z++) block.push([x, z]);
    s.addRadius(3);
    assert.deepEqual(sorted(selectedList(s, -10, -10, 10, 10)), sorted(radiusReference(block, 3)));
  });

  test("sparse selections equal the reference for several radii", () => {
    let seed = 12345;
    const next = (): number => {
      seed = (Math.imul(seed, 1103515245) + 12345) & 0x7fffffff;
      return seed >> 8;
    };
    for (const radius of [1, 2, 5, 9]) {
      const picked: Array<[number, number]> = [];
      const s = new Selection();
      for (let i = 0; i < 25; i++) {
        const x = (next() % 90) - 45;
        const z = (next() % 90) - 45;
        picked.push([x, z]);
        s.selectChunks(x, z, x, z, true);
      }
      s.addRadius(radius);
      const expected = radiusReference(picked, radius);
      assert.equal(s.counts().chunks, expected.size, "radius " + radius);
      assert.deepEqual(sorted(selectedList(s, -60, -60, 60, 60)), sorted(expected), "radius " + radius);
    }
  });

  test("nothing is added beyond the world limits", () => {
    const max = chunks([CHUNK_MAX, CHUNK_MAX]);
    max.addRadius(1);
    assert.equal(max.counts().chunks, 3);
    assert.ok(!max.isChunkSelected(CHUNK_MAX + 1, CHUNK_MAX) && !max.isChunkSelected(CHUNK_MAX, CHUNK_MAX + 1));
    const min = chunks([CHUNK_MIN, CHUNK_MIN]);
    min.addRadius(2);
    assert.equal(min.counts().chunks, radiusReference([[CHUNK_MIN, CHUNK_MIN]], 2).size);
    assert.ok(!min.isChunkSelected(CHUNK_MIN - 1, CHUNK_MIN));
  });

  test("an inverted selection and a bad radius are refused without a change", () => {
    const inverted = chunks([0, 0]);
    inverted.invert();
    const before = inverted.copy();
    assert.deepEqual(inverted.addRadius(2), { status: "inverted", added: 0 });
    assert.ok(inverted.equals(before));
    const s = chunks([0, 0]);
    for (const bad of [-1, MAX_RADIUS + 1, 1.5, Number.NaN, Number.POSITIVE_INFINITY]) {
      assert.equal(s.addRadius(bad).status, "invalid", String(bad));
    }
    assert.equal(s.counts().chunks, 1);
    assert.equal(s.addRadius(MAX_RADIUS).status, "ok");
  });

  test("too much work is refused before anything changes", () => {
    const s = new Selection();
    // more boundary chunks than 2,000,000 spans allow at the largest radius
    for (let x = 0; x < 200; x += 2) for (let z = 0; z < 100; z += 1) s.selectChunks(x, z, x, z, true);
    const before = s.copy();
    assert.deepEqual(s.addRadius(MAX_RADIUS), { status: "too_large", added: 0 });
    assert.ok(s.equals(before));
    // a smaller radius for the same selection is fine
    assert.equal(s.addRadius(1).status, "ok");
  });

  test("subscribers are told once per change, and not at all when nothing happened", () => {
    const s = chunks([0, 0]);
    let calls = 0;
    s.subscribe(() => calls++);
    s.addRadius(4);
    assert.equal(calls, 1);
    s.addRadius(0);
    s.invert();
    assert.equal(calls, 2);
    s.addRadius(4); // inverted: refused
    assert.equal(calls, 2);
  });
});

describe("applySelectionResult", () => {
  test("replace, add and subtract", () => {
    const found = chunks([1, 1], [2, 2], [40, 3]);
    const replaced = chunks([9, 9]);
    applySelectionResult(replaced, found, "replace");
    assert.ok(replaced.equals(found));

    const added = chunks([9, 9], [1, 1]);
    applySelectionResult(added, found, "add");
    assert.deepEqual(sorted(selectedList(added, 0, 0, 45, 10)), sorted(["9,9", "1,1", "2,2", "40,3"]));

    const subtracted = chunks([1, 1], [2, 3], [40, 3], [41, 3]);
    applySelectionResult(subtracted, found, "subtract");
    assert.deepEqual(sorted(selectedList(subtracted, 0, 0, 45, 10)), sorted(["2,3", "41,3"]));
  });

  test("subtracting leaves the found selection alone and removes whole regions", () => {
    const found = regions([0, 0]);
    const copy = found.copy();
    const target = regions([0, 0], [1, 0]);
    applySelectionResult(target, found, "subtract");
    assert.ok(found.equals(copy));
    assert.equal(target.regionState(0, 0), "none");
    assert.equal(target.regionState(1, 0), "full");
  });

  test("subtracting from an inverted selection excludes the found chunks too", () => {
    const target = new Selection();
    target.invert();
    applySelectionResult(target, chunks([3, 3]), "subtract");
    assert.ok(target.inverted);
    assert.ok(!target.isChunkSelected(3, 3));
    assert.ok(target.isChunkSelected(4, 3));
  });

  test("subtracting nothing or everything", () => {
    const target = chunks([1, 1], [2, 2]);
    applySelectionResult(target, new Selection(), "subtract");
    assert.equal(target.counts().chunks, 2);
    applySelectionResult(target, chunks([1, 1], [2, 2], [3, 3]), "subtract");
    assert.ok(target.isEmpty());
  });
});
