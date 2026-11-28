// Canvas map: rendering (tiles, grids, selection overlay) and input (mouse, keyboard, touch). All world coordinates
// are blocks; the canvas is devicePixelRatio aware, i.e. drawing happens in device pixels and view maths in CSS pixels.
// Colours come from CSS custom properties (see styles.css), so nothing is hard-coded here and no inline style is used.

import { FULL, Selection, blockToChunk, blockToRegion, entryCount, type RegionEntry } from "../selection";
import type { OverlayTileLayer } from "./overlay-tiles";
import { TILE_BYTE_BUDGET, type TileManager, type Wanted } from "./tiles";
import {
  chooseTileScale,
  clampScale,
  isChunkMode,
  screenToWorld,
  visibleRegions,
  zoomAt,
  TILE_SCALES,
  type RegionRange,
  type TileScale,
  type View,
} from "./viewport";

export type Tool = "pan" | "select" | "deselect";

export interface CursorInfo {
  blockX: number;
  blockZ: number;
  chunkX: number;
  chunkZ: number;
  regionX: number;
  regionZ: number;
}

export interface MapHooks {
  /** Pointer position in world coordinates, or null when the pointer left the map. */
  onCursor: (info: CursorInfo | null) => void;
  /** View centre or scale changed. */
  onView: (cx: number, cz: number, scale: number) => void;
}

interface Palette {
  bgA: string;
  bgB: string;
  selFill: string;
  selStroke: string;
  removeStroke: string;
  gridRegion: string;
  gridChunk: string;
  cursor: string;
  tipBg: string;
  tipFg: string;
  tipBorder: string;
}

interface Point {
  x: number;
  z: number;
}

type Gesture =
  | { type: "pan"; id: number; lastX: number; lastY: number }
  | { type: "select"; id: number; add: boolean; start: Point; current: Point }
  | { type: "pinch"; lastDist: number; lastMidX: number; lastMidY: number };

const MAX_PLAN_REGIONS = 1000;
/** Opacity of the overlay over the map; the image export blends at the same 50 %. */
const OVERLAY_ALPHA = 0.5;
const BASE_KEY_SPEED = 600; // CSS pixels per second
const FAST_KEY_FACTOR = 3;
const ZOOM_KEY_FACTOR = 1.25;
const MOVE_KEYS = new Set(["KeyW", "KeyA", "KeyS", "KeyD", "ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight"]);

export class MapView {
  readonly canvas: HTMLCanvasElement;
  readonly view: View = { cx: 0, cz: 0, scale: 1, width: 300, height: 300 };
  private readonly ctx: CanvasRenderingContext2D;
  private overlay: HTMLCanvasElement | null = null;
  private pattern: CanvasPattern | null = null;
  private patternSize = 0;
  private dpr = 1;
  private palette: Palette = fallbackPalette();
  private selection: Selection;
  private unsubscribeSelection: () => void;
  private tool: Tool = "select";
  private regionGrid = true;
  private chunkGrid = true;
  private pointers = new Map<number, Point>();
  private gesture: Gesture | null = null;
  private hover: Point | null = null; // world position of a hovering mouse pointer
  private pointerIsMouse = true;
  private heldKeys = new Set<string>();
  private shiftHeld = false;
  private raf: number | null = null;
  private lastFrameTime = 0;
  private dirty = true;
  private disposed = false;
  private planSignature = "";
  private overlayLayer: OverlayTileLayer | null = null;
  private tipText: string | null = null;
  private capturing = false;
  private notified = "";
  private readonly resizeObserver: ResizeObserver;
  private readonly colorQuery: MediaQueryList;
  private readonly listeners: Array<() => void> = [];

  constructor(
    private readonly tiles: TileManager,
    selection: Selection,
    private readonly hooks: MapHooks,
  ) {
    this.canvas = document.createElement("canvas");
    this.canvas.className = "map-canvas";
    this.canvas.tabIndex = 0;
    const ctx = this.canvas.getContext("2d", { alpha: false });
    if (ctx === null) throw new Error("2d canvas unavailable");
    this.ctx = ctx;
    this.selection = selection;
    this.unsubscribeSelection = selection.subscribe(() => this.requestRender());
    this.canvas.dataset["tool"] = this.tool;

    this.on(this.canvas, "pointerdown", (e) => this.onPointerDown(e));
    this.on(this.canvas, "pointermove", (e) => this.onPointerMove(e));
    this.on(this.canvas, "pointerup", (e) => this.onPointerUp(e, true));
    this.on(this.canvas, "pointercancel", (e) => this.onPointerUp(e, false));
    this.on(this.canvas, "pointerleave", (e) => {
      if (e.pointerType === "mouse" && this.gesture === null) this.setHover(null);
    });
    this.on(this.canvas, "wheel", (e) => this.onWheel(e), { passive: false });
    this.on(this.canvas, "contextmenu", (e) => e.preventDefault());
    this.on(this.canvas, "blur", () => this.releaseKeys());
    this.on(window, "blur", () => this.releaseKeys());
    this.on(window, "resize", () => this.resize());

    this.resizeObserver = new ResizeObserver(() => this.resize());
    this.resizeObserver.observe(this.canvas);
    this.colorQuery = window.matchMedia("(prefers-color-scheme: dark)");
    this.on(this.colorQuery, "change", () => {
      this.palette = this.readPalette();
      this.pattern = null;
      this.requestRender();
    });
  }

