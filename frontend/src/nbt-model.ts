// Pure model of the chunk NBT editor (no DOM, no i18n): the typed NBT JSON of the server, validation of edited values,
// structural edits on an immutable tree (path copying, so undo only keeps references), search, path display, the
// history of a chunk edit session and the request body of the "edit-chunk" write plan. Errors are returned as codes;
// the editor maps them to texts.

// ------------------------------------------------------------------ tag model

export const TAG_BYTE = 1;
export const TAG_SHORT = 2;
export const TAG_INT = 3;
export const TAG_LONG = 4;
export const TAG_FLOAT = 5;
export const TAG_DOUBLE = 6;
export const TAG_BYTE_ARRAY = 7;
export const TAG_STRING = 8;
export const TAG_LIST = 9;
export const TAG_COMPOUND = 10;
export const TAG_INT_ARRAY = 11;
export const TAG_LONG_ARRAY = 12;

export type TagType = 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 | 10 | 11 | 12;

/** All tag types in id order. */
export const TAG_TYPES: readonly TagType[] = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12];

/** Byte, short and int: JSON numbers. */
export interface IntegerTag {
  readonly t: 1 | 2 | 3;
  readonly v: number;
}
/** Long, float and double: strings (long exact as decimal, float and double as Java's toString). */
export interface TextNumberTag {
  readonly t: 4 | 5 | 6;
  readonly v: string;
}
export interface StringTag {
  readonly t: 8;
  readonly v: string;
}
export interface ByteArrayTag {
  readonly t: 7;
  readonly v: readonly number[];
}
export interface IntArrayTag {
  readonly t: 11;
  readonly v: readonly number[];
}
export interface LongArrayTag {
  readonly t: 12;
  readonly v: readonly string[];
}
/** `et` is the element type; an empty list keeps its type, 0 means an untyped empty list (a non-empty list is never 0). */
export interface ListTag {
  readonly t: 9;
  readonly et: number;
  readonly v: readonly Tag[];
}
export type CompoundEntry = readonly [string, Tag];
export interface CompoundTag {
  readonly t: 10;
  readonly v: readonly CompoundEntry[];
}

export type Tag = IntegerTag | TextNumberTag | StringTag | ByteArrayTag | IntArrayTag | LongArrayTag | ListTag | CompoundTag;
export type ArrayTag = ByteArrayTag | IntArrayTag | LongArrayTag;
export type ContainerTag = ListTag | CompoundTag;

/** One step of a path: a compound key (string) or a list index (number). */
export type Seg = string | number;
export type Path = readonly Seg[];

export const MAX_DEPTH = 512;
/** Longest string or key: the NBT format stores its length in 16 bits (modified UTF-8). */
export const MAX_STRING_BYTES = 65535;
/** Entries of a list or array shown per page. */
export const PAGE_SIZE = 200;
/** The server reads at most about 4 MiB of plan body; warn before, refuse above. */
export const MAX_BODY_BYTES = 4 * 1024 * 1024 - 16 * 1024;
export const WARN_BODY_BYTES = 3.5 * 1024 * 1024;

export const TYPE_NAMES: Readonly<Record<TagType, string>> = {
  1: "Byte",
  2: "Short",
  3: "Int",
  4: "Long",
  5: "Float",
  6: "Double",
  7: "ByteArray",
  8: "String",
  9: "List",
  10: "Compound",
  11: "IntArray",
  12: "LongArray",
};

export function isTagType(value: unknown): value is TagType {
  return typeof value === "number" && Number.isInteger(value) && value >= 1 && value <= 12;
}

export function isContainer(tag: Tag): tag is ContainerTag {
  return tag.t === TAG_LIST || tag.t === TAG_COMPOUND;
}

export function isArrayTag(tag: Tag): tag is ArrayTag {
  return tag.t === TAG_BYTE_ARRAY || tag.t === TAG_INT_ARRAY || tag.t === TAG_LONG_ARRAY;
}

export function isNumberTag(tag: Tag): boolean {
  return tag.t >= TAG_BYTE && tag.t <= TAG_DOUBLE;
}

export function emptyCompound(): CompoundTag {
  return { t: TAG_COMPOUND, v: [] };
}

/** Number of children of a container or entries of an array; 0 for scalars. */
export function childCount(tag: Tag): number {
  return isContainer(tag) || isArrayTag(tag) ? tag.v.length : 0;
}

// ------------------------------------------------------------------ parsing the typed JSON

export type ParseErrorCode = "bad_shape" | "bad_type" | "bad_value" | "bad_list" | "duplicate_key" | "too_deep" | "bad_name";

export interface ParseError {
  code: ParseErrorCode;
  /** Display path of the offending tag. */
  at: string;
}

export type ParseResult = { ok: true; tag: Tag } | { ok: false; error: ParseError };

const LONG_RE = /^-?\d+$/;
const FLOAT_TEXT_RE = /^(?:NaN|-?Infinity|-?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?)$/;
/** Non-canonical NaN with its bit payload, as the server writes it: 8 hex digits for a float, 16 for a double. */
const NAN_PAYLOAD_RE: Readonly<Record<5 | 6, RegExp>> = { 5: /^NaN:0x[0-9a-f]{8}$/, 6: /^NaN:0x[0-9a-f]{16}$/ };

const LONG_MIN = -(1n << 63n);
const LONG_MAX = (1n << 63n) - 1n;

