// "Export as image" dialog (MCA Selector: export selection as image): scale, render settings (prefilled from the map),
// optional overlay, an estimate of the picture size against the server limits, then the image job with progress and
// cancel, and a download link. Server supplied strings (messages) are only set through textContent.

import { get, post, resourceUrl } from "./api";
import { button, el, labelled } from "./dom";
import { fill, formatBytes, formatInt, formatTime } from "./format";
import { errorText, t } from "./i18n";
import {
  IMAGE_SCALES,
  MAX_IMAGE_PIXELS,
  buildImageBody,
  estimateImage,
  finestFittingScale,
  parseImageResult,
  selectionChunkBounds,
  type BoundsResult,
  type ImageRender,
  type ImageResult,
  type ImageScale,
  type RegionBounds,
} from "./image-export";
import { createLiveProgress, watchJob, type LiveProgress } from "./job-watch";
import type { Job, JobsController } from "./jobs";
import { parseFilterSelection } from "./ops";
import type { OverlayDef } from "./overlay-model";
import { overlayLabel } from "./overlay-ui";
import { SelectionDecodeError, decodeSelection } from "./selection";
import type { SelectionSource } from "./write-ops";

export interface ImageDialogHost {
  jobs: JobsController;
  /** Bounds of the existing regions of the dimension, used for the size of an inverted selection. */
  existingBounds: () => RegionBounds | null;
  /** The map's render settings, used as defaults. */
  render: () => ImageRender;
  heightRange: () => { min: number; max: number };
  /** The overlay shown on the map if it is valid, else null. */
  activeOverlay: () => { def: OverlayDef; zone: string | undefined } | null;
  /** The dialog opened or closed. */
  onActiveChange: () => void;
}

type Phase = "configure" | "running" | "error" | "result";
type BoundsState = { kind: "pending" } | { kind: "unknown" } | { kind: "known"; value: BoundsResult };

/** Soft warning from this many pixels on: the job takes long and the file is big. */
const LARGE_PIXELS = 2 ** 28;

function table(caption: string, rows: Array<[string, string]>): HTMLTableElement {
  const body = el("tbody", {}, ...rows.map(([name, value]) => el("tr", {}, el("th", { text: name, attrs: { scope: "row" } }), el("td", { text: value }))));
  return el("table", { className: "result-table" }, el("caption", { text: caption }), body);
}

export class ImageDialog {
  private dialog: HTMLDialogElement | null = null;
  private body: HTMLElement | null = null;
  private phase: Phase = "configure";
  private dimension = "";
  private source: SelectionSource | null = null;
  private bounds: BoundsState = { kind: "pending" };
  private jobId = "";
  private cancelRequested = false;
  private live: LiveProgress | null = null;
  private stopWatching: (() => void) | null = null;
  private estimateNode: HTMLElement | null = null;
  private startButton: HTMLButtonElement | null = null;
  private scaleSelect: HTMLSelectElement | null = null;
  private boundsToken = 0;

  constructor(private readonly host: ImageDialogHost) {}

  get active(): boolean {
    return this.dialog !== null;
  }

  /** Opens the dialog for the map selection or the matches of a filter run (only the result id is sent). */
  open(dimension: string, source: SelectionSource): void {
    if (this.dialog !== null || (source.kind === "selection" && source.selection.isEmpty())) return;
    this.dimension = dimension;
    this.source = source;
    this.jobId = "";
    this.cancelRequested = false;
    const heading = el("h2", { text: t("ixTitle"), attrs: { id: "image-title" } });
    this.body = el("div", { className: "flow-body" });
    const dialog = el("dialog", { className: "dialog flow-dialog image-dialog", attrs: { "aria-labelledby": "image-title" } }, heading, this.body);
    dialog.addEventListener("cancel", (e) => {
      e.preventDefault();
      if (this.phase === "running") this.cancel();
      else this.close();
    });
    this.dialog = dialog;
    document.body.append(dialog);
    dialog.showModal();
    this.host.onActiveChange();
    this.resolveBounds();
    this.showConfigure();
  }

