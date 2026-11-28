// Overlay definitions (MCA Selector "Overlays"): the data model, validation, the colour formula, the request parameters
// of the overlay endpoints and reading/writing of MCA Selector's overlays.json. Pure data code without DOM or i18n, so it
// can be unit-tested with node. It mirrors the Java classes in core/.../overlay (OverlayBounds, Overlay, PathSpec,
// OverlayColors, OverlayJson); the server re-parses every definition it receives, this module only decides what is worth
// sending and what the legend and tooltips show.

// ------------------------------------------------------------------ types

export type OverlayTypeName =
  | "INHABITED_TIME"
  | "TIMESTAMP"
  | "LAST_UPDATE"
  | "ENTITY_AMOUNT"
  | "TILE_ENTITY_AMOUNT"
  | "DATA_VERSION"
  | "AVERAGE_HEIGHT"
  | "BLOCK_AMOUNT"
  | "PATH";

export type BoundKind = "number" | "duration" | "date";
export type DataKind = "none" | "blocks" | "path";

export interface OverlayTypeInfo {
  /** Constant name as written to overlays.json. */
  name: OverlayTypeName;
  /** Name shown to users and sent to the server. */
  display: string;
  /** Bounds besides plain integers: durations (ticks), dates (epoch seconds) or only integers. */
  bounds: BoundKind;
  /** Lower and upper bound must not be negative. */
  nonNegative: boolean;
  data: DataKind;
}

/** In the order of MCA Selector's OverlayType enum (without the script type, which is never supported). */
export const OVERLAY_TYPES: readonly OverlayTypeInfo[] = [
  { name: "INHABITED_TIME", display: "InhabitedTime", bounds: "duration", nonNegative: false, data: "none" },
  { name: "TIMESTAMP", display: "Timestamp", bounds: "date", nonNegative: false, data: "none" },
  { name: "LAST_UPDATE", display: "LastUpdate", bounds: "duration", nonNegative: false, data: "none" },
  { name: "ENTITY_AMOUNT", display: "#Entities", bounds: "number", nonNegative: true, data: "none" },
  { name: "TILE_ENTITY_AMOUNT", display: "#TileEntities", bounds: "number", nonNegative: true, data: "none" },
  { name: "DATA_VERSION", display: "DataVersion", bounds: "number", nonNegative: true, data: "none" },
  { name: "AVERAGE_HEIGHT", display: "AverageHeight", bounds: "number", nonNegative: false, data: "none" },
  { name: "BLOCK_AMOUNT", display: "#Blocks", bounds: "number", nonNegative: true, data: "blocks" },
  { name: "PATH", display: "Path", bounds: "number", nonNegative: false, data: "path" },
];

export function typeInfo(name: OverlayTypeName): OverlayTypeInfo {
  const found = OVERLAY_TYPES.find((type) => type.name === name);
  if (found === undefined) throw new Error("unknown overlay type " + name);
  return found;
}

export function typeByConstantName(name: string): OverlayTypeInfo | null {
  return OVERLAY_TYPES.find((type) => type.name === name) ?? null;
}

/** One overlay as the user edits it. Numeric bounds are derived from the raw texts (see validateDef). */
export interface OverlayDef {
  /** Local identity (not part of overlays.json). */
  id: string;
  type: OverlayTypeName;
  active: boolean;
  rawMin: string;
  rawMax: string;
  /** Hue (0 to 1) of the lowest value. */
  minHue: number;
  /** Hue of the highest value. */
  maxHue: number;
  /** Block names for #Blocks, NBT path for Path, otherwise empty. */
  rawData: string;
}

/** Default hue of the lowest value (blue) as a Java float prints it, and of the highest (red). */
export const DEFAULT_MIN_HUE = 0.6666667;
export const DEFAULT_MAX_HUE = 0;

export const MAX_BOUND_TEXT = 256;
export const MAX_RAW_DATA = 4096;
export const MAX_DATA_ENTRIES = 256;
export const MAX_DATA_ENTRY_LENGTH = 256;
export const MAX_OVERLAYS = 256;
export const MAX_JSON_CHARS = 1 << 20;

let idCounter = 0;

export function newOverlayId(): string {
  idCounter++;
  return "ov" + Date.now().toString(36) + idCounter.toString(36) + Math.random().toString(36).slice(2, 6);
}

export function defaultDef(type: OverlayTypeName): OverlayDef {
  const info = typeInfo(type);
  return {
    id: newOverlayId(),
    type,
    active: false,
    rawMin: info.bounds === "date" ? "2020-01-01" : "0",
    rawMax: defaultMax(info.name),
    minHue: DEFAULT_MIN_HUE,
    maxHue: DEFAULT_MAX_HUE,
    rawData: info.data === "blocks" ? "stone" : info.data === "path" ? "region/DataVersion" : "",
  };
}

function defaultMax(type: OverlayTypeName): string {
  switch (type) {
    case "INHABITED_TIME":
      return "1 hour";
    case "LAST_UPDATE":
      return "1 day";
    case "TIMESTAMP":
      return "2030-01-01";
    case "ENTITY_AMOUNT":
    case "TILE_ENTITY_AMOUNT":
      return "100";
    case "DATA_VERSION":
      return "5000";
    case "AVERAGE_HEIGHT":
      return "320";
    case "BLOCK_AMOUNT":
      return "4096";
    case "PATH":
      return "100";
  }
}