class ParseFailure {
  constructor(
    readonly code: ParseErrorCode,
    readonly path: Path,
  ) {}
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function intInRange(value: unknown, min: number, max: number): value is number {
  return typeof value === "number" && Number.isInteger(value) && value >= min && value <= max;
}

function validLongText(value: unknown): value is string {
  if (typeof value !== "string" || !LONG_RE.test(value)) return false;
  const big = BigInt(value);
  return big >= LONG_MIN && big <= LONG_MAX;
}

function parseNode(raw: unknown, path: Path): Tag {
  if (path.length > MAX_DEPTH) throw new ParseFailure("too_deep", path);
  if (!isRecord(raw)) throw new ParseFailure("bad_shape", path);
  const type = raw["t"];
  if (!isTagType(type)) throw new ParseFailure("bad_type", path);
  const v = raw["v"];
  switch (type) {
    case TAG_BYTE:
      if (!intInRange(v, -128, 127)) throw new ParseFailure("bad_value", path);
      return { t: type, v: v + 0 };
    case TAG_SHORT:
      if (!intInRange(v, -32768, 32767)) throw new ParseFailure("bad_value", path);
      return { t: type, v: v + 0 };
    case TAG_INT:
      if (!intInRange(v, -2147483648, 2147483647)) throw new ParseFailure("bad_value", path);
      return { t: type, v: v + 0 };
    case TAG_LONG:
      if (!validLongText(v)) throw new ParseFailure("bad_value", path);
      return { t: type, v };
    case TAG_FLOAT:
    case TAG_DOUBLE:
      if (typeof v !== "string" || !(FLOAT_TEXT_RE.test(v) || NAN_PAYLOAD_RE[type].test(v))) throw new ParseFailure("bad_value", path);
      return { t: type, v };
    case TAG_STRING:
      if (typeof v !== "string") throw new ParseFailure("bad_value", path);
      return { t: type, v };
    case TAG_BYTE_ARRAY:
    case TAG_INT_ARRAY: {
      if (!Array.isArray(v)) throw new ParseFailure("bad_value", path);
      const min = type === TAG_BYTE_ARRAY ? -128 : -2147483648;
      const max = type === TAG_BYTE_ARRAY ? 127 : 2147483647;
      const out: number[] = [];
      for (const item of v as unknown[]) {
        if (!intInRange(item, min, max)) throw new ParseFailure("bad_value", path);
        out.push(item + 0);
      }
      return type === TAG_BYTE_ARRAY ? { t: TAG_BYTE_ARRAY, v: out } : { t: TAG_INT_ARRAY, v: out };
    }
    case TAG_LONG_ARRAY: {
      if (!Array.isArray(v)) throw new ParseFailure("bad_value", path);
      const out: string[] = [];
      for (const item of v as unknown[]) {
        if (!validLongText(item)) throw new ParseFailure("bad_value", path);
        out.push(item);
      }
      return { t: TAG_LONG_ARRAY, v: out };
    }
    case TAG_LIST: {
      if (!Array.isArray(v)) throw new ParseFailure("bad_list", path);
      const et = raw["et"];
      if (v.length === 0) {
        if (et === undefined || et === 0) return { t: TAG_LIST, et: 0, v: [] };
        if (!isTagType(et)) throw new ParseFailure("bad_list", path);
        return { t: TAG_LIST, et, v: [] };
      }
      if (!isTagType(et)) throw new ParseFailure("bad_list", path);
      const items: Tag[] = [];
      for (let i = 0; i < v.length; i++) {
        const child = parseNode(v[i], [...path, i]);
        if (child.t !== et) throw new ParseFailure("bad_list", [...path, i]);
        items.push(child);
      }
      return { t: TAG_LIST, et, v: items };
    }
    case TAG_COMPOUND: {
      if (!Array.isArray(v)) throw new ParseFailure("bad_value", path);
      const seen = new Set<string>();
      const entries: CompoundEntry[] = [];
      for (const pair of v as unknown[]) {
        if (!Array.isArray(pair) || pair.length !== 2 || typeof pair[0] !== "string") throw new ParseFailure("bad_shape", path);
        const name: string = pair[0];
        if (seen.has(name)) throw new ParseFailure("duplicate_key", [...path, name]);
        seen.add(name);
        entries.push([name, parseNode(pair[1], [...path, name])]);
      }
      return { t: TAG_COMPOUND, v: entries };
    }
  }
}

/** Validates and converts the typed JSON of the server. Never throws. */
export function parseTag(raw: unknown): ParseResult {
  try {
    return { ok: true, tag: parseNode(raw, []) };
  } catch (e) {
    if (e instanceof ParseFailure) return { ok: false, error: { code: e.code, at: formatPath(e.path) } };
    if (e instanceof RangeError) return { ok: false, error: { code: "too_deep", at: "" } };
    throw e;
  }
}

const serialized = new WeakMap<object, string>();

/** The typed JSON text of a tree (exactly what the server receives); cached per tree object. */
export function serializeTag(tag: Tag): string {
  let text = serialized.get(tag);
  if (text === undefined) {
    text = JSON.stringify(tag);
    serialized.set(tag, text);
  }
  return text;
}

/** Number of bytes of the UTF-8 encoding. */
export function utf8Length(text: string): number {
  let bytes = 0;
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i);
    if (code < 0x80) bytes += 1;
    else if (code < 0x800) bytes += 2;
    else if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length && (text.charCodeAt(i + 1) & 0xfc00) === 0xdc00) {
      bytes += 4;
      i++;
    } else bytes += 3;
  }
  return bytes;
}

/** Length of the modified UTF-8 form NBT stores strings in (NUL takes two bytes, supplementary characters six). */
export function modifiedUtf8Length(text: string): number {
  let bytes = 0;
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i);
    if (code === 0) bytes += 2;
    else if (code < 0x80) bytes += 1;
    else if (code < 0x800) bytes += 2;
    else bytes += 3;
  }
  return bytes;
}

// ------------------------------------------------------------------ path

