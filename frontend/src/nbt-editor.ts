// Chunk / NBT editor dialog (MCA Selector's chunk editor): loads the three parts of a chunk (region, entities, POI),
// shows each as a lazily rendered tree with a detail pane for editing, keeps an undo history and hands the result to
// the write flow as an edit-chunk plan. All data (keys, values) is world data and is only ever set via textContent.
// The model (parsing, validation, edits, plan body) lives in nbt-model.ts.

import { get } from "./api";
import { button, el } from "./dom";
import { fill, formatBytes, formatInt, formatTime } from "./format";
import { errorText, t, type MessageKey } from "./i18n";
import {
  ChunkEdit,
  MAX_BODY_BYTES,
  PAGE_SIZE,
  PART_NAMES,
  TAG_BYTE,
  TAG_BYTE_ARRAY,
  TAG_COMPOUND,
  TAG_DOUBLE,
  TAG_FLOAT,
  TAG_INT,
  TAG_INT_ARRAY,
  TAG_LIST,
  TAG_LONG,
  TAG_LONG_ARRAY,
  TAG_SHORT,
  TAG_STRING,
  TAG_TYPES,
  TYPE_NAMES,
  WARN_BODY_BYTES,
  addChildAt,
  appendArrayElement,
  arrayText,
  ancestorsOf,
  childCount,
  defaultTag,
  duplicateAt,
  emptyCompound,
  formatPath,
  getAt,
  isArrayTag,
  isContainer,
  moveAt,
  parseArrayText,
  parseChunkResponse,
  parseScalar,
  pathKey,
  planBodyBytes,
  removeArrayElement,
  removeAt,
  renameAt,
  replaceAt,
  searchTags,
  serializeTag,
  setArrayElement,
  utf8Length,
  type ArrayTag,
  type EditErrorCode,
  type EditResult,
  type Path,
  type PartName,
  type Tag,
  type TagType,
  type ValueError,
} from "./nbt-model";
import type { WriteStart } from "./write-flow";
import { parseWholeNumber } from "./write-ops";

export interface NbtEditorHost {
  /** Whether the server currently allows world writes (only saving needs it). */
  canWrite: () => boolean;
  /** Starts the plan / confirmation flow. */
  startWrite: (start: WriteStart) => void;
  /** The dialog opened or closed. */
  onActiveChange: () => void;
}

export interface ChunkRef {
  dimension: string;
  cx: number;
  cz: number;
}

const COORD_LIMIT = 4_000_000;
const SEARCH_DELAY_MS = 250;
const SIZE_DELAY_MS = 400;
const JSON_PREVIEW_CHARS = 20000;
const TEXT_PREVIEW_CHARS = 100;
const BULK_LIMIT = 20000;

const PART_LABELS: Record<PartName, MessageKey> = { region: "nbtPartRegion", entities: "nbtPartEntities", poi: "nbtPartPoi" };

const TYPE_BADGES: Record<TagType, string> = { 1: "B", 2: "S", 3: "I", 4: "L", 5: "F", 6: "D", 7: "[B]", 8: "Str", 9: "List", 10: "Cmp", 11: "[I]", 12: "[L]" };

type BannerKind = "info" | "ok" | "warn" | "error";

interface PartView {
  expanded: Set<string>;
  pages: Map<string, number>;
  selected: Path | null;
  query: string;
  matches: Path[];
  matchIndex: number;
  matchKeys: Set<string>;
  truncated: boolean;
  scrollTop: number;
}

function newView(): PartView {
  return { expanded: new Set([pathKey([])]), pages: new Map(), selected: null, query: "", matches: [], matchIndex: -1, matchKeys: new Set(), truncated: false, scrollTop: 0 };
}

function valueErrorText(error: ValueError, type: number): string {
  let text: string;
  switch (error.code) {
    case "empty":
      text = t("nbtErrEmpty");
      break;
    case "not_integer":
      text = t("nbtErrNotInteger");
      break;
    case "out_of_range":
      text = type === TAG_BYTE ? fill(t("nbtErrRange"), { min: "-128", max: "127" }) : type === TAG_SHORT ? fill(t("nbtErrRange"), { min: "-32768", max: "32767" }) : type === TAG_INT || type === TAG_INT_ARRAY ? fill(t("nbtErrRange"), { min: "-2147483648", max: "2147483647" }) : type === TAG_BYTE_ARRAY ? fill(t("nbtErrRange"), { min: "-128", max: "127" }) : fill(t("nbtErrRange"), { min: "-9223372036854775808", max: "9223372036854775807" });
      break;
    case "bad_float":
      text = t("nbtErrFloat");
      break;
    case "float_overflow":
      text = t("nbtErrFloatRange");
      break;
    case "too_long":
      text = t("nbtErrTooLong");
      break;
  }
  return error.index === undefined ? text : fill(t("nbtErrAtElement"), { n: formatInt(error.index) }) + " " + text;
}

function editErrorText(code: EditErrorCode): string {
  switch (code) {
    case "duplicate_key":
      return t("nbtErrDuplicate");
    case "bad_name":
      return t("nbtErrName");
    case "wrong_type":
      return t("nbtErrWrongType");
    default:
      return t("nbtErrEdit");
  }
}

/** Short text for the value column of a row. */
function summary(tag: Tag): string {
  switch (tag.t) {
    case TAG_STRING: {
      const s = tag.v.length > TEXT_PREVIEW_CHARS ? tag.v.slice(0, TEXT_PREVIEW_CHARS) + "…" : tag.v;
      return '"' + s + '"';
    }
    case TAG_COMPOUND:
      return "{" + formatInt(tag.v.length) + "}";
    case TAG_LIST:
      return "[" + formatInt(tag.v.length) + "]" + (tag.et !== 0 ? " " + (TYPE_NAMES[tag.et as TagType] ?? "") : "");
    case TAG_BYTE_ARRAY:
    case TAG_INT_ARRAY:
    case TAG_LONG_ARRAY:
      return "[" + formatInt(tag.v.length) + "]";
    default:
      return String(tag.v);
  }
}

function isTypingTarget(target: EventTarget | null): boolean {
  return target instanceof HTMLInputElement || target instanceof HTMLTextAreaElement || target instanceof HTMLSelectElement;
}

export class NbtEditor {
  private dialog: HTMLDialogElement | null = null;
  private dimension = "";
  private loadToken = 0;
  private chunkEdit: ChunkEdit | null = null;
  private activePart: PartName = "region";
  private readonly views: Record<PartName, PartView> = { region: newView(), entities: newView(), poi: newView() };
  private stale = false;
  private searchTimer: number | null = null;
  private sizeTimer: number | null = null;
  private detailPage = 0;
  private detailKey = "";