// ------------------------------------------------------------------ errors

export type ErrorCode =
  | "bound_empty"
  | "bound_too_long"
  | "bound_negative"
  | "bound_invalid"
  | "bound_unit"
  | "bound_range"
  | "order"
  | "blocks_empty"
  | "blocks_invalid"
  | "blocks_too_many"
  | "data_too_long"
  | "path_invalid"
  | "hue_range";

export type ErrorField = "min" | "max" | "data" | "hue";

export interface DefError {
  field: ErrorField;
  code: ErrorCode;
  /** The offending token (unit, block name) or the technical reason (path); not translated. */
  detail?: string;
}

class FormatError extends Error {
  constructor(
    readonly code: ErrorCode,
    readonly detail?: string,
  ) {
    super(code);
  }
}

// ------------------------------------------------------------------ bounds

/** Converts a local date and time (month 1 to 12) to epoch seconds in some time zone; null if out of range. */
export type EpochConverter = (year: number, month: number, day: number, hour: number, minute: number, second: number) => number | null;

const INT_MIN = -2147483648;
const INT_MAX = 2147483647;
const MAX_DURATION_SECONDS = Math.floor(INT_MAX / 20);
const UNIT_SECONDS: Record<string, number> = {
  y: 31_536_000,
  year: 31_536_000,
  years: 31_536_000,
  month: 2_592_000,
  months: 2_592_000,
  d: 86_400,
  day: 86_400,
  days: 86_400,
  h: 3_600,
  hour: 3_600,
  hours: 3_600,
  min: 60,
  mins: 60,
  minute: 60,
  minutes: 60,
  s: 1,
  sec: 1,
  secs: 1,
  second: 1,
  seconds: 1,
};

function parseDurationSeconds(text: string): number {
  const element = /\s*(\d+)\W*([A-Za-z]+)/y;
  let total = 0n;
  let end = 0;
  let any = false;
  for (;;) {
    element.lastIndex = end;
    const m = element.exec(text);
    if (m === null) break;
    const unit = UNIT_SECONDS[(m[2] ?? "").toLowerCase()];
    if (unit === undefined) throw new FormatError("bound_unit", m[2] ?? "");
    total += BigInt(m[1] ?? "0") * BigInt(unit);
    if (total > BigInt(MAX_DURATION_SECONDS)) throw new FormatError("bound_range");
    end = element.lastIndex;
    any = true;
  }
  if (!any) throw new FormatError("bound_invalid", text);
  if (text.slice(end).trim() !== "") throw new FormatError("bound_invalid", text.slice(end).trim());
  return Number(total);
}

function daysInMonth(year: number, month: number): number {
  if (month === 2) return year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0) ? 29 : 28;
  return [4, 6, 9, 11].includes(month) ? 30 : 31;
}

function parseTimestamp(text: string, epoch: EpochConverter): number {
  const m = /^(\d{4})-(\d{2})-(\d{2})(?: (?:(\d{2}))?(?::(\d{2}))?(?::(\d{2}))?)?$/.exec(text);
  if (m === null) throw new FormatError("bound_invalid", text);
  const num = (value: string | undefined): number => (value === undefined ? 0 : Number.parseInt(value, 10));
  const [year, month, day, hour, minute, second] = [num(m[1]), num(m[2]), num(m[3]), num(m[4]), num(m[5]), num(m[6])];
  if (month < 1 || month > 12 || day < 1 || day > daysInMonth(year, month) || hour > 23 || minute > 59 || second > 59) {
    throw new FormatError("bound_invalid", text);
  }
  const seconds = epoch(year, month, day, hour, minute, second);
  if (seconds === null || seconds < INT_MIN || seconds > INT_MAX) throw new FormatError("bound_range");
  return seconds;
}

function parseBoundUnchecked(type: OverlayTypeInfo, raw: string, epoch: EpochConverter): number {
  if (raw.trim() === "") throw new FormatError("bound_empty");
  if (raw.length > MAX_BOUND_TEXT) throw new FormatError("bound_too_long");
  const text = raw.trim();
  if (/^[+-]?\d+$/.test(text)) {
    const value = Number(text);
    if (value >= INT_MIN && value <= INT_MAX) {
      if (type.nonNegative && value < 0) throw new FormatError("bound_negative");
      return value + 0;
    }
    // Out of range for an int: the original tries the forms of the type next.
  }
  if (type.bounds === "duration") return parseDurationSeconds(text) * 20;
  if (type.bounds === "date") return parseTimestamp(text, epoch);
  throw new FormatError("bound_invalid", text);
}

export type BoundResult = { ok: true; value: number } | { ok: false; error: { code: ErrorCode; detail?: string } };

/** One bound: an integer, for InhabitedTime and LastUpdate also a duration (ticks), for Timestamp a date. */
export function parseBound(type: OverlayTypeName, raw: string, epoch: EpochConverter): BoundResult {
  try {
    return { ok: true, value: parseBoundUnchecked(typeInfo(type), raw, epoch) };
  } catch (e) {
    if (e instanceof FormatError) return { ok: false, error: e.detail === undefined ? { code: e.code } : { code: e.code, detail: e.detail } };
    throw e;
  }
}

