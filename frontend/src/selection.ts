// Chunk/region selection model, ported from the semantics of MCA Selector (and of core.selection.Selection on the
// server). Pure data and logic: no DOM, no i18n, so it can be unit-tested with node.
//
// Model: a map from region key to a non-empty "stored" set plus a global inverted flag. A chunk is selected if it is in
// the stored set XOR the selection is inverted. A stored set is either the FULL marker (all 1024 chunks) or a
// Uint32Array(32) in which word z holds the 32 chunks of local row z (bit x = local chunk x). The map is kept
// canonical: no empty entries and a complete set is always FULL.

/** Largest region coordinate (|r| <= 58594, from the 30,000,000 block world border). */
export const REGION_LIMIT = 58594;
export const CHUNK_MIN = -REGION_LIMIT * 32;
export const CHUNK_MAX = REGION_LIMIT * 32 + 31;
/** Rectangles touching more regions than this are ignored (guards against runaway loops). */
export const MAX_RECT_REGIONS = 1 << 22;

export const FULL = "full" as const;
export type RegionEntry = typeof FULL | Uint32Array;

const WORDS = 32;
const ALL = 0xffffffff;
const KEY_OFFSET = 65536;
const KEY_STRIDE = 131072;

/** Numeric map key for a region; keys sort by x, then z. */
export function regionKey(rx: number, rz: number): number {
  return (rx + KEY_OFFSET) * KEY_STRIDE + (rz + KEY_OFFSET);
}

export function keyRegionX(key: number): number {
  return Math.floor(key / KEY_STRIDE) - KEY_OFFSET;
}

export function keyRegionZ(key: number): number {
  return (key % KEY_STRIDE) - KEY_OFFSET;
}

export function regionInWorld(rx: number, rz: number): boolean {
  return Number.isInteger(rx) && Number.isInteger(rz) && Math.abs(rx) <= REGION_LIMIT && Math.abs(rz) <= REGION_LIMIT;
}

export function chunkInWorld(cx: number, cz: number): boolean {
  return Number.isInteger(cx) && Number.isInteger(cz) && cx >= CHUNK_MIN && cx <= CHUNK_MAX && cz >= CHUNK_MIN && cz <= CHUNK_MAX;
}

/** Region index of a chunk coordinate (floor division by 32, also correct for negatives). */
export function chunkToRegion(c: number): number {
  return c >> 5;
}

/** Chunk coordinate of a block coordinate (floor division by 16). */
export function blockToChunk(b: number): number {
  return Math.floor(b / 16);
}

/** Region coordinate of a block coordinate (floor division by 512). */
export function blockToRegion(b: number): number {
  return Math.floor(b / 512);
}

function word(bits: Uint32Array, index: number): number {
  return bits[index] ?? 0;
}

function popcount32(value: number): number {
  let v = value >>> 0;
  v -= (v >>> 1) & 0x55555555;
  v = (v & 0x33333333) + ((v >>> 2) & 0x33333333);
  v = (v + (v >>> 4)) & 0x0f0f0f0f;
  return Math.imul(v, 0x01010101) >>> 24;
}

/** Number of set chunks of an entry. */
export function entryCount(entry: RegionEntry): number {
  if (entry === FULL) return WORDS * 32;
  let count = 0;
  for (let i = 0; i < WORDS; i++) count += popcount32(word(entry, i));
  return count;
}

/** Whether chunk (lx, lz) of the region is set. */
export function entryHas(entry: RegionEntry, lx: number, lz: number): boolean {
  if (entry === FULL) return true;
  return ((word(entry, lz) >>> lx) & 1) === 1;
}

/** Maps an all-zero array to undefined, an all-one array to FULL, anything else to itself. */
function normalize(bits: Uint32Array): RegionEntry | undefined {
  let any = false;
  let all = true;
  for (let i = 0; i < WORDS; i++) {
    const w = word(bits, i);
    if (w !== 0) any = true;
    if (w !== ALL) all = false;
  }
  if (!any) return undefined;
  return all ? FULL : bits;
}

function fullBits(): Uint32Array {
  return new Uint32Array(WORDS).fill(ALL);
}

function clone(entry: RegionEntry): RegionEntry {
  return entry === FULL ? FULL : entry.slice();
}

