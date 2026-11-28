// Tile loading and caching for the map: only existing regions are requested, at most MAX_CONCURRENT fetches run at
// once, requests that left the wanted set are aborted, and decoded bitmaps live in a size-bounded LRU cache.
// Responses carry ETag + no-cache, so plain fetch() (no cache override) lets the browser revalidate cheaply.

import { resourceUrl } from "../api";
import { regionKey } from "../selection";
import type { TileScale } from "./viewport";

export type RenderMode = "default" | "caves" | "layer";

export interface RenderSettings {
  height: number;
  mode: RenderMode;
  shade: boolean;
  water: boolean;
  altitude: boolean;
}

/** Why images are missing: "busy" while the server answers 503, "failed" after render or network errors. */
export type TileProblem = "none" | "busy" | "failed";

export type Wanted = { kind: "tile"; rx: number; rz: number; scale: TileScale } | { kind: "overview"; gx: number; gz: number };

interface Request {
  key: string;
  item: Wanted;
}

const MAX_CONCURRENT = 6;
const MAX_ENTRIES = 1500;
/** Memory budget of decoded bitmaps. */
export const TILE_BYTE_BUDGET = 192 * 1024 * 1024;
const MAX_BACKOFF_MS = 30_000;
const MAX_RETRY_ENTRIES = 4000;

/** LRU cache of decoded bitmaps; null marks "the server has no image here" (204). Bitmaps are closed on eviction. */
export class BitmapCache {
  private readonly map = new Map<string, ImageBitmap | null>();
  private bytes = 0;

  constructor(
    private readonly maxEntries = MAX_ENTRIES,
    private readonly byteBudget = TILE_BYTE_BUDGET,
  ) {}

  get(key: string): ImageBitmap | null | undefined {
    const value = this.map.get(key);
    if (value === undefined) return undefined;
    this.map.delete(key);
    this.map.set(key, value);
    return value;
  }

  has(key: string): boolean {
    return this.map.has(key);
  }

  set(key: string, value: ImageBitmap | null): void {
    this.remove(key);
    this.map.set(key, value);
    this.bytes += cost(value);
    while ((this.map.size > this.maxEntries || this.bytes > this.byteBudget) && this.map.size > 1) {
      const oldest = this.map.keys().next();
      if (oldest.done === true) break;
      this.remove(oldest.value);
    }
  }

  private remove(key: string): void {
    const value = this.map.get(key);
    if (value === undefined) return;
    this.map.delete(key);
    this.bytes -= cost(value);
    value?.close();
  }

  clear(): void {
    for (const value of this.map.values()) value?.close();
    this.map.clear();
    this.bytes = 0;
  }
}

function cost(value: ImageBitmap | null): number {
  return value === null ? 0 : value.width * value.height * 4;
}

export class TileManager {
  private readonly cache = new BitmapCache();
  private regions = new Set<number>();
  private groups = new Set<number>();
  private dimension = "";
  private settings: RenderSettings = { height: 319, mode: "default", shade: true, water: true, altitude: true };
  private generation = 0;
  private wanted: Request[] = [];
  private readonly inflight = new Map<string, AbortController>();
  private readonly retry = new Map<string, { at: number; fails: number }>();
  private timer: number | null = null;
  private disposed = false;

  /** Outcome of the latest finished request; cleared by any successful answer. */
  problem: TileProblem = "none";

  /** Changes whenever tile URLs change or the region list was replaced; the map uses it to invalidate its plan. */
  signature = "";
  bounds: { x0: number; x1: number; z0: number; z1: number } | null = null;

  constructor(private readonly onUpdate: () => void) {}

  get regionCount(): number {
    return this.regions.size;
  }

  setWorld(dimension: string, regionList: ReadonlyArray<ReadonlyArray<number>>): void {
    this.cancelAll();
    this.cache.clear();
    this.retry.clear();
    this.dimension = dimension;
    this.regions = new Set();
    this.groups = new Set();
    let bounds: { x0: number; x1: number; z0: number; z1: number } | null = null;
    for (const row of regionList) {
      const x = row[0];
      const z = row[1];
      if (x === undefined || z === undefined || !Number.isInteger(x) || !Number.isInteger(z)) continue;
      this.regions.add(regionKey(x, z));
      this.groups.add(regionKey(x >> 3, z >> 3));
      bounds =
        bounds === null
          ? { x0: x, x1: x, z0: z, z1: z }
          : { x0: Math.min(bounds.x0, x), x1: Math.max(bounds.x1, x), z0: Math.min(bounds.z0, z), z1: Math.max(bounds.z1, z) };
    }
    this.bounds = bounds;
    this.generation++;
    this.updateSignature();
    this.onUpdate();
  }

  setRender(settings: RenderSettings): void {
    this.settings = { ...settings };
    this.updateSignature();
    this.onUpdate();
  }

  /** Forgets all images and fetches them again (the server revalidates through ETag). */
  reload(): void {
    this.cancelAll();
    this.cache.clear();
    this.retry.clear();
    this.generation++;
    this.updateSignature();
    this.onUpdate();
  }

  private updateSignature(): void {
    const s = this.settings;
    this.signature = [this.dimension, this.generation, s.height, s.mode, s.shade ? 1 : 0, s.water ? 1 : 0, s.altitude ? 1 : 0].join("|");
  }