  private cxInput!: HTMLInputElement;
  private czInput!: HTMLInputElement;
  private loadButton!: HTMLButtonElement;
  private statusLine!: HTMLElement;
  private banner!: HTMLElement;
  private bannerText!: HTMLElement;
  private bannerActions!: HTMLElement;
  private content!: HTMLElement;
  private confirmBar!: HTMLElement;
  private confirmText!: HTMLElement;
  private confirmYes!: HTMLButtonElement;
  private saveButton!: HTMLButtonElement;
  private discardButton!: HTMLButtonElement;
  private exportButton!: HTMLButtonElement;
  private reloadButton!: HTMLButtonElement;
  private exportPanel!: HTMLElement;
  private exportArea!: HTMLTextAreaElement;
  private exportMessage!: HTMLElement;
  private onConfirm: (() => void) | null = null;

  // Per loaded chunk (rebuilt by buildContent).
  private tabs = new Map<PartName, HTMLButtonElement>();
  private undoButton!: HTMLButtonElement;
  private redoButton!: HTMLButtonElement;
  private partInfo!: HTMLElement;
  private partActions!: HTMLElement;
  private workArea!: HTMLElement;
  private emptyNote!: HTMLElement;
  private searchInput!: HTMLInputElement;
  private searchCount!: HTMLElement;
  private treeEl!: HTMLElement;
  private detailEl!: HTMLElement;
  private sizeLine!: HTMLElement;
  private rows = new Map<string, HTMLElement>();
  private message: HTMLElement | null = null;

  constructor(private readonly host: NbtEditorHost) {}

  get active(): boolean {
    return this.dialog !== null;
  }

  /** Unsaved edits exist. */
  get dirty(): boolean {
    return this.chunkEdit !== null && this.chunkEdit.dirty;
  }

  /** Opens the editor for a dimension; the chunk is loaded right away when `load` is set. */
  open(ref: ChunkRef, load: boolean): void {
    if (this.dialog !== null) return;
    this.dimension = ref.dimension;
    this.chunkEdit = null;
    this.stale = false;
    for (const part of PART_NAMES) this.views[part] = newView();
    this.dialog = this.build(ref);
    document.body.append(this.dialog);
    this.dialog.showModal();
    this.host.onActiveChange();
    if (load) void this.load(ref.cx, ref.cz, "none");
    else this.cxInput.focus();
  }

  dispose(): void {
    this.close();
  }

  close(): void {
    this.loadToken++;
    this.clearTimers();
    const dialog = this.dialog;
    this.dialog = null;
    this.chunkEdit = null;
    this.rows.clear();
    this.tabs.clear();
    this.onConfirm = null;
    if (dialog !== null) {
      if (dialog.open) dialog.close();
      dialog.remove();
      this.host.onActiveChange();
    }
  }

  /** A write of this chunk completed: load the chunk again (new hashes) and drop the edits. */
  reloadAfterSave(): void {
    if (this.dialog === null || this.chunkEdit === null) return;
    const { cx, cz } = this.chunkEdit.chunk;
    void this.load(cx, cz, "saved");
  }

  private clearTimers(): void {
    if (this.searchTimer !== null) window.clearTimeout(this.searchTimer);
    if (this.sizeTimer !== null) window.clearTimeout(this.sizeTimer);
    this.searchTimer = null;
    this.sizeTimer = null;
  }

  // ------------------------------------------------------------------ shell

  private build(ref: ChunkRef): HTMLDialogElement {
    this.cxInput = el("input", { attrs: { type: "text", name: "nbt-cx", inputmode: "numeric", autocomplete: "off", value: String(ref.cx), "aria-label": "Chunk X" } });
    this.czInput = el("input", { attrs: { type: "text", name: "nbt-cz", inputmode: "numeric", autocomplete: "off", value: String(ref.cz), "aria-label": "Chunk Z" } });
    this.loadButton = el("button", { text: t("nbtLoad"), attrs: { type: "submit" } });
    const form = el(
      "form",
      { className: "nbt-locate" },
      el("label", { className: "nbt-coord" }, el("span", { text: "Chunk X" }), this.cxInput),
      el("label", { className: "nbt-coord" }, el("span", { text: "Chunk Z" }), this.czInput),
      this.loadButton,
      el("span", { className: "nbt-dimension", text: ref.dimension }),
    );
    form.addEventListener("submit", (event) => {
      event.preventDefault();
      const cx = parseWholeNumber(this.cxInput.value, -COORD_LIMIT, COORD_LIMIT);
      const cz = parseWholeNumber(this.czInput.value, -COORD_LIMIT, COORD_LIMIT);
      if (cx === null || cz === null) {
        this.setStatus(t("nbtBadCoords"), true);
        return;
      }
      this.guardDirty(t("nbtConfirmLoad"), () => void this.load(cx, cz, "none"));
    });

    this.statusLine = el("p", { className: "nbt-status", attrs: { role: "status" } });
    this.bannerText = el("span");
    this.bannerActions = el("span", { className: "nbt-banner-actions" });
    this.banner = el("div", { className: "nbt-banner", attrs: { role: "alert" } }, this.bannerText, this.bannerActions);
    this.banner.hidden = true;

    this.content = el("div", { className: "nbt-content" });

    this.confirmText = el("span");
    this.confirmYes = button(t("nbtDiscardContinue"), () => {
      const next = this.onConfirm;
      this.hideConfirm();
      next?.();
    }, { class: "danger" });
    this.confirmBar = el("div", { className: "nbt-confirm", attrs: { role: "alert" } }, this.confirmText, this.confirmYes, button(t("nbtBack"), () => this.hideConfirm()));
    this.confirmBar.hidden = true;

    this.exportArea = el("textarea", { className: "nbt-export-text", attrs: { readonly: "", rows: "6", spellcheck: "false", "aria-label": t("nbtExportLabel") } });
    this.exportMessage = el("p", { className: "hint", attrs: { role: "status" } });
    this.exportPanel = el(
      "div",
      { className: "nbt-export" },
      el("p", { className: "hint", text: t("nbtExportHint") }),
      this.exportArea,
      el("div", { className: "button-row" }, button(t("nbtCopy"), () => void this.copyExport()), button(t("nbtClosePanel"), () => (this.exportPanel.hidden = true))),
      this.exportMessage,
    );
    this.exportPanel.hidden = true;

    this.saveButton = button(t("nbtSave"), () => this.save(), { class: "danger" });
    this.discardButton = button(t("nbtDiscard"), () => this.discardAll());
    this.exportButton = button(t("nbtExport"), () => this.showExport(false));
    this.reloadButton = button(t("nbtReload"), () => this.reloadClicked());
    const closeButton = button(t("nbtClose"), () => this.requestClose());
    const footer = el("div", { className: "button-row nbt-footer" }, this.saveButton, this.discardButton, this.exportButton, this.reloadButton, closeButton);

    const dialog = el(
      "dialog",
      { className: "dialog flow-dialog nbt-dialog", attrs: { "aria-labelledby": "nbt-title" } },
      el("h2", { text: t("nbtTitle"), attrs: { id: "nbt-title" } }),
      el("div", { className: "flow-backup nbt-warning" }, el("p", { text: t("nbtWarnBreak") }), el("p", { text: t("nbtWarnValidated") }), el("p", { text: t("nbtWarnMaintenance") })),
      form,
      this.statusLine,
      this.banner,
      this.content,
      this.confirmBar,
      this.exportPanel,
      footer,
    );
    dialog.addEventListener("cancel", (event) => {
      event.preventDefault();
      this.requestClose();
    });
    dialog.addEventListener("keydown", (event) => this.onDialogKey(event));
    this.updateButtons();
    return dialog;
  }

