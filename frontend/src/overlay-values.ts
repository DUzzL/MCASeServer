// Overlay values for the hover tooltip: GET /api/overlay/values returns the values of the 1024 chunks of one region. They
// are fetched once per region and overlay definition, kept in a small LRU cache, and only after the pointer rested in
// the region for a moment; at most one request is in flight and a newer region replaces an older, still wanted one.

import { get } from "./api";
import type { OverlayParams } from "./overlay-model";

export type ValueState =
  /** No overlay, or nothing to look up. */
  | { kind: "off" }
  | { kind: "loading" }
  /** The chunk has no value (missing, unreadable or not supported for the type). */
  | { kind: "empty" }
  | { kind: "value"; text: string }
  | { kind: "error" };

interface RegionValues {
  values: Array<string | null>;
}

interface Failure {
  retryAt: number;
}

const FETCH_DELAY_MS = 150;
const DEFAULT_RETRY_MS = 3000;
const MAX_REGIONS = 48;

/** Parses the response of /api/overlay/values; null if the shape is wrong. Values stay decimal strings (64 bit). */
export function parseRegionValues(data: unknown): RegionValues | null {
  if (data === null || typeof data !== "object" || Array.isArray(data)) return null;
  const values = (data as Record<string, unknown>)["values"];
  if (!Array.isArray(values) || values.length !== 1024) return null;
  const result: Array<string | null> = [];
  for (const item of values as unknown[]) {
    if (item === null) result.push(null);
    else if (typeof item === "string" && /^-?\d{1,19}$/.test(item)) result.push(item);
    else return null;
  }
  return { values: result };
}

/** Index of a chunk within its region, as the server numbers them (x + z * 32). */
export function localIndex(chunkX: number, chunkZ: number): number {
  return (chunkX & 31) + (chunkZ & 31) * 32;
}

export type RegionFetch = { ok: true; values: Array<string | null> } | { ok: false; code: string; retryAfterSeconds: number };

/** Fetches the values of one region without touching the hover cache (used by the sum over a selection). */
export async function fetchRegionValues(dimension: string, params: OverlayParams, rx: number, rz: number, signal?: AbortSignal): Promise<RegionFetch> {
  const query = new URLSearchParams({ dim: dimension, x: String(rx), z: String(rz), ...params });
  const result = await get<unknown>("/api/overlay/values?" + query.toString(), signal);
  if (!result.ok) return { ok: false, code: result.error.code, retryAfterSeconds: result.error.retryAfterSeconds };
  const parsed = parseRegionValues(result.data);
  return parsed === null ? { ok: false, code: "generic", retryAfterSeconds: 0 } : { ok: true, values: parsed.values };
}

export class OverlayValues {
  private dimension = "";
  private params: OverlayParams | null = null;
  private paramsKey = "";
  private generation = 0;
  private readonly cache = new Map<string, RegionValues | Failure>();
  private wantedKey: string | null = null;
  private wanted: { rx: number; rz: number } | null = null;
  private inflightKey: string | null = null;
  private controller: AbortController | null = null;
  private timer: number | null = null;
  private disposed = false;

  constructor(private readonly onChange: () => void) {}

  /** The overlay whose values are shown, or null for none. */
  setOverlay(dimension: string, params: OverlayParams | null, key: string): void {
    if (dimension === this.dimension && key === this.paramsKey && (params === null) === (this.params === null)) return;
    this.dimension = dimension;
    this.params = params;
    this.paramsKey = key;
    this.reset();
  }

  /** The world changed (write, reload): cached values are outdated. */
  clear(): void {
    this.reset();
  }

  private reset(): void {
    this.generation++;
    this.cache.clear();
    this.wanted = null;
    this.wantedKey = null;
    this.cancelFetch();
  }

  private cacheKey(rx: number, rz: number): string {
    return this.generation + "|" + rx + "|" + rz;
  }

  /** The state of one chunk. Schedules the fetch of its region if the values are not known yet. */
  lookup(chunkX: number, chunkZ: number): ValueState {
    if (this.params === null || this.dimension === "") return { kind: "off" };
    const rx = chunkX >> 5;
    const rz = chunkZ >> 5;
    const key = this.cacheKey(rx, rz);
    const entry = this.cache.get(key);
    if (entry !== undefined && "values" in entry) {
      this.cache.delete(key);
      this.cache.set(key, entry); // most recently used
      const text = entry.values[localIndex(chunkX, chunkZ)];
      return text === null || text === undefined ? { kind: "empty" } : { kind: "value", text };
    }
    if (entry !== undefined && entry.retryAt > Date.now()) return { kind: "error" };
    this.want(rx, rz, key);
    return { kind: "loading" };
  }

  /** The cached values of a region (without marking them as recently used), or null if they are not cached. */
  peekRegion(rx: number, rz: number): Array<string | null> | null {
    if (this.params === null) return null;
    const entry = this.cache.get(this.cacheKey(rx, rz));
    return entry !== undefined && "values" in entry ? entry.values : null;
  }

  /** The pointer left the map: nothing is wanted any more. */
  idle(): void {
    this.wanted = null;
    this.wantedKey = null;
    if (this.timer !== null) {
      window.clearTimeout(this.timer);
      this.timer = null;
    }
  }

  private want(rx: number, rz: number, key: string): void {
    if (this.wantedKey === key) return;
    this.wanted = { rx, rz };
    this.wantedKey = key;
    if (this.inflightKey !== null && this.inflightKey !== key) this.cancelFetch();
    if (this.inflightKey === key) return;
    if (this.timer !== null) window.clearTimeout(this.timer);
    this.timer = window.setTimeout(() => {
      this.timer = null;
      void this.fetchWanted();
    }, FETCH_DELAY_MS);
  }

  private cancelFetch(): void {
    this.controller?.abort();
    this.controller = null;
    this.inflightKey = null;
  }

  private async fetchWanted(): Promise<void> {
    const target = this.wanted;
    const key = this.wantedKey;
    const params = this.params;
    if (this.disposed || target === null || key === null || params === null || this.inflightKey !== null) return;
    this.inflightKey = key;
    const controller = new AbortController();
    this.controller = controller;
    const query = new URLSearchParams({ dim: this.dimension, x: String(target.rx), z: String(target.rz), ...params });
    const result = await get<unknown>("/api/overlay/values?" + query.toString(), controller.signal);
    if (controller.signal.aborted || this.disposed) return;
    this.inflightKey = null;
    this.controller = null;
    if (result.ok) {
      const parsed = parseRegionValues(result.data);
      this.store(key, parsed ?? { retryAt: Date.now() + DEFAULT_RETRY_MS });
    } else {
      const wait = result.error.retryAfterSeconds > 0 ? result.error.retryAfterSeconds * 1000 : DEFAULT_RETRY_MS;
      // A refused definition (400) is not retried soon.
      this.store(key, { retryAt: Date.now() + (result.error.status === 400 ? 60_000 : wait) });
    }
    // A failed region may be asked for again once its pause is over.
    if (this.wantedKey === key) this.wantedKey = null;
    this.onChange();
  }

  private store(key: string, entry: RegionValues | Failure): void {
    this.cache.delete(key);
    this.cache.set(key, entry);
    while (this.cache.size > MAX_REGIONS) {
      const oldest = this.cache.keys().next();
      if (oldest.done === true) break;
      this.cache.delete(oldest.value);
    }
  }

  dispose(): void {
    this.disposed = true;
    this.idle();
    this.cancelFetch();
    this.cache.clear();
  }
}
