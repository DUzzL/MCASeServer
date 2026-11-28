import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  IMAGE_SCALES,
  MAX_BAND_PIXELS,
  MAX_IMAGE_DIMENSION,
  MAX_IMAGE_PIXELS,
  buildImageBody,
  estimateImage,
  finestFittingScale,
  parseImageResult,
  selectionChunkBounds,
  type ChunkBounds,
} from "./image-export";
import { DEFAULT_MAX_HUE, DEFAULT_MIN_HUE, newOverlayId, type OverlayDef } from "./overlay-model";
import { Selection, decodeSelection, encodeSelection } from "./selection";

const render = { height: 319, mode: "default", shade: true, water: false, altitude: true };

function box(w: number, h: number): ChunkBounds {
  return { minX: 0, maxX: w - 1, minZ: 0, maxZ: h - 1 };
}

function overlayDef(extra: Partial<OverlayDef> = {}): OverlayDef {
  return { id: newOverlayId(), type: "INHABITED_TIME", active: true, rawMin: "0", rawMax: "5 minutes", minHue: DEFAULT_MIN_HUE, maxHue: DEFAULT_MAX_HUE, rawData: "", ...extra };
}

describe("selectionChunkBounds", () => {
  test("a single chunk", () => {
    const s = new Selection();
    s.selectChunks(5, -7, 5, -7, true);
    assert.deepEqual(selectionChunkBounds(s, null), { bounds: { minX: 5, maxX: 5, minZ: -7, maxZ: -7 }, approximate: false });
  });

  test("scattered chunks across regions, including the edges of words", () => {
    const s = new Selection();
    s.selectChunks(0, 0, 0, 0, true);
    s.selectChunks(31, 31, 31, 31, true);
    s.selectChunks(-1, 40, -1, 40, true);
    s.selectChunks(70, -33, 70, -33, true);
    assert.deepEqual(selectionChunkBounds(s, null)?.bounds, { minX: -1, maxX: 70, minZ: -33, maxZ: 40 });
  });

  test("a full region", () => {
    const s = new Selection();
    s.selectRegions(-2, 3, -1, 3, true);
    assert.deepEqual(selectionChunkBounds(s, null)?.bounds, { minX: -64, maxX: -1, minZ: 96, maxZ: 127 });
  });

  test("matches a brute force scan", () => {
    const s = new Selection();
    s.selectChunks(3, 4, 9, 6, true);
    s.selectChunks(5, 5, 6, 5, false);
    s.selectChunks(-20, 33, -19, 40, true);
    let minX = Infinity;
    let maxX = -Infinity;
    let minZ = Infinity;
    let maxZ = -Infinity;
    for (let x = -64; x < 64; x++) {
      for (let z = -64; z < 64; z++) {
        if (!s.isChunkSelected(x, z)) continue;
        minX = Math.min(minX, x);
        maxX = Math.max(maxX, x);
        minZ = Math.min(minZ, z);
        maxZ = Math.max(maxZ, z);
      }
    }
    assert.deepEqual(selectionChunkBounds(s, null)?.bounds, { minX, maxX, minZ, maxZ });
  });

  test("an empty selection has no box", () => {
    assert.equal(selectionChunkBounds(new Selection(), null), null);
  });

  test("an inverted selection is measured by the existing regions, as an upper bound", () => {
    const s = new Selection();
    s.invert();
    assert.deepEqual(selectionChunkBounds(s, { x0: -1, x1: 2, z0: 0, z1: 0 }), {
      bounds: { minX: -32, maxX: 95, minZ: 0, maxZ: 31 },
      approximate: true,
    });
    assert.equal(selectionChunkBounds(s, null), null);
  });
});

describe("estimateImage", () => {
  test("sixteen pixels per chunk at scale 1, fewer at coarser scales", () => {
    assert.deepEqual(estimateImage(box(32, 32), 1), { width: 512, height: 512, pixels: 262_144, problem: null });
    assert.deepEqual(estimateImage(box(3, 2), 4), { width: 12, height: 8, pixels: 96, problem: null });
    assert.deepEqual(estimateImage(box(3, 2), 16), { width: 3, height: 2, pixels: 6, problem: null });
    assert.deepEqual(estimateImage(box(1, 1), 1), { width: 16, height: 16, pixels: 256, problem: null });
  });

  test("the limit is 2^30 pixels", () => {
    // 2048 x 2048 chunks = 32768 px square = exactly 2^30
    const exact = estimateImage(box(2048, 2048), 1);
    assert.equal(exact.pixels, MAX_IMAGE_PIXELS);
    assert.equal(exact.problem, null);
    assert.equal(estimateImage(box(2048, 2049), 1).problem, "pixels");
    assert.equal(estimateImage(box(2048, 2049), 2).problem, null);
  });

  test("a wide flat image hits the band limit before the pixel limit", () => {
    // 4096 x 32 chunks at scale 1: 65536 x 512 px = 33.5 Mpx, band = 65536 * 512 = 2^25 -> fine
    assert.equal(estimateImage(box(4096, 32), 1).problem, null);
    // 8192 x 64 chunks: 131072 x 1024 px = 134 Mpx; band = 131072 * 512 = 2^26 -> exactly the limit, fine
    assert.equal(estimateImage(box(8192, 64), 1).problem, null);
    // one more chunk column: band above 2^26
    const wide = estimateImage(box(8193, 64), 1);
    assert.ok(wide.width * Math.min(wide.height, 512) > MAX_BAND_PIXELS);
    assert.equal(wide.problem, "band");
    assert.ok(wide.pixels < MAX_IMAGE_PIXELS);
  });

  test("the dimension limit is 2^20", () => {
    assert.equal(estimateImage(box(65_536, 1), 1).problem, null);
    assert.equal(estimateImage(box(65_537, 1), 1).width > MAX_IMAGE_DIMENSION, true);
    assert.equal(estimateImage(box(65_537, 1), 1).problem, "dimension");
  });

  test("the finest scale that fits", () => {
    assert.equal(finestFittingScale(box(10, 10)), 1);
    assert.equal(finestFittingScale(box(2048, 2049)), 2);
    assert.equal(finestFittingScale(box(2048 * 16, 2048 * 16)), 16);
    assert.equal(finestFittingScale(box(2048 * 16 + 1, 2048 * 16)), null);
    assert.deepEqual([...IMAGE_SCALES], [1, 2, 4, 8, 16]);
  });
});