// ------------------------------------------------------------------ zone conversion

/** Epoch seconds for local times in the given IANA zone (UTC if undefined or unknown), like java.time.ZonedDateTime.of. */
export function zoneConverter(zone: string | undefined): EpochConverter {
  const wall = (y: number, mo: number, d: number, h: number, mi: number, s: number): number => {
    const date = new Date(0);
    date.setUTCFullYear(y, mo - 1, d);
    date.setUTCHours(h, mi, s, 0);
    return date.getTime();
  };
  let format: Intl.DateTimeFormat | null = null;
  if (zone !== undefined) {
    try {
      format = new Intl.DateTimeFormat("en-US", {
        timeZone: zone,
        hourCycle: "h23",
        year: "numeric",
        month: "numeric",
        day: "numeric",
        hour: "numeric",
        minute: "numeric",
        second: "numeric",
      });
    } catch {
      format = null;
    }
  }
  const offsetAt = (ms: number): number => {
    if (format === null) return 0;
    const fields: Record<string, number> = {};
    for (const part of format.formatToParts(new Date(ms))) fields[part.type] = Number.parseInt(part.value, 10);
    const local = wall(fields["year"] ?? 1970, fields["month"] ?? 1, fields["day"] ?? 1, (fields["hour"] ?? 0) % 24, fields["minute"] ?? 0, fields["second"] ?? 0);
    return local - Math.floor(ms / 1000) * 1000;
  };
  return (year, month, day, hour, minute, second) => {
    const guess = wall(year, month, day, hour, minute, second);
    if (Number.isNaN(guess)) return null;
    if (format === null) return guess / 1000;
    // The offsets in force a day before and after bracket any transition near the wanted local time.
    const offsets = [...new Set([offsetAt(guess - 86_400_000), offsetAt(guess + 86_400_000)])];
    const candidates = offsets.map((offset) => guess - offset).filter((t) => offsetAt(t) === guess - t);
    // Overlap: the earlier instant. Gap: the local time does not exist, java shifts it forward by the length of the gap.
    const instant = candidates.length > 0 ? Math.min(...candidates) : guess - Math.min(...offsets);
    return instant / 1000;
  };
}

/** The browser's time zone, or undefined if it cannot be determined. */
export function browserZone(): string | undefined {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || undefined;
  } catch {
    return undefined;
  }
}

// ------------------------------------------------------------------ block names

const BLOCK_NAME = /^[a-z0-9_.-]+(?::[a-z0-9_./-]+)?$/;

function hasControl(text: string): boolean {
  for (let i = 0; i < text.length; i++) {
    const c = text.charCodeAt(i);
    if (c < 0x20 || (c >= 0x7f && c <= 0x9f)) return true;
  }
  return false;
}

function checkedNames(names: string[]): string[] {
  if (names.length > MAX_DATA_ENTRIES) throw new FormatError("blocks_too_many");
  for (const name of names) {
    if (name === "" || name.length > MAX_DATA_ENTRY_LENGTH || hasControl(name)) throw new FormatError("blocks_invalid", name.slice(0, 40));
  }
  return names;
}

/** Comma separated block ids: "stone" becomes minecraft:stone, 'quoted' names are kept as they are. */
function parseBlockNamesUnchecked(raw: string): string[] {
  if (raw.length > MAX_RAW_DATA) throw new FormatError("data_too_long");
  const names: string[] = [];
  for (const part of raw.split(",")) {
    const token = part.trim();
    if (token === "") {
      if (raw.trim() === "") break;
      throw new FormatError("blocks_invalid", "");
    }
    if (token.length >= 2 && token.startsWith("'") && token.endsWith("'")) {
      names.push(token.slice(1, -1));
    } else if (BLOCK_NAME.test(token)) {
      names.push(token.includes(":") ? token : "minecraft:" + token);
    } else {
      throw new FormatError("blocks_invalid", token);
    }
    if (names.length > MAX_DATA_ENTRIES) throw new FormatError("blocks_too_many");
  }
  if (names.length === 0) throw new FormatError("blocks_empty");
  return checkedNames(names);
}

export type NamesResult = { ok: true; names: string[] } | { ok: false; error: { code: ErrorCode; detail?: string } };

export function parseBlockNames(raw: string): NamesResult {
  try {
    return { ok: true, names: parseBlockNamesUnchecked(raw) };
  } catch (e) {
    if (e instanceof FormatError) return { ok: false, error: e.detail === undefined ? { code: e.code } : { code: e.code, detail: e.detail } };
    throw e;
  }
}

/** Text for a list of block names, quoting what the plain syntax cannot hold. */
export function blockNamesText(names: readonly string[]): string {
  return names.map((name) => (BLOCK_NAME.test(name) ? name : "'" + name + "'")).join(", ");
}

// ------------------------------------------------------------------ NBT path

export type PathNode = { kind: "name"; name: string } | { kind: "index"; index: number };

export interface PathSpec {
  /** region, poi or entities. */
  root: string;
  nodes: PathNode[];
  size: boolean;
}

const PATH_ROOTS = ["region", "poi", "entities"];
const MAX_PATH_TEXT = 1024;
const MAX_PATH_NODES = 32;
const MAX_PATH_NAME = 256;
const MAX_INDEX_DIGITS = 9;
const SIZE_SUFFIX = ".size";