  private on<K extends keyof HTMLElementEventMap>(target: HTMLElement, type: K, handler: (e: HTMLElementEventMap[K]) => void, options?: AddEventListenerOptions): void;
  private on<K extends keyof WindowEventMap>(target: Window, type: K, handler: (e: WindowEventMap[K]) => void): void;
  private on(target: MediaQueryList, type: "change", handler: () => void): void;
  private on(target: EventTarget, type: string, handler: (e: never) => void, options?: AddEventListenerOptions): void {
    const fn = handler as EventListener;
    target.addEventListener(type, fn, options);
    this.listeners.push(() => target.removeEventListener(type, fn, options));
  }

  // ---------------------------------------------------------------- public API

  setSelection(selection: Selection): void {
    this.unsubscribeSelection();
    this.selection = selection;
    this.unsubscribeSelection = selection.subscribe(() => this.requestRender());
    this.gesture = this.gesture?.type === "select" ? null : this.gesture;
    this.requestRender();
  }

  /** The overlay layer drawn over the region tiles (never over the overview images), or null. */
  setOverlayLayer(layer: OverlayTileLayer | null): void {
    this.overlayLayer = layer;
    this.planSignature = "";
    this.requestRender();
  }

  /** Text of the tooltip next to the pointer (for example an overlay value), or null for none. */
  setTooltip(text: string | null): void {
    if (text === this.tipText) return;
    this.tipText = text;
    this.requestRender();
  }

  /**
   * PNG of the current view as the canvas shows it, without the pointer outline and tooltip. Resolves to null if the
   * browser cannot encode the canvas.
   */
  screenshot(): Promise<Blob | null> {
    this.capturing = true;
    try {
      this.render();
    } finally {
      this.capturing = false;
    }
    // toBlob takes its snapshot when it is called, so the next frame may draw the pointer again.
    const result = new Promise<Blob | null>((resolve) => this.canvas.toBlob((blob) => resolve(blob), "image/png"));
    this.requestRender();
    return result;
  }

  setTool(tool: Tool): void {
    this.tool = tool;
    this.canvas.dataset["tool"] = tool;
  }

  getTool(): Tool {
    return this.tool;
  }

  setGrids(region: boolean, chunk: boolean): void {
    this.regionGrid = region;
    this.chunkGrid = chunk;
    this.requestRender();
  }

  /** Centres the view on a world position (blocks). */
  goto(x: number, z: number): void {
    this.view.cx = x;
    this.view.cz = z;
    this.requestRender();
  }

  setScale(scale: number): void {
    this.view.scale = clampScale(scale);
    this.requestRender();
  }

  /** Zooms around the centre of the canvas; factor > 1 zooms out. */
  zoomBy(factor: number): void {
    zoomAt(this.view, factor, this.view.width / 2, this.view.height / 2);
    this.requestRender();
  }

  /** Fits an inclusive region rectangle into the view. */
  fitRegions(x0: number, z0: number, x1: number, z1: number): void {
    const w = (x1 - x0 + 1) * 512;
    const h = (z1 - z0 + 1) * 512;
    this.view.cx = ((x0 + x1 + 1) * 512) / 2;
    this.view.cz = ((z0 + z1 + 1) * 512) / 2;
    this.view.scale = clampScale(Math.max(1, (Math.max(w / this.view.width, h / this.view.height)) * 1.1));
    this.requestRender();
  }

  focus(): void {
    this.canvas.focus({ preventScroll: true });
  }

  /** Handles view keys (movement, zoom). Returns true if the key was used. Call only for non-editing targets. */
  keyDown(e: KeyboardEvent): boolean {
    if (e.ctrlKey || e.metaKey || e.altKey) return false;
    this.shiftHeld = e.shiftKey;
    if (MOVE_KEYS.has(e.code)) {
      this.heldKeys.add(e.code);
      this.requestRender();
      return true;
    }
    if (e.key === "+" || e.key === "=") {
      this.zoomBy(1 / ZOOM_KEY_FACTOR);
      return true;
    }
    if (e.key === "-" || e.key === "_") {
      this.zoomBy(ZOOM_KEY_FACTOR);
      return true;
    }
    if (e.key === "0") {
      this.setScale(1);
      return true;
    }
    return false;
  }

  keyUp(e: KeyboardEvent): void {
    this.shiftHeld = e.shiftKey;
    this.heldKeys.delete(e.code);
  }

  releaseKeys(): void {
    this.heldKeys.clear();
    this.shiftHeld = false;
  }

