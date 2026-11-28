// Pure helpers of the world-writing operations (no DOM, no i18n): request bodies of POST /api/ops/plan per operation,
// the rule for chunk swaps, offset conversion and the slicing of uploads into pieces. Kept free of browser APIs so it
// can be unit-tested with node.

import { buildEditChunkBody, type EditChunkSpec } from "./nbt-model";
import { MAX_SCRIPT_TEXT, usesScriptField } from "./scripts";
import { FULL, MAX_TRANSPORT_BYTES, blockToChunk, encodeSelection, encodedSelectionBytes, entryHas, keyRegionX, keyRegionZ, type Selection } from "./selection";

export type Operation = "delete" | "change" | "defragment" | "swap" | "import" | "edit-chunk";

/** Largest horizontal import offset in chunks and vertical one in sections (ImportOptions on the server). */
export const MAX_OFFSET_CHUNKS = 4_000_000;
export const MAX_OFFSET_SECTIONS = 24;
/** Longest field text the server accepts. */
export const MAX_FIELDS_TEXT = 16 * 1024;
export const MAX_SECTIONS_TEXT = 1024;

/** Longest field text for the request: more room for scripts, which the server only accepts when they are enabled. */
export function maxFieldsText(text: string): number {
  return usesScriptField(text) ? MAX_SCRIPT_TEXT : MAX_FIELDS_TEXT;
}

/** Where the chunks of an operation come from: the map selection, or the result of a filter run kept on the server. */
export type SelectionSource = { kind: "selection"; selection: Selection } | { kind: "filter"; resultId: string };

export interface ChunkPos {
  x: number;
  z: number;
}

export type ImportSource = { kind: "dimension"; dimension: string } | { kind: "upload"; uploadId: string };

export type PlanSpec =
  | { op: "delete"; dimension: string; source: SelectionSource }
  | { op: "change"; dimension: string; source: SelectionSource; fields: string; force: boolean }
  | { op: "defragment"; dimension: string; source: SelectionSource }
  | { op: "swap"; dimension: string; a: ChunkPos; b: ChunkPos }
  | ({ op: "edit-chunk" } & EditChunkSpec)
  | {
      op: "import";
      dimension: string;
      from: ImportSource;
      offsetX: number;
      offsetZ: number;
      offsetY: number;
      overwrite: boolean;
      /** Import only into these chunks of the target, or null for all. */
      targetSelection: Selection | null;
      /** Section ranges text such as "-4:2,5"; blank for all sections. */
      sections: string;
    };

export type PlanBody = { ok: true; body: Record<string, unknown> } | { ok: false; reason: "too_large" | "invalid" };

/** The request fields that carry the selection: the base64 selection, or only the id of a server-side filter result. */
export function selectionFields(source: SelectionSource): { ok: true; fields: Record<string, string> } | { ok: false } {
  if (source.kind === "filter") return { ok: true, fields: { filterResultId: source.resultId } };
  if (encodedSelectionBytes(source.selection) > MAX_TRANSPORT_BYTES) return { ok: false };
  return { ok: true, fields: { selection: encodeSelection(source.selection) } };
}

function isInt(value: number, min: number, max: number): boolean {
  return Number.isInteger(value) && value >= min && value <= max;
}

/** Body of POST /api/ops/plan for an operation. */
export function buildPlanBody(spec: PlanSpec): PlanBody {
  const base: Record<string, unknown> = { type: spec.op, dimension: spec.dimension };
  switch (spec.op) {
    case "delete":
    case "defragment":
    case "change": {
      const part = selectionFields(spec.source);
      if (!part.ok) return { ok: false, reason: "too_large" };
      Object.assign(base, part.fields);
      if (spec.op === "change") {
        if (spec.fields.trim() === "" || spec.fields.length > maxFieldsText(spec.fields)) return { ok: false, reason: "invalid" };
        base["fields"] = spec.fields;
        base["force"] = spec.force;
      }
      return { ok: true, body: base };
    }
    case "swap": {
      const same = spec.a.x === spec.b.x && spec.a.z === spec.b.z;
      for (const n of [spec.a.x, spec.a.z, spec.b.x, spec.b.z]) if (!Number.isInteger(n)) return { ok: false, reason: "invalid" };
      if (same) return { ok: false, reason: "invalid" };
      base["ax"] = spec.a.x;
      base["az"] = spec.a.z;
      base["bx"] = spec.b.x;
      base["bz"] = spec.b.z;
      return { ok: true, body: base };
    }
    case "edit-chunk": {
      const built = buildEditChunkBody(spec);
      return built.ok ? { ok: true, body: built.body } : { ok: false, reason: built.reason };
    }
    case "import": {
      if (!isInt(spec.offsetX, -MAX_OFFSET_CHUNKS, MAX_OFFSET_CHUNKS) || !isInt(spec.offsetZ, -MAX_OFFSET_CHUNKS, MAX_OFFSET_CHUNKS)) return { ok: false, reason: "invalid" };
      if (!isInt(spec.offsetY, -MAX_OFFSET_SECTIONS, MAX_OFFSET_SECTIONS)) return { ok: false, reason: "invalid" };
      // The server prefers sourceUpload when both are sent, so exactly one of the two is ever included.
      if (spec.from.kind === "upload") base["sourceUpload"] = spec.from.uploadId;
      else base["sourceDimension"] = spec.from.dimension;
      base["offsetX"] = spec.offsetX;
      base["offsetZ"] = spec.offsetZ;
      base["offsetY"] = spec.offsetY;
      base["overwrite"] = spec.overwrite;
      if (spec.targetSelection !== null) {
        const part = selectionFields({ kind: "selection", selection: spec.targetSelection });
        if (!part.ok) return { ok: false, reason: "too_large" };
        base["targetSelection"] = part.fields["selection"];
      }
      const sections = spec.sections.trim();
      if (sections.length > MAX_SECTIONS_TEXT) return { ok: false, reason: "invalid" };
      if (sections !== "") base["sections"] = sections;
      return { ok: true, body: base };
    }
  }
}

