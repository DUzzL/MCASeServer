// Pure helpers for Groovy scripts (the filters Custom and Script, the change fields Custom and Script). Scripts run
// arbitrary code on the server, so the server refuses them unless the feature is switched on and the session confirmed
// its password recently. This module maps the refusal codes to what the panel does and builds script filter terms.
// No DOM, no i18n.

import { formatValue, parseFilter } from "./filter-syntax";

/** What a refusal means: the feature is off on the server, or the session has to confirm its password first. */
export type ScriptRefusal = "disabled" | "step-up";

/** Error codes of the API (HTTP 400/403) and of /api/filter/validate (field `code`). */
export const SCRIPTS_DISABLED = "scripts_disabled";
export const SCRIPTS_REQUIRE_STEP_UP = "scripts_require_step_up";

/** The refusal an API error code stands for, or null for every other code. */
export function scriptRefusal(code: string): ScriptRefusal | null {
  if (code === SCRIPTS_DISABLED) return "disabled";
  if (code === SCRIPTS_REQUIRE_STEP_UP) return "step-up";
  return null;
}

/** Longest filter or change text the server accepts when scripts are enabled (characters). */
export const MAX_SCRIPT_TEXT = 256 * 1024;

export type ScriptFilterType = "Custom" | "Script";

export interface ScriptFilterInfo {
  name: ScriptFilterType;
  /** Comparators the server accepts: Custom may be negated, Script only has "=". */
  comparators: readonly string[];
}

export const SCRIPT_FILTERS: readonly ScriptFilterInfo[] = [
  { name: "Custom", comparators: ["=", "!="] },
  { name: "Script", comparators: ["="] },
];

/** Names of the change fields that run code, in the order of the server's field list. */
export const SCRIPT_FIELDS: readonly string[] = ["Custom", "Script"];

/** Whether a filter text contains a script condition (approximation by shape; the server decides). */
export function usesScriptFilter(text: string): boolean {
  return /(^|[\s(!])(Custom|Script)\s+!?=(\s|")/.test(text);
}

/** Whether a change text contains a script field (approximation by shape; the server decides). */
export function usesScriptField(text: string): boolean {
  return /(^|,)\s*(Custom|Script)\s*=/.test(text);
}

/** The filter condition `Type Comparator "code"` with the code quoted and escaped as the server's parser expects. */
export function scriptFilterTerm(type: ScriptFilterType, comparator: string, code: string): string {
  const info = SCRIPT_FILTERS.find((f) => f.name === type);
  const op = info !== undefined && info.comparators.includes(comparator) ? comparator : (info?.comparators[0] ?? "=");
  return type + " " + op + " " + formatValue(code);
}

/**
 * Appends a condition to a filter text with AND. A text that is more than one condition is put in parentheses first, so
 * the new condition is combined with the whole text.
 */
export function appendFilterTerm(text: string, term: string): string {
  const trimmed = text.trim();
  if (trimmed === "") return term;
  const parsed = parseFilter(trimmed);
  const single = parsed.ok && parsed.root.terms.length <= 1;
  return (single ? trimmed : "(" + trimmed + ")") + " AND " + term;
}