  dispose(): void {
    this.disposed = true;
    if (this.raf !== null) cancelAnimationFrame(this.raf);
    this.raf = null;
    this.resizeObserver.disconnect();
    for (const remove of this.listeners) remove();
    this.listeners.length = 0;
    this.unsubscribeSelection();
    this.pointers.clear();
    this.gesture = null;
    this.overlay = null;
    this.pattern = null;
  }

  // ---------------------------------------------------------------- sizing and palette

  resize(): void {
    if (this.disposed) return;
    const rect = this.canvas.getBoundingClientRect();
    const width = Math.max(1, Math.round(rect.width));
    const height = Math.max(1, Math.round(rect.height));
    const dpr = window.devicePixelRatio > 0 ? window.devicePixelRatio : 1;
    const pw = Math.max(1, Math.round(width * dpr));
    const ph = Math.max(1, Math.round(height * dpr));
    if (width === this.view.width && height === this.view.height && dpr === this.dpr && this.canvas.width === pw && this.canvas.height === ph) return;
    this.dpr = dpr;
    this.view.width = width;
    this.view.height = height;
    this.canvas.width = pw;
    this.canvas.height = ph;
    if (this.overlay !== null) {
      this.overlay.width = pw;
      this.overlay.height = ph;
    }
    this.pattern = null;
    this.palette = this.readPalette();
    this.dirty = true;
    this.render(); // synchronously, so the cleared canvas is never painted
  }

  private readPalette(): Palette {
    const style = getComputedStyle(this.canvas);
    const fb = fallbackPalette();
    const v = (name: string, fallback: string): string => {
      const value = style.getPropertyValue(name).trim();
      return value === "" ? fallback : value;
    };
    return {
      bgA: v("--map-bg-a", fb.bgA),
      bgB: v("--map-bg-b", fb.bgB),
      selFill: v("--sel-fill", fb.selFill),
      selStroke: v("--sel-stroke", fb.selStroke),
      removeStroke: v("--sel-remove", fb.removeStroke),
      gridRegion: v("--grid-region", fb.gridRegion),
      gridChunk: v("--grid-chunk", fb.gridChunk),
      cursor: v("--map-cursor", fb.cursor),
      tipBg: v("--map-tip-bg", fb.tipBg),
      tipFg: v("--map-tip-fg", fb.tipFg),
      tipBorder: v("--map-tip-border", fb.tipBorder),
    };
  }

  // ---------------------------------------------------------------- frame loop

  requestRender(): void {
    this.dirty = true;
    if (this.raf === null && !this.disposed) this.raf = requestAnimationFrame(this.frame);
  }

  private readonly frame = (time: number): void => {
    this.raf = null;
    if (this.disposed) return;
    const dt = this.lastFrameTime === 0 ? 16 : Math.min(64, time - this.lastFrameTime);
    this.lastFrameTime = time;
    if (this.heldKeys.size > 0) {
      const step = (BASE_KEY_SPEED * (this.shiftHeld ? FAST_KEY_FACTOR : 1) * dt) / 1000;
      let dx = 0;
      let dy = 0;
      if (this.heldKeys.has("KeyA") || this.heldKeys.has("ArrowLeft")) dx -= step;
      if (this.heldKeys.has("KeyD") || this.heldKeys.has("ArrowRight")) dx += step;
      if (this.heldKeys.has("KeyW") || this.heldKeys.has("ArrowUp")) dy -= step;
      if (this.heldKeys.has("KeyS") || this.heldKeys.has("ArrowDown")) dy += step;
      this.view.cx += dx * this.view.scale;
      this.view.cz += dy * this.view.scale;
      this.dirty = true;
    }
    if (this.dirty) {
      this.dirty = false;
      this.render();
    }
    if (this.heldKeys.size > 0) this.raf = requestAnimationFrame(this.frame);
    else this.lastFrameTime = 0;
  };

  // ---------------------------------------------------------------- input

  private localPoint(e: PointerEvent | WheelEvent): Point {
    const rect = this.canvas.getBoundingClientRect();
    return { x: e.clientX - rect.left, z: e.clientY - rect.top };
  }

  private worldAt(p: Point): Point {
    const w = screenToWorld(this.view, p.x, p.z);
    return { x: w.x, z: w.z };
  }

  private onPointerDown(e: PointerEvent): void {
    this.pointerIsMouse = e.pointerType === "mouse";
    const p = this.localPoint(e);
    if (e.pointerType === "mouse" && e.button === 1) e.preventDefault(); // no autoscroll
    if (e.pointerType === "mouse" && e.button > 2) return;
    this.canvas.focus({ preventScroll: true });
    try {
      this.canvas.setPointerCapture(e.pointerId);
    } catch {
      // Capture is best effort (the pointer may already be gone).
    }
    this.pointers.set(e.pointerId, p);
    if (this.pointers.size >= 2) {
      this.beginPinch();
      return;
    }
    if (this.pointers.size > 2 || this.gesture !== null) return;
    const mouse = e.pointerType === "mouse";
    if (mouse && e.button === 1) {
      this.gesture = { type: "pan", id: e.pointerId, lastX: p.x, lastY: p.z };
    } else if (mouse && e.button === 2) {
      this.beginSelect(e.pointerId, p, false);
    } else if (this.tool === "pan") {
      this.gesture = { type: "pan", id: e.pointerId, lastX: p.x, lastY: p.z };
    } else {
      this.beginSelect(e.pointerId, p, this.tool === "select");
    }
    this.canvas.dataset["dragging"] = this.gesture?.type ?? "";
    this.requestRender();
  }

