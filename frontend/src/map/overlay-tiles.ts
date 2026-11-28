// Overlay tile layer: one coloured image per region and tile scale, drawn over the region tiles. It uses the same tile
// grid and scales as TileManager (GET /api/overlay returns an image of the size and position of the region tile), but has
// its own cache and a low fetch concurrency, because computing overlay values makes the server read whole region files.

import { resourceUrl } from "../api";
import type { OverlayParams } from "../overlay-model";
import { regionKey } from "../selection";
import { BitmapCache } from "./tiles";

export interface OverlayTileKey {
  rx: number;
  rz: number;
  scale: number;
}

const MAX_CONCURRENT = 3;
const MAX_ENTRIES = 1000;
const BYTE_BUDGET = 128 * 1024 * 1024;
const MAX_BACKOFF_MS = 30_000;
const MAX_RETRY_ENTRIES = 2000;

interface Request {
  key: string;
  item: OverlayTileKey;
}

export class OverlayTileLayer {
  private readonly cache = new BitmapCache(MAX_ENTRIES, BYTE_BUDGET);
  private params: OverlayParams | null = null;
  private paramsText = "";
  private dimension = "";
  private generation = 0;
  private wanted: Request[] = [];
  private readonly inflight = new Map<string, AbortController>();
  private readonly retry = new Map<string, { at: number; fails: number }>();
  private timer: number | null = null;
  private disposed = false;
  private rejected = false;

  /** Changes whenever tile URLs change; the map uses it to invalidate its plan. */
  signature = "";

  constructor(
    private readonly onUpdate: () => void,
    /** The server refused the definition (400 bad_overlay) or the layer failed permanently. */
    private readonly onRejected: () => void,
  ) {}

  get active(): boolean {
    return this.params !== null;
  }

  /** True after the server refused the current definition. */
  get failed(): boolean {
    return this.rejected;
  }

  /** The dimension changed or the world was modified: forget all images. */
  setWorld(dimension: string): void {
    this.cancelAll();
    this.cache.clear();
    this.retry.clear();
    this.dimension = dimension;
    this.generation++;
    this.rejected = false;
    this.updateSignature();
    this.onUpdate();
  }

  /** Sets the overlay to draw (parameters as built by overlayParams), or null for none. */
  setOverlay(params: OverlayParams | null, key: string): void {
    if (key === this.paramsText && (params === null) === (this.params === null)) return;
    this.cancelAll();
    this.cache.clear();
    this.retry.clear();
    this.params = params;
    this.paramsText = key;
    this.generation++;
    this.rejected = false;
    this.updateSignature();
    this.onUpdate();
  }

  /** Forgets all images and fetches them again. */
  reload(): void {
    this.setWorld(this.dimension);
  }

  private updateSignature(): void {
    this.signature = this.params === null ? "" : this.dimension + "|" + this.generation + "|" + this.paramsText;
  }

  private tileKey(rx: number, rz: number, scale: number): string {
    return this.signature + "|" + regionKey(rx, rz) + "|" + scale;
  }

  /** Decoded overlay tile; null if the server has none (no values), undefined if not (yet) loaded. */
  getTile(rx: number, rz: number, scale: number): ImageBitmap | null | undefined {
    if (this.params === null) return undefined;
    return this.cache.get(this.tileKey(rx, rz, scale));
  }

  /** The tiles to load in priority order (centre first). Everything in flight that is not wanted is aborted. */
  setWanted(items: OverlayTileKey[]): void {
    if (this.disposed) return;
    if (this.params === null) {
      this.wanted = [];
      this.cancelInflight();
      return;
    }
    this.wanted = items.map((item) => ({ key: this.tileKey(item.rx, item.rz, item.scale), item }));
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
    if (this.disposed || this.params === null || this.rejected) return;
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

  private urlFor(item: OverlayTileKey): string {
    return resourceUrl("/api/overlay", { dim: this.dimension, x: item.rx, z: item.rz, scale: item.scale, ...(this.params ?? {}) });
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
      } else if (response.status === 204) {
        this.retry.delete(key);
        this.cache.set(key, null);
      } else if (response.status === 503) {
        const seconds = Number.parseInt(response.headers.get("retry-after") ?? "", 10);
        this.scheduleRetry(key, Number.isNaN(seconds) ? 0 : seconds * 1000);
      } else if (response.status === 400) {
        // The definition itself is refused: retrying cannot help.
        if (!controller.signal.aborted && !this.rejected) {
          this.rejected = true;
          this.onRejected();
        }
      } else {
        this.scheduleRetry(key, 0);
      }
    } catch {
      if (!controller.signal.aborted) this.scheduleRetry(key, 0);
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
    const delay = Math.min(MAX_BACKOFF_MS, Math.max(minimumMs, 1000 * 2 ** (fails - 1)));
    this.retry.set(key, { at: performance.now() + delay, fails });
  }

  private cancelInflight(): void {
    for (const controller of this.inflight.values()) controller.abort();
    this.inflight.clear();
  }

  private cancelAll(): void {
    this.cancelInflight();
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