  dispose(): void {
    this.close();
  }

  private close(): void {
    this.stopWatching?.();
    this.stopWatching = null;
    this.boundsToken++;
    const dialog = this.dialog;
    this.dialog = null;
    this.body = null;
    this.live = null;
    this.estimateNode = null;
    this.startButton = null;
    this.scaleSelect = null;
    if (dialog !== null) {
      if (dialog.open) dialog.close();
      dialog.remove();
      this.host.onActiveChange();
    }
  }

  private show(phase: Phase, ...nodes: Node[]): void {
    this.phase = phase;
    this.live = null;
    this.estimateNode = null;
    this.startButton = null;
    this.scaleSelect = null;
    this.body?.replaceChildren(...nodes);
  }

  private focusFirst(selector: string): void {
    this.body?.querySelector<HTMLElement>(selector)?.focus();
  }

  // ------------------------------------------------------------------ bounds and estimate

  /** Finds the bounding box of the chunks: from the selection, or from the stored result of a filter run. */
  private resolveBounds(): void {
    const source = this.source;
    if (source === null) return;
    if (source.kind === "selection") {
      const found = selectionChunkBounds(source.selection, this.host.existingBounds());
      this.bounds = found === null ? { kind: "unknown" } : { kind: "known", value: found };
      return;
    }
    this.bounds = { kind: "pending" };
    const token = ++this.boundsToken;
    void get<unknown>("/api/filter/result?id=" + encodeURIComponent(source.resultId)).then((result) => {
      if (this.dialog === null || token !== this.boundsToken) return;
      let state: BoundsState = { kind: "unknown" };
      if (result.ok) {
        const encoded = parseFilterSelection(result.data);
        if (encoded !== null) {
          try {
            const found = selectionChunkBounds(decodeSelection(encoded), this.host.existingBounds());
            if (found !== null) state = { kind: "known", value: found };
          } catch (e) {
            if (!(e instanceof SelectionDecodeError)) throw e;
          }
        }
      }
      this.bounds = state;
      if (this.phase === "configure") this.updateEstimate();
    });
  }

  private currentScale(): ImageScale {
    const value = Number.parseInt(this.scaleSelect?.value ?? "1", 10);
    return IMAGE_SCALES.find((s) => s === value) ?? 1;
  }

  private updateEstimate(): void {
    const node = this.estimateNode;
    const start = this.startButton;
    if (node === null || start === null) return;
    const state = this.bounds;
    node.className = "image-estimate";
    if (state.kind === "pending") {
      node.textContent = t("ixEstimatePending");
      start.disabled = true;
      return;
    }
    if (state.kind === "unknown") {
      node.textContent = t("ixEstimateUnknown");
      start.disabled = false;
      return;
    }
    const scale = this.currentScale();
    const estimate = estimateImage(state.value.bounds, scale);
    const size = fill(state.value.approximate ? t("ixEstimateAtMost") : t("ixEstimate"), {
      width: formatInt(estimate.width),
      height: formatInt(estimate.height),
      megapixels: formatInt(estimate.pixels / 1_000_000),
    });
    const lines: string[] = [size];
    if (estimate.problem !== null) {
      // An upper bound (inverted selection) is only a warning: the server decides on the real size.
      node.className = state.value.approximate ? "image-estimate flow-warning-text" : "image-estimate error";
      lines.push(
        estimate.problem === "pixels"
          ? fill(t("ixTooManyPixels"), { exact: formatInt(MAX_IMAGE_PIXELS) })
          : estimate.problem === "band"
            ? t("ixTooWide")
            : t("ixTooLargeSide"),
      );
      const fit = finestFittingScale(state.value.bounds);
      if (fit !== null) lines.push(fill(t("ixSuggestScale"), { scale: fit }));
      else lines.push(t("ixNoScaleFits"));
      if (state.value.approximate) lines.push(t("ixApproxWarning"));
    } else if (estimate.pixels >= LARGE_PIXELS) {
      node.className = "image-estimate flow-warning-text";
      lines.push(t("ixLarge"));
    }
    node.replaceChildren(...lines.map((line) => el("span", { className: "image-estimate-line", text: line })));
    start.disabled = estimate.problem !== null && !state.value.approximate;
  }

