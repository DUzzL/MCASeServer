// View geometry for the map. World coordinates are blocks (x to the right, z down). The scale is the MCA Selector
// zoom semantic: blocks per CSS pixel, so smaller values are zoomed in. No DOM access here.

export const MIN_SCALE = 0.05;
export const MAX_SCALE = 64;
/** The chunk grid is shown and chunk selection is used up to this many blocks per pixel (as in MCA Selector). */
export const CHUNK_MODE_MAX_SCALE = 1.5;
/** Above this many blocks per pixel the overview images are used instead of region tiles. */
export const OVERVIEW_MIN_SCALE = 16;

export const TILE_SCALES = [1, 2, 4, 8, 16] as const;
export type TileScale = (typeof TILE_SCALES)[number];

export interface View {
  /** World position (blocks) shown in the centre of the canvas. */
  cx: number;
  cz: number;
  /** Blocks per CSS pixel. */
  scale: number;
  /** Canvas size in CSS pixels. */
  width: number;
  height: number;
}

export function clampScale(scale: number): number {
  return Math.min(MAX_SCALE, Math.max(MIN_SCALE, scale));
}

export function screenToWorld(view: View, sx: number, sz: number): { x: number; z: number } {
  return { x: view.cx + (sx - view.width / 2) * view.scale, z: view.cz + (sz - view.height / 2) * view.scale };
}

export function worldToScreen(view: View, wx: number, wz: number): { x: number; z: number } {
  return { x: (wx - view.cx) / view.scale + view.width / 2, z: (wz - view.cz) / view.scale + view.height / 2 };
}

/** Multiplies the scale by factor (clamped) while the world point under the screen position stays where it is. */
export function zoomAt(view: View, factor: number, sx: number, sz: number): void {
  const before = screenToWorld(view, sx, sz);
  view.scale = clampScale(view.scale * factor);
  view.cx = before.x - (sx - view.width / 2) * view.scale;
  view.cz = before.z - (sz - view.height / 2) * view.scale;
}

export interface RegionRange {
  rx0: number;
  rx1: number;
  rz0: number;
  rz1: number;
}

/** Inclusive range of region indices touching the visible area, grown by margin regions on every side. */
export function visibleRegions(view: View, margin: number, blocksPerUnit = 512): RegionRange {
  const half = view.scale;
  const left = view.cx - (view.width / 2) * half;
  const right = view.cx + (view.width / 2) * half;
  const top = view.cz - (view.height / 2) * half;
  const bottom = view.cz + (view.height / 2) * half;
  return {
    rx0: Math.floor(left / blocksPerUnit) - margin,
    rx1: Math.floor(right / blocksPerUnit) + margin,
    rz0: Math.floor(top / blocksPerUnit) - margin,
    rz1: Math.floor(bottom / blocksPerUnit) + margin,
  };
}

/**
 * Tile scale for a zoom level: the largest of 1, 2, 4, 8, 16 that is not coarser than the blocks per pixel (so tiles are
 * never magnified by more than needed), or "overview" beyond 16 blocks per pixel.
 */
export function chooseTileScale(scale: number): TileScale | "overview" {
  if (scale > OVERVIEW_MIN_SCALE) return "overview";
  let chosen: TileScale = 1;
  for (const s of TILE_SCALES) if (s <= scale) chosen = s;
  return chosen;
}

/** Whether chunk granularity is used (chunk grid, chunk selection) at this zoom level. */
export function isChunkMode(scale: number): boolean {
  return scale <= CHUNK_MODE_MAX_SCALE;
}