  private beginSelect(id: number, p: Point, add: boolean): void {
    const w = this.worldAt(p);
    this.gesture = { type: "select", id, add, start: w, current: w };
  }

  private beginPinch(): void {
    const pts = [...this.pointers.values()];
    const a = pts[0];
    const b = pts[1];
    if (a === undefined || b === undefined) return;
    this.gesture = { type: "pinch", lastDist: Math.max(1, Math.hypot(a.x - b.x, a.z - b.z)), lastMidX: (a.x + b.x) / 2, lastMidY: (a.z + b.z) / 2 };
    this.canvas.dataset["dragging"] = "pinch";
  }

  private onPointerMove(e: PointerEvent): void {
    this.pointerIsMouse = e.pointerType === "mouse";
    const p = this.localPoint(e);
    if (this.pointers.has(e.pointerId)) this.pointers.set(e.pointerId, p);
    if (e.pointerType === "mouse" || e.pointerType === "pen") this.setHover(this.worldAt(p));
    const g = this.gesture;
    if (g === null) return;
    if (g.type === "pan" && g.id === e.pointerId) {
      this.view.cx -= (p.x - g.lastX) * this.view.scale;
      this.view.cz -= (p.z - g.lastY) * this.view.scale;
      g.lastX = p.x;
      g.lastY = p.z;
      this.requestRender();
    } else if (g.type === "select" && g.id === e.pointerId) {
      g.current = this.worldAt(p);
      if (e.shiftKey) {
        // Paint mode: apply immediately, the start point follows the pointer.
        this.applyRect(g.start, g.current, g.add);
        g.start = g.current;
      }
      this.requestRender();
    } else if (g.type === "pinch") {
      const pts = [...this.pointers.values()];
      const a = pts[0];
      const b = pts[1];
      if (a === undefined || b === undefined) return;
      const dist = Math.max(1, Math.hypot(a.x - b.x, a.z - b.z));
      const midX = (a.x + b.x) / 2;
      const midY = (a.z + b.z) / 2;
      this.view.cx -= (midX - g.lastMidX) * this.view.scale;
      this.view.cz -= (midY - g.lastMidY) * this.view.scale;
      zoomAt(this.view, g.lastDist / dist, midX, midY);
      g.lastDist = dist;
      g.lastMidX = midX;
      g.lastMidY = midY;
      this.requestRender();
    }
  }

  private onPointerUp(e: PointerEvent, commit: boolean): void {
    const g = this.gesture;
    this.pointers.delete(e.pointerId);
    if (this.canvas.hasPointerCapture(e.pointerId)) this.canvas.releasePointerCapture(e.pointerId);
    if (g !== null) {
      if (g.type === "select" && g.id === e.pointerId) {
        if (commit) {
          g.current = this.worldAt(this.localPoint(e));
          this.applyRect(g.start, g.current, g.add);
        }
        this.gesture = null;
      } else if (g.type === "pan" && g.id === e.pointerId) {
        this.gesture = null;
      } else if (g.type === "pinch" && this.pointers.size < 2) {
        this.gesture = null; // a remaining finger does not start a new gesture
      }
    }
    if (this.gesture === null) this.canvas.dataset["dragging"] = "";
    if (e.pointerType !== "mouse" && this.pointers.size === 0) this.setHover(null);
    this.requestRender();
  }

  private onWheel(e: WheelEvent): void {
    e.preventDefault();
    let dy = e.deltaY;
    if (e.deltaMode === 1) dy *= 16;
    else if (e.deltaMode === 2) dy *= this.view.height;
    dy = Math.max(-300, Math.min(300, dy));
    const factor = Math.exp(dy * (e.ctrlKey ? 0.01 : 0.0015)); // ctrl+wheel is a trackpad pinch
    const p = this.localPoint(e);
    zoomAt(this.view, factor, p.x, p.z);
    this.requestRender();
  }

  private setHover(world: Point | null): void {
    this.hover = world;
    if (world === null) {
      this.hooks.onCursor(null);
    } else {
      this.hooks.onCursor({
        blockX: Math.floor(world.x),
        blockZ: Math.floor(world.z),
        chunkX: blockToChunk(world.x),
        chunkZ: blockToChunk(world.z),
        regionX: blockToRegion(world.x),
        regionZ: blockToRegion(world.z),
      });
    }
    this.requestRender();
  }