/** Display form, e.g. `sections[3].block_states.palette[0].Name`; unusual keys are written as `["a.b"]`. */
export function formatPath(path: Path): string {
  let out = "";
  for (const seg of path) {
    if (typeof seg === "number") out += "[" + String(seg) + "]";
    else if (/^[A-Za-z0-9_:+-]+$/.test(seg)) out += out === "" ? seg : "." + seg;
    else out += "[" + JSON.stringify(seg) + "]";
  }
  return out;
}

/** Stable identity of a path, used for expansion and selection state. */
export function pathKey(path: Path): string {
  return JSON.stringify(path);
}

export function isPrefix(prefix: Path, path: Path): boolean {
  if (prefix.length > path.length) return false;
  for (let i = 0; i < prefix.length; i++) if (prefix[i] !== path[i]) return false;
  return true;
}

function indexOfKey(entries: readonly CompoundEntry[], name: string): number {
  for (let i = 0; i < entries.length; i++) if (entries[i]?.[0] === name) return i;
  return -1;
}

export function childOf(tag: Tag, seg: Seg): Tag | undefined {
  if (tag.t === TAG_COMPOUND && typeof seg === "string") return tag.v[indexOfKey(tag.v, seg)]?.[1];
  if (tag.t === TAG_LIST && typeof seg === "number") return tag.v[seg];
  return undefined;
}

export function getAt(root: Tag, path: Path): Tag | undefined {
  let tag: Tag | undefined = root;
  for (const seg of path) {
    if (tag === undefined) return undefined;
    tag = childOf(tag, seg);
  }
  return tag;
}

/** Children of a container as [segment, tag] pairs, in order. */
export function children(tag: ContainerTag): Array<[Seg, Tag]> {
  return tag.t === TAG_COMPOUND ? tag.v.map(([name, child]): [Seg, Tag] => [name, child]) : tag.v.map((child, i): [Seg, Tag] => [i, child]);
}

// ------------------------------------------------------------------ value validation

export type ValueErrorCode = "empty" | "not_integer" | "out_of_range" | "bad_float" | "float_overflow" | "too_long";

export interface ValueError {
  code: ValueErrorCode;
  /** Position (0-based) of the offending element when parsing a list of array elements. */
  index?: number;
}

export type ValueResult<T> = { ok: true; value: T } | { ok: false; error: ValueError };

export const INT_RANGES: Readonly<Record<1 | 2 | 3, readonly [number, number]>> = {
  1: [-128, 127],
  2: [-32768, 32767],
  3: [-2147483648, 2147483647],
};

const INTEGER_TEXT_RE = /^[+-]?\d+$/;
const FLOAT_INPUT_RE = /^([+-]?)(\d*)(?:\.(\d*))?(?:[eE]([+-]?\d+))?$/;

/** An integer of byte, short or int: plain decimal digits with optional sign. */
export function parseIntegerText(type: 1 | 2 | 3, text: string): ValueResult<number> {
  const s = text.trim();
  if (s === "") return { ok: false, error: { code: "empty" } };
  if (!INTEGER_TEXT_RE.test(s)) return { ok: false, error: { code: "not_integer" } };
  const [min, max] = INT_RANGES[type];
  const n = Number(s);
  if (!Number.isFinite(n) || n < min || n > max) return { ok: false, error: { code: "out_of_range" } };
  return { ok: true, value: n + 0 };
}

/** A long as canonical decimal text (no plus sign, no leading zeros, no "-0"). */
export function parseLongText(text: string): ValueResult<string> {
  const s = text.trim();
  if (s === "") return { ok: false, error: { code: "empty" } };
  if (!INTEGER_TEXT_RE.test(s)) return { ok: false, error: { code: "not_integer" } };
  const big = BigInt(s);
  if (big < LONG_MIN || big > LONG_MAX) return { ok: false, error: { code: "out_of_range" } };
  return { ok: true, value: big.toString() };
}

/**
 * Digits and decimal exponent (value = d.ddd x 10^exp) of the shortest text that reads back as the same number; for a
 * float the shortest text that reads back as the same float.
 */
function shortestDigits(value: number, isFloat: boolean): { digits: string; exp: number } {
  const magnitude = Math.abs(value);
  let text = magnitude.toExponential();
  if (isFloat) {
    for (let precision = 0; precision <= 9; precision++) {
      const candidate = magnitude.toExponential(precision);
      if (Math.fround(Number(candidate)) === magnitude) {
        text = candidate;
        break;
      }
    }
  }
  // Java prints at least two digits and then picks the 2-digit text closest to the value (5e-324 is "4.9E-324").
  if (!text.includes(".")) {
    const two = magnitude.toExponential(1);
    const back = Number(two);
    if (isFloat ? Math.fround(back) === magnitude : back === magnitude) text = two;
  }
  const [mantissa = "0", exponent = "0"] = text.split("e");
  const digits = mantissa.replace(".", "").replace(/0+$/, "");
  return { digits: digits === "" ? "0" : digits, exp: Number(exponent) };
}

/**
 * Text of a number as Java's Float.toString / Double.toString prints it: plain decimal with at least one fraction
 * digit from 1e-3 up to (not including) 1e7, otherwise computerized scientific notation ("1.0E10", "1.0E-5");
 * shortest digits that identify the value. `value` must already be a float when `isFloat` is set.
 */
export function javaNumberText(value: number, isFloat: boolean): string {
  if (Number.isNaN(value)) return "NaN";
  if (!Number.isFinite(value)) return value < 0 ? "-Infinity" : "Infinity";
  const sign = value < 0 || Object.is(value, -0) ? "-" : "";
  if (value === 0) return sign + "0.0";
  const { digits, exp } = shortestDigits(value, isFloat);
  const magnitude = Math.abs(value);
  if (magnitude >= 1e-3 && magnitude < 1e7) {
    if (exp >= 0) {
      const whole = digits.length > exp + 1 ? digits.slice(0, exp + 1) : digits + "0".repeat(exp + 1 - digits.length);
      const fraction = digits.length > exp + 1 ? digits.slice(exp + 1) : "0";
      return sign + whole + "." + fraction;
    }
    return sign + "0." + "0".repeat(-exp - 1) + digits;
  }
  return sign + digits.slice(0, 1) + "." + (digits.length > 1 ? digits.slice(1) : "0") + "E" + String(exp);
}

