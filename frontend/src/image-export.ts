// "Export selection as image": size estimate of the PNG and the request body of POST /api/image-export. Pure data code
// without DOM or i18n so it can be unit-tested with node. The limits mirror ExportApi / SelectionImage / StreamingPngWriter.

import { overlayParams, type OverlayDef, type OverlayParams } from "./overlay-model";
import { FULL, keyRegionX, keyRegionZ, type Selection } from "./selection";
import { selectionFields, type SelectionSource } from "./write-ops";

/** Most pixels of an exported image (ExportApi.MAX_IMAGE_PIXELS, 1 Gpx). */
export const MAX_IMAGE_PIXELS = 2 ** 30;
/** Most pixels of one region row of the image, width * min(height, 512 / scale) (SelectionImage.Options). */
export const MAX_BAND_PIXELS = 2 ** 26;
/** Largest width or height (StreamingPngWriter.MAX_DIMENSION). */
export const MAX_IMAGE_DIMENSION = 2 ** 20;

export const IMAGE_SCALES = [1, 2, 4, 8, 16] as const;
export type ImageScale = (typeof IMAGE_SCALES)[number];

/** Inclusive chunk rectangle. */
export interface ChunkBounds {
  minX: number;
  maxX: number;
  minZ: number;
  maxZ: number;
}

/** Inclusive region rectangle (the bounds of the existing regions of a dimension). */
export interface RegionBounds {
  x0: number;
  x1: number;
  z0: number;
  z1: number;
}

export interface BoundsResult {
  bounds: ChunkBounds;
  /** True if only an upper bound is known (inverted selection: the server uses the existing regions). */
  approximate: boolean;
}

/**
 * Bounding box in chunks of the selected chunks. An inverted selection has no box of its own; the server draws it over
 * the existing regions, so their box is returned as an upper bound. Null if nothing is selected (or nothing exists).
 */
export function selectionChunkBounds(selection: Selection, existing: RegionBounds | null): BoundsResult | null {
  if (selection.inverted) {
    if (existing === null) return null;
    return { bounds: { minX: existing.x0 * 32, maxX: existing.x1 * 32 + 31, minZ: existing.z0 * 32, maxZ: existing.z1 * 32 + 31 }, approximate: true };
  }
  let minX = Number.POSITIVE_INFINITY;
  let maxX = Number.NEGATIVE_INFINITY;
  let minZ = Number.POSITIVE_INFINITY;
  let maxZ = Number.NEGATIVE_INFINITY;
  for (const [key, entry] of selection.sortedStoredEntries()) {
    const rx = keyRegionX(key);
    const rz = keyRegionZ(key);
    if (entry === FULL) {
      minX = Math.min(minX, rx * 32);
      maxX = Math.max(maxX, rx * 32 + 31);
      minZ = Math.min(minZ, rz * 32);
      maxZ = Math.max(maxZ, rz * 32 + 31);
      continue;
    }
    for (let lz = 0; lz < 32; lz++) {
      const word = entry[lz] ?? 0;
      if (word === 0) continue;
      minX = Math.min(minX, rx * 32 + (31 - Math.clz32(word & -word)));
      maxX = Math.max(maxX, rx * 32 + (31 - Math.clz32(word)));
      minZ = Math.min(minZ, rz * 32 + lz);
      maxZ = Math.max(maxZ, rz * 32 + lz);
    }
  }
  if (!Number.isFinite(minX)) return null;
  return { bounds: { minX, maxX, minZ, maxZ }, approximate: false };
}

export type ImageProblem = "dimension" | "pixels" | "band";

export interface ImageEstimate {
  width: number;
  height: number;
  pixels: number;
  /** The first limit the image exceeds (the server refuses such a job), or null. */
  problem: ImageProblem | null;
}

/** Size of the image for a bounding box: 16 / scale pixels per chunk. */
export function estimateImage(bounds: ChunkBounds, scale: ImageScale): ImageEstimate {
  const chunkPixels = 16 / scale;
  const width = (bounds.maxX - bounds.minX + 1) * chunkPixels;
  const height = (bounds.maxZ - bounds.minZ + 1) * chunkPixels;
  const pixels = width * height;
  let problem: ImageProblem | null = null;
  if (width > MAX_IMAGE_DIMENSION || height > MAX_IMAGE_DIMENSION) problem = "dimension";
  else if (pixels > MAX_IMAGE_PIXELS) problem = "pixels";
  else if (width * Math.min(height, 512 / scale) > MAX_BAND_PIXELS) problem = "band";
  return { width, height, pixels, problem };
}

/** The smallest scale (largest picture) whose image the server accepts, or null if even 1:16 is too large. */
export function finestFittingScale(bounds: ChunkBounds): ImageScale | null {
  for (const scale of IMAGE_SCALES) if (estimateImage(bounds, scale).problem === null) return scale;
  return null;
}

/** Render settings of the map as the image export takes them. */
export interface ImageRender {
  height: number;
  mode: string;
  shade: boolean;
  water: boolean;
  altitude: boolean;
}

export interface ImageExportSpec {
  dimension: string;
  source: SelectionSource;
  scale: ImageScale;
  render: ImageRender;
  /** A valid overlay to blend over the map at 50 %, or null for the plain map. */
  overlay: { def: OverlayDef; zone: string | undefined } | null;
}

/** The overlay member of the request: hues as numbers, no absent members (the server fails on JSON null). */
export function overlayBody(params: OverlayParams): Record<string, string | number> {
  const body: Record<string, string | number> = {};
  for (const [key, value] of Object.entries(params)) body[key] = key === "minHue" || key === "maxHue" ? Number(value) : value;
  return body;
}

export type ImageBody = { ok: true; body: Record<string, unknown> } | { ok: false; reason: "too_large" };

/** Body of POST /api/image-export. */
export function buildImageBody(spec: ImageExportSpec): ImageBody {
  const part = selectionFields(spec.source);
  if (!part.ok) return { ok: false, reason: "too_large" };
  const body: Record<string, unknown> = {
    dimension: spec.dimension,
    ...part.fields,
    scale: spec.scale,
    height: spec.render.height,
    mode: spec.render.mode,
    shade: spec.render.shade,
    water: spec.render.water,
    altitude: spec.render.altitude,
  };
  if (spec.overlay !== null) body["overlay"] = overlayBody(overlayParams(spec.overlay.def, spec.overlay.zone));
  return { ok: true, body };
}

/** Result of a finished image job. */
export interface ImageResult {
  exportId: string;
  width: number;
  height: number;
  regionsDrawn: number;
  archiveBytes: number;
  expires: string;
}

/** Defensive parse of the result of an "image" job; null if the id is missing. */
export function parseImageResult(value: unknown): ImageResult | null {
  if (value === null || typeof value !== "object" || Array.isArray(value)) return null;
  const raw = value as Record<string, unknown>;
  const num = (name: string): number => (typeof raw[name] === "number" && Number.isFinite(raw[name]) ? (raw[name] as number) : 0);
  const exportId = raw["exportId"];
  if (typeof exportId !== "string" || !/^[0-9a-f]{32}$/.test(exportId)) return null;
  const expires = raw["expires"];
  return { exportId, width: num("width"), height: num("height"), regionsDrawn: num("regionsDrawn"), archiveBytes: num("archiveBytes"), expires: typeof expires === "string" ? expires : "" };
}
