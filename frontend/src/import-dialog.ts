// "Import chunks" dialog (MCA Selector's import): source (another dimension of this world, or an uploaded ZIP), offsets,
// overwrite, "only into the selected chunks" and section ranges. The ZIP upload happens here, in pieces, with progress
// and cancel; uploads stay on the server for a while and can be used again or deleted. The dialog only collects the
// options; the plan / confirmation flow does the rest. Server supplied strings (names, details) use textContent only.

import { get, post } from "./api";
import { button, el } from "./dom";
import { fill, formatBytes, formatInt, formatTime } from "./format";
import { errorText, t } from "./i18n";
import { createLiveProgress, watchJob, type LiveProgress } from "./job-watch";
import type { Job, JobsController } from "./jobs";
import { parseUpload, parseUploadList, type UploadInfo } from "./ops";
import type { Selection } from "./selection";
import { UploadTask } from "./upload-client";
import { MAX_OFFSET_CHUNKS, MAX_OFFSET_SECTIONS, MAX_SECTIONS_TEXT, blocksAreChunkAligned, blocksToChunks, parseWholeNumber, type ImportSource } from "./write-ops";
import type { WriteStart } from "./write-flow";

export interface ImportHost {
  jobs: JobsController;
  /** Target of the import: the dimension shown on the map. */
  dimension: () => string;
  dimensions: () => string[];
  currentSelection: () => Selection;
  /** Whether the server currently allows world writes. */
  canWrite: () => boolean;
  startWrite: (start: WriteStart) => void;
  /** The dialog opened or closed. */
  onActiveChange: () => void;
}

type SourceKind = "dimension" | "upload";
type Unit = "chunks" | "blocks";

export class ImportDialog {
  private dialog: HTMLDialogElement | null = null;
  private task: UploadTask | null = null;
  private stopWatching: (() => void) | null = null;
  private live: LiveProgress | null = null;
  private uploads: UploadInfo[] = [];
  private targetDimension = "";
  private listToken = 0;

  // Remembered between openings.
  private sourceKind: SourceKind = "dimension";
  private sourceDimension = "";
  private selectedUpload = "";
  private unit: Unit = "chunks";
  private offsetX = "0";
  private offsetZ = "0";
  private offsetY = "0";
  private overwrite = false;
  private sections = "";

  // Elements of the open dialog.
  private kindRadios!: Record<SourceKind, HTMLInputElement>;
  private dimensionSelect!: HTMLSelectElement;
  private uploadHost!: HTMLElement;
  private uploadList!: HTMLElement;
  private fileInput!: HTMLInputElement;
  private uploadButton!: HTMLButtonElement;
  private uploadProgress!: HTMLElement;
  private uploadMessage!: HTMLElement;
  private unitSelect!: HTMLSelectElement;
  private xInput!: HTMLInputElement;
  private zInput!: HTMLInputElement;
  private yInput!: HTMLInputElement;
  private offsetNote!: HTMLElement;
  private overwriteBox!: HTMLInputElement;
  private onlySelectedBox!: HTMLInputElement;
  private onlySelectedHint!: HTMLElement;
  private sectionsInput!: HTMLInputElement;
  private problems!: HTMLElement;
  private planButton!: HTMLButtonElement;
  private closeButton!: HTMLButtonElement;

  constructor(private readonly host: ImportHost) {}

  get active(): boolean {
    return this.dialog !== null;
  }

  open(): void {
    if (this.dialog !== null) return;
    this.targetDimension = this.host.dimension();
    this.dialog = this.build();
    document.body.append(this.dialog);
    this.dialog.showModal();
    this.host.onActiveChange();
    this.refresh();
    void this.refreshUploads();
  }

  dispose(): void {
    this.task?.cancel();
    this.close();
  }

  close(): void {
    this.stopWatching?.();
    this.stopWatching = null;
    this.live = null;
    this.listToken++;
    const dialog = this.dialog;
    this.dialog = null;
    if (dialog !== null) {
      if (dialog.open) dialog.close();
      dialog.remove();
      this.host.onActiveChange();
    }
  }

  private get uploading(): boolean {
    return this.task !== null;
  }

  // ------------------------------------------------------------------ construction

  private otherDimensions(): string[] {
    return this.host.dimensions().filter((d) => d !== this.targetDimension);
  }