/**
 * A float or double as the canonical text Java prints ("1.5", "100.0", "-0.0", "1.0E10", "1.0E-5", "NaN", "Infinity",
 * "-Infinity"). Plain decimal syntax only (no f/d suffix, no hex); finite values must fit the type. The text of a NaN
 * with a payload ("NaN:0x...") is accepted as it is.
 */
export function parseFloatText(type: 5 | 6, text: string): ValueResult<string> {
  const s = text.trim();
  if (s === "") return { ok: false, error: { code: "empty" } };
  if (s === "NaN" || s === "Infinity" || s === "-Infinity") return { ok: true, value: s };
  if (s === "+Infinity") return { ok: true, value: "Infinity" };
  if (NAN_PAYLOAD_RE[type].test(s)) return { ok: true, value: s };
  const m = FLOAT_INPUT_RE.exec(s);
  if (m === null || ((m[2] ?? "") === "" && (m[3] ?? "") === "")) return { ok: false, error: { code: "bad_float" } };
  const n = Number(s);
  if (Number.isNaN(n)) return { ok: false, error: { code: "bad_float" } };
  const fitted = type === TAG_FLOAT ? Math.fround(n) : n;
  if (!Number.isFinite(fitted)) return { ok: false, error: { code: "float_overflow" } };
  return { ok: true, value: javaNumberText(fitted, type === TAG_FLOAT) };
}

export function parseStringValue(text: string): ValueResult<string> {
  if (modifiedUtf8Length(text) > MAX_STRING_BYTES) return { ok: false, error: { code: "too_long" } };
  return { ok: true, value: text };
}

/** A tag of a scalar or string type from the text of an input. */
export function parseScalar(type: TagType, text: string): ValueResult<Tag> {
  switch (type) {
    case TAG_BYTE:
    case TAG_SHORT:
    case TAG_INT: {
      const r = parseIntegerText(type, text);
      return r.ok ? { ok: true, value: { t: type, v: r.value } } : r;
    }
    case TAG_LONG: {
      const r = parseLongText(text);
      return r.ok ? { ok: true, value: { t: TAG_LONG, v: r.value } } : r;
    }
    case TAG_FLOAT:
    case TAG_DOUBLE: {
      const r = parseFloatText(type, text);
      return r.ok ? { ok: true, value: { t: type, v: r.value } } : r;
    }
    case TAG_STRING: {
      const r = parseStringValue(text);
      return r.ok ? { ok: true, value: { t: TAG_STRING, v: r.value } } : r;
    }
    default:
      return { ok: false, error: { code: "bad_float" } };
  }
}

/** One element of a byte, int or long array. */
export function parseArrayElement(type: 7 | 11 | 12, text: string): ValueResult<number | string> {
  if (type === TAG_LONG_ARRAY) return parseLongText(text);
  return parseIntegerText(type === TAG_BYTE_ARRAY ? TAG_BYTE : TAG_INT, text);
}

/** Replaces the elements of an array by the numbers in a text (separated by whitespace, commas or semicolons). */
export function parseArrayText(type: 7 | 11 | 12, text: string): ValueResult<ArrayTag> {
  const parts = text.split(/[\s,;]+/).filter((p) => p !== "");
  const numbers: number[] = [];
  const longs: string[] = [];
  for (let i = 0; i < parts.length; i++) {
    const r = parseArrayElement(type, parts[i] ?? "");
    if (!r.ok) return { ok: false, error: { ...r.error, index: i } };
    if (typeof r.value === "number") numbers.push(r.value);
    else longs.push(r.value);
  }
  if (type === TAG_BYTE_ARRAY) return { ok: true, value: { t: TAG_BYTE_ARRAY, v: numbers } };
  if (type === TAG_INT_ARRAY) return { ok: true, value: { t: TAG_INT_ARRAY, v: numbers } };
  return { ok: true, value: { t: TAG_LONG_ARRAY, v: longs } };
}

/** Text of an array's elements, one number per entry separated by spaces. */
export function arrayText(tag: ArrayTag): string {
  return tag.v.join(" ");
}

/** Replaces one element, returning a new array tag; the text must be valid for the array's type. */
export function setArrayElement(tag: ArrayTag, index: number, text: string): ValueResult<ArrayTag> {
  if (!Number.isInteger(index) || index < 0 || index >= tag.v.length) return { ok: false, error: { code: "out_of_range" } };
  const r = parseArrayElement(tag.t, text);
  if (!r.ok) return r;
  return { ok: true, value: withArrayItems(tag, (items) => items.splice(index, 1, r.value)) };
}

/** Appends an element (0 for a new numeric element). */
export function appendArrayElement(tag: ArrayTag): ArrayTag {
  return withArrayItems(tag, (items) => items.push(tag.t === TAG_LONG_ARRAY ? "0" : 0));
}

export function removeArrayElement(tag: ArrayTag, index: number): ArrayTag {
  return withArrayItems(tag, (items) => items.splice(index, 1));
}

function withArrayItems(tag: ArrayTag, edit: (items: Array<number | string>) => unknown): ArrayTag {
  const items: Array<number | string> = [...tag.v];
  edit(items);
  if (tag.t === TAG_LONG_ARRAY) return { t: TAG_LONG_ARRAY, v: items as string[] };
  if (tag.t === TAG_BYTE_ARRAY) return { t: TAG_BYTE_ARRAY, v: items as number[] };
  return { t: TAG_INT_ARRAY, v: items as number[] };
}

