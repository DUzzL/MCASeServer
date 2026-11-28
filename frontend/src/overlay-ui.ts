// Shared pieces of the overlay user interface: labels, validation messages, the gradient bar (drawn on a canvas with the
// same colour formula as the server, so no inline style is needed) and the legend on the map.

import { el } from "./dom";
import { fill } from "./format";
import { t, type MessageKey } from "./i18n";
import { boundLabel, hsbToRgb, hueAt, typeInfo, type DefError, type ErrorCode, type OverlayDef } from "./overlay-model";

const ERROR_KEYS: Record<ErrorCode, MessageKey> = {
  bound_empty: "ovErrBoundEmpty",
  bound_too_long: "ovErrBoundLong",
  bound_negative: "ovErrBoundNegative",
  bound_invalid: "ovErrBoundInvalid",
  bound_unit: "ovErrBoundUnit",
  bound_range: "ovErrBoundRange",
  order: "ovErrOrder",
  blocks_empty: "ovErrBlocksEmpty",
  blocks_invalid: "ovErrBlocksInvalid",
  blocks_too_many: "ovErrBlocksMany",
  data_too_long: "ovErrDataLong",
  path_invalid: "ovErrPathInvalid",
  hue_range: "ovErrHue",
};

/** Message for one validation error; the offending token (unit, name, path reason) is appended as it is. */
export function defErrorText(error: DefError): string {
  const text = t(ERROR_KEYS[error.code]);
  return error.detail === undefined || error.detail === "" ? text : text + " (" + error.detail + ")";
}

/** Short description of a definition, for lists and the legend: type, range, and the data for #Blocks and Path. */
export function overlayLabel(def: OverlayDef): string {
  const info = typeInfo(def.type);
  const range = def.rawMin.trim() === "" && def.rawMax.trim() === "" ? "" : " " + boundLabel(def.rawMin) + " – " + boundLabel(def.rawMax);
  const data = info.data === "none" || def.rawData.trim() === "" ? "" : " [" + boundLabel(def.rawData) + "]";
  return info.display + range + data;
}

/** Draws the colours from minHue to maxHue left to right; the middle follows the server's hue interpolation. */
export function drawGradient(canvas: HTMLCanvasElement, minHue: number, maxHue: number): void {
  const ctx = canvas.getContext("2d");
  if (ctx === null) return;
  const width = canvas.width;
  for (let x = 0; x < width; x++) {
    const rgb = hsbToRgb(hueAt(minHue, maxHue, width <= 1 ? 0 : x / (width - 1)));
    ctx.fillStyle = "rgb(" + ((rgb >> 16) & 255) + "," + ((rgb >> 8) & 255) + "," + (rgb & 255) + ")";
    ctx.fillRect(x, 0, 1, canvas.height);
  }
}

export function gradientCanvas(width: number, height: number, className: string): HTMLCanvasElement {
  const canvas = el("canvas", { className, attrs: { width: String(width), height: String(height), role: "img" } });
  return canvas;
}

export interface LegendState {
  /** The overlay shown on the map (valid or not), or null for none. */
  def: OverlayDef | null;
  valid: boolean;
  /** The server refused the definition. */
  rejected: boolean;
}

/** Overlay legend on the map: name, gradient with the lower and upper bound as entered. */
export class OverlayLegend {
  readonly element: HTMLElement;
  private readonly title = el("strong", { className: "overlay-legend-title" });
  private readonly canvas = gradientCanvas(192, 12, "overlay-legend-bar");
  private readonly min = el("span", { className: "overlay-legend-min" });
  private readonly max = el("span", { className: "overlay-legend-max" });
  private readonly bar = el("div", { className: "overlay-legend-scale" });
  private readonly note = el("p", { className: "overlay-legend-note", attrs: { role: "status" } });

  constructor() {
    this.bar.append(this.min, this.max);
    this.element = el("div", { className: "overlay-legend" }, this.title, this.canvas, this.bar, this.note);
    this.element.hidden = true;
  }

  update(state: LegendState): void {
    const def = state.def;
    this.element.hidden = def === null;
    if (def === null) return;
    this.title.textContent = typeInfo(def.type).display + (def.rawData.trim() !== "" && typeInfo(def.type).data !== "none" ? " [" + boundLabel(def.rawData) + "]" : "");
    this.min.textContent = boundLabel(def.rawMin);
    this.max.textContent = boundLabel(def.rawMax);
    this.canvas.hidden = !state.valid;
    this.bar.hidden = !state.valid;
    if (state.valid) {
      drawGradient(this.canvas, def.minHue, def.maxHue);
      this.canvas.setAttribute("aria-label", fill(t("ovLegendLabel"), { min: boundLabel(def.rawMin), max: boundLabel(def.rawMax) }));
    }
    this.note.textContent = !state.valid ? t("ovLegendInvalid") : state.rejected ? t("ovLegendRejected") : "";
    this.note.className = state.rejected || !state.valid ? "overlay-legend-note error" : "overlay-legend-note";
    this.note.hidden = this.note.textContent === "";
  }
}