  private onDialogKey(event: KeyboardEvent): void {
    if (!(event.ctrlKey || event.metaKey) || event.altKey || isTypingTarget(event.target)) return;
    const key = event.key.toLowerCase();
    if (key === "z" && !event.shiftKey) this.undo();
    else if (key === "y" || (key === "z" && event.shiftKey)) this.redo();
    else return;
    event.preventDefault();
  }

  private setStatus(text: string, isError = false): void {
    this.statusLine.textContent = text;
    this.statusLine.className = isError ? "nbt-status error" : "nbt-status";
  }

  private showBanner(kind: BannerKind, text: string, ...actions: HTMLElement[]): void {
    this.banner.hidden = false;
    this.banner.className = "nbt-banner nbt-banner-" + kind;
    this.bannerText.textContent = text;
    this.bannerActions.replaceChildren(...actions);
  }

  private hideBanner(): void {
    this.banner.hidden = true;
    this.bannerText.textContent = "";
    this.bannerActions.replaceChildren();
  }

  private guardDirty(text: string, proceed: () => void): void {
    if (!this.dirty) {
      proceed();
      return;
    }
    this.onConfirm = proceed;
    this.confirmText.textContent = text;
    this.confirmBar.hidden = false;
    this.confirmYes.focus();
  }

  private hideConfirm(): void {
    this.onConfirm = null;
    this.confirmBar.hidden = true;
  }

  private requestClose(): void {
    this.guardDirty(t("nbtConfirmClose"), () => this.close());
  }

  private reloadClicked(): void {
    const edit = this.chunkEdit;
    const cx = edit === null ? parseWholeNumber(this.cxInput.value, -COORD_LIMIT, COORD_LIMIT) : edit.chunk.cx;
    const cz = edit === null ? parseWholeNumber(this.czInput.value, -COORD_LIMIT, COORD_LIMIT) : edit.chunk.cz;
    if (cx === null || cz === null) return;
    this.guardDirty(t("nbtConfirmReload"), () => void this.load(cx, cz, "reloaded"));
  }

  // ------------------------------------------------------------------ loading

  private async load(cx: number, cz: number, notice: "none" | "saved" | "reloaded"): Promise<void> {
    const token = ++this.loadToken;
    this.clearTimers();
    this.chunkEdit = null;
    this.stale = false;
    this.hideBanner();
    this.exportPanel.hidden = true;
    this.cxInput.value = String(cx);
    this.czInput.value = String(cz);
    this.content.replaceChildren();
    this.loadButton.disabled = true;
    this.setStatus(t("loading"));
    this.updateButtons();
    const result = await get<unknown>("/api/chunk?dim=" + encodeURIComponent(this.dimension) + "&cx=" + String(cx) + "&cz=" + String(cz));
    if (token !== this.loadToken || this.dialog === null) return;
    this.loadButton.disabled = false;
    if (!result.ok) {
      const code = result.error.code;
      const wait = result.error.retryAfterSeconds > 0 ? " " + fill(t("nbtRetryIn"), { seconds: result.error.retryAfterSeconds }) : "";
      this.setStatus(errorText(code) + wait, true);
      this.updateButtons();
      return;
    }
    const chunk = parseChunkResponse(result.data);
    if (chunk === null) {
      this.setStatus(errorText("generic"), true);
      this.updateButtons();
      return;
    }
    this.chunkEdit = new ChunkEdit(chunk);
    for (const part of PART_NAMES) this.views[part] = newView();
    this.activePart = chunk.parts.region.exists ? "region" : (PART_NAMES.find((p) => chunk.parts[p].exists) ?? "region");
    this.setStatus(fill(t("nbtLoaded"), { cx: String(chunk.cx), cz: String(chunk.cz) }));
    if (notice === "saved") this.showBanner("ok", t("nbtSavedReloaded"));
    else if (notice === "reloaded") this.showBanner("info", t("nbtReloaded"));
    this.buildContent();
    this.updateButtons();
  }

  // ------------------------------------------------------------------ content (tabs, part, tree, detail)

  private get edit(): ChunkEdit {
    if (this.chunkEdit === null) throw new Error("no chunk loaded");
    return this.chunkEdit;
  }

  private get view(): PartView {
    return this.views[this.activePart];
  }

  private buildContent(): void {
    const tablist = el("div", { className: "nbt-tabs", attrs: { role: "tablist", "aria-label": t("nbtParts") } });
    this.tabs.clear();
    for (const part of PART_NAMES) {
      const tab = el("button", { attrs: { type: "button", role: "tab", id: "nbt-tab-" + part, "aria-controls": "nbt-panel" } });
      tab.addEventListener("click", () => this.switchPart(part));
      tab.addEventListener("keydown", (event) => {
        const delta = event.key === "ArrowRight" ? 1 : event.key === "ArrowLeft" ? -1 : 0;
        if (delta === 0) return;
        event.preventDefault();
        const next = PART_NAMES[(PART_NAMES.indexOf(part) + delta + PART_NAMES.length) % PART_NAMES.length];
        if (next !== undefined) {
          this.switchPart(next);
          this.tabs.get(next)?.focus();
        }
      });
      this.tabs.set(part, tab);
      tablist.append(tab);
    }
    this.undoButton = button(t("nbtUndo"), () => this.undo(), { title: "Ctrl+Z" });
    this.redoButton = button(t("nbtRedo"), () => this.redo(), { title: "Ctrl+Y" });
    this.searchInput = el("input", { attrs: { type: "search", name: "nbt-search", autocomplete: "off", spellcheck: "false", placeholder: t("nbtSearchPlaceholder"), "aria-label": t("nbtSearch") } });
    this.searchInput.addEventListener("input", () => {
      if (this.searchTimer !== null) window.clearTimeout(this.searchTimer);
      this.searchTimer = window.setTimeout(() => {
        this.searchTimer = null;
        this.runSearch(true);
      }, SEARCH_DELAY_MS);
    });
    this.searchInput.addEventListener("keydown", (event) => {
      if (event.key !== "Enter") return;
      event.preventDefault();
      if (this.searchTimer !== null) {
        window.clearTimeout(this.searchTimer);
        this.searchTimer = null;
        this.runSearch(true);
      } else this.stepMatch(event.shiftKey ? -1 : 1);
    });
    this.searchCount = el("span", { className: "nbt-search-count", attrs: { "aria-live": "polite" } });
    const toolbar = el(
      "div",
      { className: "nbt-toolbar" },
      this.undoButton,
      this.redoButton,
      this.searchInput,
      button("‹", () => this.stepMatch(-1), { "aria-label": t("nbtPrevMatch"), title: t("nbtPrevMatch") }),
      button("›", () => this.stepMatch(1), { "aria-label": t("nbtNextMatch"), title: t("nbtNextMatch") }),
      this.searchCount,
      button(t("nbtCollapseAll"), () => this.collapseAll()),
    );
    this.treeEl = el("div", { className: "nbt-tree", attrs: { tabindex: "-1" } });
    this.treeEl.addEventListener("keydown", (event) => this.onTreeKey(event));
    this.detailEl = el("div", { className: "nbt-detail" });
    this.workArea = el("div", { className: "nbt-work" }, toolbar, el("div", { className: "nbt-main" }, this.treeEl, this.detailEl));
    this.emptyNote = el("p", { className: "hint nbt-empty" });
    this.partInfo = el("div", { className: "nbt-part-info" });
    this.partActions = el("div", { className: "button-row" });
    this.sizeLine = el("p", { className: "hint nbt-size", attrs: { role: "status" } });
    const panel = el("div", { className: "nbt-panel", attrs: { role: "tabpanel", id: "nbt-panel" } }, this.partInfo, this.partActions, this.emptyNote, this.workArea);
    this.content.replaceChildren(tablist, panel, this.sizeLine);
    this.renderPart();
  }