function pathNode(element: string): PathNode {
  if (element === "") throw new FormatError("path_invalid", "empty path element");
  if (element.length >= 3 && element.startsWith("[") && element.endsWith("]")) {
    const digits = element.slice(1, -1);
    if (/^\d+$/.test(digits)) {
      if (digits.length > MAX_INDEX_DIGITS) throw new FormatError("path_invalid", "list index has more than " + MAX_INDEX_DIGITS + " digits");
      return { kind: "index", index: Number.parseInt(digits, 10) };
    }
  }
  return { kind: "name", name: element };
}

function checkSpec(spec: PathSpec): PathSpec {
  if (!PATH_ROOTS.includes(spec.root)) throw new FormatError("path_invalid", "path must start with region, poi or entities");
  if (spec.nodes.length === 0) throw new FormatError("path_invalid", "path needs at least one element after the chunk part");
  if (spec.nodes.length > MAX_PATH_NODES) throw new FormatError("path_invalid", "path has more than " + MAX_PATH_NODES + " elements");
  for (const node of spec.nodes) {
    if (node.kind === "name" && (node.name === "" || node.name.length > MAX_PATH_NAME)) {
      throw new FormatError("path_invalid", "path element is empty or longer than " + MAX_PATH_NAME);
    }
  }
  return spec;
}

function splitPath(raw: string): string[] {
  const result: string[] = [];
  let current = "";
  for (let i = 0; i < raw.length; i++) {
    const c = raw.charAt(i);
    if (c === "\\") {
      const next = raw.charAt(i + 1);
      if (next !== "/" && next !== "\\") throw new FormatError("path_invalid", "invalid escape sequence at position " + i);
      current += next;
      i++;
    } else if (c === "/") {
      result.push(current);
      current = "";
    } else {
      current += c;
    }
    if (current.length > MAX_PATH_NAME + SIZE_SUFFIX.length) throw new FormatError("path_invalid", "path element is longer than " + MAX_PATH_NAME);
  }
  result.push(current);
  if (result.some((element) => element === "")) throw new FormatError("path_invalid", "empty path element");
  return result;
}

/** "region/sections/[0]/Y" with an optional ".size" at the end; "/" and "\" inside a name are escaped with "\". */
function parsePathUnchecked(raw: string): PathSpec {
  if (raw === "") throw new FormatError("path_invalid", "path is empty");
  if (raw.length > MAX_PATH_TEXT) throw new FormatError("data_too_long");
  const elements = splitPath(raw);
  if (elements.length < 2) throw new FormatError("path_invalid", "path needs a chunk part and at least one element");
  if (elements.length - 1 > MAX_PATH_NODES) throw new FormatError("path_invalid", "path has more than " + MAX_PATH_NODES + " elements");
  let size = false;
  const last = elements[elements.length - 1] ?? "";
  if (last.endsWith(SIZE_SUFFIX)) {
    size = true;
    elements[elements.length - 1] = last.slice(0, last.length - SIZE_SUFFIX.length);
  }
  return checkSpec({ root: elements[0] ?? "", nodes: elements.slice(1).map(pathNode), size });
}

export type PathResult = { ok: true; spec: PathSpec } | { ok: false; error: { code: ErrorCode; detail?: string } };

function wrapPath(build: () => PathSpec): PathResult {
  try {
    return { ok: true, spec: build() };
  } catch (e) {
    if (e instanceof FormatError) return { ok: false, error: e.detail === undefined ? { code: e.code } : { code: e.code, detail: e.detail } };
    throw e;
  }
}

export function parsePath(raw: string): PathResult {
  return wrapPath(() => parsePathUnchecked(raw));
}

/** From the members path/root/size of overlays.json; every node text is a name or "[n]". */
export function pathFromParts(root: string, nodeTexts: readonly string[], size: boolean): PathResult {
  return wrapPath(() => {
    if (nodeTexts.length > MAX_PATH_NODES) throw new FormatError("path_invalid", "path has more than " + MAX_PATH_NODES + " elements");
    return checkSpec({ root, nodes: nodeTexts.map(pathNode), size });
  });
}

function nodeText(node: PathNode): string {
  return node.kind === "name" ? node.name : "[" + node.index + "]";
}

/** The elements as MCA Selector keeps them in "multiValues": chunk part, nodes, the last with ".size" if wanted. */
export function pathElements(spec: PathSpec): string[] {
  const result = [spec.root, ...spec.nodes.map(nodeText)];
  if (spec.size) result[result.length - 1] = (result[result.length - 1] ?? "") + SIZE_SUFFIX;
  return result;
}

/** The path as text that parsePath reads back to an equal path. */
export function formatPath(spec: PathSpec): string {
  let text = spec.root;
  for (const node of spec.nodes) {
    text += "/" + (node.kind === "name" ? node.name.replace(/[\\/]/g, (c) => "\\" + c) : nodeText(node));
  }
  return spec.size ? text + SIZE_SUFFIX : text;
}

// ------------------------------------------------------------------ validation

export interface ResolvedOverlay {
  min: number;
  max: number;
  /** Canonical block names of a #Blocks overlay. */
  names: string[];
  /** Parsed path of a Path overlay. */
  path: PathSpec | null;
}