  // ------------------------------------------------------------------ phases

  private showConfigure(): void {
    const render = this.host.render();
    const range = this.host.heightRange();
    const overlay = this.host.activeOverlay();
    const source = this.source;

    const scale = el("select", { attrs: { name: "scale" } });
    for (const s of IMAGE_SCALES) scale.append(el("option", { text: fill(t("ixScaleOption"), { scale: s, chunk: 16 / s }), attrs: { value: String(s) } }));
    const startScale = this.bounds.kind === "known" ? (finestFittingScale(this.bounds.value.bounds) ?? 16) : 1;
    scale.value = String(startScale);
    scale.addEventListener("change", () => this.updateEstimate());

    const height = el("input", { attrs: { type: "number", name: "height", step: "1", min: String(range.min), max: String(range.max), inputmode: "numeric" } });
    height.value = String(Math.min(range.max, Math.max(range.min, render.height)));
    const mode = el("select", { attrs: { name: "mode" } });
    for (const [value, label] of [
      ["default", t("modeDefault")],
      ["caves", t("modeCaves")],
      ["layer", t("modeLayer")],
    ] as const) {
      mode.append(el("option", { text: label, attrs: { value } }));
    }
    mode.value = render.mode;
    const check = (name: string, label: string, value: boolean): { box: HTMLInputElement; label: HTMLLabelElement } => {
      const box = el("input", { attrs: { type: "checkbox", name } });
      box.checked = value;
      return { box, label: labelled(label, box, "check") };
    };
    const shade = check("shade", t("shade"), render.shade);
    const water = check("water", t("waterShade"), render.water);
    const altitude = check("altitude", t("altitudeShade"), render.altitude);

    const overlayBox = el("input", { attrs: { type: "checkbox", name: "overlay" } });
    overlayBox.checked = overlay !== null;
    overlayBox.disabled = overlay === null;
    const overlayRow = labelled(overlay === null ? t("ixOverlayNone") : fill(t("ixOverlay"), { name: overlayLabel(overlay.def) }), overlayBox, "check");

    const estimate = el("p", { className: "image-estimate", attrs: { role: "status", "aria-live": "polite" } });
    const error = el("p", { className: "error", attrs: { role: "alert" } });
    const start = button(t("ixStart"), () => {
      const h = Number.parseInt(height.value, 10);
      if (!Number.isInteger(h) || h < range.min || h > range.max) {
        error.textContent = fill(t("ixHeightRange"), { min: range.min, max: range.max });
        height.focus();
        return;
      }
      error.textContent = "";
      void this.submit({
        scale: this.currentScale(),
        render: { height: h, mode: mode.value, shade: shade.box.checked, water: water.box.checked, altitude: altitude.box.checked },
        overlay: overlayBox.checked ? overlay : null,
      });
    });

    const summary =
      source !== null && source.kind === "selection"
        ? fill(t("ixSourceSelection"), { chunks: formatInt(source.selection.counts().chunks) })
        : t("ixSourceFilter");
    this.show(
      "configure",
      el("p", { className: "hint", text: t("ixIntro") }),
      el("p", { text: summary }),
      el("div", { className: "flow-form" }, labelled(t("ixScale"), scale), labelled(t("height"), height), labelled(t("mode"), mode), shade.label, water.label, altitude.label, overlayRow),
      estimate,
      error,
      el("div", { className: "button-row" }, start, button(t("cancel"), () => this.close())),
    );
    this.estimateNode = estimate;
    this.scaleSelect = scale;
    this.startButton = start;
    this.updateEstimate();
    this.focusFirst("select");
  }

