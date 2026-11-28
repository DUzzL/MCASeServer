// Runs the sum over a selection: reads the affected regions one after the other (cached hover values are reused, other
// regions are fetched without filling the hover cache), reports progress and can be cancelled. Aggregation itself is in
// selection-sum.ts.

import type { OverlayParams } from "./overlay-model";
import { fetchRegionValues } from "./overlay-values";
import type { Selection } from "./selection";
import { MAX_SUM_REGIONS, addRegionValues, emptySum, regionsToSum, type SumStats } from "./selection-sum";

export type SumOutcome =
  | { kind: "done"; stats: SumStats; regions: number }
  | { kind: "cancelled" }
  | { kind: "error"; code: string }
  | { kind: "too_many"; regions: number };

export interface SumInput {
  dimension: string;
  params: OverlayParams;
  /** A copy of the selection; it must not change during the run. */
  selection: Selection;
  existing: ReadonlyArray<readonly [number, number]>;
  /** Values of a region from the hover cache, if cached. */
  peek: (rx: number, rz: number) => Array<string | null> | null;
  onProgress: (done: number, total: number) => void;
  signal: AbortSignal;
}

const MAX_RETRIES = 3;
const MAX_WAIT_MS = 10_000;

function wait(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    const timer = window.setTimeout(resolve, ms);
    signal.addEventListener(
      "abort",
      () => {
        window.clearTimeout(timer);
        resolve();
      },
      { once: true },
    );
  });
}

export async function runSum(input: SumInput): Promise<SumOutcome> {
  const regions = regionsToSum(input.selection, input.existing);
  if (regions.length > MAX_SUM_REGIONS) return { kind: "too_many", regions: regions.length };
  const stats = emptySum();
  input.onProgress(0, regions.length);
  for (let i = 0; i < regions.length; i++) {
    if (input.signal.aborted) return { kind: "cancelled" };
    const [rx, rz] = regions[i] ?? [0, 0];
    let values = input.peek(rx, rz);
    for (let attempt = 0; values === null; attempt++) {
      const fetched = await fetchRegionValues(input.dimension, input.params, rx, rz, input.signal);
      if (input.signal.aborted) return { kind: "cancelled" };
      if (fetched.ok) {
        values = fetched.values;
      } else if (fetched.code === "rate_limited" && attempt < MAX_RETRIES) {
        await wait(Math.min(MAX_WAIT_MS, Math.max(1, fetched.retryAfterSeconds) * 1000), input.signal);
      } else {
        return { kind: "error", code: fetched.code };
      }
    }
    addRegionValues(stats, input.selection, rx, rz, values);
    input.onProgress(i + 1, regions.length);
  }
  return { kind: "done", stats, regions: regions.length };
}