function entryUnion(a: RegionEntry | undefined, b: RegionEntry | undefined): RegionEntry | undefined {
  if (a === undefined) return b === undefined ? undefined : clone(b);
  if (b === undefined) return clone(a);
  if (a === FULL || b === FULL) return FULL;
  const r = new Uint32Array(WORDS);
  for (let i = 0; i < WORDS; i++) r[i] = word(a, i) | word(b, i);
  return normalize(r);
}

function entryIntersection(a: RegionEntry | undefined, b: RegionEntry | undefined): RegionEntry | undefined {
  if (a === undefined || b === undefined) return undefined;
  if (a === FULL) return clone(b);
  if (b === FULL) return clone(a);
  const r = new Uint32Array(WORDS);
  for (let i = 0; i < WORDS; i++) r[i] = word(a, i) & word(b, i);
  return normalize(r);
}

function entryDifference(a: RegionEntry | undefined, b: RegionEntry | undefined): RegionEntry | undefined {
  if (a === undefined) return undefined;
  if (b === undefined) return clone(a);
  if (b === FULL) return undefined;
  const base = a === FULL ? fullBits() : a;
  const r = new Uint32Array(WORDS);
  for (let i = 0; i < WORDS; i++) r[i] = word(base, i) & ~word(b, i);
  return normalize(r);
}

function entryComplement(entry: RegionEntry): RegionEntry | undefined {
  if (entry === FULL) return undefined;
  const r = new Uint32Array(WORDS);
  for (let i = 0; i < WORDS; i++) r[i] = ~word(entry, i);
  return normalize(r);
}

type EntryOp = (a: RegionEntry | undefined, b: RegionEntry | undefined) => RegionEntry | undefined;

/** Bit mask for the local columns a..b (inclusive) of one row word. */
function columnMask(a: number, b: number): number {
  const n = b - a + 1;
  if (n >= 32) return ALL;
  return (((1 << n) - 1) << a) >>> 0;
}

export interface SelectionCounts {
  inverted: boolean;
  /** Chunks in the stored sets: the selected chunks, or for an inverted selection the excluded ones. */
  chunks: number;
  /** Regions with a stored entry: regions holding selected chunks, or for an inverted selection the exceptions. */
  regions: number;
}

export type RegionState = "none" | "partial" | "full";

/** Largest radius of Selection.addRadius (Selection.MAX_RADIUS on the server). */
export const MAX_RADIUS = 128;
/** Most row spans one radius expansion may write; bigger expansions are refused before anything changes. */
export const MAX_RADIUS_SPANS = 2_000_000;

export interface RadiusResult {
  /** "invalid": radius not a whole number in 0..MAX_RADIUS; "inverted": not defined for inverted selections. */
  status: "ok" | "unchanged" | "invalid" | "inverted" | "too_large";
  /** Chunks that were newly selected. */
  added: number;
}

/** How the chunks of a filter run are combined with the map selection. */
export type ApplyMode = "replace" | "add" | "subtract";

/** Applies the chunks found by a filter run to the selection: replace it, add to it or subtract from it. */
export function applySelectionResult(target: Selection, result: Selection, mode: ApplyMode): void {
  if (mode === "replace") target.replaceWith(result);
  else if (mode === "add") target.merge(result);
  else target.subtract(result);
}

export class Selection {
  private stored = new Map<number, RegionEntry>();
  private inv = false;
  private readonly listeners = new Set<() => void>();
  /** Incremented on every change. */
  version = 0;

  /** Builds a selection directly from stored entries (used by the transport decoder; entries must be canonical). */
  static fromEntries(entries: Iterable<[number, number, RegionEntry]>, inverted: boolean): Selection {
    const result = new Selection();
    for (const [rx, rz, entry] of entries) result.stored.set(regionKey(rx, rz), entry);
    result.inv = inverted;
    return result;
  }

  get inverted(): boolean {
    return this.inv;
  }

  /** Sets the flag without touching the stored sets (used by the CSV reader, which applies it last). */
  setInverted(value: boolean): void {
    if (this.inv === value) return;
    this.inv = value;
    this.changed();
  }

  subscribe(listener: () => void): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  private changed(): void {
    this.version++;
    for (const listener of this.listeners) listener();
  }