  /** Cell rectangle (inclusive, in chunk or region units) spanned by two world points. */
  private cellRect(a: Point, b: Point): { x0: number; z0: number; x1: number; z1: number; chunks: boolean } {
    const chunks = isChunkMode(this.view.scale);
    const f = chunks ? blockToChunk : blockToRegion;
    const ax = f(a.x);
    const az = f(a.z);
    const bx = f(b.x);
    const bz = f(b.z);
    return { x0: Math.min(ax, bx), z0: Math.min(az, bz), x1: Math.max(ax, bx), z1: Math.max(az, bz), chunks };
  }

  private applyRect(a: Point, b: Point, add: boolean): void {
    const r = this.cellRect(a, b);
    if (r.chunks) this.selection.selectChunks(r.x0, r.z0, r.x1, r.z1, add);
    else this.selection.selectRegions(r.x0, r.z0, r.x1, r.z1, add);
  }

  // ---------------------------------------------------------------- rendering

  /** Device pixel x for a world x. */
  private px(wx: number): number {
    return ((wx - this.view.cx) / this.view.scale + this.view.width / 2) * this.dpr;
  }

  private pz(wz: number): number {
    return ((wz - this.view.cz) / this.view.scale + this.view.height / 2) * this.dpr;
  }

  private render(): void {
    const ctx = this.ctx;
    const { width: cw, height: ch } = this.canvas;
    this.view.scale = clampScale(this.view.scale);
    ctx.setTransform(1, 0, 0, 1, 0, 0);
    ctx.globalAlpha = 1;
    this.drawBackground(ctx, cw, ch);
    this.drawImages(ctx);
    this.drawGrids(ctx, cw, ch);
    this.drawSelection(ctx, cw, ch);
    this.drawPreview(ctx);
    const notify = this.view.cx + "|" + this.view.cz + "|" + this.view.scale;
    if (notify !== this.notified) {
      this.notified = notify;
      this.hooks.onView(this.view.cx, this.view.cz, this.view.scale);
    }
  }

  private drawBackground(ctx: CanvasRenderingContext2D, cw: number, ch: number): void {
    const cell = Math.max(2, Math.round(16 * this.dpr));
    if (this.pattern === null || this.patternSize !== cell) {
      const tile = document.createElement("canvas");
      tile.width = cell * 2;
      tile.height = cell * 2;
      const tctx = tile.getContext("2d");
      if (tctx !== null) {
        tctx.fillStyle = this.palette.bgA;
        tctx.fillRect(0, 0, cell * 2, cell * 2);
        tctx.fillStyle = this.palette.bgB;
        tctx.fillRect(0, 0, cell, cell);
        tctx.fillRect(cell, cell, cell, cell);
        this.pattern = ctx.createPattern(tile, "repeat");
        this.patternSize = cell;
      }
    }
    if (this.pattern !== null) {
      // The pattern moves with the world.
      const tx = this.px(0) % (cell * 2);
      const ty = this.pz(0) % (cell * 2);
      this.pattern.setTransform(new DOMMatrix([1, 0, 0, 1, tx, ty]));
      ctx.fillStyle = this.pattern;
    } else {
      ctx.fillStyle = this.palette.bgA;
    }
    ctx.fillRect(0, 0, cw, ch);
  }

  /** Chooses the image source for the current zoom and updates the wanted list when the plan changed. */
  private plan(): { overview: boolean; scale: TileScale; visible: RegionRange } {
    const view = this.view;
    let choice = chooseTileScale(view.scale);
    const margin = visibleRegions(view, 1);
    if (choice !== "overview") {
      let count = 0;
      for (let rx = margin.rx0; rx <= margin.rx1; rx++) {
        for (let rz = margin.rz0; rz <= margin.rz1; rz++) if (this.tiles.hasRegion(rx, rz)) count++;
      }
      if (count > MAX_PLAN_REGIONS) {
        choice = "overview";
      } else {
        // Keep everything that is wanted inside the bitmap budget, otherwise the cache would evict wanted tiles forever.
        let s: TileScale = choice;
        while (s < 16 && count * (512 / s) ** 2 * 4 > 0.6 * TILE_BYTE_BUDGET) s = (s * 2) as TileScale;
        choice = s;
      }
    }
    const overview = choice === "overview";
    const scale: TileScale = choice === "overview" ? 16 : choice;
    const visible = overview ? visibleRegions(view, 0, 4096) : visibleRegions(view, 0);
    const wantedRange = overview ? visibleRegions(view, 1, 4096) : margin;
    const signature = [this.tiles.signature, this.overlayLayer?.signature ?? "", overview ? "o" : scale, wantedRange.rx0, wantedRange.rx1, wantedRange.rz0, wantedRange.rz1].join("|");
    if (signature !== this.planSignature) {
      this.planSignature = signature;
      const wanted = this.buildWanted(overview, scale, wantedRange);
      this.tiles.setWanted(wanted);
      if (this.overlayLayer !== null) {
        const tiles: Array<{ rx: number; rz: number; scale: number }> = [];
        if (!overview) for (const item of wanted) if (item.kind === "tile") tiles.push({ rx: item.rx, rz: item.rz, scale: item.scale });
        this.overlayLayer.setWanted(tiles);
      }
    }
    return { overview, scale, visible };
  }