  private switchPart(part: PartName): void {
    if (part === this.activePart) return;
    this.view.scrollTop = this.treeEl.scrollTop;
    this.activePart = part;
    this.detailPage = 0;
    this.renderPart();
  }

  /** Redraws everything of the active part: header, tree and detail. */
  private renderPart(): void {
    const part = this.activePart;
    const edit = this.edit;
    const info = edit.chunk.parts[part];
    const current = edit.get(part);
    const unreadable = edit.isUnreadable(part);
    for (const [name, tab] of this.tabs) {
      const selected = name === part;
      tab.setAttribute("aria-selected", selected ? "true" : "false");
      tab.tabIndex = selected ? 0 : -1;
    }
    const rows: Array<[string, string]> = [
      [t("nbtExists"), info.exists ? t("nbtYes") : t("nbtNo")],
      [t("nbtCompression"), info.compression !== "" ? info.compression : "–"],
      [t("nbtTimestamp"), this.timestampText(info.timestamp)],
    ];
    if (info.external) rows.push([t("nbtExternal"), t("nbtYes")]);
    this.partInfo.replaceChildren(
      el("dl", { className: "nbt-facts" }, ...rows.flatMap(([name, value]) => [el("dt", { text: name }), el("dd", { text: value })])),
      ...(info.problem !== "" ? [el("p", { className: "error", text: t("nbtProblem") + ": " + info.problem })] : []),
    );
    this.partActions.replaceChildren();
    if (current !== null) this.partActions.append(button(t("nbtDeletePart"), () => this.deletePart(), { title: t("nbtDeletePartHint") }));
    if (current === null || unreadable) {
      this.partActions.append(button(unreadable ? t("nbtReplacePart") : t("nbtCreatePart"), () => this.createPart(), { title: t("nbtCreatePartHint") }));
    }
    const showTree = current !== null && !unreadable;
    this.workArea.hidden = !showTree;
    this.emptyNote.hidden = showTree;
    if (!showTree) {
      this.emptyNote.textContent = unreadable ? t("nbtUnreadable") : info.exists ? t("nbtPartDeleted") : t("nbtPartMissing");
      this.rows.clear();
      this.treeEl.replaceChildren();
      this.detailEl.replaceChildren();
    } else {
      this.searchInput.value = this.view.query;
      this.renderTree();
      this.treeEl.scrollTop = this.view.scrollTop;
      this.renderDetail();
      this.updateSearchCount();
    }
    this.updateChrome();
  }

  private timestampText(value: number | string | null): string {
    if (value === null) return "–";
    if (typeof value === "string") return value;
    if (value <= 0) return "–";
    const ms = value < 1e11 ? value * 1000 : value;
    return formatTime(new Date(ms).toISOString());
  }

  /** Updates the parts of the UI that depend on the edit state (tabs, buttons, size). */
  private updateChrome(): void {
    if (this.chunkEdit === null) return;
    const edit = this.chunkEdit;
    for (const [name, tab] of this.tabs) {
      tab.textContent = t(PART_LABELS[name]) + (edit.isDirty(name) ? " ●" : "");
      tab.title = edit.isDirty(name) ? t("nbtPartChanged") : "";
    }
    this.undoButton.disabled = !edit.canUndo;
    this.redoButton.disabled = !edit.canRedo;
    this.updateButtons();
    this.scheduleSize();
  }

  private updateButtons(): void {
    const edit = this.chunkEdit;
    const dirty = edit !== null && edit.dirty;
    this.saveButton.disabled = !dirty || this.stale || !this.host.canWrite();
    this.saveButton.title = !this.host.canWrite() ? t("opsDeleteBlockedHint") : "";
    this.discardButton.disabled = !dirty;
    this.exportButton.disabled = !dirty;
    this.reloadButton.disabled = edit === null && this.loadToken === 0;
    if (edit !== null) {
      const state = this.stale ? t("nbtStateStale") : dirty ? t("nbtStateDirty") : t("nbtStateClean");
      this.statusLine.textContent = fill(t("nbtLoaded"), { cx: String(edit.chunk.cx), cz: String(edit.chunk.cz) }) + " · " + state;
      this.statusLine.className = dirty ? "nbt-status nbt-dirty" : "nbt-status";
    }
  }

  private scheduleSize(): void {
    if (this.sizeTimer !== null) window.clearTimeout(this.sizeTimer);
    this.sizeTimer = window.setTimeout(() => {
      this.sizeTimer = null;
      this.updateSize();
    }, SIZE_DELAY_MS);
  }

  private updateSize(): void {
    const edit = this.chunkEdit;
    if (edit === null || this.dialog === null) return;
    const current = edit.get(this.activePart);
    const lines: string[] = [];
    if (current !== null && !edit.isUnreadable(this.activePart)) lines.push(fill(t("nbtSizePart"), { size: formatBytes(utf8Length(serializeTag(current))) }));
    let warn = false;
    let blocked = false;
    if (edit.dirty) {
      const bytes = planBodyBytes(edit.spec());
      lines.push(fill(t("nbtSizeBody"), { size: formatBytes(bytes), limit: formatBytes(MAX_BODY_BYTES) }));
      warn = bytes > WARN_BODY_BYTES;
      blocked = bytes > MAX_BODY_BYTES;
      if (blocked) lines.push(t("nbtSizeBlocked"));
      else if (warn) lines.push(t("nbtSizeWarn"));
    }
    this.sizeLine.textContent = lines.join(" · ");
    this.sizeLine.className = blocked || warn ? "hint nbt-size error" : "hint nbt-size";
    this.saveButton.disabled = this.saveButton.disabled || blocked;
  }