  copy(): Selection {
    const result = new Selection();
    for (const [key, entry] of this.stored) result.stored.set(key, clone(entry));
    result.inv = this.inv;
    return result;
  }

  equals(other: Selection): boolean {
    if (this.inv !== other.inv || this.stored.size !== other.stored.size) return false;
    for (const [key, entry] of this.stored) {
      const o = other.stored.get(key);
      if (o === undefined) return false;
      if (entry === FULL || o === FULL) {
        if (entry !== o) return false;
        continue;
      }
      for (let i = 0; i < WORDS; i++) if (word(entry, i) !== word(o, i)) return false;
    }
    return true;
  }

  /** True if nothing is stored and the selection is not inverted. */
  isEmpty(): boolean {
    return !this.inv && this.stored.size === 0;
  }

  clear(): void {
    if (this.isEmpty()) return;
    this.stored = new Map();
    this.inv = false;
    this.changed();
  }

  /** Toggles the inverted flag (MCA Selector "invert selection"). */
  invert(): void {
    this.inv = !this.inv;
    this.changed();
  }

  // ---------------------------------------------------------------- queries

  isChunkSelected(cx: number, cz: number): boolean {
    const entry = this.stored.get(regionKey(cx >> 5, cz >> 5));
    const inStored = entry !== undefined && entryHas(entry, cx & 31, cz & 31);
    return inStored !== this.inv;
  }

  regionState(rx: number, rz: number): RegionState {
    const entry = this.stored.get(regionKey(rx, rz));
    if (entry === undefined) return this.inv ? "full" : "none";
    if (entry === FULL) return this.inv ? "none" : "full";
    return "partial";
  }

  /** The stored entry of a region (the exceptions for an inverted selection). */
  storedEntry(rx: number, rz: number): RegionEntry | undefined {
    return this.stored.get(regionKey(rx, rz));
  }

  get storedRegionCount(): number {
    return this.stored.size;
  }

  /** Stored entries sorted by (x, z). */
  sortedStoredEntries(): Array<[number, RegionEntry]> {
    return [...this.stored.entries()].sort((a, b) => a[0] - b[0]);
  }

  /**
   * Calls fn for every stored entry whose region lies in the inclusive range. Iterates whichever is smaller, the
   * stored entries or the range.
   */
  forStoredInRange(rx0: number, rz0: number, rx1: number, rz1: number, fn: (rx: number, rz: number, entry: RegionEntry) => void): void {
    const area = (rx1 - rx0 + 1) * (rz1 - rz0 + 1);
    if (area <= 0) return;
    if (area < this.stored.size) {
      for (let rx = rx0; rx <= rx1; rx++) {
        for (let rz = rz0; rz <= rz1; rz++) {
          const entry = this.stored.get(regionKey(rx, rz));
          if (entry !== undefined) fn(rx, rz, entry);
        }
      }
      return;
    }
    for (const [key, entry] of this.stored) {
      const rx = keyRegionX(key);
      const rz = keyRegionZ(key);
      if (rx >= rx0 && rx <= rx1 && rz >= rz0 && rz <= rz1) fn(rx, rz, entry);
    }
  }

  counts(): SelectionCounts {
    let chunks = 0;
    for (const entry of this.stored.values()) chunks += entryCount(entry);
    return { inverted: this.inv, chunks, regions: this.stored.size };
  }

  // ---------------------------------------------------------------- mutators