  private buildWanted(overview: boolean, scale: TileScale, range: RegionRange): Wanted[] {
    const unit = overview ? 4096 : 512;
    const centerX = this.view.cx / unit - 0.5;
    const centerZ = this.view.cz / unit - 0.5;
    const found: Array<{ dist: number; item: Wanted }> = [];
    for (let x = range.rx0; x <= range.rx1; x++) {
      for (let z = range.rz0; z <= range.rz1; z++) {
        const exists = overview ? this.tiles.hasGroup(x, z) : this.tiles.hasRegion(x, z);
        if (!exists) continue;
        const dist = (x - centerX) ** 2 + (z - centerZ) ** 2;
        found.push({ dist, item: overview ? { kind: "overview", gx: x, gz: z } : { kind: "tile", rx: x, rz: z, scale } });
      }
    }
    found.sort((a, b) => a.dist - b.dist);
    const wanted = found.map((f) => f.item);
    if (overview) return wanted;
    // The small overview images go first: they serve as a blurry placeholder while the tiles of their groups load.
    const groups: Array<{ dist: number; item: Wanted }> = [];
    for (let gx = range.rx0 >> 3; gx <= range.rx1 >> 3; gx++) {
      for (let gz = range.rz0 >> 3; gz <= range.rz1 >> 3; gz++) {
        if (!this.tiles.hasGroup(gx, gz)) continue;
        groups.push({ dist: (gx * 8 + 3.5 - centerX) ** 2 + (gz * 8 + 3.5 - centerZ) ** 2, item: { kind: "overview", gx, gz } });
      }
    }
    groups.sort((a, b) => a.dist - b.dist);
    return [...groups.map((g) => g.item), ...wanted];
  }

  private drawImages(ctx: CanvasRenderingContext2D): void {
    const { overview, scale, visible } = this.plan();
    ctx.imageSmoothingQuality = "high";
    if (overview) {
      for (let gx = visible.rx0; gx <= visible.rx1; gx++) {
        for (let gz = visible.rz0; gz <= visible.rz1; gz++) {
          if (!this.tiles.hasGroup(gx, gz)) continue;
          const bitmap = this.tiles.getOverview(gx, gz);
          if (bitmap === null || bitmap === undefined) continue;
          const x0 = Math.round(this.px(gx * 4096));
          const x1 = Math.round(this.px((gx + 1) * 4096));
          const z0 = Math.round(this.pz(gz * 4096));
          const z1 = Math.round(this.pz((gz + 1) * 4096));
          ctx.imageSmoothingEnabled = x1 - x0 < bitmap.width;
          ctx.drawImage(bitmap, x0, z0, x1 - x0, z1 - z0);
        }
      }
      return;
    }
    // Order of preference: the wanted scale, then coarser scales, then finer ones, then the overview.
    const order: TileScale[] = [scale, ...TILE_SCALES.filter((s) => s > scale), ...TILE_SCALES.filter((s) => s < scale).reverse()];
    for (let rx = visible.rx0; rx <= visible.rx1; rx++) {
      for (let rz = visible.rz0; rz <= visible.rz1; rz++) {
        if (!this.tiles.hasRegion(rx, rz)) continue;
        const x0 = Math.round(this.px(rx * 512));
        const x1 = Math.round(this.px((rx + 1) * 512));
        const z0 = Math.round(this.pz(rz * 512));
        const z1 = Math.round(this.pz((rz + 1) * 512));
        if (this.drawRegionImage(ctx, rx, rz, order, x0, z0, x1 - x0, z1 - z0)) continue;
        const group = this.tiles.getOverview(rx >> 3, rz >> 3);
        if (group !== null && group !== undefined) {
          const sx = (rx & 7) * 32;
          const sz = (rz & 7) * 32;
          ctx.imageSmoothingEnabled = x1 - x0 < 32;
          ctx.drawImage(group, sx, sz, 32, 32, x0, z0, x1 - x0, z1 - z0);
        }
      }
    }
    this.drawOverlay(ctx, order, visible);
  }

  /** Draws the overlay tiles of the visible regions over the map, with the same fallback order as the region tiles. */
  private drawOverlay(ctx: CanvasRenderingContext2D, order: TileScale[], visible: RegionRange): void {
    const layer = this.overlayLayer;
    if (layer === null || !layer.active) return;
    ctx.globalAlpha = OVERLAY_ALPHA;
    for (let rx = visible.rx0; rx <= visible.rx1; rx++) {
      for (let rz = visible.rz0; rz <= visible.rz1; rz++) {
        if (!this.tiles.hasRegion(rx, rz)) continue;
        for (const s of order) {
          const bitmap = layer.getTile(rx, rz, s);
          if (bitmap === null) {
            if (s === order[0]) break; // no values in this region
            continue;
          }
          if (bitmap === undefined) continue;
          const x0 = Math.round(this.px(rx * 512));
          const x1 = Math.round(this.px((rx + 1) * 512));
          const z0 = Math.round(this.pz(rz * 512));
          const z1 = Math.round(this.pz((rz + 1) * 512));
          // Chunks are solid squares: smooth only when the tile is shrunk.
          ctx.imageSmoothingEnabled = x1 - x0 < bitmap.width;
          ctx.drawImage(bitmap, x0, z0, x1 - x0, z1 - z0);
          break;
        }
      }
    }
    ctx.globalAlpha = 1;
  }