/** A new tag of a type with its default value (0, "", empty list of `listType`, empty compound, empty array). */
export function defaultTag(type: TagType, listType = 0): Tag {
  switch (type) {
    case TAG_BYTE:
    case TAG_SHORT:
    case TAG_INT:
      return { t: type, v: 0 };
    case TAG_LONG:
      return { t: TAG_LONG, v: "0" };
    case TAG_FLOAT:
    case TAG_DOUBLE:
      return { t: type, v: "0.0" };
    case TAG_STRING:
      return { t: TAG_STRING, v: "" };
    case TAG_BYTE_ARRAY:
      return { t: TAG_BYTE_ARRAY, v: [] };
    case TAG_INT_ARRAY:
      return { t: TAG_INT_ARRAY, v: [] };
    case TAG_LONG_ARRAY:
      return { t: TAG_LONG_ARRAY, v: [] };
    case TAG_LIST:
      return { t: TAG_LIST, et: listType, v: [] };
    case TAG_COMPOUND:
      return emptyCompound();
  }
}

// ------------------------------------------------------------------ structural edits

export type EditErrorCode = "not_found" | "bad_parent" | "duplicate_key" | "bad_name" | "wrong_type" | "is_root";

export type EditResult = { ok: true; root: Tag; /** Path of the tag that was added, moved or renamed. */ path: Path } | { ok: false; error: EditErrorCode };

function fail(error: EditErrorCode): EditResult {
  return { ok: false, error };
}

/** Rebuilds the containers along a path with the child at its end replaced by `edit(child)`. */
function updateAt(root: Tag, path: Path, edit: (tag: Tag) => Tag | undefined): Tag | undefined {
  if (path.length === 0) return edit(root);
  const [seg, ...rest] = path;
  if (seg === undefined) return undefined;
  if (root.t === TAG_COMPOUND && typeof seg === "string") {
    const i = indexOfKey(root.v, seg);
    const entry = root.v[i];
    if (entry === undefined) return undefined;
    const next = updateAt(entry[1], rest, edit);
    if (next === undefined) return undefined;
    const copy = root.v.slice();
    copy[i] = [seg, next];
    return { t: TAG_COMPOUND, v: copy };
  }
  if (root.t === TAG_LIST && typeof seg === "number") {
    const child = root.v[seg];
    if (child === undefined) return undefined;
    const next = updateAt(child, rest, edit);
    if (next === undefined) return undefined;
    const copy = root.v.slice();
    copy[seg] = next;
    return { t: TAG_LIST, et: root.et, v: copy };
  }
  return undefined;
}

export function validKeyName(name: string): boolean {
  return modifiedUtf8Length(name) <= MAX_STRING_BYTES;
}

/** Replaces the value of the tag at `path` by a tag of the same type (a list element must keep the list's type). */
export function replaceAt(root: Tag, path: Path, next: Tag): EditResult {
  const old = getAt(root, path);
  if (old === undefined) return fail("not_found");
  if (old.t !== next.t) return fail("wrong_type");
  const updated = updateAt(root, path, () => next);
  return updated === undefined ? fail("not_found") : { ok: true, root: updated, path };
}

/** Renames a compound entry; the new name must not exist yet. */
export function renameAt(root: Tag, path: Path, newName: string): EditResult {
  const key = path[path.length - 1];
  if (typeof key !== "string") return fail(path.length === 0 ? "is_root" : "bad_parent");
  const parentPath = path.slice(0, -1);
  const parent = getAt(root, parentPath);
  if (parent === undefined) return fail("not_found");
  if (parent.t !== TAG_COMPOUND) return fail("bad_parent");
  if (!validKeyName(newName)) return fail("bad_name");
  const i = indexOfKey(parent.v, key);
  if (i < 0) return fail("not_found");
  if (newName === key) return { ok: true, root, path };
  if (indexOfKey(parent.v, newName) >= 0) return fail("duplicate_key");
  const updated = updateAt(root, parentPath, (p) => {
    if (p.t !== TAG_COMPOUND) return undefined;
    const copy = p.v.slice();
    const entry = copy[i];
    if (entry === undefined) return undefined;
    copy[i] = [newName, entry[1]];
    return { t: TAG_COMPOUND, v: copy };
  });
  return updated === undefined ? fail("not_found") : { ok: true, root: updated, path: [...parentPath, newName] };
}

/**
 * Adds a tag to a compound (name required, must be new) or a list (the tag's type must be the list's element type; an
 * empty list takes the type of the first element). `index` positions the tag; the default is the end.
 */
export function addChildAt(root: Tag, parentPath: Path, name: string | null, tag: Tag, index?: number): EditResult {
  const parent = getAt(root, parentPath);
  if (parent === undefined) return fail("not_found");
  if (parent.t === TAG_COMPOUND) {
    if (name === null) return fail("bad_name");
    if (!validKeyName(name)) return fail("bad_name");
    if (indexOfKey(parent.v, name) >= 0) return fail("duplicate_key");
    const at = index === undefined ? parent.v.length : Math.max(0, Math.min(index, parent.v.length));
    const updated = updateAt(root, parentPath, (p) => {
      if (p.t !== TAG_COMPOUND) return undefined;
      const copy = p.v.slice();
      copy.splice(at, 0, [name, tag]);
      return { t: TAG_COMPOUND, v: copy };
    });
    return updated === undefined ? fail("not_found") : { ok: true, root: updated, path: [...parentPath, name] };
  }
  if (parent.t === TAG_LIST) {
    if (parent.et !== 0 && tag.t !== parent.et) return fail("wrong_type");
    const at = index === undefined ? parent.v.length : Math.max(0, Math.min(index, parent.v.length));
    const updated = updateAt(root, parentPath, (p) => {
      if (p.t !== TAG_LIST) return undefined;
      const copy = p.v.slice();
      copy.splice(at, 0, tag);
      return { t: TAG_LIST, et: tag.t, v: copy };
    });
    return updated === undefined ? fail("not_found") : { ok: true, root: updated, path: [...parentPath, at] };
  }
  return fail("bad_parent");
}