  private build(): HTMLDialogElement {
    const others = this.otherDimensions();
    if (!others.includes(this.sourceDimension)) this.sourceDimension = others[0] ?? "";
    if (this.sourceKind === "dimension" && others.length === 0) this.sourceKind = "upload";

    const radio = (kind: SourceKind): HTMLInputElement => {
      const input = el("input", { attrs: { type: "radio", name: "import-source", value: kind } });
      input.checked = this.sourceKind === kind;
      input.addEventListener("change", () => {
        if (input.checked) {
          this.sourceKind = kind;
          this.refresh();
        }
      });
      return input;
    };
    this.kindRadios = { dimension: radio("dimension"), upload: radio("upload") };
    this.dimensionSelect = el("select", { attrs: { name: "source-dimension", "aria-label": t("imSourceDimension") } });
    for (const id of others) this.dimensionSelect.append(el("option", { text: id, attrs: { value: id } }));
    this.dimensionSelect.value = this.sourceDimension;
    this.dimensionSelect.addEventListener("change", () => {
      this.sourceDimension = this.dimensionSelect.value;
      this.refresh();
    });

    this.uploadList = el("ul", { className: "import-uploads" });
    this.fileInput = el("input", { attrs: { type: "file", accept: ".zip,application/zip", name: "upload-file", "aria-label": t("imUploadChoose") } });
    this.fileInput.addEventListener("change", () => this.refresh());
    this.uploadButton = button(t("imUploadStart"), () => this.startUpload());
    this.uploadProgress = el("div", { className: "import-upload-progress" });
    this.uploadMessage = el("p", { className: "hint", attrs: { role: "status", "aria-live": "polite" } });
    this.uploadHost = el(
      "div",
      { className: "import-upload" },
      el("p", { className: "hint", text: t("imUploadIntro") }),
      this.uploadList,
      el("div", { className: "import-upload-new" }, this.fileInput, this.uploadButton),
      this.uploadProgress,
      this.uploadMessage,
    );

    this.unitSelect = el("select", { attrs: { name: "offset-unit", "aria-label": t("imOffsetUnit") } }, el("option", { text: t("imUnitChunks"), attrs: { value: "chunks" } }), el("option", { text: t("imUnitBlocks"), attrs: { value: "blocks" } }));
    this.unitSelect.value = this.unit;
    this.unitSelect.addEventListener("change", () => {
      this.unit = this.unitSelect.value === "blocks" ? "blocks" : "chunks";
      this.refresh();
    });
    const number = (name: string, label: string, value: string, set: (v: string) => void): HTMLInputElement => {
      const input = el("input", { attrs: { type: "text", inputmode: "text", name, autocomplete: "off", spellcheck: "false", value, "aria-label": label } });
      input.addEventListener("input", () => {
        set(input.value);
        this.refresh();
      });
      return input;
    };
    this.xInput = number("offset-x", t("imOffsetX"), this.offsetX, (v) => (this.offsetX = v));
    this.zInput = number("offset-z", t("imOffsetZ"), this.offsetZ, (v) => (this.offsetZ = v));
    this.yInput = number("offset-y", t("imOffsetY"), this.offsetY, (v) => (this.offsetY = v));
    this.offsetNote = el("p", { className: "hint", attrs: { role: "status", "aria-live": "polite" } });

    this.overwriteBox = el("input", { attrs: { type: "checkbox", name: "overwrite" } });
    this.overwriteBox.checked = this.overwrite;
    this.overwriteBox.addEventListener("change", () => {
      this.overwrite = this.overwriteBox.checked;
    });
    this.onlySelectedBox = el("input", { attrs: { type: "checkbox", name: "only-selected" } });
    this.onlySelectedHint = el("p", { className: "hint" });
    this.sectionsInput = el("input", { attrs: { type: "text", name: "sections", autocomplete: "off", spellcheck: "false", maxlength: String(MAX_SECTIONS_TEXT), placeholder: "-4:2,5", value: this.sections, "aria-label": t("imSections") } });
    this.sectionsInput.addEventListener("input", () => {
      this.sections = this.sectionsInput.value;
      this.refresh();
    });

    this.problems = el("p", { className: "error", attrs: { role: "alert" } });
    this.planButton = button(t("imPlan"), () => this.plan(), { class: "danger" });
    this.closeButton = button(t("cancel"), () => this.close());

    const field = (label: string, control: Node, hint = ""): HTMLElement =>
      el("label", { className: "field" }, el("span", { text: label }), control, ...(hint === "" ? [] : [el("span", { className: "hint", text: hint })]));

    const dialog = el(
      "dialog",
      { className: "dialog flow-dialog wf-dialog", attrs: { "aria-labelledby": "import-title" } },
      el("h2", { text: t("imTitle"), attrs: { id: "import-title" } }),
      el("p", { className: "hint", text: t("imIntro") }),
      el("p", { className: "wf-target", text: fill(t("imTarget"), { dimension: this.targetDimension }) }),
      el("p", { className: "flow-warning-text", text: t("imNotes") }),
      el(
        "fieldset",
        { className: "import-source" },
        el("legend", { className: "flow-subtitle", text: t("imSourceTitle") }),
        el("label", { className: "check" }, this.kindRadios.dimension, el("span", { text: t("imSourceDimension") })),
        this.dimensionSelect,
        el("p", { className: "hint", text: others.length === 0 ? t("imNoOtherDimension") : t("imSameDimension") }),
        el("label", { className: "check" }, this.kindRadios.upload, el("span", { text: t("imSourceUpload") })),
        this.uploadHost,
      ),
      el(
        "fieldset",
        { className: "import-options" },
        el("legend", { className: "flow-subtitle", text: t("imOffsetTitle") }),
        field(t("imOffsetUnit"), this.unitSelect),
        el("div", { className: "import-offsets" }, field(t("imOffsetX"), this.xInput), field(t("imOffsetZ"), this.zInput)),
        this.offsetNote,
        field(t("imOffsetY"), this.yInput, t("imOffsetYHint")),
        el("label", { className: "check" }, this.overwriteBox, el("span", { text: t("imOverwrite") })),
        el("p", { className: "hint", text: t("imOverwriteHint") }),
        el("label", { className: "check" }, this.onlySelectedBox, el("span", { text: t("imOnlySelected") })),
        this.onlySelectedHint,
        field(t("imSections"), this.sectionsInput, t("imSectionsHint")),
      ),
      this.problems,
      el("div", { className: "button-row" }, this.planButton, this.closeButton),
    );
    dialog.addEventListener("cancel", (e) => {
      e.preventDefault();
      if (!this.uploading) this.close();
    });
    return dialog;
  }