  // ------------------------------------------------------------------ part actions

  private deletePart(): void {
    this.edit.set(this.activePart, null);
    this.view.selected = null;
    this.renderPart();
  }

  private createPart(): void {
    this.edit.set(this.activePart, emptyCompound());
    this.view.selected = [];
    this.renderPart();
  }

  private undo(): void {
    if (this.chunkEdit === null) return;
    this.afterHistory(this.chunkEdit.undo());
  }

  private redo(): void {
    if (this.chunkEdit === null) return;
    this.afterHistory(this.chunkEdit.redo());
  }

  private afterHistory(parts: PartName[]): void {
    const first = parts[0];
    if (first === undefined) return;
    if (!parts.includes(this.activePart)) this.activePart = first;
    this.fixSelection();
    this.renderPart();
    this.scheduleSearch();
  }

  private discardAll(): void {
    if (this.chunkEdit === null || !this.chunkEdit.dirty) return;
    this.guardDirty(t("nbtConfirmDiscard"), () => {
      this.edit.discard();
      this.stale = false;
      this.fixSelection();
      this.renderPart();
      this.scheduleSearch();
    });
  }

  // ------------------------------------------------------------------ saving, export

  private save(): void {
    const edit = this.chunkEdit;
    if (edit === null || !edit.dirty || this.stale) return;
    const spec = edit.spec();
    if (planBodyBytes(spec) > MAX_BODY_BYTES) {
      this.showBanner("error", t("nbtSizeBlocked"));
      return;
    }
    const kinds = PART_NAMES.map((p) => {
      const kind = edit.kind(p);
      return t(PART_LABELS[p]) + ": " + t(kind === "keep" ? "nbtKindKeep" : kind === "delete" ? "nbtKindDelete" : "nbtKindReplace");
    });
    this.host.startWrite({
      spec: { op: "edit-chunk", ...spec },
      origin: "selection",
      details: [
        [t("nbtDetailChunk"), String(edit.chunk.cx) + " / " + String(edit.chunk.cz)],
        [t("nbtDetailParts"), kinds.join(", ")],
      ],
      onStale: () => this.markStale(),
    });
  }

  /** The chunk changed on the server: saving is refused; the edits can be exported before reloading. */
  private markStale(): void {
    if (this.dialog === null || this.chunkEdit === null) return;
    this.stale = true;
    this.showBanner(
      "error",
      t("nbtStale"),
      button(t("nbtExport"), () => void this.showExport(true)),
      button(t("nbtReloadLose"), () => {
        const { cx, cz } = this.edit.chunk;
        void this.load(cx, cz, "reloaded");
      }, { class: "danger" }),
    );
    this.updateButtons();
    this.updateSize();
  }

  private showExport(copy: boolean): void {
    if (this.chunkEdit === null || !this.chunkEdit.dirty) return;
    this.exportArea.value = this.chunkEdit.exportJson();
    this.exportPanel.hidden = false;
    this.exportMessage.textContent = "";
    this.exportArea.focus();
    this.exportArea.select();
    if (copy) void this.copyExport();
  }

  private async copyExport(): Promise<void> {
    this.exportArea.focus();
    this.exportArea.select();
    try {
      await navigator.clipboard.writeText(this.exportArea.value);
      this.exportMessage.textContent = t("nbtCopied");
    } catch {
      // The clipboard API may be unavailable; the text stays selected for a manual copy.
      this.exportMessage.textContent = t("nbtCopyManual");
    }
  }

  // ------------------------------------------------------------------ tree

  private renderTree(): void {
    const part = this.activePart;
    const root = this.edit.get(part);
    this.rows.clear();
    if (root === null) {
      this.treeEl.replaceChildren();
      return;
    }
    const tree = el("ul", { className: "nbt-list nbt-root", attrs: { role: "tree", "aria-label": t(PART_LABELS[part]) } });
    tree.append(this.buildNode(root, [], t(PART_LABELS[part])));
    this.treeEl.replaceChildren(tree);
  }

  private buildNode(tag: Tag, path: Path, label: string): HTMLLIElement {
    const view = this.view;
    const key = pathKey(path);
    const expandable = childCount(tag) > 0;
    const li = el("li", { attrs: { role: "none" } });
    const toggle = el("span", { className: "nbt-toggle", attrs: { "aria-hidden": "true" } });
    const row = el(
      "div",
      { className: "nbt-row", attrs: { role: "treeitem", tabindex: "-1", "aria-selected": "false" } },
      toggle,
      el("span", { className: "nbt-type nbt-t" + String(tag.t), text: TYPE_BADGES[tag.t], attrs: { title: TYPE_NAMES[tag.t] } }),
      el("span", { className: "nbt-key", text: label }),
      el("span", { className: "nbt-val", text: summary(tag) }),
    );
    row.dataset["key"] = key;
    if (view.matchKeys.has(key)) row.classList.add("nbt-match");
    if (view.matchIndex >= 0 && view.matches[view.matchIndex] !== undefined && pathKey(view.matches[view.matchIndex] ?? []) === key) row.classList.add("nbt-match-current");
    this.rows.set(key, row);
    li.append(row);
    if (expandable) {
      const open = view.expanded.has(key);
      row.setAttribute("aria-expanded", open ? "true" : "false");
      toggle.textContent = open ? "▾" : "▸";
      if (open) this.fillChildren(li, tag, path);
    }
    if (view.selected !== null && pathKey(view.selected) === key) this.markSelected(row);
    row.addEventListener("click", (event) => {
      if ((event.target as HTMLElement).classList.contains("nbt-toggle") && expandable) {
        this.toggleNode(li, tag, path);
        return;
      }
      this.select(path);
    });
    row.addEventListener("dblclick", () => {
      if (expandable) this.toggleNode(li, tag, path);
    });
    return li;
  }

  private markSelected(row: HTMLElement): void {
    for (const other of this.treeEl.querySelectorAll<HTMLElement>('.nbt-row[aria-selected="true"]')) {
      other.setAttribute("aria-selected", "false");
      other.tabIndex = -1;
      other.classList.remove("nbt-selected");
    }
    row.setAttribute("aria-selected", "true");
    row.tabIndex = 0;
    row.classList.add("nbt-selected");
  }

  private toggleNode(li: HTMLElement, tag: Tag, path: Path): void {
    const view = this.view;
    const key = pathKey(path);
    const row = li.firstElementChild;
    const toggle = row?.querySelector(".nbt-toggle");
    li.querySelector(":scope > ul")?.remove();
    if (view.expanded.has(key)) {
      view.expanded.delete(key);
      row?.setAttribute("aria-expanded", "false");
      if (toggle) toggle.textContent = "▸";
    } else {
      view.expanded.add(key);
      row?.setAttribute("aria-expanded", "true");
      if (toggle) toggle.textContent = "▾";
      this.fillChildren(li, tag, path);
    }
  }