describe("buildImageBody", () => {
  test("selection source with render settings as booleans and numbers", () => {
    const selection = new Selection();
    selection.selectChunks(0, 0, 3, 3, true);
    const result = buildImageBody({ dimension: "minecraft:overworld", source: { kind: "selection", selection }, scale: 4, render, overlay: null });
    assert.ok(result.ok);
    assert.equal(result.body["dimension"], "minecraft:overworld");
    assert.equal(result.body["scale"], 4);
    assert.equal(result.body["height"], 319);
    assert.equal(result.body["mode"], "default");
    assert.equal(result.body["shade"], true);
    assert.equal(result.body["water"], false);
    assert.equal(result.body["altitude"], true);
    assert.equal("overlay" in result.body, false);
    assert.equal("filterResultId" in result.body, false);
    const decoded = decodeSelection(String(result.body["selection"]));
    assert.ok(decoded.equals(selection));
    assert.equal(String(result.body["selection"]), encodeSelection(selection));
  });

  test("a filter result is sent by its id only", () => {
    const result = buildImageBody({ dimension: "minecraft:the_nether", source: { kind: "filter", resultId: "abc123" }, scale: 1, render, overlay: null });
    assert.ok(result.ok);
    assert.equal(result.body["filterResultId"], "abc123");
    assert.equal("selection" in result.body, false);
  });

  test("the overlay is added with its raw texts, numeric hues and no null members", () => {
    const selection = new Selection();
    selection.selectChunks(0, 0, 0, 0, true);
    const result = buildImageBody({
      dimension: "minecraft:overworld",
      source: { kind: "selection", selection },
      scale: 1,
      render,
      overlay: { def: overlayDef(), zone: "Europe/Berlin" },
    });
    assert.ok(result.ok);
    assert.deepEqual(result.body["overlay"], { type: "InhabitedTime", min: "0", max: "5 minutes", minHue: 0.6666667, maxHue: 0 });
    const timestamp = buildImageBody({
      dimension: "minecraft:overworld",
      source: { kind: "selection", selection },
      scale: 1,
      render,
      overlay: { def: overlayDef({ type: "TIMESTAMP", rawMin: "2024-01-01", rawMax: "2025-01-01" }), zone: "Europe/Berlin" },
    });
    assert.ok(timestamp.ok);
    assert.deepEqual(timestamp.body["overlay"], { type: "Timestamp", min: "2024-01-01", max: "2025-01-01", minHue: 0.6666667, maxHue: 0, zone: "Europe/Berlin" });
    const blocks = buildImageBody({
      dimension: "minecraft:overworld",
      source: { kind: "selection", selection },
      scale: 1,
      render,
      overlay: { def: overlayDef({ type: "BLOCK_AMOUNT", rawData: "stone, dirt" }), zone: undefined },
    });
    assert.ok(blocks.ok);
    assert.deepEqual(blocks.body["overlay"], { type: "#Blocks", min: "0", max: "5 minutes", minHue: 0.6666667, maxHue: 0, data: "stone, dirt" });
    assert.equal(JSON.stringify(blocks.body).includes("null"), false);
  });
});

describe("parseImageResult", () => {
  const id = "0123456789abcdef0123456789abcdef";

  test("reads the result of the job", () => {
    assert.deepEqual(parseImageResult({ operation: "image", exportId: id, width: 512, height: 256, regionsDrawn: 3, archiveBytes: 1234, expires: "2030-01-01T00:00:00Z" }), {
      exportId: id,
      width: 512,
      height: 256,
      regionsDrawn: 3,
      archiveBytes: 1234,
      expires: "2030-01-01T00:00:00Z",
    });
  });

  test("anything else is refused", () => {
    assert.equal(parseImageResult(null), null);
    assert.equal(parseImageResult([]), null);
    assert.equal(parseImageResult({}), null);
    assert.equal(parseImageResult({ exportId: "../x" }), null);
    assert.equal(parseImageResult({ exportId: 5 }), null);
  });
});