/** Removes a compound entry or a list element; a list that becomes empty keeps its element type. */
export function removeAt(root: Tag, path: Path): EditResult {
  if (path.length === 0) return fail("is_root");
  const seg = path[path.length - 1];
  const parentPath = path.slice(0, -1);
  const parent = getAt(root, parentPath);
  if (parent === undefined || seg === undefined) return fail("not_found");
  const updated = updateAt(root, parentPath, (p) => {
    if (p.t === TAG_COMPOUND && typeof seg === "string") {
      const i = indexOfKey(p.v, seg);
      if (i < 0) return undefined;
      const copy = p.v.slice();
      copy.splice(i, 1);
      return { t: TAG_COMPOUND, v: copy };
    }
    if (p.t === TAG_LIST && typeof seg === "number") {
      if (seg < 0 || seg >= p.v.length) return undefined;
      const copy = p.v.slice();
      copy.splice(seg, 1);
      return { t: TAG_LIST, et: p.et, v: copy };
    }
    return undefined;
  });
  return updated === undefined ? fail("not_found") : { ok: true, root: updated, path: parentPath };
}

/** A name based on `base` that is not used in the entries: "base_copy", "base_copy2", ... */
export function uniqueName(entries: readonly CompoundEntry[], base: string): string {
  let candidate = base + "_copy";
  for (let n = 2; indexOfKey(entries, candidate) >= 0; n++) candidate = base + "_copy" + String(n);
  return candidate;
}

/** Duplicates a compound entry (as "name_copy") or a list element (inserted behind the original). */
export function duplicateAt(root: Tag, path: Path): EditResult {
  if (path.length === 0) return fail("is_root");
  const seg = path[path.length - 1];
  const parentPath = path.slice(0, -1);
  const parent = getAt(root, parentPath);
  const tag = getAt(root, path);
  if (parent === undefined || tag === undefined || seg === undefined) return fail("not_found");
  if (parent.t === TAG_COMPOUND && typeof seg === "string") {
    const name = uniqueName(parent.v, seg);
    if (!validKeyName(name)) return fail("bad_name");
    return addChildAt(root, parentPath, name, tag, indexOfKey(parent.v, seg) + 1);
  }
  if (parent.t === TAG_LIST && typeof seg === "number") return addChildAt(root, parentPath, null, tag, seg + 1);
  return fail("bad_parent");
}

/** Moves a compound entry or list element by `delta` positions (clamped to the container). */
export function moveAt(root: Tag, path: Path, delta: number): EditResult {
  if (path.length === 0) return fail("is_root");
  const seg = path[path.length - 1];
  const parentPath = path.slice(0, -1);
  const parent = getAt(root, parentPath);
  if (parent === undefined || seg === undefined) return fail("not_found");
  if (parent.t !== TAG_LIST && parent.t !== TAG_COMPOUND) return fail("bad_parent");
  const from = parent.t === TAG_COMPOUND ? indexOfKey(parent.v, String(seg)) : (seg as number);
  const size = parent.v.length;
  if (from < 0 || from >= size) return fail("not_found");
  const to = Math.max(0, Math.min(size - 1, from + delta));
  if (to === from) return { ok: true, root, path };
  const updated = updateAt(root, parentPath, (p) => {
    if (p.t === TAG_COMPOUND) {
      const copy = p.v.slice();
      const [moved] = copy.splice(from, 1);
      if (moved === undefined) return undefined;
      copy.splice(to, 0, moved);
      return { t: TAG_COMPOUND, v: copy };
    }
    if (p.t === TAG_LIST) {
      const copy = p.v.slice();
      const [moved] = copy.splice(from, 1);
      if (moved === undefined) return undefined;
      copy.splice(to, 0, moved);
      return { t: TAG_LIST, et: p.et, v: copy };
    }
    return undefined;
  });
  if (updated === undefined) return fail("not_found");
  return { ok: true, root: updated, path: [...parentPath, parent.t === TAG_COMPOUND ? String(seg) : to] };
}

// ------------------------------------------------------------------ search

export interface SearchResult {
  matches: Path[];
  truncated: boolean;
}

function scalarText(tag: Tag): string | null {
  switch (tag.t) {
    case TAG_BYTE:
    case TAG_SHORT:
    case TAG_INT:
      return String(tag.v);
    case TAG_LONG:
    case TAG_FLOAT:
    case TAG_DOUBLE:
    case TAG_STRING:
      return tag.v;
    default:
      return null;
  }
}

/**
 * Tags whose key or scalar value contains the text (case-insensitive), in document order. List indexes do not match
 * and array elements are not searched. The search stops after `limit` matches.
 */
export function searchTags(root: Tag, query: string, limit = 1000): SearchResult {
  const needle = query.trim().toLowerCase();
  const matches: Path[] = [];
  if (needle === "") return { matches, truncated: false };
  let truncated = false;
  const visit = (tag: Tag, path: Path, key: string | null): void => {
    if (truncated) return;
    let hit = key !== null && key.toLowerCase().includes(needle);
    if (!hit) {
      const text = scalarText(tag);
      hit = text !== null && text.toLowerCase().includes(needle);
    }
    if (hit) {
      if (matches.length >= limit) {
        truncated = true;
        return;
      }
      matches.push(path);
    }
    if (tag.t === TAG_COMPOUND) {
      for (const [name, child] of tag.v) visit(child, [...path, name], name);
    } else if (tag.t === TAG_LIST) {
      for (let i = 0; i < tag.v.length; i++) {
        const child = tag.v[i];
        if (child !== undefined) visit(child, [...path, i], null);
      }
    }
  };
  visit(root, [], null);
  return { matches, truncated };
}