  // ------------------------------------------------------------------ uploads

  private async refreshUploads(): Promise<void> {
    const token = ++this.listToken;
    const result = await get<unknown>("/api/uploads");
    if (this.dialog === null || token !== this.listToken) return;
    this.uploads = result.ok ? parseUploadList(result.data) : [];
    if (!this.uploads.some((u) => u.uploadId === this.selectedUpload && u.state === "ready")) this.selectedUpload = "";
    this.renderUploads();
    this.refresh();
  }

  private renderUploads(): void {
    if (this.dialog === null) return;
    if (this.uploads.length === 0) {
      this.uploadList.replaceChildren(el("li", { className: "hint", text: t("imUploadEmpty") }));
      return;
    }
    const items = this.uploads.map((upload) => {
      const ready = upload.state === "ready";
      const pick = el("input", { attrs: { type: "radio", name: "import-upload", value: upload.uploadId, "aria-label": upload.name } });
      pick.checked = this.selectedUpload === upload.uploadId;
      pick.disabled = !ready;
      pick.addEventListener("change", () => {
        if (pick.checked) {
          this.selectedUpload = upload.uploadId;
          this.sourceKind = "upload";
          this.kindRadios.upload.checked = true;
          this.refresh();
        }
      });
      const stateText = this.stateText(upload);
      const info = el("span", { className: "import-upload-info" }, el("strong", { text: upload.name !== "" ? upload.name : upload.uploadId }), el("span", { className: "hint", text: stateText }));
      const remove = button(t("imUploadDelete"), () => void this.deleteUpload(upload));
      remove.disabled = upload.state === "checking" || this.uploading;
      return el("li", { className: "import-upload-item" }, el("label", { className: "check" }, pick, info), remove);
    });
    this.uploadList.replaceChildren(...items);
  }

  private stateText(upload: UploadInfo): string {
    const size = formatBytes(upload.size);
    const created = upload.created !== "" ? formatTime(upload.created) : "";
    switch (upload.state) {
      case "ready":
        return [size, fill(t("imUploadFiles"), { files: formatInt(upload.files), regions: formatInt(upload.regions) }), created].filter((s) => s !== "").join(" · ");
      case "checking":
        return t("imUploadChecking");
      case "receiving":
        return fill(t("imUploadReceiving"), { received: formatBytes(upload.received), size });
      case "failed":
        return t("imUploadFailed") + (upload.detail !== "" ? ": " + upload.detail : "");
      default:
        return size;
    }
  }

