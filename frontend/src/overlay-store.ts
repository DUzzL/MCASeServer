// The overlay definitions of this browser: list, which one is shown on the map, persistence in localStorage, cycling with
// the keys N and O. All state changes go through this class; listeners are told after every change. Storage access is
// best effort (private windows and blocked site data make it throw), the panel works without it.

import {
  MAX_OVERLAYS,
  browserZone,
  defaultDef,
  newOverlayId,
  nextSameTypeId,
  nextTypeId,
  overlayParams,
  parseStore,
  paramsKey,
  serializeStore,
  validateDef,
  zoneConverter,
  type EpochConverter,
  type OverlayDef,
  type OverlayParams,
  type OverlayTypeName,
  type Validation,
} from "./overlay-model";

const STORAGE_KEY = "mcase.overlays";

/** An overlay that can be drawn: valid, with the request parameters the server needs. */
export interface ResolvedActive {
  def: OverlayDef;
  params: OverlayParams;
  key: string;
}

export class OverlayStore {
  private defs: OverlayDef[];
  private readonly listeners = new Set<() => void>();
  readonly zone: string | undefined = browserZone();
  readonly epoch: EpochConverter = zoneConverter(this.zone);

  constructor() {
    this.defs = parseStore(this.read());
  }

  private read(): string | null {
    try {
      return window.localStorage.getItem(STORAGE_KEY);
    } catch {
      return null;
    }
  }

  private persist(): void {
    try {
      window.localStorage.setItem(STORAGE_KEY, serializeStore(this.defs));
    } catch {
      // Storage is unavailable or full; the definitions only live for this page view then.
    }
  }

  subscribe(listener: () => void): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  private changed(): void {
    this.persist();
    for (const listener of this.listeners) listener();
  }

  /** A copy of the list, in display order. */
  list(): OverlayDef[] {
    return this.defs.map((d) => ({ ...d }));
  }

  get(id: string): OverlayDef | undefined {
    const found = this.defs.find((d) => d.id === id);
    return found === undefined ? undefined : { ...found };
  }

  get size(): number {
    return this.defs.length;
  }

  validate(def: OverlayDef): Validation {
    return validateDef(def, this.epoch);
  }

  usable(def: OverlayDef): boolean {
    return this.validate(def).ok;
  }

  /** The definition shown on the map (valid or not), or null. */
  active(): OverlayDef | null {
    const found = this.defs.find((d) => d.active);
    return found === undefined ? null : { ...found };
  }

  /** The active definition with its request parameters, or null if none is active or the active one is invalid. */
  resolvedActive(): ResolvedActive | null {
    const def = this.active();
    if (def === null || !this.usable(def)) return null;
    const params = overlayParams(def, this.zone);
    return { def, params, key: paramsKey(params) };
  }

  add(type: OverlayTypeName): OverlayDef | null {
    if (this.defs.length >= MAX_OVERLAYS) return null;
    const def = defaultDef(type);
    this.defs.push(def);
    this.changed();
    return { ...def };
  }

  duplicate(id: string): OverlayDef | null {
    const index = this.defs.findIndex((d) => d.id === id);
    const source = this.defs[index];
    if (source === undefined || this.defs.length >= MAX_OVERLAYS) return null;
    const copy: OverlayDef = { ...source, id: newOverlayId(), active: false };
    this.defs.splice(index + 1, 0, copy);
    this.changed();
    return { ...copy };
  }

  remove(id: string): void {
    const before = this.defs.length;
    this.defs = this.defs.filter((d) => d.id !== id);
    if (this.defs.length !== before) this.changed();
  }

  /** Changes the fields of one definition (not its identity). Switching the type resets the data text. */
  update(id: string, patch: Partial<Omit<OverlayDef, "id">>): void {
    const index = this.defs.findIndex((d) => d.id === id);
    const current = this.defs[index];
    if (current === undefined) return;
    const next: OverlayDef = { ...current, ...patch };
    if (patch.type !== undefined && patch.type !== current.type) {
      const fresh = defaultDef(patch.type);
      next.rawData = fresh.rawData;
      next.rawMin = fresh.rawMin;
      next.rawMax = fresh.rawMax;
    }
    if (patch.active === true) for (const other of this.defs) if (other.id !== id) other.active = false;
    this.defs[index] = next;
    this.changed();
  }

  /** Shows the overlay on the map; null shows none. */
  setActive(id: string | null): void {
    let touched = false;
    for (const def of this.defs) {
      const want = def.id === id;
      if (def.active !== want) {
        def.active = want;
        touched = true;
      }
    }
    if (touched) this.changed();
  }

  /** Key N: the first usable overlay of the next type. */
  nextType(): OverlayDef | null {
    const id = nextTypeId(this.defs, this.active()?.id ?? null, (d) => this.usable(d));
    if (id === null) return null;
    this.setActive(id);
    return this.get(id) ?? null;
  }

  /** Key O: the next usable overlay of the same type. */
  nextSame(): OverlayDef | null {
    const id = nextSameTypeId(this.defs, this.active()?.id ?? null, (d) => this.usable(d));
    if (id === null) return null;
    this.setActive(id);
    return this.get(id) ?? null;
  }

  /** Replaces the whole list (import). */
  replaceAll(defs: OverlayDef[]): void {
    this.defs = defs.slice(0, MAX_OVERLAYS).map((d) => ({ ...d }));
    this.changed();
  }

  /** Appends definitions (import); false if the list would exceed the limit. Appended ones are never active. */
  append(defs: OverlayDef[]): boolean {
    if (this.defs.length + defs.length > MAX_OVERLAYS) return false;
    for (const def of defs) this.defs.push({ ...def, active: false });
    this.changed();
    return true;
  }
}