  /** Renders the children of an expanded node: one page of at most PAGE_SIZE entries. */
  private fillChildren(li: HTMLElement, tag: Tag, path: Path): void {
    if (!isContainer(tag) && !isArrayTag(tag)) return;
    const view = this.view;
    const key = pathKey(path);
    const total = tag.v.length;
    const pages = Math.max(1, Math.ceil(total / PAGE_SIZE));
    const page = Math.min(view.pages.get(key) ?? 0, pages - 1);
    const start = page * PAGE_SIZE;
    const end = Math.min(total, start + PAGE_SIZE);
    const ul = el("ul", { className: "nbt-list nbt-children", attrs: { role: "group" } });
    if (total > PAGE_SIZE) {
      const goto = (to: number): void => {
        view.pages.set(key, to);
        li.querySelector(":scope > ul")?.remove();
        this.fillChildren(li, tag, path);
      };
      const prev = button("‹", () => goto(page - 1), { "aria-label": t("nbtPrevPage") });
      prev.disabled = page === 0;
      const next = button("›", () => goto(page + 1), { "aria-label": t("nbtNextPage") });
      next.disabled = page >= pages - 1;
      ul.append(
        el("li", { className: "nbt-pager", attrs: { role: "none" } }, prev, el("span", { text: fill(t("nbtPageRange"), { from: formatInt(start + 1), to: formatInt(end), total: formatInt(total) }) }), next),
      );
    }
    if (tag.t === TAG_COMPOUND) {
      for (let i = start; i < end; i++) {
        const entry = tag.v[i];
        if (entry !== undefined) ul.append(this.buildNode(entry[1], [...path, entry[0]], entry[0]));
      }
    } else if (tag.t === TAG_LIST) {
      for (let i = start; i < end; i++) {
        const child = tag.v[i];
        if (child !== undefined) ul.append(this.buildNode(child, [...path, i], "[" + String(i) + "]"));
      }
    } else {
      for (let i = start; i < end; i++) {
        const item = el("li", { className: "nbt-elem", attrs: { role: "none" } }, el("span", { className: "nbt-key", text: "[" + String(i) + "]" }), el("span", { className: "nbt-val", text: String(tag.v[i]) }));
        item.addEventListener("click", () => this.select(path));
        ul.append(item);
      }
    }
    li.append(ul);
  }

  private select(path: Path, scroll = false): void {
    const view = this.view;
    view.selected = path;
    this.detailPage = 0;
    const row = this.rows.get(pathKey(path));
    if (row !== undefined) {
      this.markSelected(row);
      if (scroll) row.scrollIntoView({ block: "center" });
    }
    this.renderDetail();
  }

  /** Expands and pages to every ancestor of a path so that its row is rendered. */
  private reveal(path: Path): void {
    const root = this.edit.get(this.activePart);
    if (root === null) return;
    const view = this.view;
    let tag: Tag | undefined = root;
    for (const prefix of ancestorsOf(path)) {
      if (tag === undefined) return;
      view.expanded.add(pathKey(prefix));
      const seg = path[prefix.length];
      if (seg !== undefined && (tag.t === TAG_LIST || tag.t === TAG_COMPOUND)) {
        const index = tag.t === TAG_LIST ? (seg as number) : tag.v.findIndex((entry) => entry[0] === seg);
        if (index >= 0) view.pages.set(pathKey(prefix), Math.floor(index / PAGE_SIZE));
      }
      tag = seg === undefined ? undefined : tag.t === TAG_LIST || tag.t === TAG_COMPOUND ? getAt(tag, [seg]) : undefined;
    }
  }

  private collapseAll(): void {
    const view = this.view;
    view.expanded = new Set([pathKey([])]);
    view.pages.clear();
    this.renderTree();
  }

  /** Arrow keys, Home and End move between the visible rows; right and left expand and collapse. */
  private onTreeKey(event: KeyboardEvent): void {
    const target = event.target;
    if (!(target instanceof HTMLElement) || !target.classList.contains("nbt-row")) return;
    const rows = [...this.treeEl.querySelectorAll<HTMLElement>(".nbt-row")];
    const index = rows.indexOf(target);
    const focusRow = (i: number): void => {
      const next = rows[Math.max(0, Math.min(rows.length - 1, i))];
      const key = next?.dataset["key"];
      if (next === undefined || key === undefined) return;
      next.focus();
      this.select(JSON.parse(key) as Path);
      next.focus();
    };
    const key = target.dataset["key"];
    if (key === undefined) return;
    const path = JSON.parse(key) as Path;
    const node = getAt(this.edit.get(this.activePart) ?? emptyCompound(), path);
    const open = target.getAttribute("aria-expanded");
    switch (event.key) {
      case "ArrowDown":
        focusRow(index + 1);
        break;
      case "ArrowUp":
        focusRow(index - 1);
        break;
      case "Home":
        focusRow(0);
        break;
      case "End":
        focusRow(rows.length - 1);
        break;
      case "ArrowRight":
        if (open === "false" && node !== undefined) this.toggleNode(target.parentElement as HTMLElement, node, path);
        else if (open === "true") focusRow(index + 1);
        break;
      case "ArrowLeft":
        if (open === "true" && node !== undefined) this.toggleNode(target.parentElement as HTMLElement, node, path);
        else if (path.length > 0) {
          const parent = this.rows.get(pathKey(path.slice(0, -1)));
          if (parent !== undefined) focusRow(rows.indexOf(parent));
        }
        break;
      case "Enter":
      case " ":
        if (open !== null && node !== undefined) this.toggleNode(target.parentElement as HTMLElement, node, path);
        break;
      default:
        return;
    }
    event.preventDefault();
  }

  // ------------------------------------------------------------------ search

  private scheduleSearch(): void {
    if (this.view.query === "") return;
    if (this.searchTimer !== null) window.clearTimeout(this.searchTimer);
    this.searchTimer = window.setTimeout(() => {
      this.searchTimer = null;
      this.runSearch(false);
    }, SEARCH_DELAY_MS);
  }

  /** Runs the search of the input on the active part; `jump` moves to the first match. */
  private runSearch(jump: boolean): void {
    const root = this.chunkEdit?.get(this.activePart) ?? null;
    const view = this.view;
    view.query = jump ? this.searchInput.value : view.query;
    if (root === null) return;
    const result = searchTags(root, view.query);
    view.matches = result.matches;
    view.truncated = result.truncated;
    view.matchKeys = new Set(result.matches.map((m) => pathKey(m)));
    view.matchIndex = result.matches.length === 0 ? -1 : jump ? 0 : Math.min(Math.max(view.matchIndex, 0), result.matches.length - 1);
    if (jump && view.matchIndex >= 0) this.goToMatch(view.matchIndex);
    else {
      this.renderTree();
      this.treeEl.scrollTop = view.scrollTop;
    }
    this.updateSearchCount();
  }