  private async deleteUpload(upload: UploadInfo): Promise<void> {
    this.uploadMessage.textContent = "";
    const result = await post<unknown>("/api/uploads/delete", { uploadId: upload.uploadId });
    if (this.dialog === null) return;
    if (!result.ok) {
      // upload_in_use: a plan or write still uses it. upload_not_found: it is already gone.
      this.uploadMessage.textContent = errorText(result.error.code);
      if (result.error.code === "upload_not_found") void this.refreshUploads();
      return;
    }
    if (this.selectedUpload === upload.uploadId) this.selectedUpload = "";
    this.uploadMessage.textContent = t("imUploadDeleted");
    void this.refreshUploads();
  }

  private startUpload(): void {
    const file = this.fileInput.files?.[0];
    if (file === undefined || this.uploading || this.dialog === null) return;
    const task = new UploadTask(file);
    this.task = task;
    this.uploadMessage.textContent = "";
    const bar = el("progress", { attrs: { max: String(file.size), value: "0", "aria-label": t("imUploadProgressLabel") } });
    const text = el("span", { className: "job-progress-text" });
    const cancel = button(t("imUploadCancel"), () => {
      cancel.disabled = true;
      task.cancel();
    });
    this.uploadProgress.replaceChildren(el("div", { className: "job-progress" }, bar, text), el("div", { className: "button-row" }, cancel));
    this.renderUploads();
    this.refresh();
    void task.run((sent, total) => {
      bar.max = total;
      bar.value = sent;
      text.textContent = formatBytes(sent) + " / " + formatBytes(total);
    }).then((outcome) => {
      this.task = null;
      if (outcome.kind === "sent") {
        // The job is tracked even if the dialog was closed, so it shows up in the jobs panel.
        const job = this.host.jobs.track(outcome.job);
        if (this.dialog !== null && job !== null) this.watchCheck(job, outcome.uploadId);
        else if (this.dialog !== null) this.uploadMessage.textContent = errorText("generic");
      } else if (this.dialog !== null) {
        this.uploadProgress.replaceChildren();
        this.uploadMessage.textContent = outcome.kind === "cancelled" ? t("imUploadCancelled") : errorText(outcome.code);
        this.fileInput.value = "";
      }
      if (this.dialog !== null) {
        void this.refreshUploads();
        this.refresh();
      }
    });
  }

  /** Follows the server's check of the archive until the upload is ready. */
  private watchCheck(job: Job, uploadId: string): void {
    const live = createLiveProgress(t("imCheckCancel"), () => {
      live.cancel.disabled = true;
      void this.host.jobs.cancel(job.id);
    });
    this.live = live;
    this.uploadProgress.replaceChildren(el("p", { className: "hint", text: t("imChecking") }), live.element);
    this.stopWatching?.();
    this.stopWatching = watchJob(
      this.host.jobs,
      job,
      (j) => this.live?.update(j),
      (j) => {
        this.stopWatching = null;
        this.live = null;
        if (this.dialog === null) return;
        this.uploadProgress.replaceChildren();
        this.fileInput.value = "";
        if (j.state === "succeeded") {
          const done = parseUpload(j.rawResult);
          this.selectedUpload = done !== null && done.state === "ready" ? done.uploadId : uploadId;
          this.sourceKind = "upload";
          this.kindRadios.upload.checked = true;
          this.uploadMessage.textContent = t("imUploadReady");
        } else if (j.state === "cancelled") {
          this.uploadMessage.textContent = t("imCheckCancelled");
        } else {
          this.uploadMessage.textContent = j.message !== "" ? j.message : errorText("upload_failed");
        }
        void this.refreshUploads();
      },
    );
    this.refresh();
  }

  // ------------------------------------------------------------------ state

  /** Offsets in chunks as entered, or an error text. */
  private offsets(): { ok: true; x: number; z: number; y: number } | { ok: false; error: string } {
    const blocks = this.unit === "blocks";
    const limit = blocks ? MAX_OFFSET_CHUNKS * 16 + 15 : MAX_OFFSET_CHUNKS;
    const x = parseWholeNumber(this.offsetX, -limit, limit);
    const z = parseWholeNumber(this.offsetZ, -limit, limit);
    if (x === null || z === null) return { ok: false, error: fill(t("imOffsetInvalid"), { max: formatInt(limit) }) };
    const cx = blocks ? blocksToChunks(x) : x;
    const cz = blocks ? blocksToChunks(z) : z;
    if (Math.abs(cx) > MAX_OFFSET_CHUNKS || Math.abs(cz) > MAX_OFFSET_CHUNKS) return { ok: false, error: fill(t("imOffsetInvalid"), { max: formatInt(limit) }) };
    const y = parseWholeNumber(this.offsetY, -MAX_OFFSET_SECTIONS, MAX_OFFSET_SECTIONS);
    if (y === null) return { ok: false, error: fill(t("imOffsetYInvalid"), { max: MAX_OFFSET_SECTIONS }) };
    return { ok: true, x: cx, z: cz, y };
  }