// ------------------------------------------------------------------ swap

/**
 * The two chunks of a selection that holds exactly two chunks, in ascending order of region and index; null for any
 * other selection. An inverted selection never qualifies (its stored chunks are the excluded ones).
 */
export function swapPair(selection: Selection): [ChunkPos, ChunkPos] | null {
  if (selection.inverted) return null;
  if (selection.counts().chunks !== 2) return null;
  const found: ChunkPos[] = [];
  for (const [key, entry] of selection.sortedStoredEntries()) {
    if (entry === FULL) return null;
    const rx = keyRegionX(key);
    const rz = keyRegionZ(key);
    for (let lz = 0; lz < 32; lz++) {
      for (let lx = 0; lx < 32; lx++) {
        if (entryHas(entry, lx, lz)) found.push({ x: rx * 32 + lx, z: rz * 32 + lz });
      }
    }
  }
  const [a, b] = found;
  return found.length === 2 && a !== undefined && b !== undefined ? [a, b] : null;
}

/** The chunk of a selection that holds exactly one chunk; null for any other (or an inverted) selection. */
export function singleChunk(selection: Selection): ChunkPos | null {
  if (selection.inverted) return null;
  if (selection.counts().chunks !== 1) return null;
  for (const [key, entry] of selection.sortedStoredEntries()) {
    if (entry === FULL) return null;
    const rx = keyRegionX(key);
    const rz = keyRegionZ(key);
    for (let lz = 0; lz < 32; lz++) {
      for (let lx = 0; lx < 32; lx++) {
        if (entryHas(entry, lx, lz)) return { x: rx * 32 + lx, z: rz * 32 + lz };
      }
    }
  }
  return null;
}

// ------------------------------------------------------------------ offsets

/** Chunk offset for a block offset: whole chunks only, floor division (-1 block is -1 chunk). Never returns -0. */
export function blocksToChunks(blocks: number): number {
  return blockToChunk(blocks) + 0;
}

/** Whether a block offset is an exact multiple of 16 (otherwise the conversion rounds). */
export function blocksAreChunkAligned(blocks: number): boolean {
  return Number.isInteger(blocks) && blocks % 16 === 0;
}

/**
 * Reads a whole number from an input's text; null if it is empty, not an integer or outside the range. Plain decimal
 * only (no exponent, no hex), so "1e3" is rejected instead of silently becoming 1000.
 */
export function parseWholeNumber(text: string, min: number, max: number): number | null {
  const trimmed = text.trim();
  if (!/^[+-]?[0-9]{1,12}$/.test(trimmed)) return null;
  const value = Number.parseInt(trimmed, 10) + 0;
  return value >= min && value <= max ? value : null;
}

// ------------------------------------------------------------------ uploads

/** Largest piece the server accepts (UploadApi.PIECE_BYTES); a bigger piece would exceed its request body limit. */
export const MAX_PIECE_BYTES = 3 * 1024 * 1024;

export interface PieceRange {
  offset: number;
  length: number;
}

/** Splits a file of `size` bytes into consecutive pieces of at most `pieceBytes` (capped at MAX_PIECE_BYTES). */
export function pieceRanges(size: number, pieceBytes: number): PieceRange[] {
  const piece = Math.min(Math.floor(pieceBytes), MAX_PIECE_BYTES);
  if (!Number.isInteger(size) || size <= 0 || !Number.isFinite(piece) || piece <= 0) return [];
  const ranges: PieceRange[] = [];
  for (let offset = 0; offset < size; offset += piece) ranges.push({ offset, length: Math.min(piece, size - offset) });
  return ranges;
}

const BASE64_STEP = 0x6000; // multiple of 3, keeps String.fromCharCode argument lists small

/** Standard base64 (with padding) of the bytes, as expected by the upload endpoint. */
export function bytesToBase64(bytes: Uint8Array): string {
  let text = "";
  for (let i = 0; i < bytes.length; i += BASE64_STEP) {
    text += String.fromCharCode(...bytes.subarray(i, Math.min(i + BASE64_STEP, bytes.length)));
  }
  return btoa(text);
}

// ------------------------------------------------------------------ execute

/** When a confirmed plan runs: now (maintenance mode, players are disconnected) or at the next server start. */
export type ExecuteMode = "now" | "restart";

/**
 * Body of POST /api/ops/execute. `mode` is only sent for "restart", so the request of an immediate write stays exactly
 * what it was before the choice existed.
 */
export function executeBody(planId: string, password: string, totp: string, mode: ExecuteMode): Record<string, unknown> {
  const body: Record<string, unknown> = { planId, backupConfirmed: true, password, totp };
  if (mode === "restart") body["mode"] = "restart";
  return body;
}

/** Whether a planned operation can wait for the next server start (an upload used as import source cannot). */
export function restartSupported(spec: PlanSpec): boolean {
  return !(spec.op === "import" && spec.from.kind === "upload");
}