  /** Draws the best cached image of a region; returns true if the wanted scale reported "no image" or something was drawn. */
  private drawRegionImage(ctx: CanvasRenderingContext2D, rx: number, rz: number, order: TileScale[], x: number, z: number, w: number, h: number): boolean {
    for (const s of order) {
      const bitmap = this.tiles.getTile(rx, rz, s);
      if (bitmap === null) {
        if (s === order[0]) return true; // the server has no image for this region
        continue;
      }
      if (bitmap !== undefined) {
        ctx.imageSmoothingEnabled = w < bitmap.width;
        ctx.drawImage(bitmap, x, z, w, h);
        return true;
      }
    }
    return false;
  }

  private drawGrids(ctx: CanvasRenderingContext2D, cw: number, ch: number): void {
    if (this.chunkGrid && isChunkMode(this.view.scale)) this.strokeGrid(ctx, cw, ch, 16, this.palette.gridChunk, 8);
    if (this.regionGrid) this.strokeGrid(ctx, cw, ch, 512, this.palette.gridRegion, 6);
  }

  private strokeGrid(ctx: CanvasRenderingContext2D, cw: number, ch: number, spacing: number, color: string, minCssPx: number): void {
    const view = this.view;
    if (spacing / view.scale < minCssPx) return;
    const left = view.cx - (view.width / 2) * view.scale;
    const right = view.cx + (view.width / 2) * view.scale;
    const top = view.cz - (view.height / 2) * view.scale;
    const bottom = view.cz + (view.height / 2) * view.scale;
    ctx.beginPath();
    for (let wx = Math.floor(left / spacing) * spacing; wx <= right; wx += spacing) {
      const x = Math.round(this.px(wx)) + 0.5;
      ctx.moveTo(x, 0);
      ctx.lineTo(x, ch);
    }
    for (let wz = Math.floor(top / spacing) * spacing; wz <= bottom; wz += spacing) {
      const y = Math.round(this.pz(wz)) + 0.5;
      ctx.moveTo(0, y);
      ctx.lineTo(cw, y);
    }
    ctx.lineWidth = 1;
    ctx.strokeStyle = color;
    ctx.stroke();
  }

  private drawSelection(ctx: CanvasRenderingContext2D, cw: number, ch: number): void {
    const sel = this.selection;
    if (sel.isEmpty()) return;
    const r = visibleRegions(this.view, 0);
    const detail = (16 / this.view.scale) * this.dpr >= 2;
    if (!sel.inverted) {
      ctx.fillStyle = this.palette.selFill;
      sel.forStoredInRange(r.rx0, r.rz0, r.rx1, r.rz1, (rx, rz, entry) => this.paintEntry(ctx, rx, rz, entry, detail, false));
      ctx.globalAlpha = 1;
      return;
    }
    // Inverted: everything is selected except the stored exceptions. Paint all, then erase the exceptions on a layer.
    if (this.overlay === null) this.overlay = document.createElement("canvas");
    const layer = this.overlay;
    if (layer.width !== cw || layer.height !== ch) {
      layer.width = cw;
      layer.height = ch;
    }
    const octx = layer.getContext("2d");
    if (octx === null) return;
    octx.setTransform(1, 0, 0, 1, 0, 0);
    octx.globalCompositeOperation = "source-over";
    octx.globalAlpha = 1;
    octx.clearRect(0, 0, cw, ch);
    octx.fillStyle = this.palette.selFill;
    octx.fillRect(0, 0, cw, ch);
    octx.globalCompositeOperation = "destination-out";
    octx.fillStyle = "#000";
    sel.forStoredInRange(r.rx0, r.rz0, r.rx1, r.rz1, (rx, rz, entry) => this.paintEntry(octx, rx, rz, entry, detail, true));
    octx.globalAlpha = 1;
    octx.globalCompositeOperation = "source-over";
    ctx.drawImage(layer, 0, 0);
  }