  hasRegion(rx: number, rz: number): boolean {
    return this.regions.has(regionKey(rx, rz));
  }

  hasGroup(gx: number, gz: number): boolean {
    return this.groups.has(regionKey(gx, gz));
  }

  private tileKey(rx: number, rz: number, scale: number): string {
    return this.signature + "|t|" + rx + "|" + rz + "|" + scale;
  }

  private overviewKey(gx: number, gz: number): string {
    return this.dimension + "|" + this.generation + "|o|" + gx + "|" + gz;
  }

  /** Decoded tile; null if the server has none, undefined if not (yet) loaded. */
  getTile(rx: number, rz: number, scale: number): ImageBitmap | null | undefined {
    return this.cache.get(this.tileKey(rx, rz, scale));
  }

  getOverview(gx: number, gz: number): ImageBitmap | null | undefined {
    return this.cache.get(this.overviewKey(gx, gz));
  }

  /** Sets the wanted images in priority order (centre first). Everything in flight that is not wanted is aborted. */
  setWanted(items: Wanted[]): void {
    if (this.disposed) return;
    this.wanted = items.map((item) => ({
      key: item.kind === "tile" ? this.tileKey(item.rx, item.rz, item.scale) : this.overviewKey(item.gx, item.gz),
      item,
    }));
    const keep = new Set(this.wanted.map((r) => r.key));
    for (const [key, controller] of this.inflight) {
      if (!keep.has(key)) {
        this.inflight.delete(key);
        controller.abort();
      }
    }
    this.pump();
  }

  private pump(): void {
    if (this.disposed) return;
    const now = performance.now();
    let nextRetry = Number.POSITIVE_INFINITY;
    for (const request of this.wanted) {
      if (this.inflight.size >= MAX_CONCURRENT) break;
      if (this.cache.has(request.key) || this.inflight.has(request.key)) continue;
      const retry = this.retry.get(request.key);
      if (retry !== undefined && retry.at > now) {
        nextRetry = Math.min(nextRetry, retry.at);
        continue;
      }
      const controller = new AbortController();
      this.inflight.set(request.key, controller);
      void this.load(request, controller);
    }
    // A waiting request does not occupy a slot: it is simply picked up again by this timer.
    if (this.timer !== null) {
      window.clearTimeout(this.timer);
      this.timer = null;
    }
    if (Number.isFinite(nextRetry)) {
      this.timer = window.setTimeout(() => {
        this.timer = null;
        this.pump();
      }, Math.max(50, nextRetry - now));
    }
  }

  private urlFor(item: Wanted): string {
    if (item.kind === "overview") return resourceUrl("/api/overview", { dim: this.dimension, gx: item.gx, gz: item.gz });
    const s = this.settings;
    return resourceUrl("/api/tile", {
      dim: this.dimension,
      x: item.rx,
      z: item.rz,
      scale: item.scale,
      height: s.height,
      mode: s.mode,
      shade: s.shade ? 1 : 0,
      water: s.water ? 1 : 0,
      altitude: s.altitude ? 1 : 0,
    });
  }

  private async load(request: Request, controller: AbortController): Promise<void> {
    const { key } = request;
    try {
      const response = await fetch(this.urlFor(request.item), { credentials: "same-origin", signal: controller.signal });
      if (response.status === 200) {
        const bitmap = await createImageBitmap(await response.blob());
        if (controller.signal.aborted || this.disposed) {
          bitmap.close();
          return;
        }
        this.retry.delete(key);
        this.cache.set(key, bitmap);
        this.problem = "none";
      } else if (response.status === 204) {
        this.retry.delete(key);
        this.cache.set(key, null);
        this.problem = "none";
      } else if (response.status === 503) {
        const seconds = Number.parseInt(response.headers.get("retry-after") ?? "", 10);
        this.scheduleRetry(key, Number.isNaN(seconds) ? 0 : seconds * 1000);
        this.problem = "busy";
      } else {
        this.scheduleRetry(key, 0);
        this.problem = "failed";
      }
    } catch {
      if (!controller.signal.aborted) {
        this.scheduleRetry(key, 0);
        this.problem = "failed";
      }
    } finally {
      if (this.inflight.get(key) === controller) this.inflight.delete(key);
      if (!this.disposed) {
        this.pump();
        this.onUpdate();
      }
    }
  }

  private scheduleRetry(key: string, minimumMs: number): void {
    if (this.retry.size > MAX_RETRY_ENTRIES) this.retry.clear();
    const fails = (this.retry.get(key)?.fails ?? 0) + 1;
    const delay = Math.min(MAX_BACKOFF_MS, Math.max(minimumMs, 500 * 2 ** (fails - 1)));
    this.retry.set(key, { at: performance.now() + delay, fails });
  }

  private cancelAll(): void {
    for (const controller of this.inflight.values()) controller.abort();
    this.inflight.clear();
    this.wanted = [];
    if (this.timer !== null) {
      window.clearTimeout(this.timer);
      this.timer = null;
    }
  }

  dispose(): void {
    this.disposed = true;
    this.cancelAll();
    this.cache.clear();
    this.retry.clear();
  }
}