  /**
   * Selects (or deselects) all chunks in the inclusive chunk rectangle. Coordinates are clamped to the world limits.
   * Returns true if the selection changed.
   */
  selectChunks(cx1: number, cz1: number, cx2: number, cz2: number, selected: boolean): boolean {
    const x0 = Math.max(Math.min(cx1, cx2), CHUNK_MIN);
    const x1 = Math.min(Math.max(cx1, cx2), CHUNK_MAX);
    const z0 = Math.max(Math.min(cz1, cz2), CHUNK_MIN);
    const z1 = Math.min(Math.max(cz1, cz2), CHUNK_MAX);
    if (x0 > x1 || z0 > z1) return false;
    const rx0 = x0 >> 5;
    const rx1 = x1 >> 5;
    const rz0 = z0 >> 5;
    const rz1 = z1 >> 5;
    if ((rx1 - rx0 + 1) * (rz1 - rz0 + 1) > MAX_RECT_REGIONS) return false;
    const add = selected !== this.inv; // true: add to the stored sets, false: remove from them
    let changed = false;
    const apply = (rx: number, rz: number): void => {
      const lx0 = Math.max(x0, rx * 32) - rx * 32;
      const lx1 = Math.min(x1, rx * 32 + 31) - rx * 32;
      const lz0 = Math.max(z0, rz * 32) - rz * 32;
      const lz1 = Math.min(z1, rz * 32 + 31) - rz * 32;
      const done = add ? this.storedAdd(rx, rz, lx0, lx1, lz0, lz1) : this.storedRemove(rx, rz, lx0, lx1, lz0, lz1);
      if (done) changed = true;
    };
    this.forRegionRect(rx0, rz0, rx1, rz1, !add, apply);
    if (changed) this.changed();
    return changed;
  }

  /** Selects (or deselects) whole regions in the inclusive region rectangle. Returns true if the selection changed. */
  selectRegions(rx1: number, rz1: number, rx2: number, rz2: number, selected: boolean): boolean {
    const x0 = Math.max(Math.min(rx1, rx2), -REGION_LIMIT);
    const x1 = Math.min(Math.max(rx1, rx2), REGION_LIMIT);
    const z0 = Math.max(Math.min(rz1, rz2), -REGION_LIMIT);
    const z1 = Math.min(Math.max(rz1, rz2), REGION_LIMIT);
    if (x0 > x1 || z0 > z1) return false;
    if ((x1 - x0 + 1) * (z1 - z0 + 1) > MAX_RECT_REGIONS) return false;
    const add = selected !== this.inv;
    let changed = false;
    this.forRegionRect(x0, z0, x1, z1, !add, (rx, rz) => {
      if (add ? this.storedAdd(rx, rz, 0, 31, 0, 31) : this.storedRemove(rx, rz, 0, 31, 0, 31)) changed = true;
    });
    if (changed) this.changed();
    return changed;
  }

  /**
   * Visits the regions of a rectangle. If only existing entries matter (removal) and the stored map is smaller than
   * the rectangle, the stored keys are visited instead.
   */
  private forRegionRect(rx0: number, rz0: number, rx1: number, rz1: number, onlyExisting: boolean, fn: (rx: number, rz: number) => void): void {
    const area = (rx1 - rx0 + 1) * (rz1 - rz0 + 1);
    if (onlyExisting && this.stored.size < area) {
      // Collect first: the callback may delete or replace entries while we iterate.
      const hits: Array<[number, number]> = [];
      for (const key of this.stored.keys()) {
        const rx = keyRegionX(key);
        const rz = keyRegionZ(key);
        if (rx >= rx0 && rx <= rx1 && rz >= rz0 && rz <= rz1) hits.push([rx, rz]);
      }
      for (const [rx, rz] of hits) fn(rx, rz);
      return;
    }
    for (let rx = rx0; rx <= rx1; rx++) {
      for (let rz = rz0; rz <= rz1; rz++) fn(rx, rz);
    }
  }

  private storedAdd(rx: number, rz: number, lx0: number, lx1: number, lz0: number, lz1: number): boolean {
    const key = regionKey(rx, rz);
    const entry = this.stored.get(key);
    if (entry === FULL) return false;
    if (lx0 === 0 && lx1 === 31 && lz0 === 0 && lz1 === 31) {
      this.stored.set(key, FULL);
      return true;
    }
    const bits = entry ?? new Uint32Array(WORDS);
    const mask = columnMask(lx0, lx1);
    let changed = false;
    for (let z = lz0; z <= lz1; z++) {
      const old = word(bits, z);
      const next = (old | mask) >>> 0;
      if (next !== old) {
        bits[z] = next;
        changed = true;
      }
    }
    if (changed) {
      const normalized = normalize(bits);
      if (normalized !== undefined) this.stored.set(key, normalized);
    }
    return changed;
  }

