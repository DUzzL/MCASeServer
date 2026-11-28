// Field catalogue and text generator of the "change fields" dialog. The generated text has the syntax of the server's
// ChangeParser: `Name = Value[, Name = Value ...]`. Pure code without DOM or i18n.

import { BIOMES, STATUSES } from "./registry";

export type FieldKind = "flag" | "int" | "long" | "choice" | "name" | "blocks" | "ranges" | "names" | "script";

export interface FieldDef {
  /** Name used in the text (FieldType.fieldName on the server). */
  name: string;
  kind: FieldKind;
  /** Fixed values of a "choice" field. */
  options?: readonly string[];
  /** Suggestions of a "name" field. */
  suggestions?: readonly string[];
  /** Placeholder / example value. */
  example: string;
  min?: number;
  max?: number;
  /** Whether "Change" (without force) only sets the tag where it exists (see the force toggle). */
  onlyExisting: boolean;
}

/** Oldest and newest DataVersion the server writes. */
export const MIN_DATA_VERSION = 2834;
export const MAX_DATA_VERSION = 5023;

/** In the order of FieldType on the server, which is also the order of the generated text. */
export const FIELD_DEFS: readonly FieldDef[] = [
  { name: "DataVersion", kind: "int", min: MIN_DATA_VERSION, max: MAX_DATA_VERSION, example: "4325", onlyExisting: true },
  { name: "InhabitedTime", kind: "long", example: "0", onlyExisting: true },
  { name: "Timestamp", kind: "int", min: -2147483648, max: 2147483647, example: "1700000000", onlyExisting: false },
  { name: "Compression", kind: "choice", options: ["gzip", "zlib", "none", "lz4"], example: "zlib", onlyExisting: false },
  { name: "LastUpdate", kind: "long", example: "0", onlyExisting: true },
  { name: "Status", kind: "name", suggestions: STATUSES, example: "full", onlyExisting: true },
  { name: "Biome", kind: "name", suggestions: BIOMES, example: "minecraft:plains", onlyExisting: true },
  { name: "ReplaceBlocks", kind: "blocks", example: "minecraft:stone=minecraft:dirt", onlyExisting: false },
  { name: "DeleteEntities", kind: "flag", example: "true", onlyExisting: false },
  { name: "DeleteSections", kind: "ranges", example: "-4:2,5", onlyExisting: false },
  { name: "FixStatus", kind: "flag", example: "true", onlyExisting: false },
  { name: "FixHeightmaps", kind: "flag", example: "true", onlyExisting: false },
  { name: "DeleteStructureReference", kind: "names", example: "Village, Mineshaft", onlyExisting: false },
  { name: "PreventRetrogen", kind: "flag", example: "true", onlyExisting: false },
  { name: "ForceBlend", kind: "flag", example: "true", onlyExisting: false },
  { name: "RemoveLightingInfo", kind: "flag", example: "true", onlyExisting: false },
  { name: "LightPopulated", kind: "choice", options: ["0", "1"], example: "1", onlyExisting: true },
  { name: "FixStructureReferences", kind: "flag", example: "true", onlyExisting: false },
];

/**
 * The change fields that run Groovy code on the server (Custom: a statement per chunk; Script: defines apply(chunk)).
 * They are not part of FIELD_DEFS: the dialog shows them in a separate, clearly marked advanced section, and the server
 * refuses them unless scripts are enabled and the session confirmed its password.
 */
export const SCRIPT_FIELD_DEFS: readonly FieldDef[] = [
  { name: "Custom", kind: "script", example: "// Groovy code, runs once per chunk", onlyExisting: false },
  { name: "Script", kind: "script", example: "def apply(chunk) {\n  // edit chunk.region here\n}", onlyExisting: false },
];

/** What the user entered for one field. */
export interface FieldInput {
  enabled: boolean;
  value: string;
}

export type FieldValue = { ok: true; value: string } | { ok: false; reason: "empty" | "invalid" };

const LONG_MIN = -(2n ** 63n);
const LONG_MAX = 2n ** 63n - 1n;

/**
 * Checks and normalises the entered value of a field. The result is the unquoted value as the server's parser reads
 * it; the server remains the authority (it knows the real name registries), so this only catches obvious mistakes.
 */