  private showError(text: string, title = t("ixFailedTitle")): void {
    this.show(
      "error",
      el("h3", { className: "flow-subtitle flow-danger", text: title }),
      el("p", { className: "error", text, attrs: { role: "alert" } }),
      el("div", { className: "button-row" }, button(t("ixBack"), () => this.showConfigure()), button(t("flowClose"), () => this.close())),
    );
    this.focusFirst("button");
  }

  private cancel(): void {
    if (this.live !== null) this.live.cancel.disabled = true;
    if (this.jobId === "") {
      // The job id is not known yet; the job is cancelled as soon as the server has answered.
      this.cancelRequested = true;
      return;
    }
    void this.host.jobs.cancel(this.jobId);
  }

  private async submit(options: { scale: ImageScale; render: ImageRender; overlay: { def: OverlayDef; zone: string | undefined } | null }): Promise<void> {
    const source = this.source;
    if (source === null) return;
    const built = buildImageBody({ dimension: this.dimension, source, scale: options.scale, render: options.render, overlay: options.overlay });
    if (!built.ok) {
      this.showError(t("flowTooLarge"));
      return;
    }
    this.cancelRequested = false;
    this.jobId = "";
    const live = createLiveProgress(t("ixCancel"), () => this.cancel());
    this.show("running", el("p", { className: "hint", text: t("ixRunning") }), live.element);
    this.live = live;
    this.focusFirst("button");
    const result = await post<unknown>("/api/image-export", built.body);
    if (this.dialog === null) return;
    if (!result.ok) {
      this.showError(result.error.code === "bad_selection" && source.kind === "filter" ? t("flowFilterResultGone") : errorText(result.error.code));
      return;
    }
    const job = this.host.jobs.track(result.data);
    if (job === null) {
      this.showError(errorText("generic"));
      return;
    }
    this.jobId = job.id;
    if (this.cancelRequested) void this.host.jobs.cancel(job.id);
    this.stopWatching = watchJob(
      this.host.jobs,
      job,
      (j) => this.live?.update(j),
      (j) => this.finished(j),
    );
  }

  private finished(job: Job): void {
    if (this.dialog === null) return;
    this.stopWatching = null;
    if (job.state === "cancelled") {
      this.show(
        "error",
        el("h3", { className: "flow-subtitle", text: t("ixCancelledTitle") }),
        el("p", { text: t("ixCancelledText") }),
        el("div", { className: "button-row" }, button(t("ixBack"), () => this.showConfigure()), button(t("flowClose"), () => this.close())),
      );
      this.focusFirst("button");
      return;
    }
    if (job.state === "failed") {
      this.showError(job.message !== "" ? job.message : errorText("generic"));
      return;
    }
    const result = parseImageResult(job.rawResult);
    if (result === null) {
      this.showError(errorText("generic"));
      return;
    }
    this.showResult(result);
  }

  private showResult(result: ImageResult): void {
    const link = el("a", {
      className: "button-link",
      text: t("ixDownload"),
      attrs: { href: resourceUrl("/api/exports/download", { id: result.exportId }), download: "" },
    });
    this.show(
      "result",
      el("h3", { className: "flow-subtitle", text: t("ixDoneTitle") }),
      table(t("ixSummary"), [
        [t("ixResultSize"), formatInt(result.width) + " × " + formatInt(result.height) + " px"],
        [t("ixResultRegions"), formatInt(result.regionsDrawn)],
        [t("ixResultBytes"), formatBytes(result.archiveBytes)],
        [t("exportExpires"), result.expires !== "" ? formatTime(result.expires) : "–"],
      ]),
      el("div", { className: "button-row" }, link, button(t("flowClose"), () => this.close())),
      el("p", { className: "hint", text: t("ixRetention") }),
    );
    this.focusFirst("a, button");
  }
}