  private storedRemove(rx: number, rz: number, lx0: number, lx1: number, lz0: number, lz1: number): boolean {
    const key = regionKey(rx, rz);
    const entry = this.stored.get(key);
    if (entry === undefined) return false;
    if (lx0 === 0 && lx1 === 31 && lz0 === 0 && lz1 === 31) {
      this.stored.delete(key);
      return true;
    }
    const bits = entry === FULL ? fullBits() : entry;
    const mask = columnMask(lx0, lx1);
    let changed = false;
    for (let z = lz0; z <= lz1; z++) {
      const old = word(bits, z);
      const next = (old & ~mask) >>> 0;
      if (next !== old) {
        bits[z] = next;
        changed = true;
      }
    }
    if (changed) {
      const normalized = normalize(bits);
      if (normalized === undefined) this.stored.delete(key);
      else this.stored.set(key, normalized);
    }
    return changed;
  }

  /**
   * "Invert regions with selection": in every region that has stored chunks, set and unset chunks swap and a full
   * region becomes empty. Not defined for an inverted selection; returns false then (and for no change).
   */
  invertRegionsWithSelection(): boolean {
    if (this.inv || this.stored.size === 0) return false;
    const result = new Map<number, RegionEntry>();
    for (const [key, entry] of this.stored) {
      const flipped = entryComplement(entry);
      if (flipped !== undefined) result.set(key, flipped);
    }
    this.stored = result;
    this.changed();
    return true;
  }

  /**
   * "Expand selection by radius" (MCA Selector addRadius, ported from core.selection.Selection.addRadius): every chunk
   * whose distance to a selected chunk is within the radius is selected, that is all chunks with
   * dx*dx + dz*dz <= (radius + 0.3)^2. Chunks outside the world are skipped. Refuses an inverted selection (the radius
   * would apply to the unselected chunks), a radius outside 0..MAX_RADIUS and an expansion that would take too long
   * (more than MAX_RADIUS_SPANS row spans); the selection is not touched then.
   */
  addRadius(radius: number): RadiusResult {
    if (!Number.isInteger(radius) || radius < 0 || radius > MAX_RADIUS) return { status: "invalid", added: 0 };
    if (this.inv) return { status: "inverted", added: 0 };
    if (radius === 0 || this.stored.size === 0) return { status: "unchanged", added: 0 };
    const rowsPerSource = 2 * radius + 1;
    // A chunk whose four neighbours are all selected adds nothing (every chunk within its radius is also within the
    // radius of the neighbour that lies closer to it), so only boundary chunks are sources. They are all collected
    // before anything is written.
    const sources: number[] = [];
    const maxSources = Math.floor(MAX_RADIUS_SPANS / rowsPerSource);
    for (const [key, entry] of this.stored) {
      const rx = keyRegionX(key);
      const rz = keyRegionZ(key);
      for (let lz = 0; lz < 32; lz++) {
        for (let lx = 0; lx < 32; lx++) {
          if (!entryHas(entry, lx, lz)) continue;
          const cx = rx * 32 + lx;
          const cz = rz * 32 + lz;
          const inside = (nx: number, nz: number, ax: number, az: number): boolean =>
            nx >= 0 && nx < 32 && nz >= 0 && nz < 32 ? entryHas(entry, nx, nz) : this.isChunkSelected(ax, az);
          if (inside(lx - 1, lz, cx - 1, cz) && inside(lx + 1, lz, cx + 1, cz) && inside(lx, lz - 1, cx, cz - 1) && inside(lx, lz + 1, cx, cz + 1)) continue;
          sources.push(cx, cz);
          if (sources.length / 2 > maxSources) return { status: "too_large", added: 0 };
        }
      }
    }
    const before = this.counts().chunks;
    const limit = radius + 0.3;
    const radiusSquared = limit * limit;
    const halfWidth: number[] = [];
    for (let dz = -radius; dz <= radius; dz++) {
      let dx = radius;
      while (dx * dx + dz * dz > radiusSquared) dx--;
      halfWidth.push(dx);
    }
    for (let i = 0; i < sources.length; i += 2) {
      const sx = sources[i] ?? 0;
      const sz = sources[i + 1] ?? 0;
      for (let dz = -radius; dz <= radius; dz++) {
        const z = sz + dz;
        const w = halfWidth[dz + radius] ?? -1;
        if (w < 0 || z < CHUNK_MIN || z > CHUNK_MAX) continue;
        this.addRowSpan(Math.max(sx - w, CHUNK_MIN), Math.min(sx + w, CHUNK_MAX), z);
      }
    }
    const added = this.counts().chunks - before;
    if (added > 0) this.changed();
    return { status: added > 0 ? "ok" : "unchanged", added };
  }