  private stepMatch(delta: number): void {
    const view = this.view;
    if (view.matches.length === 0) return;
    const next = (Math.max(view.matchIndex, 0) + delta + view.matches.length) % view.matches.length;
    view.matchIndex = next;
    this.goToMatch(next);
    this.updateSearchCount();
  }

  private goToMatch(index: number): void {
    const view = this.view;
    const path = view.matches[index];
    if (path === undefined) return;
    view.matchIndex = index;
    this.reveal(path);
    view.selected = path;
    this.detailPage = 0;
    this.renderTree();
    this.renderDetail();
    this.rows.get(pathKey(path))?.scrollIntoView({ block: "center" });
  }

  private updateSearchCount(): void {
    const view = this.view;
    if (view.query.trim() === "") this.searchCount.textContent = "";
    else if (view.matches.length === 0) this.searchCount.textContent = t("nbtNoMatch");
    else this.searchCount.textContent = String(view.matchIndex + 1) + " / " + formatInt(view.matches.length) + (view.truncated ? "+" : "");
  }

  // ------------------------------------------------------------------ editing

  /** The selected path, or the nearest ancestor that still exists after an edit. */
  private fixSelection(): void {
    const root = this.edit.get(this.activePart);
    const view = this.view;
    if (root === null || view.selected === null) return;
    let path = view.selected;
    while (path.length > 0 && getAt(root, path) === undefined) path = path.slice(0, -1);
    view.selected = path;
  }

  /** Applies the result of a structural edit to the active part and redraws. */
  private commit(result: EditResult, select: boolean): boolean {
    if (!result.ok) {
      this.showMessage(editErrorText(result.error), true);
      return false;
    }
    this.edit.set(this.activePart, result.root);
    this.afterEdit(select ? result.path : null);
    return true;
  }

  private afterEdit(select: Path | null): void {
    const view = this.view;
    if (select !== null) {
      view.selected = select;
      this.reveal(select);
      this.detailPage = 0;
    }
    this.fixSelection();
    const scroll = this.treeEl.scrollTop;
    this.renderTree();
    this.treeEl.scrollTop = scroll;
    this.renderDetail();
    this.updateChrome();
    this.scheduleSearch();
  }

  private showMessage(text: string, isError: boolean): void {
    if (this.message === null) return;
    this.message.textContent = text;
    this.message.className = isError ? "error nbt-message" : "hint nbt-message";
  }

  private renderDetail(): void {
    const part = this.activePart;
    const root = this.edit.get(part);
    const view = this.view;
    const detail = this.detailEl;
    detail.replaceChildren();
    this.message = null;
    if (root === null) return;
    const path = view.selected;
    const tag = path === null ? undefined : getAt(root, path);
    if (path === null || tag === undefined) {
      detail.append(el("p", { className: "hint", text: t("nbtSelectHint") }));
      return;
    }
    const parentPath = path.slice(0, -1);
    const parent = path.length > 0 ? getAt(root, parentPath) : undefined;
    const shownPath = path.length === 0 ? t(PART_LABELS[part]) : formatPath(path);
    this.message = el("p", { className: "nbt-message", attrs: { role: "alert" } });

    detail.append(
      el("h3", { className: "nbt-path", text: shownPath }),
      el("p", { className: "hint", text: TYPE_NAMES[tag.t] + (tag.t === TAG_LIST && tag.et !== 0 ? " <" + (TYPE_NAMES[tag.et as TagType] ?? "") + ">" : "") + (childCount(tag) > 0 || isContainer(tag) || isArrayTag(tag) ? " · " + fill(t("nbtEntries"), { n: formatInt(childCount(tag)) }) : "") }),
    );

    // Rename the key of a compound entry.
    const key = path[path.length - 1];
    if (typeof key === "string" && parent !== undefined && parent.t === TAG_COMPOUND) {
      const name = el("input", { attrs: { type: "text", name: "nbt-key", autocomplete: "off", spellcheck: "false", "aria-label": t("nbtKey") } });
      name.value = key;
      const apply = (): void => {
        if (name.value === "") {
          this.showMessage(t("nbtErrName"), true);
          return;
        }
        this.commit(renameAt(root, path, name.value), true);
      };
      name.addEventListener("keydown", (event) => {
        if (event.key === "Enter") {
          event.preventDefault();
          apply();
        }
      });
      detail.append(el("div", { className: "nbt-field" }, el("label", { text: t("nbtKey") }, name), button(t("nbtRename"), apply)));
    }

    // Edit the value.
    detail.append(...this.valueEditor(root, path, tag));

    // Add a child.
    if (tag.t === TAG_COMPOUND || tag.t === TAG_LIST) detail.append(this.addForm(root, path, tag));

    // Structural actions on the node itself.
    if (path.length > 0) {
      detail.append(
        el(
          "div",
          { className: "button-row" },
          button(t("nbtDuplicate"), () => this.commit(duplicateAt(root, path), true)),
          button(t("nbtMoveUp"), () => this.commit(moveAt(root, path, -1), true), { title: t("nbtMoveUp") }),
          button(t("nbtMoveDown"), () => this.commit(moveAt(root, path, 1), true), { title: t("nbtMoveDown") }),
          button(t("nbtDelete"), () => this.commit(removeAt(root, path), true), { class: "danger" }),
        ),
      );
    }
    detail.append(this.message, this.jsonPreview(tag));
  }

  private jsonPreview(tag: Tag): HTMLElement {
    const pre = el("pre", { className: "nbt-json" });
    const details = el("details", { className: "nbt-json-box" }, el("summary", { text: t("nbtJson") }), pre);
    details.addEventListener("toggle", () => {
      if (!details.open || pre.textContent !== "") return;
      const text = JSON.stringify(tag, null, 1);
      pre.textContent = text.length > JSON_PREVIEW_CHARS ? text.slice(0, JSON_PREVIEW_CHARS) + "\n…" : text;
    });
    return details;
  }

  private valueEditor(root: Tag, path: Path, tag: Tag): Node[] {
    if (tag.t === TAG_COMPOUND || tag.t === TAG_LIST) return [];
    if (isArrayTag(tag)) return this.arrayEditor(root, path, tag);
    const multiline = tag.t === TAG_STRING;
    const control = multiline
      ? el("textarea", { className: "nbt-value-text", attrs: { name: "nbt-value", rows: "4", spellcheck: "false", autocomplete: "off", "aria-label": t("nbtValue") } })
      : el("input", { attrs: { type: "text", name: "nbt-value", autocomplete: "off", spellcheck: "false", inputmode: tag.t >= TAG_FLOAT ? "decimal" : "numeric", "aria-label": t("nbtValue") } });
    control.value = String(tag.v);
    const apply = (): void => {
      const parsed = parseScalar(tag.t, control.value);
      if (!parsed.ok) {
        this.showMessage(valueErrorText(parsed.error, tag.t), true);
        return;
      }
      if (parsed.value.v === tag.v) {
        this.showMessage(t("nbtUnchanged"), false);
        return;
      }
      this.commit(replaceAt(root, path, parsed.value), false);
    };
    control.addEventListener("keydown", (e: Event) => {
      const event = e as KeyboardEvent;
      if (event.key === "Enter" && (!multiline || event.ctrlKey || event.metaKey)) {
        event.preventDefault();
        apply();
      }
    });
    const hints: Partial<Record<TagType, MessageKey>> = { 1: "nbtHintByte", 2: "nbtHintShort", 3: "nbtHintInt", 4: "nbtHintLong", 5: "nbtHintFloat", 6: "nbtHintDouble", 8: "nbtHintString" };
    const hint = hints[tag.t];
    return [el("div", { className: "nbt-field" }, el("label", { text: t("nbtValue") }, control), button(t("nbtApply"), apply)), ...(hint === undefined ? [] : [el("p", { className: "hint", text: t(hint) })])];
  }