export function fieldValue(def: FieldDef, raw: string): FieldValue {
  const text = raw.trim();
  switch (def.kind) {
    case "flag":
      return { ok: true, value: "true" };
    case "int": {
      if (text === "") return { ok: false, reason: "empty" };
      if (!/^[+-]?[0-9]{1,10}$/.test(text)) return { ok: false, reason: "invalid" };
      const n = Number.parseInt(text, 10);
      if (n < (def.min ?? Number.MIN_SAFE_INTEGER) || n > (def.max ?? Number.MAX_SAFE_INTEGER)) return { ok: false, reason: "invalid" };
      return { ok: true, value: String(n) };
    }
    case "long": {
      if (text === "") return { ok: false, reason: "empty" };
      if (!/^[+-]?[0-9]{1,19}$/.test(text)) return { ok: false, reason: "invalid" };
      const n = BigInt(text);
      if (n < LONG_MIN || n > LONG_MAX) return { ok: false, reason: "invalid" };
      return { ok: true, value: n.toString() };
    }
    case "choice":
      if (text === "") return { ok: false, reason: "empty" };
      return def.options?.includes(text) === true ? { ok: true, value: text } : { ok: false, reason: "invalid" };
    case "name":
      if (text === "") return { ok: false, reason: "empty" };
      return /\s/.test(text) ? { ok: false, reason: "invalid" } : { ok: true, value: text };
    case "blocks": {
      // One `old=new` entry per line; the entries are joined with commas (commas inside SNBT stay in their line).
      const lines = raw.split(/\r?\n/).map((l) => l.trim()).filter((l) => l !== "");
      if (lines.length === 0) return { ok: false, reason: "empty" };
      if (lines.some((l) => !l.includes("=") || l.startsWith("=") || l.endsWith("="))) return { ok: false, reason: "invalid" };
      return { ok: true, value: lines.join(",") };
    }
    case "ranges":
      if (text === "") return { ok: false, reason: "empty" };
      return text === "true" || /^[-0-9:,\s]+$/.test(text) ? { ok: true, value: text } : { ok: false, reason: "invalid" };
    case "script":
      // Code is kept as typed (only the outer whitespace goes); the quoting escapes backslashes and quotes.
      return text === "" ? { ok: false, reason: "empty" } : { ok: true, value: text };
    case "names": {
      if (text === "") return { ok: false, reason: "empty" };
      const tokens = text.split(",").map((s) => s.trim());
      return tokens.some((s) => s === "") ? { ok: false, reason: "invalid" } : { ok: true, value: tokens.join(",") };
    }
  }
}

function isPlainChar(c: string): boolean {
  return (c >= "a" && c <= "z") || (c >= "A" && c <= "Z") || (c >= "0" && c <= "9") || c === "-" || c === "+";
}

/**
 * The value bare if it consists only of letters, digits, '-' and '+' (the characters the original MCA Selector accepts
 * unquoted), otherwise in double quotes with `"` and `\` escaped. Same rule as ChangeText.render on the server.
 */
export function renderValue(value: string): string {
  if (value !== "" && [...value].every(isPlainChar)) return value;
  let out = '"';
  for (const c of value) out += c === '"' || c === "\\" ? "\\" + c : c;
  return out + '"';
}

export interface GeneratedChange {
  /** `Name = Value, ...` for all enabled fields with a valid value, in the order of FIELD_DEFS. */
  text: string;
  /** Enabled fields without a usable value. */
  invalid: string[];
  /** Fields in the text. */
  count: number;
}

export function generateChangeText(inputs: Readonly<Record<string, FieldInput | undefined>>): GeneratedChange {
  const parts: string[] = [];
  const invalid: string[] = [];
  for (const def of [...FIELD_DEFS, ...SCRIPT_FIELD_DEFS]) {
    const input = inputs[def.name];
    if (input === undefined || !input.enabled) continue;
    const value = fieldValue(def, input.value);
    if (value.ok) parts.push(def.name + " = " + renderValue(value.value));
    else invalid.push(def.name);
  }
  return { text: parts.join(", "), invalid, count: parts.length };
}