  /** Adds the chunks x0..x1 of row z to the stored sets (split at the region borders). Does not notify. */
  private addRowSpan(x0: number, x1: number, z: number): void {
    const rz = z >> 5;
    const lz = z & 31;
    for (let rx = x0 >> 5; rx <= x1 >> 5; rx++) {
      this.storedAdd(rx, rz, Math.max(x0, rx * 32) - rx * 32, Math.min(x1, rx * 32 + 31) - rx * 32, lz, lz);
    }
  }

  /** Replaces this selection with a copy of the other one. */
  replaceWith(other: Selection): void {
    this.stored = other.copy().stored;
    this.inv = other.inv;
    this.changed();
  }

  /** Union: afterwards a chunk is selected if it was selected here or in the other selection. */
  merge(other: Selection): void {
    const a = this.inv;
    const b = other.inv;
    if (!a && !b) this.combine(other, entryUnion, false);
    else if (a && !b) this.combine(other, entryDifference, true);
    else if (!a) this.combineReversed(other, entryDifference, true);
    else this.combine(other, entryIntersection, true);
  }

  /** Difference: afterwards a chunk is selected if it was selected here but not in the other selection. */
  subtract(other: Selection): void {
    const a = this.inv;
    const b = other.inv;
    if (!a && !b) this.combine(other, entryDifference, false);
    else if (a && !b) this.combine(other, entryUnion, true);
    else if (!a) this.combine(other, entryIntersection, false);
    else this.combineReversed(other, entryDifference, false);
  }

  /** stored = op(this.stored, other.stored), flag = inverted. */
  private combine(other: Selection, op: EntryOp, inverted: boolean): void {
    this.stored = combineMaps(this.stored, other.stored, op);
    this.inv = inverted;
    this.changed();
  }

  /** stored = op(other.stored, this.stored), flag = inverted. */
  private combineReversed(other: Selection, op: EntryOp, inverted: boolean): void {
    this.stored = combineMaps(other.stored, this.stored, op);
    this.inv = inverted;
    this.changed();
  }
}

function combineMaps(a: Map<number, RegionEntry>, b: Map<number, RegionEntry>, op: EntryOp): Map<number, RegionEntry> {
  const result = new Map<number, RegionEntry>();
  const keys = new Set<number>([...a.keys(), ...b.keys()]);
  for (const key of keys) {
    const merged = op(a.get(key), b.get(key));
    if (merged !== undefined) result.set(key, merged);
  }
  return result;
}

// ------------------------------------------------------------------ transport encoding

/** Version byte of the binary selection format understood by POST /api/ops/plan (see SelectionCodec on the server). */
export const SELECTION_CODEC_VERSION = 1;
const CODEC_FULL = 0;
const CODEC_PARTIAL = 1;
const BITMAP_BYTES = 128;
const BASE64_CHUNK = 0x6000; // multiple of 3, keeps String.fromCharCode argument lists small

/** Number of bytes of the binary form: 6-byte header plus 9 bytes per region and 128 bitmap bytes per partial one. */
export function encodedSelectionBytes(selection: Selection): number {
  let size = 6;
  for (const [, entry] of selection.sortedStoredEntries()) size += entry === FULL ? 9 : 9 + BITMAP_BYTES;
  return size;
}

/**
 * Binary form of the selection, base64-encoded: u8 version, u8 flags (bit 0 = inverted), i32 BE region count, then per
 * region i32 BE x, i32 BE z, u8 kind (0 = full, 1 = partial) and for partial regions a 128-byte bitmap in which chunk
 * index localX + localZ * 32 is bit (index & 7) of byte (index >> 3). That equals the little-endian bytes of the 32
 * row words, which are written explicitly so the result does not depend on the platform's endianness.
 */