  private arrayEditor(root: Tag, path: Path, tag: ArrayTag): Node[] {
    const nodes: Node[] = [];
    const total = tag.v.length;
    const pages = Math.max(1, Math.ceil(total / PAGE_SIZE));
    const key = pathKey(path);
    if (this.detailKey !== key) {
      this.detailKey = key;
      this.detailPage = 0;
    }
    this.detailPage = Math.min(this.detailPage, pages - 1);
    const start = this.detailPage * PAGE_SIZE;
    const end = Math.min(total, start + PAGE_SIZE);

    if (total <= BULK_LIMIT) {
      const area = el("textarea", { className: "nbt-value-text", attrs: { name: "nbt-bulk", rows: "4", spellcheck: "false", autocomplete: "off", "aria-label": t("nbtBulk") } });
      area.value = arrayText(tag);
      const apply = (): void => {
        const parsed = parseArrayText(tag.t, area.value);
        if (!parsed.ok) {
          this.showMessage(valueErrorText(parsed.error, tag.t), true);
          return;
        }
        this.commit(replaceAt(root, path, parsed.value), false);
      };
      nodes.push(el("div", { className: "nbt-field" }, el("label", { text: t("nbtBulk") }, area), button(t("nbtApplyAll"), apply)), el("p", { className: "hint", text: t("nbtBulkHint") }));
    } else {
      nodes.push(el("p", { className: "hint", text: t("nbtBulkTooLarge") }));
    }

    if (total > PAGE_SIZE) {
      const goto = (to: number): void => {
        this.detailPage = to;
        this.renderDetail();
      };
      const prev = button("‹", () => goto(this.detailPage - 1), { "aria-label": t("nbtPrevPage") });
      prev.disabled = this.detailPage === 0;
      const next = button("›", () => goto(this.detailPage + 1), { "aria-label": t("nbtNextPage") });
      next.disabled = this.detailPage >= pages - 1;
      nodes.push(el("div", { className: "nbt-pager" }, prev, el("span", { text: fill(t("nbtPageRange"), { from: formatInt(start + 1), to: formatInt(end), total: formatInt(total) }) }), next));
    }
    const list = el("ol", { className: "nbt-elements", attrs: { start: String(start) } });
    for (let i = start; i < end; i++) {
      const input = el("input", { attrs: { type: "text", name: "nbt-element", autocomplete: "off", spellcheck: "false", inputmode: "numeric", "aria-label": "[" + String(i) + "]" } });
      input.value = String(tag.v[i]);
      input.addEventListener("change", () => {
        const r = setArrayElement(tag, i, input.value);
        if (!r.ok) {
          input.setAttribute("aria-invalid", "true");
          this.showMessage(valueErrorText(r.error, tag.t), true);
          return;
        }
        this.commit(replaceAt(root, path, r.value), false);
      });
      const remove = button("✕", () => this.commit(replaceAt(root, path, removeArrayElement(tag, i)), false), { "aria-label": t("nbtDelete") + " [" + String(i) + "]", title: t("nbtDelete") });
      list.append(el("li", { className: "nbt-element" }, el("span", { className: "nbt-key", text: "[" + String(i) + "]" }), input, remove));
    }
    nodes.push(list);
    nodes.push(
      el(
        "div",
        { className: "button-row" },
        button(t("nbtAppendElement"), () => {
          const next = appendArrayElement(tag);
          this.detailPage = Math.floor((next.v.length - 1) / PAGE_SIZE);
          this.commit(replaceAt(root, path, next), false);
        }),
      ),
    );
    return nodes;
  }

  private addForm(root: Tag, path: Path, tag: Tag): HTMLElement {
    const isList = tag.t === TAG_LIST;
    const fixedType = tag.t === TAG_LIST && tag.et !== 0 ? (tag.et as TagType) : null;
    const name = el("input", { attrs: { type: "text", name: "nbt-new-key", autocomplete: "off", spellcheck: "false", "aria-label": t("nbtNewKey") } });
    const type = el("select", { attrs: { name: "nbt-new-type", "aria-label": t("nbtNewType") } });
    for (const id of TAG_TYPES) type.append(el("option", { text: TYPE_NAMES[id], attrs: { value: String(id) } }));
    type.value = String(fixedType ?? TAG_COMPOUND);
    type.disabled = fixedType !== null;
    // A new list needs its element type (also when it stays empty); 0 leaves an empty list untyped.
    const listType = el("select", { attrs: { name: "nbt-new-list-type", "aria-label": t("nbtNewListType") } }, el("option", { text: t("nbtUntyped"), attrs: { value: "0" } }));
    for (const id of TAG_TYPES) listType.append(el("option", { text: TYPE_NAMES[id], attrs: { value: String(id) } }));
    const listTypeLabel = el("label", { className: "nbt-field-label" }, el("span", { text: t("nbtNewListType") }), listType);
    const syncListType = (): void => {
      listTypeLabel.hidden = Number(type.value) !== TAG_LIST;
    };
    type.addEventListener("change", syncListType);
    syncListType();
    const add = (): void => {
      const chosen = Number(type.value) as TagType;
      if (!isList && name.value === "") {
        this.showMessage(t("nbtErrName"), true);
        return;
      }
      this.commit(addChildAt(root, path, isList ? null : name.value, defaultTag(chosen, Number(listType.value))), true);
    };
    name.addEventListener("keydown", (event) => {
      if (event.key === "Enter") {
        event.preventDefault();
        add();
      }
    });
    const hint = isList ? (fixedType === null ? t("nbtAddEmptyList") : fill(t("nbtAddListType"), { type: TYPE_NAMES[fixedType] })) : t("nbtAddCompound");
    return el(
      "fieldset",
      { className: "nbt-add" },
      el("legend", { text: t("nbtAdd") }),
      ...(isList ? [] : [el("label", { className: "nbt-field-label" }, el("span", { text: t("nbtNewKey") }), name)]),
      el("label", { className: "nbt-field-label" }, el("span", { text: t("nbtNewType") }), type),
      listTypeLabel,
      button(t("nbtAddButton"), add),
      el("p", { className: "hint", text: hint }),
    );
  }
}