/** Prefixes of a path from the root's first child down to the parent of the target (the nodes to expand). */
export function ancestorsOf(path: Path): Path[] {
  const out: Path[] = [[]];
  for (let i = 1; i < path.length; i++) out.push(path.slice(0, i));
  return out;
}

// ------------------------------------------------------------------ chunk response

export type PartName = "region" | "entities" | "poi";
export const PART_NAMES: readonly PartName[] = ["region", "entities", "poi"];

export interface PartInfo {
  name: PartName;
  exists: boolean;
  /** Hash for the edit plan: the server's hash, or "absent" for a missing part. */
  hash: string;
  compression: string;
  external: boolean;
  /** Raw timestamp of the part as sent; null if none. */
  timestamp: number | string | null;
  problem: string;
  /** The part exists but its NBT could not be read: it can only be deleted or replaced. */
  unreadable: boolean;
  /** The NBT of the part when loaded; null for a missing part; the UNREADABLE marker if it could not be read. */
  original: Tag | null;
}

export interface ChunkData {
  dimension: string;
  cx: number;
  cz: number;
  parts: Record<PartName, PartInfo>;
}

/** Stand-in for the (unknown) content of an existing part that could not be read. Compared by identity only. */
export const UNREADABLE: CompoundTag = { t: TAG_COMPOUND, v: [] };

function textOf(value: unknown): string {
  return typeof value === "string" ? value : "";
}

function parsePart(name: PartName, raw: unknown): PartInfo | null {
  if (!isRecord(raw)) return null;
  const exists = raw["exists"] === true;
  const hash = raw["hash"];
  const hasHash = typeof hash === "string" && hash !== "";
  if (exists && !hasHash) return null;
  const compression = raw["compression"];
  const timestamp = raw["timestamp"];
  const base = {
    name,
    exists,
    hash: hasHash ? hash : "absent",
    compression: typeof compression === "string" ? compression : typeof compression === "number" ? String(compression) : "",
    external: raw["external"] === true,
    timestamp: typeof timestamp === "number" && Number.isFinite(timestamp) ? timestamp : typeof timestamp === "string" ? timestamp : null,
  };
  let problem = textOf(raw["problem"]);
  // A slot that cannot be decoded has a problem and no NBT (its hash then names the kind of failure).
  if (!exists && problem === "") return { ...base, problem, unreadable: false, original: null };
  if (raw["nbt"] === undefined || raw["nbt"] === null) return { ...base, problem, unreadable: true, original: UNREADABLE };
  const parsed = parseTag(raw["nbt"]);
  if (!parsed.ok) {
    problem = problem === "" ? "nbt:" + parsed.error.code + (parsed.error.at !== "" ? " @ " + parsed.error.at : "") : problem;
    return { ...base, problem, unreadable: true, original: UNREADABLE };
  }
  return { ...base, problem, unreadable: false, original: parsed.tag };
}

/** Answer of GET /api/chunk; null if it has no usable shape. */
export function parseChunkResponse(data: unknown): ChunkData | null {
  if (!isRecord(data) || typeof data["dimension"] !== "string") return null;
  const cx = data["cx"];
  const cz = data["cz"];
  if (typeof cx !== "number" || typeof cz !== "number" || !Number.isInteger(cx) || !Number.isInteger(cz)) return null;
  const rawParts = data["parts"];
  if (!isRecord(rawParts)) return null;
  const region = parsePart("region", rawParts["region"]);
  const entities = parsePart("entities", rawParts["entities"]);
  const poi = parsePart("poi", rawParts["poi"]);
  if (region === null || entities === null || poi === null) return null;
  return { dimension: data["dimension"], cx, cz, parts: { region, entities, poi } };
}

// ------------------------------------------------------------------ edit session

/** Part of the problem text with which the server reports that the chunk changed after it was loaded. */
export const PLAN_STALE_MARKER = "seit dem Laden geändert";

export type PartKind = "keep" | "replace" | "delete";

interface Change {
  part: PartName;
  before: Tag | null;
  after: Tag | null;
}

const HISTORY_LIMIT = 200;

/**
 * The edits of one chunk: the current tree of each part (null = part absent or deleted) and an undo / redo history.
 * Trees are immutable, so history entries only hold references.
 */
export class ChunkEdit {
  private readonly values: Record<PartName, Tag | null>;
  private undoStack: Change[][] = [];
  private redoStack: Change[][] = [];

  constructor(readonly chunk: ChunkData) {
    this.values = { region: chunk.parts.region.original, entities: chunk.parts.entities.original, poi: chunk.parts.poi.original };
  }

  /** The current content of a part; null if the part is absent or was deleted. */
  get(part: PartName): Tag | null {
    return this.values[part];
  }

  /** The part is an unread existing one that has not been replaced or deleted. */
  isUnreadable(part: PartName): boolean {
    return this.chunk.parts[part].unreadable && this.values[part] === UNREADABLE;
  }

  /** Applies changes as one undo step; unchanged parts are skipped. Returns false if nothing changed. */
  apply(changes: ReadonlyArray<{ part: PartName; after: Tag | null }>): boolean {
    const entry: Change[] = [];
    for (const { part, after } of changes) {
      const before = this.values[part];
      if (before === after) continue;
      entry.push({ part, before, after });
    }
    if (entry.length === 0) return false;
    for (const c of entry) this.values[c.part] = c.after;
    this.undoStack.push(entry);
    if (this.undoStack.length > HISTORY_LIMIT) this.undoStack.shift();
    this.redoStack = [];
    return true;
  }