export function encodeSelection(selection: Selection): string {
  const entries = selection.sortedStoredEntries();
  const bytes = new Uint8Array(encodedSelectionBytes(selection));
  const view = new DataView(bytes.buffer);
  view.setUint8(0, SELECTION_CODEC_VERSION);
  view.setUint8(1, selection.inverted ? 1 : 0);
  view.setInt32(2, entries.length, false);
  let offset = 6;
  for (const [key, entry] of entries) {
    view.setInt32(offset, keyRegionX(key), false);
    view.setInt32(offset + 4, keyRegionZ(key), false);
    offset += 8;
    if (entry === FULL) {
      view.setUint8(offset, CODEC_FULL);
      offset += 1;
    } else {
      view.setUint8(offset, CODEC_PARTIAL);
      offset += 1;
      for (let i = 0; i < WORDS; i++) view.setUint32(offset + i * 4, word(entry, i), true);
      offset += BITMAP_BYTES;
    }
  }
  let text = "";
  for (let i = 0; i < bytes.length; i += BASE64_CHUNK) {
    text += String.fromCharCode(...bytes.subarray(i, Math.min(i + BASE64_CHUNK, bytes.length)));
  }
  return btoa(text);
}

/** Largest binary selection (3 MiB) that fits the server's limit of 4 Mi base64 characters. */
export const MAX_TRANSPORT_BYTES = 3 * 1024 * 1024;
/** Most regions the server accepts in one encoded selection. */
export const MAX_TRANSPORT_REGIONS = 100_000;

export type SelectionDecodeCode =
  | "base64"
  | "version"
  | "flags"
  | "truncated"
  | "too_many_regions"
  | "region"
  | "partial_region"
  | "region_kind"
  | "trailing_bytes";

/** Thrown by decodeSelection; `code` mirrors the detail codes of SelectionCodec on the server. */
export class SelectionDecodeError extends Error {
  constructor(readonly code: SelectionDecodeCode) {
    super("invalid selection: " + code);
    this.name = "SelectionDecodeError";
  }
}

/**
 * Inverse of encodeSelection. Strict like the server's decoder: unknown version or flag bits, regions outside the
 * world or listed twice, partial sets that are empty or complete, truncated data and trailing bytes are rejected.
 */
export function decodeSelection(text: string): Selection {
  let raw: string;
  try {
    raw = atob(text);
  } catch {
    throw new SelectionDecodeError("base64");
  }
  const bytes = new Uint8Array(raw.length);
  for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
  const view = new DataView(bytes.buffer);
  const need = (end: number): void => {
    if (end > bytes.length) throw new SelectionDecodeError("truncated");
  };
  need(1);
  if (bytes[0] !== SELECTION_CODEC_VERSION) throw new SelectionDecodeError("version");
  need(2);
  const flags = bytes[1] ?? 0;
  if ((flags & ~1) !== 0) throw new SelectionDecodeError("flags");
  need(6);
  const count = view.getInt32(2, false);
  if (count < 0 || count > MAX_TRANSPORT_REGIONS) throw new SelectionDecodeError("too_many_regions");
  let offset = 6;
  const entries: Array<[number, number, RegionEntry]> = [];
  const seen = new Set<number>();
  for (let i = 0; i < count; i++) {
    need(offset + 9);
    const rx = view.getInt32(offset, false);
    const rz = view.getInt32(offset + 4, false);
    const kind = view.getUint8(offset + 8);
    offset += 9;
    if (!regionInWorld(rx, rz) || seen.has(regionKey(rx, rz))) throw new SelectionDecodeError("region");
    seen.add(regionKey(rx, rz));
    if (kind === CODEC_FULL) {
      entries.push([rx, rz, FULL]);
    } else if (kind === CODEC_PARTIAL) {
      need(offset + BITMAP_BYTES);
      const bits = new Uint32Array(WORDS);
      for (let w = 0; w < WORDS; w++) bits[w] = view.getUint32(offset + w * 4, true);
      offset += BITMAP_BYTES;
      const normalized = normalize(bits);
      if (normalized === undefined || normalized === FULL) throw new SelectionDecodeError("partial_region");
      entries.push([rx, rz, normalized]);
    } else {
      throw new SelectionDecodeError("region_kind");
    }
  }
  if (offset !== bytes.length) throw new SelectionDecodeError("trailing_bytes");
  return Selection.fromEntries(entries, (flags & 1) === 1);
}