export type Validation = { ok: true; value: ResolvedOverlay } | { ok: false; errors: DefError[] };

function hueOk(hue: number): boolean {
  return Number.isFinite(hue) && hue >= 0 && hue <= 1;
}

/**
 * Whether a definition can be used: both bounds parse and min < max, the data text parses for its type, and the hues
 * are within 0 to 1 (the overlay endpoints refuse other values). An invalid definition is never sent to the server.
 */
export function validateDef(def: OverlayDef, epoch: EpochConverter): Validation {
  const info = typeInfo(def.type);
  const errors: DefError[] = [];
  const min = parseBound(def.type, def.rawMin, epoch);
  const max = parseBound(def.type, def.rawMax, epoch);
  if (!min.ok) errors.push({ field: "min", ...min.error });
  if (!max.ok) errors.push({ field: "max", ...max.error });
  if (min.ok && max.ok && min.value >= max.value) errors.push({ field: "max", code: "order" });
  let names: string[] = [];
  let path: PathSpec | null = null;
  if (info.data === "blocks") {
    const parsed = parseBlockNames(def.rawData);
    if (parsed.ok) names = parsed.names;
    else errors.push({ field: "data", ...parsed.error });
  } else if (info.data === "path") {
    const parsed = parsePath(def.rawData);
    if (parsed.ok) path = parsed.spec;
    else errors.push({ field: "data", ...parsed.error });
  }
  if (!hueOk(def.minHue) || !hueOk(def.maxHue)) errors.push({ field: "hue", code: "hue_range" });
  if (errors.length > 0 || !min.ok || !max.ok) return { ok: false, errors };
  return { ok: true, value: { min: min.value, max: max.value, names, path } };
}

// ------------------------------------------------------------------ request parameters

/** Overlay part of the query of GET /api/overlay and /api/overlay/values, and of the body of POST /api/image-export. */
export type OverlayParams = Record<string, string>;

/**
 * Parameters for a definition that passed validateDef: type (display name), the bound texts as entered, hues, the data
 * text for #Blocks and Path, and the time zone in which dates are read. Absent values are left out, never null.
 */
export function overlayParams(def: OverlayDef, zone: string | undefined): OverlayParams {
  const info = typeInfo(def.type);
  const params: OverlayParams = {
    type: info.display,
    min: def.rawMin,
    max: def.rawMax,
    minHue: String(def.minHue),
    maxHue: String(def.maxHue),
  };
  if (info.data !== "none") params["data"] = def.rawData;
  if (zone !== undefined && info.bounds === "date") params["zone"] = zone;
  return params;
}

/** Stable text of a parameter set; identical definitions give identical keys (cache keys, change detection). */
export function paramsKey(params: OverlayParams): string {
  return Object.keys(params)
    .sort()
    .map((key) => key + "=" + (params[key] ?? ""))
    .join("\u0001");
}

// ------------------------------------------------------------------ colours

const f32 = Math.fround;

/**
 * java.awt.Color.HSBtoRGB(hue, 1, 1) with the same float arithmetic (every intermediate rounded to 32 bits), so colours
 * are identical to the ones the server draws. Returns 0xRRGGBB.
 */
export function hsbToRgb(hueIn: number): number {
  const hue = f32(hueIn);
  const h = f32(f32(hue - Math.floor(hue)) * 6);
  const fraction = f32(h - Math.floor(h));
  const q = f32(1 - fraction);
  const t = f32(1 - f32(1 - fraction));
  const channel = (x: number): number => Math.trunc(f32(f32(x * 255) + 0.5));
  let r: number;
  let g: number;
  let b: number;
  switch (Math.trunc(h)) {
    case 0:
      [r, g, b] = [255, channel(t), 0];
      break;
    case 1:
      [r, g, b] = [channel(q), 255, 0];
      break;
    case 2:
      [r, g, b] = [0, 255, channel(t)];
      break;
    case 3:
      [r, g, b] = [0, channel(q), 255];
      break;
    case 4:
      [r, g, b] = [channel(t), 0, 255];
      break;
    default:
      [r, g, b] = [255, 0, channel(q)];
      break;
  }
  return (r << 16) | (g << 8) | b;
}

/** Hue between minHue and maxHue at a share (0 to 1) of the way, as the server interpolates it. */
export function hueAt(minHue: number, maxHue: number, percent: number): number {
  return f32(f32(minHue) + f32(f32(percent) * f32(f32(maxHue) - f32(minHue))));
}

/** The colour of a value (a 64-bit decimal string or number) between min and max; 0xRRGGBB. */
export function overlayColor(value: bigint | number, min: number, max: number, minHue: number, maxHue: number): number {
  const v = typeof value === "bigint" ? value : BigInt(Math.trunc(value));
  if (v <= BigInt(min)) return hsbToRgb(minHue);
  if (v >= BigInt(max)) return hsbToRgb(maxHue);
  const percent = f32(f32(Number(v - BigInt(min))) / f32(Number(BigInt(max) - BigInt(min))));
  return hsbToRgb(hueAt(minHue, maxHue, percent));
}

/** "#rrggbb" of a 0xRRGGBB colour. */
export function rgbToHex(rgb: number): string {
  return "#" + (rgb & 0xffffff).toString(16).padStart(6, "0");
}