  private source(): ImportSource | null {
    if (this.sourceKind === "dimension") return this.sourceDimension !== "" ? { kind: "dimension", dimension: this.sourceDimension } : null;
    const upload = this.uploads.find((u) => u.uploadId === this.selectedUpload && u.state === "ready");
    return upload === undefined ? null : { kind: "upload", uploadId: upload.uploadId };
  }

  private refresh(): void {
    if (this.dialog === null) return;
    const busy = this.uploading || this.stopWatching !== null;
    const uploadMode = this.sourceKind === "upload";
    this.dimensionSelect.disabled = uploadMode || this.otherDimensions().length === 0;
    this.kindRadios.dimension.disabled = this.otherDimensions().length === 0;
    this.uploadHost.classList.toggle("import-upload-off", !uploadMode);
    this.fileInput.disabled = !uploadMode || busy;
    this.uploadButton.disabled = !uploadMode || busy || (this.fileInput.files?.length ?? 0) === 0;
    this.closeButton.disabled = this.uploading;

    const selection = this.host.currentSelection();
    this.onlySelectedBox.disabled = selection.isEmpty();
    if (selection.isEmpty()) this.onlySelectedBox.checked = false;
    this.onlySelectedHint.textContent = selection.isEmpty() ? t("imOnlySelectedNone") : t("imOnlySelectedHint");

    const offsets = this.offsets();
    let note = "";
    if (offsets.ok && this.unit === "blocks") {
      const aligned = blocksAreChunkAligned(parseWholeNumber(this.offsetX, -1e12, 1e12) ?? 1) && blocksAreChunkAligned(parseWholeNumber(this.offsetZ, -1e12, 1e12) ?? 1);
      note = fill(t("imOffsetBlocksNote"), { x: formatInt(offsets.x), z: formatInt(offsets.z) }) + (aligned ? "" : " " + t("imOffsetRounded"));
    }
    this.offsetNote.textContent = note;

    const sectionsOk = this.sections.length <= MAX_SECTIONS_TEXT;
    let problem = "";
    if (!offsets.ok) problem = offsets.error;
    else if (!sectionsOk) problem = t("chTooLong");
    else if (this.source() === null) problem = this.sourceKind === "upload" ? t("imNoUploadChosen") : t("imNoOtherDimension");
    this.problems.textContent = problem;
    this.planButton.disabled = problem !== "" || busy || !this.host.canWrite();
    this.planButton.title = this.host.canWrite() ? "" : t("opsDeleteBlockedHint");
  }

  private plan(): void {
    const from = this.source();
    const offsets = this.offsets();
    if (this.dialog === null || from === null || !offsets.ok || this.planButton.disabled) return;
    const selection = this.host.currentSelection();
    const onlySelected = this.onlySelectedBox.checked && !selection.isEmpty();
    const upload = from.kind === "upload" ? this.uploads.find((u) => u.uploadId === from.uploadId) : undefined;
    const sourceText = from.kind === "dimension" ? from.dimension : t("imDetailZip") + " " + (upload?.name ?? "");
    const sections = this.sections.trim();
    const yes = t("wfYes");
    const no = t("wfNo");
    const details: Array<[string, string]> = [
      [t("imDetailSource"), sourceText],
      [t("imDetailOffset"), fill(t("imDetailOffsetValue"), { x: formatInt(offsets.x), z: formatInt(offsets.z), y: formatInt(offsets.y) })],
      [t("imDetailOverwrite"), this.overwrite ? yes : no],
      [t("imDetailOnlySelected"), onlySelected ? yes : no],
      [t("imDetailSections"), sections !== "" ? sections : t("imDetailAllSections")],
    ];
    this.host.startWrite({
      spec: {
        op: "import",
        dimension: this.targetDimension,
        from,
        offsetX: offsets.x,
        offsetZ: offsets.z,
        offsetY: offsets.y,
        overwrite: this.overwrite,
        targetSelection: onlySelected ? selection : null,
        sections,
      },
      origin: "selection",
      details,
    });
  }
}