  /** Fills the chunks of one stored entry with the current fillStyle; at coarse zoom partial regions get a density alpha. */
  private paintEntry(ctx: CanvasRenderingContext2D, rx: number, rz: number, entry: RegionEntry, detail: boolean, erase: boolean): void {
    const x0 = Math.round(this.px(rx * 512));
    const x1 = Math.round(this.px((rx + 1) * 512));
    const z0 = Math.round(this.pz(rz * 512));
    const z1 = Math.round(this.pz((rz + 1) * 512));
    if (entry === FULL) {
      ctx.globalAlpha = 1;
      ctx.fillRect(x0, z0, x1 - x0, z1 - z0);
      return;
    }
    if (!detail) {
      const fraction = entryCount(entry) / 1024;
      ctx.globalAlpha = erase ? fraction : 0.25 + 0.75 * fraction;
      ctx.fillRect(x0, z0, x1 - x0, z1 - z0);
      ctx.globalAlpha = 1;
      return;
    }
    ctx.globalAlpha = 1;
    for (let lz = 0; lz < 32; lz++) {
      const w = entry[lz] ?? 0;
      if (w === 0) continue;
      const y0 = Math.round(this.pz((rz * 32 + lz) * 16));
      const y1 = Math.round(this.pz((rz * 32 + lz + 1) * 16));
      if (w === 0xffffffff) {
        ctx.fillRect(x0, y0, x1 - x0, y1 - y0);
        continue;
      }
      let lx = 0;
      while (lx < 32) {
        if (((w >>> lx) & 1) === 0) {
          lx++;
          continue;
        }
        const start = lx;
        while (lx < 32 && ((w >>> lx) & 1) === 1) lx++;
        const rxa = Math.round(this.px((rx * 32 + start) * 16));
        const rxb = Math.round(this.px((rx * 32 + lx) * 16));
        ctx.fillRect(rxa, y0, rxb - rxa, y1 - y0);
      }
    }
  }

  private drawPreview(ctx: CanvasRenderingContext2D): void {
    const g = this.gesture;
    if (g !== null && g.type === "select") {
      const r = this.cellRect(g.start, g.current);
      this.outlineCells(ctx, r, g.add ? this.palette.selStroke : this.palette.removeStroke, true);
      return;
    }
    if (g === null && this.hover !== null && this.pointerIsMouse && !this.capturing) {
      const r = this.cellRect(this.hover, this.hover);
      this.outlineCells(ctx, r, this.palette.cursor, false);
      if (this.tipText !== null) this.drawTooltip(ctx, this.tipText, this.px(this.hover.x), this.pz(this.hover.z));
    }
  }

  /** A one-line label next to the pointer position (device pixels), kept inside the canvas. */
  private drawTooltip(ctx: CanvasRenderingContext2D, text: string, x: number, y: number): void {
    const size = Math.round(13 * this.dpr);
    const pad = Math.round(6 * this.dpr);
    ctx.font = size + "px system-ui, -apple-system, sans-serif";
    ctx.textBaseline = "middle";
    const w = Math.ceil(ctx.measureText(text).width) + pad * 2;
    const h = size + pad * 2;
    const gap = Math.round(14 * this.dpr);
    const left = Math.max(0, Math.min(this.canvas.width - w, x + gap > this.canvas.width - w ? x - gap - w : x + gap));
    const top = Math.max(0, Math.min(this.canvas.height - h, y + gap > this.canvas.height - h ? y - gap - h : y + gap));
    ctx.fillStyle = this.palette.tipBg;
    ctx.fillRect(left, top, w, h);
    ctx.lineWidth = Math.max(1, Math.round(this.dpr));
    ctx.strokeStyle = this.palette.tipBorder;
    ctx.strokeRect(left + 0.5, top + 0.5, w - 1, h - 1);
    ctx.fillStyle = this.palette.tipFg;
    ctx.fillText(text, left + pad, top + h / 2);
  }

  private outlineCells(ctx: CanvasRenderingContext2D, r: { x0: number; z0: number; x1: number; z1: number; chunks: boolean }, color: string, fill: boolean): void {
    const size = r.chunks ? 16 : 512;
    const x0 = Math.round(this.px(r.x0 * size));
    const x1 = Math.round(this.px((r.x1 + 1) * size));
    const z0 = Math.round(this.pz(r.z0 * size));
    const z1 = Math.round(this.pz((r.z1 + 1) * size));
    if (fill) {
      ctx.globalAlpha = 0.25;
      ctx.fillStyle = color;
      ctx.fillRect(x0, z0, x1 - x0, z1 - z0);
      ctx.globalAlpha = 1;
    }
    ctx.lineWidth = Math.max(1, Math.round(this.dpr));
    ctx.strokeStyle = color;
    ctx.strokeRect(x0 + 0.5, z0 + 0.5, Math.max(1, x1 - x0 - 1), Math.max(1, z1 - z0 - 1));
  }
}

function fallbackPalette(): Palette {
  return {
    bgA: "#2b2f36",
    bgB: "#30353d",
    selFill: "rgba(31, 111, 235, 0.45)",
    selStroke: "#58a6ff",
    removeStroke: "#ff6b6b",
    gridRegion: "rgba(255, 255, 255, 0.45)",
    gridChunk: "rgba(255, 255, 255, 0.16)",
    cursor: "#ffd33d",
    tipBg: "rgba(20, 24, 30, 0.9)",
    tipFg: "#f0f3f6",
    tipBorder: "rgba(255, 255, 255, 0.4)",
  };
}
