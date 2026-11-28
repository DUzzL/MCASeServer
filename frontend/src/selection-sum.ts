// "Sum of the selection": the values of the active overlay added up over the selected chunks. Pure aggregation (no DOM,
// no network): the caller fetches the 1024 values of each affected region. Values are decimal strings of up to 64 bits,
// so all arithmetic uses BigInt.

import type { Selection } from "./selection";

/** Most regions one summation reads; every region costs one request. */
export const MAX_SUM_REGIONS = 2000;

export interface SumStats {
  /** Sum over the selected chunks that have a value. */
  sum: bigint;
  /** Selected chunks that have a value. */
  count: number;
  /** Selected chunks without a value (missing, unreadable, or not supported for the overlay type). */
  missing: number;
  min: bigint | null;
  max: bigint | null;
}

export function emptySum(): SumStats {
  return { sum: 0n, count: 0, missing: 0, min: null, max: null };
}

/**
 * Adds the selected chunks of one region to the statistics. `values` are the 1024 values of the region (null = no
 * value), indexed x + z * 32 as the server numbers them. Values that are not decimal integers count as missing.
 */
export function addRegionValues(stats: SumStats, selection: Selection, rx: number, rz: number, values: ReadonlyArray<string | null>): void {
  if (selection.regionState(rx, rz) === "none") return;
  for (let lz = 0; lz < 32; lz++) {
    for (let lx = 0; lx < 32; lx++) {
      if (!selection.isChunkSelected(rx * 32 + lx, rz * 32 + lz)) continue;
      const text = values[lx + lz * 32];
      let value: bigint | null = null;
      if (typeof text === "string" && /^-?\d{1,19}$/.test(text)) value = BigInt(text);
      if (value === null) {
        stats.missing++;
        continue;
      }
      stats.sum += value;
      stats.count++;
      if (stats.min === null || value < stats.min) stats.min = value;
      if (stats.max === null || value > stats.max) stats.max = value;
    }
  }
}

/**
 * The existing regions that hold selected chunks, in the order of `existing`. An inverted selection counts all existing
 * regions except those it excludes completely; chunks of regions that do not exist have no values anyway.
 */
export function regionsToSum(selection: Selection, existing: ReadonlyArray<readonly [number, number]>): Array<[number, number]> {
  const result: Array<[number, number]> = [];
  for (const [rx, rz] of existing) {
    if (selection.regionState(rx, rz) !== "none") result.push([rx, rz]);
  }
  return result;
}

/** The average rounded half away from zero to `digits` decimals, as exact decimal text; null without values. */
export function averageText(stats: SumStats, digits: number): string | null {
  if (stats.count === 0) return null;
  const scale = 10n ** BigInt(digits);
  const count = BigInt(stats.count);
  const negative = stats.sum < 0n;
  const abs = negative ? -stats.sum : stats.sum;
  const scaled = (abs * scale * 2n + count) / (count * 2n);
  const whole = scaled / scale;
  const fraction = scaled % scale;
  const sign = negative && scaled !== 0n ? "-" : "";
  return digits === 0 ? sign + whole.toString() : sign + whole.toString() + "." + fraction.toString().padStart(digits, "0");
}

/** Exact decimal text such as "-1234.50" in the locale's grouping and decimal separator; other text is returned as is. */
export function formatDecimalText(text: string, locale: string): string {
  const match = /^(-?)(\d+)(?:\.(\d+))?$/.exec(text);
  if (match === null) return text;
  const [, sign = "", whole = "0", fraction] = match;
  const grouped = BigInt(whole).toLocaleString(locale);
  if (fraction === undefined) return sign + grouped;
  const separator = (1.1).toLocaleString(locale).charAt(1);
  return sign + grouped + separator + fraction;
}
