// Reader and writer for selection CSV files in the MCA Selector format (same rules as core.selection.SelectionCsv):
// UTF-8, ";" as separator, optional first line "inverted", "rx;rz" for a whole region, "rx;rz;cx;cz" for one chunk
// with absolute chunk coordinates. The files describe the stored sets, so the inverted flag round-trips exactly.
// No DOM and no i18n here: errors are reported as a code plus a line number and translated by the UI.

import {
  CHUNK_MAX,
  CHUNK_MIN,
  FULL,
  REGION_LIMIT,
  Selection,
  keyRegionX,
  keyRegionZ,
} from "./selection";

export interface CsvLimits {
  maxBytes: number;
  maxLines: number;
  maxLineLength: number;
  maxRegions: number;
}

export const DEFAULT_CSV_LIMITS: CsvLimits = {
  maxBytes: 16 * 1024 * 1024,
  maxLines: 1_000_000,
  maxLineLength: 128,
  maxRegions: 100_000,
};

export type CsvErrorCode =
  | "too_large"
  | "invalid_utf8"
  | "bom"
  | "too_many_lines"
  | "line_too_long"
  | "field_count"
  | "not_integer"
  | "integer_range"
  | "region_out_of_world"
  | "chunk_not_in_region"
  | "chunk_out_of_world"
  | "too_many_regions";

/** line is 1-based; 0 means the error is not tied to a line (file too large, invalid UTF-8). */
export interface CsvError {
  code: CsvErrorCode;
  line: number;
}

export type CsvResult = { ok: true; selection: Selection } | { ok: false; error: CsvError };

const MAX_INT_CHARS = 11;

function fail(code: CsvErrorCode, line: number): CsvResult {
  return { ok: false, error: { code, line } };
}

/** Strict decimal parser: optional "-", then ASCII digits only, must fit into an int32. */
function parseInteger(text: string): number | CsvErrorCode {
  const start = text.startsWith("-") ? 1 : 0;
  if (text.length === start || text.length > MAX_INT_CHARS) return "not_integer";
  for (let i = start; i < text.length; i++) {
    const c = text.charCodeAt(i);
    if (c < 48 || c > 57) return "not_integer";
  }
  const value = Number(text);
  if (value < -2147483648 || value > 2147483647) return "integer_range";
  return value === 0 ? 0 : value; // normalises "-0"
}

function utf8Length(text: string): number {
  return new TextEncoder().encode(text).length;
}

/** Parses CSV text. Line terminators \n, \r and \r\n are accepted; empty lines are skipped. */
export function parseSelectionCsv(text: string, limits: CsvLimits = DEFAULT_CSV_LIMITS): CsvResult {
  // Every UTF-16 unit takes at most 3 bytes in UTF-8, so short strings cannot exceed the limit.
  if (text.length * 3 > limits.maxBytes && utf8Length(text) > limits.maxBytes) return fail("too_large", 0);
  const selection = new Selection();
  let inverted = false;
  let lineNumber = 0;
  let pos = 0;
  const length = text.length;
  while (pos < length) {
    let end = pos;
    while (end < length) {
      const c = text.charCodeAt(end);
      if (c === 10 || c === 13) break;
      end++;
    }
    lineNumber++;
    const raw = text.slice(pos, end);
    // \r\n counts as one terminator.
    pos = end < length && text.charCodeAt(end) === 13 && text.charCodeAt(end + 1) === 10 ? end + 2 : end + 1;
    if (raw.length > limits.maxLineLength) return fail("line_too_long", lineNumber);
    if (lineNumber > limits.maxLines) return fail("too_many_lines", lineNumber);
    if (raw.charCodeAt(0) === 0xfeff) return fail("bom", lineNumber);
    const line = raw.trim();
    if (line.length === 0) continue;
    if (lineNumber === 1 && line === "inverted") {
      inverted = true;
      continue;
    }
    const error = parseLine(selection, line);
    if (error !== null) return fail(error, lineNumber);
    if (selection.storedRegionCount > limits.maxRegions) return fail("too_many_regions", lineNumber);
  }
  // The lines describe the stored sets, so the flag is applied last.
  selection.setInverted(inverted);
  return { ok: true, selection };
}

function parseLine(selection: Selection, line: string): CsvErrorCode | null {
  const fields = line.split(";");
  if (fields.length !== 2 && fields.length !== 4) return "field_count";
  const rx = parseInteger(fields[0] ?? "");
  if (typeof rx === "string") return rx;
  const rz = parseInteger(fields[1] ?? "");
  if (typeof rz === "string") return rz;
  if (Math.abs(rx) > REGION_LIMIT || Math.abs(rz) > REGION_LIMIT) return "region_out_of_world";
  if (fields.length === 2) {
    selection.selectRegions(rx, rz, rx, rz, true);
    return null;
  }
  const cx = parseInteger(fields[2] ?? "");
  if (typeof cx === "string") return cx;
  const cz = parseInteger(fields[3] ?? "");
  if (typeof cz === "string") return cz;
  if (cx >> 5 !== rx || cz >> 5 !== rz) return "chunk_not_in_region";
  if (cx < CHUNK_MIN || cx > CHUNK_MAX || cz < CHUNK_MIN || cz > CHUNK_MAX) return "chunk_out_of_world";
  selection.selectChunks(cx, cz, cx, cz, true);
  return null;
}

/** Reads a File: size pre-check, strict UTF-8 decoding, then parse. */
export async function readSelectionCsvFile(file: File, limits: CsvLimits = DEFAULT_CSV_LIMITS): Promise<CsvResult> {
  if (file.size > limits.maxBytes) return fail("too_large", 0);
  const buffer = await file.arrayBuffer();
  let text: string;
  try {
    // ignoreBOM keeps a BOM in the text so the parser can report it instead of silently dropping it.
    text = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(buffer);
  } catch {
    return fail("invalid_utf8", 0);
  }
  return parseSelectionCsv(text, limits);
}

/** The selection as CSV text: regions sorted by (x, z), chunks by local index, lines end with \n. */
export function writeSelectionCsv(selection: Selection): string {
  const lines: string[] = [];
  if (selection.inverted) lines.push("inverted");
  for (const [key, entry] of selection.sortedStoredEntries()) {
    const rx = keyRegionX(key);
    const rz = keyRegionZ(key);
    if (entry === FULL) {
      lines.push(rx + ";" + rz);
      continue;
    }
    for (let lz = 0; lz < 32; lz++) {
      const w = entry[lz] ?? 0;
      if (w === 0) continue;
      for (let lx = 0; lx < 32; lx++) {
        if (((w >>> lx) & 1) === 1) lines.push(rx + ";" + rz + ";" + (rx * 32 + lx) + ";" + (rz * 32 + lz));
      }
    }
  }
  return lines.length === 0 ? "" : lines.join("\n") + "\n";
}