  set(part: PartName, after: Tag | null): boolean {
    return this.apply([{ part, after }]);
  }

  get canUndo(): boolean {
    return this.undoStack.length > 0;
  }

  get canRedo(): boolean {
    return this.redoStack.length > 0;
  }

  /** Reverts the last step; returns the parts it touched (empty if there was nothing to undo). */
  undo(): PartName[] {
    const entry = this.undoStack.pop();
    if (entry === undefined) return [];
    for (const c of entry) this.values[c.part] = c.before;
    this.redoStack.push(entry);
    return entry.map((c) => c.part);
  }

  redo(): PartName[] {
    const entry = this.redoStack.pop();
    if (entry === undefined) return [];
    for (const c of entry) this.values[c.part] = c.after;
    this.undoStack.push(entry);
    return entry.map((c) => c.part);
  }

  /** What saving would do with a part. Content equal to the original (e.g. after manual reverting) is "keep". */
  kind(part: PartName): PartKind {
    const original = this.chunk.parts[part].original;
    const current = this.values[part];
    if (current === original) return "keep";
    if (current === null) return "delete";
    if (original !== null && original !== UNREADABLE && serializeTag(current) === serializeTag(original)) return "keep";
    return "replace";
  }

  isDirty(part: PartName): boolean {
    return this.kind(part) !== "keep";
  }

  get dirty(): boolean {
    return PART_NAMES.some((p) => this.isDirty(p));
  }

  /** Restores every changed part to its loaded state, as one undo step. */
  discard(): boolean {
    return this.apply(PART_NAMES.filter((p) => this.isDirty(p)).map((part) => ({ part, after: this.chunk.parts[part].original })));
  }

  /** The parts of the edit-chunk plan. */
  planParts(): Record<PartName, PartPlan> {
    const plan = (part: PartName): PartPlan => {
      const kind = this.kind(part);
      const tag = this.values[part];
      if (kind === "replace" && tag !== null) return { kind: "replace", tag };
      return kind === "delete" ? { kind: "delete" } : { kind: "keep" };
    };
    return { region: plan("region"), entities: plan("entities"), poi: plan("poi") };
  }

  /** The edit-chunk plan: hashes as loaded and what to do with each part. */
  spec(): EditChunkSpec {
    const { chunk } = this;
    return {
      dimension: chunk.dimension,
      cx: chunk.cx,
      cz: chunk.cz,
      hashes: { region: chunk.parts.region.hash, entities: chunk.parts.entities.hash, poi: chunk.parts.poi.hash },
      parts: this.planParts(),
    };
  }

  /** The changed parts as JSON text for keeping the edits outside of the panel. */
  exportJson(): string {
    const out: Record<string, unknown> = {};
    for (const part of PART_NAMES) {
      const kind = this.kind(part);
      const tag = this.values[part];
      if (kind === "delete") out[part] = { deleted: true };
      else if (kind === "replace" && tag !== null) out[part] = { nbt: tag };
    }
    return JSON.stringify({ dimension: this.chunk.dimension, cx: this.chunk.cx, cz: this.chunk.cz, parts: out });
  }
}

// ------------------------------------------------------------------ edit-chunk plan body

export type PartPlan = { kind: "keep" } | { kind: "delete" } | { kind: "replace"; tag: Tag };

export interface EditChunkSpec {
  dimension: string;
  cx: number;
  cz: number;
  /** Hashes of the parts as loaded ("absent" for a missing part). */
  hashes: Record<PartName, string>;
  parts: Record<PartName, PartPlan>;
}

export type EditChunkBody = { ok: true; body: Record<string, unknown>; bytes: number } | { ok: false; reason: "too_large" | "invalid" };

/**
 * Body of POST /api/ops/plan for the edit-chunk operation. The NBT of a replaced part is sent as a string holding the
 * typed JSON. Refuses a spec without a change, and a body above the server limit.
 */
export function buildEditChunkBody(spec: EditChunkSpec): EditChunkBody {
  if (!Number.isInteger(spec.cx) || !Number.isInteger(spec.cz) || spec.dimension === "") return { ok: false, reason: "invalid" };
  const body: Record<string, unknown> = {
    type: "edit-chunk",
    dimension: spec.dimension,
    cx: spec.cx,
    cz: spec.cz,
    hashes: { region: spec.hashes.region, entities: spec.hashes.entities, poi: spec.hashes.poi },
  };
  let changes = 0;
  for (const part of PART_NAMES) {
    const plan = spec.parts[part];
    if (plan.kind === "replace") {
      body[part] = { kind: "replace", nbt: serializeTag(plan.tag) };
      changes++;
    } else if (plan.kind === "delete") {
      body[part] = { kind: "delete" };
      changes++;
    } else {
      body[part] = { kind: "keep" };
    }
  }
  if (changes === 0) return { ok: false, reason: "invalid" };
  const bytes = utf8Length(JSON.stringify(body));
  if (bytes > MAX_BODY_BYTES) return { ok: false, reason: "too_large" };
  return { ok: true, body, bytes };
}

/** Size of the request body a spec would produce (also when it is too large); 0 without any change. */
export function planBodyBytes(spec: EditChunkSpec): number {
  const r = buildEditChunkBody(spec);
  if (r.ok) return r.bytes;
  if (r.reason === "invalid") return 0;
  let bytes = 512;
  for (const part of PART_NAMES) {
    const plan = spec.parts[part];
    if (plan.kind === "replace") bytes += utf8Length(JSON.stringify(serializeTag(plan.tag)));
  }
  return bytes;
}