/** The hue (0 to 1) of "#rrggbb", as java.awt.Color.RGBtoHSB computes it; null if the text is not a colour. */
export function hexToHue(hex: string): number | null {
  const m = /^#([0-9a-fA-F]{2})([0-9a-fA-F]{2})([0-9a-fA-F]{2})$/.exec(hex);
  if (m === null) return null;
  const r = Number.parseInt(m[1] ?? "0", 16);
  const g = Number.parseInt(m[2] ?? "0", 16);
  const b = Number.parseInt(m[3] ?? "0", 16);
  const max = Math.max(r, g, b);
  const min = Math.min(r, g, b);
  if (max === min) return 0;
  const span = max - min;
  const redc = (max - r) / span;
  const greenc = (max - g) / span;
  const bluec = (max - b) / span;
  let hue: number;
  if (r === max) hue = bluec - greenc;
  else if (g === max) hue = 2 + redc - bluec;
  else hue = 4 + greenc - redc;
  hue /= 6;
  if (hue < 0) hue += 1;
  return f32(hue);
}

/** A hue as it is stored: seven digits, like a Java float prints. */
export function roundHue(hue: number): number {
  return Number(f32(hue).toPrecision(7));
}

// ------------------------------------------------------------------ value display

/** "1 d 2 h 3 min 4 s" for a number of ticks (20 per second); the sign is kept. */
export function formatTicks(ticks: bigint): string {
  const negative = ticks < 0n;
  let seconds = (negative ? -ticks : ticks) / 20n;
  const parts: string[] = [];
  const days = seconds / 86_400n;
  seconds -= days * 86_400n;
  const hours = seconds / 3_600n;
  seconds -= hours * 3_600n;
  const minutes = seconds / 60n;
  seconds -= minutes * 60n;
  if (days > 0n) parts.push(days + " d");
  if (hours > 0n) parts.push(hours + " h");
  if (minutes > 0n) parts.push(minutes + " min");
  if (seconds > 0n || parts.length === 0) parts.push(seconds + " s");
  return (negative ? "-" : "") + parts.join(" ");
}

/** Decimal text of a value with thousands separators of the locale. */
export function formatCount(text: string, locale: string): string {
  try {
    return BigInt(text).toLocaleString(locale);
  } catch {
    return text;
  }
}

/** Text of an overlay value (decimal string from the server) for a tooltip. */
export function formatOverlayValue(type: OverlayTypeName, text: string, locale: string): string {
  let value: bigint;
  try {
    value = BigInt(text);
  } catch {
    return text;
  }
  switch (type) {
    case "INHABITED_TIME":
    case "LAST_UPDATE":
      return formatTicks(value) + " (" + value.toLocaleString(locale) + " ticks)";
    case "TIMESTAMP": {
      const date = new Date(Number(value) * 1000);
      return Number.isNaN(date.getTime()) ? text : date.toLocaleString(locale);
    }
    default:
      return value.toLocaleString(locale);
  }
}

/** Legend text of a bound as the user entered it, or the number if the text is empty. */
export function boundLabel(raw: string): string {
  const text = raw.trim();
  return text.length > 24 ? text.slice(0, 23) + "…" : text;
}

// ------------------------------------------------------------------ cycling (keys N and O)

/** Id of the first usable overlay of the next type that has one (wraps around); the active one if it is the only type. */
export function nextTypeId(defs: readonly OverlayDef[], activeId: string | null, usable: (def: OverlayDef) => boolean): string | null {
  const candidates = defs.filter(usable);
  if (candidates.length === 0) return null;
  const active = candidates.find((def) => def.id === activeId);
  if (active === undefined) return candidates[0]?.id ?? null;
  const order = OVERLAY_TYPES.map((type) => type.name);
  const present = order.filter((name) => candidates.some((def) => def.type === name));
  const index = present.indexOf(active.type);
  const nextType = present[(index + 1) % present.length];
  return candidates.find((def) => def.type === nextType)?.id ?? active.id;
}

/** Id of the next usable overlay of the same type as the active one (list order, wraps around). */
export function nextSameTypeId(defs: readonly OverlayDef[], activeId: string | null, usable: (def: OverlayDef) => boolean): string | null {
  const candidates = defs.filter(usable);
  if (candidates.length === 0) return null;
  const active = candidates.find((def) => def.id === activeId);
  if (active === undefined) return candidates[0]?.id ?? null;
  const same = candidates.filter((def) => def.type === active.type);
  const index = same.findIndex((def) => def.id === active.id);
  return same[(index + 1) % same.length]?.id ?? active.id;
}

// ------------------------------------------------------------------ overlays.json

export type ImportErrorCode = "too_large" | "invalid_json" | "not_array" | "too_many" | "entry";

export type ImportEntryProblem =
  | "not_object"
  | "type_missing"
  | "type_invalid"
  | "member_string"
  | "member_bool"
  | "member_int"
  | "member_number"
  | "member_array"
  | "member_strings"
  | "text_too_long"
  | "too_many_values"
  | "data_invalid";

export type ImportError =
  | { code: "too_large" | "invalid_json" | "not_array" | "too_many" }
  | { code: "entry"; entry: number; problem: ImportEntryProblem; member?: string; detail?: string };

export interface ImportWarning {
  /** 1-based position in the file. */
  entry: number;
  code: "script_skipped";
}

export type ImportResult = { ok: true; overlays: OverlayDef[]; warnings: ImportWarning[] } | { ok: false; error: ImportError };

class EntryError extends Error {
  constructor(
    readonly problem: ImportEntryProblem,
    readonly member?: string,
    readonly detail?: string,
  ) {
    super(problem);
  }
}

type Json = Record<string, unknown>;

function isObject(value: unknown): value is Json {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function stringMember(obj: Json, name: string): string | null {
  const value = obj[name];
  if (value === undefined || value === null) return null;
  if (typeof value !== "string") throw new EntryError("member_string", name);
  return value;
}

function boolMember(obj: Json, name: string): boolean {
  const value = obj[name];
  if (value === undefined || value === null) return false;
  if (typeof value !== "boolean") throw new EntryError("member_bool", name);
  return value;
}

function intMember(obj: Json, name: string): number | null {
  const value = obj[name];
  if (value === undefined || value === null) return null;
  if (typeof value !== "number" || !Number.isInteger(value) || value < INT_MIN || value > INT_MAX) throw new EntryError("member_int", name);
  return value + 0;
}

function hueMember(obj: Json, name: string): number {
  const value = obj[name];
  if (value === undefined || value === null) return 0;
  if (typeof value !== "number" || !Number.isFinite(value)) throw new EntryError("member_number", name);
  return value;
}

function stringsMember(obj: Json, name: string): string[] | null {
  const value = obj[name];
  if (value === undefined || value === null) return null;
  if (!Array.isArray(value)) throw new EntryError("member_array", name);
  if (value.length > MAX_DATA_ENTRIES) throw new EntryError("too_many_values", name);
  const result: string[] = [];
  for (const item of value as unknown[]) {
    if (typeof item !== "string") throw new EntryError("member_strings", name);
    result.push(item);
  }
  return result;
}

function checkText(name: string, value: string | null, max: number): void {
  if (value !== null && value.length > max) throw new EntryError("text_too_long", name);
}

/** The raw text for a bound: the file's rawMin/rawMax if it still parses, else the stored integer. */
function boundText(raw: string | null, stored: number | null, type: OverlayTypeName, epoch: EpochConverter): string {
  if (raw !== null && (parseBound(type, raw, epoch).ok || stored === null)) return raw;
  return stored === null ? "" : String(stored);
}

function entryToDef(value: unknown, epoch: EpochConverter): OverlayDef | "script" {
  if (!isObject(value)) throw new EntryError("not_object");
  const typeName = stringMember(value, "type");
  if (typeName === null) throw new EntryError("type_missing");
  if (typeName === "SCRIPT") return "script";
  const info = typeByConstantName(typeName);
  if (info === null) throw new EntryError("type_invalid", undefined, typeName.slice(0, 40));
  const active = boolMember(value, "active");
  const min = intMember(value, "min");
  const max = intMember(value, "max");
  const rawMin = stringMember(value, "rawMin");
  const rawMax = stringMember(value, "rawMax");
  const multiValues = stringsMember(value, "multiValues");
  const rawMulti = stringMember(value, "rawMultiValues");
  const minHue = hueMember(value, "minHue");
  const maxHue = hueMember(value, "maxHue");
  checkText("rawMin", rawMin, MAX_BOUND_TEXT);
  checkText("rawMax", rawMax, MAX_BOUND_TEXT);
  checkText("rawMultiValues", rawMulti, MAX_RAW_DATA);
  let rawData = "";
  if (info.data === "blocks") {
    for (const name of multiValues ?? []) {
      if (name === "" || name.length > MAX_DATA_ENTRY_LENGTH || hasControl(name)) throw new EntryError("data_invalid", "multiValues");
    }
    if (rawMulti !== null && parseBlockNames(rawMulti).ok) rawData = rawMulti;
    else if (multiValues !== null) rawData = blockNamesText(multiValues);
    else rawData = rawMulti ?? "";
  } else if (info.data === "path") {
    const nodes = stringsMember(value, "path");
    const root = stringMember(value, "root");
    const size = boolMember(value, "size");
    let spec: PathResult | null = null;
    if (nodes !== null && nodes.length > 0 && root !== null) spec = pathFromParts(root, nodes, size);
    else if (rawMulti !== null) spec = parsePath(rawMulti);
    if (spec === null) throw new EntryError("data_invalid", "path");
    if (!spec.ok) throw new EntryError("data_invalid", "path", spec.error.detail);
    const parsedRaw = rawMulti === null ? null : parsePath(rawMulti);
    rawData = rawMulti !== null && parsedRaw !== null && parsedRaw.ok && formatPath(parsedRaw.spec) === formatPath(spec.spec) ? rawMulti : formatPath(spec.spec);
  }
  return {
    id: newOverlayId(),
    type: info.name,
    active,
    rawMin: boundText(rawMin, min, info.name, epoch),
    rawMax: boundText(rawMax, max, info.name, epoch),
    minHue,
    maxHue,
    rawData,
  };
}

/**
 * Reads an overlays.json document of MCA Selector. Strict about syntax and member types (like the server), lenient about
 * what the original also accepts: unknown members are ignored, a missing "active" is false, a missing hue is 0, an
 * incomplete bound leaves an invalid definition. Script overlays are skipped with a warning. Only the first active
 * overlay stays active (the map shows one overlay).
 */
export function parseOverlaysJson(text: string, epoch: EpochConverter): ImportResult {
  if (text.length > MAX_JSON_CHARS) return { ok: false, error: { code: "too_large" } };
  let root: unknown;
  try {
    root = JSON.parse(text);
  } catch {
    return { ok: false, error: { code: "invalid_json" } };
  }
  if (root === null) return { ok: true, overlays: [], warnings: [] };
  if (!Array.isArray(root)) return { ok: false, error: { code: "not_array" } };
  if (root.length > MAX_OVERLAYS) return { ok: false, error: { code: "too_many" } };
  const overlays: OverlayDef[] = [];
  const warnings: ImportWarning[] = [];
  for (let i = 0; i < root.length; i++) {
    try {
      const def = entryToDef(root[i], epoch);
      if (def === "script") warnings.push({ entry: i + 1, code: "script_skipped" });
      else overlays.push(def);
    } catch (e) {
      if (e instanceof EntryError) {
        const error: ImportError = { code: "entry", entry: i + 1, problem: e.problem };
        if (e.member !== undefined) error.member = e.member;
        if (e.detail !== undefined) error.detail = e.detail;
        return { ok: false, error };
      }
      throw e;
    }
  }
  let seenActive = false;
  for (const def of overlays) {
    if (def.active && seenActive) def.active = false;
    if (def.active) seenActive = true;
  }
  return { ok: true, overlays, warnings };
}

/**
 * overlays.json for MCA Selector: pretty printed, members in the order the original writes them, members without a value
 * left out. Numeric bounds are computed from the raw texts with the given converter; a bound that does not parse is left
 * out like in the original's incomplete definitions.
 */
export function writeOverlaysJson(defs: readonly OverlayDef[], epoch: EpochConverter): string {
  const array = defs.map((def) => {
    const info = typeInfo(def.type);
    const obj: Json = { type: def.type, active: def.active };
    const min = parseBound(def.type, def.rawMin, epoch);
    const max = parseBound(def.type, def.rawMax, epoch);
    if (min.ok) obj["min"] = min.value;
    if (max.ok) obj["max"] = max.value;
    if (def.rawMin !== "") obj["rawMin"] = def.rawMin;
    if (def.rawMax !== "") obj["rawMax"] = def.rawMax;
    let path: PathSpec | null = null;
    if (info.data === "blocks") {
      const names = parseBlockNames(def.rawData);
      obj["multiValues"] = names.ok ? names.names : [];
    } else if (info.data === "path") {
      const parsed = parsePath(def.rawData);
      if (parsed.ok) path = parsed.spec;
      obj["multiValues"] = path === null ? [] : pathElements(path);
    }
    if (info.data !== "none" && def.rawData !== "") obj["rawMultiValues"] = def.rawData;
    obj["minHue"] = def.minHue;
    obj["maxHue"] = def.maxHue;
    if (path !== null) {
      obj["path"] = path.nodes.map(nodeText);
      obj["root"] = path.root;
      obj["size"] = path.size;
    }
    return obj;
  });
  return JSON.stringify(array, null, 2) + "\n";
}

// ------------------------------------------------------------------ local storage format

/** Definitions as kept in the browser: the same fields as OverlayDef, validated defensively when read. */
export function serializeStore(defs: readonly OverlayDef[]): string {
  return JSON.stringify(defs.map((d) => ({ id: d.id, type: d.type, active: d.active, rawMin: d.rawMin, rawMax: d.rawMax, minHue: d.minHue, maxHue: d.maxHue, rawData: d.rawData })));
}

export function parseStore(text: string | null): OverlayDef[] {
  if (text === null) return [];
  let root: unknown;
  try {
    root = JSON.parse(text);
  } catch {
    return [];
  }
  if (!Array.isArray(root)) return [];
  const result: OverlayDef[] = [];
  const ids = new Set<string>();
  for (const item of (root as unknown[]).slice(0, MAX_OVERLAYS)) {
    if (!isObject(item)) continue;
    const info = typeof item["type"] === "string" ? typeByConstantName(item["type"]) : null;
    if (info === null) continue;
    const text = (name: string, max: number): string => {
      const v = item[name];
      return typeof v === "string" && v.length <= max ? v : "";
    };
    const hue = (name: string, fallback: number): number => {
      const v = item[name];
      return typeof v === "number" && Number.isFinite(v) ? v : fallback;
    };
    let id = typeof item["id"] === "string" && item["id"] !== "" && item["id"].length <= 64 ? item["id"] : newOverlayId();
    if (ids.has(id)) id = newOverlayId();
    ids.add(id);
    result.push({
      id,
      type: info.name,
      active: item["active"] === true,
      rawMin: text("rawMin", MAX_BOUND_TEXT),
      rawMax: text("rawMax", MAX_BOUND_TEXT),
      minHue: hue("minHue", DEFAULT_MIN_HUE),
      maxHue: hue("maxHue", DEFAULT_MAX_HUE),
      rawData: info.data === "none" ? "" : text("rawData", MAX_RAW_DATA),
    });
  }
  let seenActive = false;
  for (const def of result) {
    if (def.active && seenActive) def.active = false;
    if (def.active) seenActive = true;
  }
  return result;
}
