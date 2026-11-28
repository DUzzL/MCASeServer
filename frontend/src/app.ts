// Main panel UI: header, map, side panel (navigation, render settings, selection, jobs). Model objects (map, tiles,
// selections, jobs) live in the App class and survive UI rebuilds, so switching the language never resets the map.

import { get, post, type Me } from "./api";
import { logout } from "./auth";
import { writeSelectionCsv, readSelectionCsvFile, type CsvError, type CsvErrorCode } from "./csv";
import { button, el, labelled } from "./dom";
import { fill, formatDecimal, formatInt, formatTime } from "./format";
import { errorText, getLanguage, setLanguage, t, type Language, type MessageKey } from "./i18n";
import { ChangeDialog } from "./change-dialog";
import { ExportFlow } from "./export-flow";
import { FilterDialog } from "./filter-dialog";
import { ImageDialog } from "./image-dialog";
import { ImportDialog } from "./import-dialog";
import { createJobsView, JobsController, type JobsView } from "./jobs";
import { NbtEditor } from "./nbt-editor";
import { MapView, type CursorInfo, type Tool } from "./map/mapview";
import { OverlayTileLayer } from "./map/overlay-tiles";
import { TileManager, type RenderMode, type RenderSettings, type TileProblem } from "./map/tiles";
import { formatOverlayValue, typeInfo, type OverlayTypeName } from "./overlay-model";
import { OverlayDialog } from "./overlay-dialog";
import { OverlayStore } from "./overlay-store";
import { OverlayLegend, overlayLabel } from "./overlay-ui";
import { OverlayValues } from "./overlay-values";
import { OVERVIEW_MIN_SCALE, isChunkMode } from "./map/viewport";
import { parseOpsStatus, parseScheduledList, type OpsStatus, type ScheduledList, type ScheduledWrite } from "./ops";
import { MAX_RADIUS, Selection, applySelectionResult, type SelectionCounts } from "./selection";
import { MAX_SUM_REGIONS, averageText, formatDecimalText, type SumStats } from "./selection-sum";
import { runSum, type SumOutcome } from "./sum-run";
import { WriteFlow, type WriteOrigin, type WriteStart } from "./write-flow";
import { parseWholeNumber, singleChunk, swapPair, type Operation, type SelectionSource } from "./write-ops";

export interface AppCallbacks {
  /** Opens the TOTP enrollment view. */
  enrollTotp: () => void;
  /** Called after the user signed out. */
  signedOut: () => void;
}

interface WorldInfo {
  dimensions: string[];
  minRenderHeight: number;
  maxRenderHeight: number;
}

interface RegionsResponse {
  dimension: string;
  regions: number[][];
}

type ImportMode = "overwrite" | "merge" | "subtract";

const NARROW_PX = 700;
const HEIGHT_DEBOUNCE_MS = 300;

const CSV_ERROR_KEYS: Record<CsvErrorCode, MessageKey> = {
  too_large: "csvErrTooLarge",
  invalid_utf8: "csvErrUtf8",
  bom: "csvErrBom",
  too_many_lines: "csvErrTooManyLines",
  line_too_long: "csvErrLineTooLong",
  field_count: "csvErrFieldCount",
  not_integer: "csvErrNotInteger",
  integer_range: "csvErrIntegerRange",
  region_out_of_world: "csvErrRegionWorld",
  chunk_not_in_region: "csvErrChunkRegion",
  chunk_out_of_world: "csvErrChunkWorld",
  too_many_regions: "csvErrTooManyRegions",
};

function csvErrorMessage(error: CsvError): string {
  const text = t(CSV_ERROR_KEYS[error.code]);
  return error.line > 0 ? t("csvLine") + " " + error.line + ": " + text : text;
}

/** True for elements that take typed text or use the arrow keys themselves; global shortcuts must not fire there. */
function isTypingTarget(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false;
  if (target.isContentEditable) return true;
  if (target instanceof HTMLTextAreaElement || target instanceof HTMLSelectElement) return true;
  if (target instanceof HTMLInputElement) return !["checkbox", "button", "submit", "file"].includes(target.type);
  return false;
}

function plural(n: number, one: MessageKey, many: MessageKey): string {
  return t(n === 1 ? one : many);
}

/** One-line description of a selection, e.g. "12 chunks in 2 regions". */
function selectionText(c: SelectionCounts): string {
  const values = {
    chunks: formatInt(c.chunks),
    chunkUnit: plural(c.chunks, "unitChunk", "unitChunks"),
    regions: formatInt(c.regions),
    regionUnit: plural(c.regions, "unitRegion", "unitRegions"),
  };
  if (c.inverted) return c.chunks === 0 ? t("selAll") : fill(t("selAllExcept"), values);
  return c.chunks === 0 ? t("selNone") : fill(t("selCount"), values);
}

interface Ui {
  shell: HTMLElement;
  panel: HTMLElement;
  panelToggle: HTMLButtonElement;
  status: HTMLElement;
  message: HTMLElement;
  messageText: HTMLElement;
  retry: HTMLButtonElement;
  toolButtons: Record<Tool, HTMLButtonElement>;
  regionGridButton: HTMLButtonElement;
  chunkGridButton: HTMLButtonElement;
  gotoX: HTMLInputElement;
  gotoZ: HTMLInputElement;
  dimension: HTMLSelectElement;
  slider: HTMLInputElement;
  sliderOut: HTMLElement;
  counts: HTMLElement;
  selMessage: HTMLElement;
  clear: HTMLButtonElement;
  invert: HTMLButtonElement;
  invertRegions: HTMLButtonElement;
  exportButton: HTMLButtonElement;
  exportChunksButton: HTMLButtonElement;
  imageButton: HTMLButtonElement;
  deleteButton: HTMLButtonElement;
  changeButton: HTMLButtonElement;
  importButton: HTMLButtonElement;
  swapButton: HTMLButtonElement;
  defragButton: HTMLButtonElement;
  radiusInput: HTMLInputElement;
  radiusButton: HTMLButtonElement;
  sumButton: HTMLButtonElement;
  sumHost: HTMLElement;
  legend: OverlayLegend;
  overlaySelect: HTMLSelectElement;
  overlayMessage: HTMLElement;
  opsBanner: HTMLElement;
  scheduledSection: HTMLElement;
  scheduledHost: HTMLElement;
  jobsView: JobsView;
}

class App {
  private readonly selections = new Map<string, Selection>();
  private readonly tiles: TileManager;
  private readonly map: MapView;
  private readonly jobs = new JobsController();
  private readonly flow: WriteFlow;
  private readonly exportFlow: ExportFlow;
  private readonly imageDialog: ImageDialog;
  private readonly overlayStore = new OverlayStore();
  private readonly overlayTiles: OverlayTileLayer;
  private readonly overlayValues: OverlayValues;
  private readonly overlayDialog: OverlayDialog;
  private overlayTimer: number | null = null;
  private unsubscribeOverlays: (() => void) | null = null;
  /** Tooltip / status text for the chunk under the pointer when an overlay is shown. */
  private overlayValueText = "";
  private readonly filterDialog: FilterDialog;
  private readonly changeDialog: ChangeDialog;
  private readonly importDialog: ImportDialog;
  private readonly nbtEditor: NbtEditor;
  /** The chunk the pointer was last over; the default chunk of the NBT editor. */
  private lastCursorChunk: { x: number; z: number } | null = null;
  /** State of world writes as last reported by the server; null while unknown. */
  private opsStatus: OpsStatus | null = null;
  /** Writes waiting for the next server start, as last reported; disabled while unknown. */
  private scheduled: ScheduledList = { enabled: false, scheduled: [] };
  private scheduledMessage = "";
  /** Existing regions of the current dimension (for the sum over the selection). */
  private regionList: Array<[number, number]> = [];
  private sumController: AbortController | null = null;
  /** What the sum area shows, kept so it survives a rebuild of the panel (language switch). */
  private sumState: { kind: "none" } | { kind: "running"; done: number; total: number } | { kind: "outcome"; outcome: SumOutcome; label: string; type: OverlayTypeName } = { kind: "none" };
  private confirmFinish: ((ok: boolean) => void) | null = null;
  private ui: Ui | null = null;

  private dimensions: string[] = [];
  private dimension = "";
  private minHeight = -64;
  private maxHeight = 319;
  private render: RenderSettings = { height: 319, mode: "default", shade: true, water: true, altitude: true };
  private regionGrid = true;
  private chunkGrid = true;
  private tool: Tool;
  private panelOpen: boolean;
  private loadState: "loading" | "ready" | "error" = "loading";
  private loadError = "";
  private cursor: CursorInfo | null = null;
  private viewScale = 1;
  private shownTileProblem: TileProblem = "none";
  private unsaved = false;

  private alive = true;
  private loadToken = 0;
  private heightTimer: number | null = null;
  private dialogFinish: ((mode: ImportMode | null) => void) | null = null;
  private readonly downloads: Array<{ url: string; timer: number }> = [];

  private readonly onKeyDown = (e: KeyboardEvent): void => this.handleKeyDown(e);
  private readonly onKeyUp = (e: KeyboardEvent): void => this.map.keyUp(e);
  private readonly onBeforeUnload = (e: BeforeUnloadEvent): void => {
    if (this.nbtEditor.dirty || (this.unsaved && [...this.selections.values()].some((s) => !s.isEmpty()))) {
      e.preventDefault();
      e.returnValue = "";
    }
  };

  constructor(
    private readonly container: HTMLElement,
    private readonly me: Me,
    private readonly callbacks: AppCallbacks,
  ) {
    this.flow = new WriteFlow({
      jobs: this.jobs,
      totpEnabled: this.me.totpEnabled,
      onFinished: (operation, dimension, completed, origin) => this.writeFinished(operation, dimension, completed, origin),
      onWritesBlocked: () => void this.refreshOps(),
      onActiveChange: () => this.updateSelectionUi(),
      restartAvailable: () => this.scheduled.enabled,
      onScheduled: () => {
        // Like after a completed write, the settings dialogs below the flow are done; the world itself did not change.
        this.changeDialog.close();
        this.importDialog.close();
        void this.refreshScheduled();
      },
    });
    this.exportFlow = new ExportFlow({ jobs: this.jobs, onActiveChange: () => this.updateSelectionUi() });
    this.imageDialog = new ImageDialog({
      jobs: this.jobs,
      existingBounds: () => this.tiles.bounds,
      render: () => ({ ...this.render }),
      heightRange: () => ({ min: this.minHeight, max: this.maxHeight }),
      activeOverlay: () => {
        const resolved = this.overlayStore.resolvedActive();
        return resolved === null ? null : { def: resolved.def, zone: this.overlayStore.zone };
      },
      onActiveChange: () => this.updateSelectionUi(),
    });
    this.overlayDialog = new OverlayDialog({
      store: this.overlayStore,
      onActiveChange: () => undefined,
      saveFile: (blob, name) => this.saveBlob(blob, name),
    });
    this.filterDialog = new FilterDialog({
      jobs: this.jobs,
      dimension: () => this.dimension,
      dimensions: () => this.dimensions,
      currentSelection: () => this.currentSelection(),
      canDelete: () => this.opsStatus !== null && this.opsStatus.writesEnabled,
      totpEnabled: this.me.totpEnabled,
      applySelection: (result, mode) => applySelectionResult(this.currentSelection(), result, mode),
      exportResult: (dimension, resultId) => this.startChunkExport(dimension, { kind: "filter", resultId }),
      imageResult: (dimension, resultId) => this.startImageExport(dimension, { kind: "filter", resultId }),
      deleteResult: (dimension, resultId) =>
        void this.startWrite({ spec: { op: "delete", dimension, source: { kind: "filter", resultId } }, origin: "filter", details: [[t("wfDetailSource"), t("wfDetailFilter")]] }),
      changeResult: (dimension, resultId, chunks) => {
        if (this.changeDialog.active || this.flow.active) return;
        this.changeDialog.open({ dimension, source: { kind: "filter", resultId }, summary: ChangeDialog.filterSummary(chunks) });
      },
      onActiveChange: () => this.updateSelectionUi(),
    });
    const writable = (): boolean => this.opsStatus !== null && this.opsStatus.writesEnabled;
    this.changeDialog = new ChangeDialog({ canWrite: writable, startWrite: (start) => void this.startWrite(start), onActiveChange: () => this.updateSelectionUi() });
    this.importDialog = new ImportDialog({
      jobs: this.jobs,
      dimension: () => this.dimension,
      dimensions: () => this.dimensions,
      currentSelection: () => this.currentSelection(),
      canWrite: writable,
      startWrite: (start) => void this.startWrite(start),
      onActiveChange: () => this.updateSelectionUi(),
    });
    this.nbtEditor = new NbtEditor({ canWrite: writable, startWrite: (start) => void this.startWrite(start), onActiveChange: () => this.updateSelectionUi() });
    this.tool = window.matchMedia("(pointer: coarse)").matches ? "pan" : "select";
    this.panelOpen = window.innerWidth >= NARROW_PX;
    this.tiles = new TileManager(() => {
      this.map.requestRender();
      if (this.tiles.problem !== this.shownTileProblem) this.updateStatus();
    });
    this.overlayTiles = new OverlayTileLayer(
      () => this.map.requestRender(),
      () => this.updateOverlayUi(),
    );
    this.overlayValues = new OverlayValues(() => this.refreshTooltip());
    this.map = new MapView(this.tiles, new Selection(), {
      onCursor: (info) => {
        this.cursor = info;
        if (info !== null) this.lastCursorChunk = { x: info.chunkX, z: info.chunkZ };
        this.refreshTooltip();
        this.updateStatus();
      },
      onView: (_cx, _cz, scale) => {
        this.viewScale = scale;
        this.refreshTooltip();
        this.updateStatus();
      },
    });
    this.map.setOverlayLayer(this.overlayTiles);
    this.map.setTool(this.tool);
    this.map.setGrids(this.regionGrid, this.chunkGrid);
  }

  start(): void {
    this.container.classList.add("app-mounted");
    this.buildUi();
    document.addEventListener("keydown", this.onKeyDown);
    document.addEventListener("keyup", this.onKeyUp);
    window.addEventListener("beforeunload", this.onBeforeUnload);
    this.unsubscribeOverlays = this.overlayStore.subscribe(() => this.overlaysChanged());
    this.jobs.start();
    void this.refreshOps();
    void this.refreshScheduled();
    void this.loadWorld();
  }

  dispose(): void {
    if (!this.alive) return;
    this.alive = false;
    this.loadToken++;
    document.removeEventListener("keydown", this.onKeyDown);
    document.removeEventListener("keyup", this.onKeyUp);
    window.removeEventListener("beforeunload", this.onBeforeUnload);
    if (this.heightTimer !== null) window.clearTimeout(this.heightTimer);
    this.dialogFinish?.(null);
    this.confirmFinish?.(false);
    this.sumController?.abort();
    this.flow.dispose();
    this.exportFlow.dispose();
    this.imageDialog.dispose();
    this.overlayDialog.dispose();
    this.unsubscribeOverlays?.();
    if (this.overlayTimer !== null) window.clearTimeout(this.overlayTimer);
    this.overlayValues.dispose();
    this.overlayTiles.dispose();
    this.filterDialog.dispose();
    this.changeDialog.dispose();
    this.importDialog.dispose();
    this.nbtEditor.dispose();
    for (const download of this.downloads) {
      window.clearTimeout(download.timer);
      URL.revokeObjectURL(download.url);
    }
    this.downloads.length = 0;
    this.ui?.jobsView.destroy();
    this.jobs.dispose();
    this.map.dispose();
    this.tiles.dispose();
    this.container.classList.remove("app-mounted");
    this.container.replaceChildren();
  }

  // ---------------------------------------------------------------- data

  private currentSelection(): Selection {
    return this.selectionFor(this.dimension);
  }

  private selectionFor(dimension: string): Selection {
    let selection = this.selections.get(dimension);
    if (selection === undefined) {
      selection = new Selection();
      const created = selection;
      created.subscribe(() => {
        this.unsaved = true;
        if (created === this.currentSelection()) this.updateSelectionUi();
      });
      this.selections.set(dimension, selection);
    }
    return selection;
  }

  private async loadWorld(): Promise<void> {
    const token = ++this.loadToken;
    this.setLoad("loading", "");
    const result = await get<WorldInfo>("/api/world");
    if (!this.alive || token !== this.loadToken) return;
    if (!result.ok) {
      this.setLoad("error", errorText(result.error.code));
      return;
    }
    this.dimensions = Array.isArray(result.data.dimensions) ? result.data.dimensions.filter((d) => typeof d === "string") : [];
    this.minHeight = Number.isFinite(result.data.minRenderHeight) ? result.data.minRenderHeight : -64;
    this.maxHeight = Number.isFinite(result.data.maxRenderHeight) ? result.data.maxRenderHeight : 319;
    this.render.height = this.maxHeight;
    const first = this.dimensions.includes("minecraft:overworld") ? "minecraft:overworld" : this.dimensions[0];
    if (first === undefined) {
      this.setLoad("error", t("noDimensions"));
      this.buildUi();
      return;
    }
    this.tiles.setRender(this.render);
    this.buildUi();
    await this.loadDimension(first, true);
  }

  /** Loads the region list of a dimension and shows it. */
  private async loadDimension(dimension: string, fit: boolean): Promise<void> {
    const token = ++this.loadToken;
    this.dimension = dimension;
    this.setLoad("loading", "");
    if (this.ui !== null) this.ui.dimension.value = dimension;
    const result = await get<RegionsResponse>("/api/regions?dim=" + encodeURIComponent(dimension));
    if (!this.alive || token !== this.loadToken) return;
    if (!result.ok) {
      this.setLoad("error", errorText(result.error.code));
      return;
    }
    const regions = Array.isArray(result.data.regions) ? result.data.regions : [];
    this.regionList = regions.flatMap((row): Array<[number, number]> => {
      const x = row[0];
      const z = row[1];
      return x !== undefined && z !== undefined && Number.isInteger(x) && Number.isInteger(z) ? [[x, z]] : [];
    });
    this.cancelSum();
    this.map.setSelection(this.currentSelection());
    this.tiles.setWorld(dimension, regions);
    this.overlayTiles.setWorld(dimension);
    this.overlayValues.clear();
    this.applyOverlay();
    const bounds = this.tiles.bounds;
    if (fit) {
      if (bounds !== null) this.map.fitRegions(bounds.x0, bounds.z0, bounds.x1, bounds.z1);
      else {
        this.map.goto(0, 0);
        this.map.setScale(1);
      }
    }
    this.setLoad("ready", "");
    this.updateSelectionUi();
    this.map.requestRender();
  }

  private setLoad(state: "loading" | "ready" | "error", error: string): void {
    this.loadState = state;
    this.loadError = error;
    this.updateMessage();
  }

  private applyRender(): void {
    this.tiles.setRender(this.render);
  }

  // ---------------------------------------------------------------- shortcuts

  private handleKeyDown(e: KeyboardEvent): void {
    if (e.isComposing || isTypingTarget(e.target) || this.dialogFinish !== null || this.confirmFinish !== null || this.flow.active || this.exportFlow.active || this.imageDialog.active || this.overlayDialog.active || this.filterDialog.active || this.changeDialog.active || this.importDialog.active || this.nbtEditor.active) return;
    if (e.ctrlKey || e.metaKey) {
      switch (e.key.toLowerCase()) {
        case "r":
          this.toggleRegionGrid();
          break;
        case "t":
          this.toggleChunkGrid();
          break;
        case "u":
          if (e.shiftKey) this.currentSelection().invertRegionsWithSelection();
          else this.currentSelection().invert();
          break;
        case "g":
          this.openPanel();
          this.ui?.gotoX.focus();
          break;
        case "h":
          this.overlayDialog.open();
          break;
        default:
          return;
      }
      e.preventDefault();
      return;
    }
    if (!e.altKey && !e.shiftKey && (e.code === "KeyN" || e.code === "KeyO")) {
      this.cycleOverlay(e.code === "KeyN" ? "type" : "same");
      e.preventDefault();
      return;
    }
    if (this.map.keyDown(e)) e.preventDefault();
  }

  private openPanel(): void {
    if (this.panelOpen) return;
    this.setPanelOpen(true);
  }

  private setPanelOpen(open: boolean): void {
    this.panelOpen = open;
    if (this.ui === null) return;
    this.ui.panel.hidden = !open;
    this.ui.panelToggle.setAttribute("aria-expanded", String(open));
  }

  private setTool(tool: Tool): void {
    this.tool = tool;
    this.map.setTool(tool);
    if (this.ui === null) return;
    for (const [name, node] of Object.entries(this.ui.toolButtons)) node.setAttribute("aria-pressed", String(name === tool));
  }

  private toggleRegionGrid(): void {
    this.regionGrid = !this.regionGrid;
    this.map.setGrids(this.regionGrid, this.chunkGrid);
    this.ui?.regionGridButton.setAttribute("aria-pressed", String(this.regionGrid));
  }

  private toggleChunkGrid(): void {
    this.chunkGrid = !this.chunkGrid;
    this.map.setGrids(this.regionGrid, this.chunkGrid);
    this.ui?.chunkGridButton.setAttribute("aria-pressed", String(this.chunkGrid));
  }

  // ---------------------------------------------------------------- UI construction

  private buildUi(): void {
    this.dialogFinish?.(null);
    this.confirmFinish?.(false);
    this.ui?.jobsView.destroy();
    const header = this.buildHeader();
    const banner = this.me.warnings.includes("insecure_http")
      ? el("div", { className: "banner banner-danger", text: t("warnInsecureHttp"), attrs: { role: "alert" } })
      : null;
    const opsBanner = el("div", { className: "banner banner-warning", attrs: { role: "alert" } });
    opsBanner.hidden = true;
    const mapArea = this.buildMapArea();
    const panel = this.buildPanel();
    const workspace = el("div", { className: "workspace" }, mapArea.wrap, panel.panel);
    const shell = el("div", { className: "app-shell" }, header.header);
    if (banner !== null) shell.append(banner);
    shell.append(opsBanner);
    shell.append(workspace);
    this.container.replaceChildren(shell);
    this.ui = {
      shell,
      panel: panel.panel,
      panelToggle: header.panelToggle,
      status: mapArea.status,
      message: mapArea.message,
      messageText: mapArea.messageText,
      retry: mapArea.retry,
      toolButtons: mapArea.toolButtons,
      regionGridButton: mapArea.regionGridButton,
      chunkGridButton: mapArea.chunkGridButton,
      gotoX: panel.gotoX,
      gotoZ: panel.gotoZ,
      dimension: panel.dimension,
      slider: panel.slider,
      sliderOut: panel.sliderOut,
      counts: panel.counts,
      selMessage: panel.selMessage,
      clear: panel.clear,
      invert: panel.invert,
      invertRegions: panel.invertRegions,
      exportButton: panel.exportButton,
      exportChunksButton: panel.exportChunksButton,
      imageButton: panel.imageButton,
      deleteButton: panel.deleteButton,
      changeButton: panel.changeButton,
      importButton: panel.importButton,
      swapButton: panel.swapButton,
      defragButton: panel.defragButton,
      radiusInput: panel.radiusInput,
      radiusButton: panel.radiusButton,
      sumButton: panel.sumButton,
      sumHost: panel.sumHost,
      legend: mapArea.legend,
      overlaySelect: panel.overlaySelect,
      overlayMessage: panel.overlayMessage,
      opsBanner,
      scheduledSection: panel.scheduledSection,
      scheduledHost: panel.scheduledHost,
      jobsView: panel.jobsView,
    };
    this.setPanelOpen(this.panelOpen);
    this.setTool(this.tool);
    this.updateStatus();
    this.updateMessage();
    this.updateOpsUi();
    this.updateSelectionUi();
    this.updateOverlayUi();
    this.updateScheduledUi();
    this.renderSum();
    this.map.resize();
    this.map.requestRender();
  }

  private buildHeader(): { header: HTMLElement; panelToggle: HTMLButtonElement } {
    const panelToggle = button(t("panelToggle"), () => this.setPanelOpen(!this.panelOpen), {
      "aria-controls": "side-panel",
      "aria-expanded": String(this.panelOpen),
    });
    const lang = el("div", { className: "lang", attrs: { role: "group", "aria-label": t("language") } });
    for (const code of ["de", "en"] as const satisfies readonly Language[]) {
      const b = button(code === "de" ? t("langDe") : t("langEn"), () => this.switchLanguage(code), {
        "aria-pressed": String(getLanguage() === code),
        lang: code,
        "data-lang": code,
      });
      lang.append(b);
    }
    const actions = el("div", { className: "header-actions" }, panelToggle, lang);
    if (!this.me.totpEnabled) actions.append(button(
          t("enrollTotp"),
          () => {
            // The enrollment card replaces the whole view, so stop the panel (timers, listeners) first.
            this.dispose();
            this.callbacks.enrollTotp();
          },
          { "data-action": "totp" },
        ));
    const logoutButton = button(t("logout"), () => {
      void logout().then(this.callbacks.signedOut);
    });
    actions.append(logoutButton);
    const header = el(
      "header",
      { className: "topbar" },
      el("div", { className: "brand" }, el("strong", { text: t("appName") }), el("span", { className: "user", text: this.me.name })),
      actions,
    );
    return { header, panelToggle };
  }

  private switchLanguage(lang: Language): void {
    setLanguage(lang);
    this.buildUi();
    this.ui?.shell.querySelector<HTMLElement>('[data-lang="' + lang + '"]')?.focus();
  }

  private buildMapArea(): {
    wrap: HTMLElement;
    status: HTMLElement;
    message: HTMLElement;
    messageText: HTMLElement;
    retry: HTMLButtonElement;
    toolButtons: Record<Tool, HTMLButtonElement>;
    regionGridButton: HTMLButtonElement;
    chunkGridButton: HTMLButtonElement;
    legend: OverlayLegend;
  } {
    const canvas = this.map.canvas;
    canvas.setAttribute("role", "application");
    canvas.setAttribute("aria-label", t("mapLabel"));
    canvas.setAttribute("aria-describedby", "map-help");
    const help = el("p", { className: "visually-hidden", text: t("mapHelp"), attrs: { id: "map-help" } });

    const toolButtons: Record<Tool, HTMLButtonElement> = {
      pan: button(t("toolPan"), () => this.setTool("pan"), { "aria-pressed": "false", title: t("toolPanHint") }),
      select: button(t("toolSelect"), () => this.setTool("select"), { "aria-pressed": "false", title: t("toolSelectHint") }),
      deselect: button(t("toolDeselect"), () => this.setTool("deselect"), { "aria-pressed": "false", title: t("toolDeselectHint") }),
    };
    const regionGridButton = button(t("gridRegion"), () => this.toggleRegionGrid(), {
      "aria-pressed": String(this.regionGrid),
      title: t("gridRegionHint"),
    });
    const chunkGridButton = button(t("gridChunk"), () => this.toggleChunkGrid(), {
      "aria-pressed": String(this.chunkGrid),
      title: t("gridChunkHint"),
    });
    const tools = el(
      "div",
      { className: "map-tools", attrs: { role: "toolbar", "aria-label": t("mapTools") } },
      el("div", { className: "tool-group", attrs: { role: "group", "aria-label": t("toolsLabel") } }, toolButtons.pan, toolButtons.select, toolButtons.deselect),
      el(
        "div",
        { className: "tool-group", attrs: { role: "group", "aria-label": t("zoomLabel") } },
        button("+", () => this.map.zoomBy(1 / 1.25), { "aria-label": t("zoomIn"), title: t("zoomIn") }),
        button("−", () => this.map.zoomBy(1.25), { "aria-label": t("zoomOut"), title: t("zoomOut") }),
        button("1:1", () => this.map.setScale(1), { "aria-label": t("zoomReset"), title: t("zoomReset") }),
      ),
      el(
        "div",
        { className: "tool-group", attrs: { role: "group", "aria-label": t("gridLabel") } },
        regionGridButton,
        chunkGridButton,
        button(t("reload"), () => void this.loadDimension(this.dimension, false), { title: t("reloadHint") }),
      ),
      el(
        "div",
        { className: "tool-group", attrs: { role: "group", "aria-label": t("filterTitle") } },
        button(t("filterOpen"), () => this.filterDialog.open(), { title: t("filterOpenHint") }),
        button(t("screenshotButton"), () => void this.takeScreenshot(), { title: t("screenshotHint") }),
      ),
    );
    const status = el("div", { className: "status-bar", attrs: { role: "status", "aria-live": "off" } });
    const messageText = el("p", { attrs: { role: "status" } });
    const retry = button(t("retry"), () => void (this.dimension === "" ? this.loadWorld() : this.loadDimension(this.dimension, false)));
    const message = el("div", { className: "map-message" }, messageText, retry);
    const legend = new OverlayLegend();
    const wrap = el("div", { className: "map-wrap" }, canvas, help, tools, legend.element, status, message);
    return { wrap, status, message, messageText, retry, toolButtons, regionGridButton, chunkGridButton, legend };
  }

  private buildPanel(): {
    panel: HTMLElement;
    gotoX: HTMLInputElement;
    gotoZ: HTMLInputElement;
    dimension: HTMLSelectElement;
    slider: HTMLInputElement;
    sliderOut: HTMLElement;
    counts: HTMLElement;
    selMessage: HTMLElement;
    clear: HTMLButtonElement;
    invert: HTMLButtonElement;
    invertRegions: HTMLButtonElement;
    exportButton: HTMLButtonElement;
    exportChunksButton: HTMLButtonElement;
    imageButton: HTMLButtonElement;
    deleteButton: HTMLButtonElement;
    changeButton: HTMLButtonElement;
    importButton: HTMLButtonElement;
    swapButton: HTMLButtonElement;
    defragButton: HTMLButtonElement;
    radiusInput: HTMLInputElement;
    radiusButton: HTMLButtonElement;
    sumButton: HTMLButtonElement;
    sumHost: HTMLElement;
    overlaySelect: HTMLSelectElement;
    overlayMessage: HTMLElement;
    scheduledSection: HTMLElement;
    scheduledHost: HTMLElement;
    jobsView: JobsView;
  } {
    // Goto
    const gotoX = el("input", { attrs: { type: "number", name: "goto-x", step: "1", inputmode: "numeric", autocomplete: "off", value: "0" } });
    const gotoZ = el("input", { attrs: { type: "number", name: "goto-z", step: "1", inputmode: "numeric", autocomplete: "off", value: "0" } });
    const gotoForm = el(
      "form",
      { className: "goto-form" },
      labelled("X", gotoX),
      labelled("Z", gotoZ),
      el("button", { text: t("gotoGo"), attrs: { type: "submit" } }),
    );
    gotoForm.addEventListener("submit", (e) => {
      e.preventDefault();
      const x = Number.parseInt(gotoX.value, 10);
      const z = Number.parseInt(gotoZ.value, 10);
      if (Number.isFinite(x) && Number.isFinite(z)) {
        this.map.goto(x, z);
        this.map.focus();
      }
    });

    // Render settings
    const dimension = el("select", { attrs: { name: "dimension" } });
    for (const id of this.dimensions) dimension.append(el("option", { text: id, attrs: { value: id } }));
    dimension.value = this.dimension;
    dimension.addEventListener("change", () => {
      if (dimension.value !== "") void this.loadDimension(dimension.value, true);
    });
    const slider = el("input", {
      attrs: {
        type: "range",
        name: "height",
        min: String(this.minHeight),
        max: String(this.maxHeight),
        step: "1",
        value: String(this.render.height),
      },
    });
    const sliderOut = el("output", { text: String(this.render.height) });
    slider.addEventListener("input", () => {
      this.render.height = Number.parseInt(slider.value, 10);
      sliderOut.textContent = String(this.render.height);
      if (this.heightTimer !== null) window.clearTimeout(this.heightTimer);
      this.heightTimer = window.setTimeout(() => {
        this.heightTimer = null;
        this.applyRender();
      }, HEIGHT_DEBOUNCE_MS);
    });
    const mode = el("select", { attrs: { name: "mode" } });
    for (const [value, label] of [
      ["default", t("modeDefault")],
      ["caves", t("modeCaves")],
      ["layer", t("modeLayer")],
    ] as const) {
      mode.append(el("option", { text: label, attrs: { value } }));
    }
    mode.value = this.render.mode;
    mode.addEventListener("change", () => {
      this.render.mode = mode.value as RenderMode;
      this.applyRender();
    });
    const toggle = (name: string, label: string, key: "shade" | "water" | "altitude"): HTMLLabelElement => {
      const box = el("input", { attrs: { type: "checkbox", name } });
      box.checked = this.render[key];
      box.addEventListener("change", () => {
        this.render[key] = box.checked;
        this.applyRender();
      });
      return labelled(label, box, "check");
    };

    // Selection
    const counts = el("p", { className: "sel-counts", attrs: { "aria-live": "polite" } });
    const clear = button(t("selClear"), () => this.currentSelection().clear());
    const invert = button(t("selInvert"), () => this.currentSelection().invert(), { title: t("selInvertHint") });
    const invertRegions = button(t("selInvertRegions"), () => void this.currentSelection().invertRegionsWithSelection(), {
      title: t("selInvertRegionsHint"),
    });
    const exportButton = button(t("selExport"), () => this.exportSelection());
    const fileInput = el("input", { className: "visually-hidden", attrs: { type: "file", accept: ".csv,text/csv", tabindex: "-1", "aria-label": t("selImport") } });
    fileInput.addEventListener("change", () => {
      const file = fileInput.files?.[0];
      fileInput.value = "";
      if (file !== undefined) void this.importFile(file);
    });
    const csvImportButton = button(t("selImport"), () => fileInput.click());
    const filterButton = button(t("filterOpen"), () => this.filterDialog.open(), { title: t("filterOpenHint") });
    const exportChunksButton = button(t("exportChunks"), () => this.startChunkExport(this.dimension, { kind: "selection", selection: this.currentSelection() }), { title: t("exportChunksHint") });
    const imageButton = button(t("selImage"), () => this.startImageExport(this.dimension, { kind: "selection", selection: this.currentSelection() }), { title: t("selImageHint") });
    const overlaySelect = el("select", { attrs: { name: "overlay" } });
    overlaySelect.addEventListener("change", () => {
      this.overlayStore.setActive(overlaySelect.value === "" ? null : overlaySelect.value);
      this.applyOverlay();
    });
    const overlayMessage = el("p", { className: "hint", attrs: { role: "status", "aria-live": "polite" } });
    const deleteButton = button(t("opsDelete"), () => void this.startDelete(), { class: "danger", title: t("opsDeleteHint") });
    const changeButton = button(t("wsChange"), () => this.openChange(), { class: "danger", title: t("wsChangeHint") });
    const importButton = button(t("wsImport"), () => void this.openImport(), { class: "danger", title: t("wsImportHint") });
    const swapButton = button(t("wsSwap"), () => void this.startSwap(), { class: "danger", title: t("wsSwapNeedsTwo") });
    const defragButton = button(t("wsDefrag"), () => void this.startDefrag(), { class: "danger", title: t("wsDefragHint") });
    const nbtButton = button(t("nbtOpen"), () => this.openNbtEditor(), { title: t("nbtOpenHint") });
    const selMessage = el("p", { className: "sel-message", attrs: { role: "status" } });

    // Expand the selection by a radius (MCA Selector "expand selection by radius").
    const radiusInput = el("input", { attrs: { type: "number", name: "radius", min: "0", max: String(MAX_RADIUS), step: "1", inputmode: "numeric", autocomplete: "off", value: "1" } });
    const radiusButton = el("button", { text: t("selRadiusButton"), attrs: { type: "submit", title: t("selRadiusHint") } });
    const radiusForm = el("form", { className: "goto-form", attrs: { "aria-label": t("selRadiusLabel") } }, labelled(t("selRadiusLabel"), radiusInput), radiusButton);
    radiusForm.addEventListener("submit", (event) => {
      event.preventDefault();
      this.expandSelection(radiusInput.value);
    });

    // Sum of the active overlay's values over the selection.
    const sumButton = button(t("sumButton"), () => void this.startSum(), { title: t("sumHint") });
    const sumHost = el("div", { className: "sum-result", attrs: { "aria-live": "polite" } });

    // Writes waiting for the next server start (hidden when the server does not support them).
    const scheduledHost = el("div", { className: "scheduled-list" });

    const jobsView = createJobsView(this.jobs, () => this.dimension);

    const section = (title: string, ...children: Node[]): HTMLElement => {
      const heading = el("h2", { text: title });
      return el("div", { className: "panel-section" }, heading, ...children);
    };
    const shortcuts = el(
      "details",
      { className: "panel-section" },
      el("summary", { text: t("helpTitle") }),
      el("ul", { className: "help-list" }, ...(["helpNav", "helpZoom", "helpSelect", "helpGrid", "helpInvert", "helpOverlay"] as const).map((k) => el("li", { text: t(k) }))),
    );
    const scheduledSection = section(t("scheduledTitle"), el("p", { className: "hint", text: t("scheduledIntro") }), scheduledHost);
    scheduledSection.hidden = !this.scheduled.enabled;
    const panel = el(
      "aside",
      { className: "side-panel", attrs: { id: "side-panel", "aria-label": t("panelLabel") } },
      section(t("gotoTitle"), gotoForm),
      section(
        t("renderTitle"),
        labelled(t("dimension"), dimension),
        el("div", { className: "field" }, el("label", { attrs: { for: "height-slider" }, text: t("height") }), el("span", { className: "slider-row" }, slider, sliderOut)),
        labelled(t("mode"), mode),
        toggle("shade", t("shade"), "shade"),
        toggle("water", t("waterShade"), "water"),
        toggle("altitude", t("altitudeShade"), "altitude"),
      ),
      section(
        t("selTitle"),
        counts,
        el("div", { className: "button-row" }, clear, invert, invertRegions),
        el("div", { className: "button-row" }, exportButton, csvImportButton, fileInput),
        el("div", { className: "button-row" }, filterButton, exportChunksButton, imageButton),
        radiusForm,
        el("div", { className: "button-row" }, sumButton),
        sumHost,
        selMessage,
      ),
      section(
        t("ovPanelTitle"),
        el("p", { className: "hint", text: t("ovPanelHint") }),
        labelled(t("ovPanelShow"), overlaySelect),
        el(
          "div",
          { className: "button-row" },
          button(t("ovEdit"), () => this.overlayDialog.open(), { title: t("ovEditHint") }),
          button(t("ovNextType"), () => this.cycleOverlay("type"), { title: t("ovNextTypeHint") }),
          button(t("ovNextSame"), () => this.cycleOverlay("same"), { title: t("ovNextSameHint") }),
        ),
        overlayMessage,
      ),
      section(t("wsTitle"), el("p", { className: "hint", text: t("wsIntro") }), el("div", { className: "button-row" }, changeButton, importButton), el("div", { className: "button-row" }, swapButton, defragButton), el("div", { className: "button-row" }, deleteButton)),
      scheduledSection,
      section(t("nbtSectionTitle"), el("p", { className: "hint", text: t("nbtSectionIntro") }), el("div", { className: "button-row" }, nbtButton)),
      section(t("jobsTitle"), jobsView.element),
      shortcuts,
    );
    slider.id = "height-slider";
    return { panel, gotoX, gotoZ, dimension, slider, sliderOut, counts, selMessage, clear, invert, invertRegions, exportButton, exportChunksButton, imageButton, deleteButton, changeButton, importButton, swapButton, defragButton, radiusInput, radiusButton, sumButton, sumHost, overlaySelect, overlayMessage, scheduledSection, scheduledHost, jobsView };
  }

  // ---------------------------------------------------------------- UI updates

  private updateStatus(): void {
    const ui = this.ui;
    if (ui === null) return;
    const c = this.cursor;
    const place =
      c === null
        ? "–"
        : fill(t("statusPlace"), {
            bx: c.blockX,
            bz: c.blockZ,
            cx: c.chunkX,
            cz: c.chunkZ,
            rx: c.regionX,
            rz: c.regionZ,
          });
    const modeText = isChunkMode(this.viewScale) ? t("modeChunks") : t("modeRegions");
    const overlayText = this.overlayValueText === "" ? "" : " · " + this.overlayValueText;
    // Without this the map just stays empty (background pattern only) when the server cannot deliver tiles.
    this.shownTileProblem = this.tiles.problem;
    const tileText = this.shownTileProblem === "busy" ? " · " + t("tilesBusy") : this.shownTileProblem === "failed" ? " · " + t("tilesFailed") : "";
    ui.status.textContent = place + " · " + fill(t("statusZoom"), { scale: formatDecimal(this.viewScale, this.viewScale < 1 ? 2 : 1) }) + " · " + modeText + overlayText + tileText;
    ui.status.classList.toggle("map-status-warn", this.shownTileProblem !== "none");
  }

  private updateMessage(): void {
    const ui = this.ui;
    if (ui === null) return;
    ui.message.hidden = this.loadState === "ready";
    ui.messageText.textContent = this.loadState === "loading" ? t("loading") : this.loadError;
    ui.retry.hidden = this.loadState !== "error";
  }

  private updateSelectionUi(): void {
    const ui = this.ui;
    if (ui === null) return;
    const sel = this.currentSelection();
    ui.counts.textContent = selectionText(sel.counts());
    ui.clear.disabled = sel.isEmpty();
    ui.exportButton.disabled = sel.isEmpty();
    ui.exportChunksButton.disabled = sel.isEmpty() || this.exportFlow.active;
    ui.imageButton.disabled = sel.isEmpty() || this.imageDialog.active;
    ui.invertRegions.disabled = sel.inverted || sel.isEmpty();
    ui.radiusButton.disabled = sel.inverted || sel.isEmpty();
    ui.sumButton.disabled = sel.isEmpty() || this.sumController !== null;
    const writable = this.opsStatus !== null && this.opsStatus.writesEnabled;
    const idle = writable && !this.flow.active && !this.changeDialog.active && !this.importDialog.active;
    ui.deleteButton.disabled = sel.isEmpty() || !idle;
    ui.deleteButton.title = writable ? t("opsDeleteHint") : t("opsDeleteBlockedHint");
    ui.changeButton.disabled = sel.isEmpty() || !idle;
    ui.changeButton.title = writable ? t("wsChangeHint") : t("opsDeleteBlockedHint");
    ui.importButton.disabled = !idle;
    ui.importButton.title = writable ? t("wsImportHint") : t("opsDeleteBlockedHint");
    ui.defragButton.disabled = sel.isEmpty() || !idle;
    ui.defragButton.title = writable ? t("wsDefragHint") : t("opsDeleteBlockedHint");
    // A swap needs exactly two selected chunks.
    const pair = swapPair(sel);
    ui.swapButton.disabled = pair === null || !idle;
    ui.swapButton.title = !writable ? t("opsDeleteBlockedHint") : pair === null ? t("wsSwapNeedsTwo") : fill(t("wsSwapPair"), { ax: pair[0].x, az: pair[0].z, bx: pair[1].x, bz: pair[1].z });
  }

  // ---------------------------------------------------------------- overlays, image export, screenshot

  /** The overlay definitions changed: the legend follows at once, the map and the tooltip values after a short pause. */
  private overlaysChanged(): void {
    this.updateOverlayUi();
    if (this.overlayTimer !== null) window.clearTimeout(this.overlayTimer);
    this.overlayTimer = window.setTimeout(() => {
      this.overlayTimer = null;
      this.applyOverlay();
    }, 250);
  }

  /** Hands the active overlay (or none) to the tile layer and the value lookup. */
  private applyOverlay(): void {
    if (this.overlayTimer !== null) {
      window.clearTimeout(this.overlayTimer);
      this.overlayTimer = null;
    }
    this.cancelSum();
    const resolved = this.overlayStore.resolvedActive();
    this.overlayTiles.setOverlay(resolved === null ? null : resolved.params, resolved === null ? "" : resolved.key);
    this.overlayValues.setOverlay(this.dimension, resolved === null ? null : resolved.params, resolved === null ? "" : resolved.key);
    this.updateOverlayUi();
    this.refreshTooltip();
    this.map.requestRender();
  }

  /** Key N (next type) and key O (next overlay of the same type). */
  private cycleOverlay(kind: "type" | "same"): void {
    const next = kind === "type" ? this.overlayStore.nextType() : this.overlayStore.nextSame();
    this.applyOverlay();
    const message = this.ui?.overlayMessage;
    if (message !== undefined) message.textContent = next === null ? t("ovNoUsable") : fill(t("ovStatus"), { name: overlayLabel(next) });
  }

  /** Legend and the overlay choice in the panel. */
  private updateOverlayUi(): void {
    const ui = this.ui;
    if (ui === null) return;
    const store = this.overlayStore;
    const active = store.active();
    const valid = active !== null && store.usable(active);
    ui.legend.update({ def: active, valid, rejected: this.overlayTiles.failed });
    const select = ui.overlaySelect;
    select.replaceChildren(el("option", { text: t("ovNone"), attrs: { value: "" } }));
    for (const def of store.list()) {
      const option = el("option", { text: overlayLabel(def), attrs: { value: def.id } });
      option.disabled = !store.usable(def);
      select.append(option);
    }
    select.value = active === null ? "" : active.id;
  }

  /** Shows the value of the chunk under the pointer as map tooltip and in the status line. */
  private refreshTooltip(): void {
    const resolved = this.overlayStore.resolvedActive();
    const c = this.cursor;
    let text = "";
    if (resolved !== null && c !== null && this.viewScale <= OVERVIEW_MIN_SCALE && this.tiles.hasRegion(c.regionX, c.regionZ)) {
      const name = typeInfo(resolved.def.type).display;
      const state = this.overlayValues.lookup(c.chunkX, c.chunkZ);
      switch (state.kind) {
        case "value":
          text = name + ": " + formatOverlayValue(resolved.def.type, state.text, getLanguage());
          break;
        case "empty":
          text = name + ": " + t("ovTipEmpty");
          break;
        case "loading":
          text = t("ovTipLoading");
          break;
        case "error":
          text = t("ovTipError");
          break;
        case "off":
          break;
      }
    } else {
      this.overlayValues.idle();
    }
    this.map.setTooltip(text === "" ? null : text);
    if (text !== this.overlayValueText) {
      this.overlayValueText = text;
      this.updateStatus();
    }
  }

  /** Opens the image export dialog for the map selection or a filter result. */
  private startImageExport(dimension: string, source: SelectionSource): void {
    if (this.imageDialog.active || (source.kind === "selection" && source.selection.isEmpty())) return;
    this.setSelectionMessage("", false);
    this.imageDialog.open(dimension, source);
    this.updateSelectionUi();
  }

  /** Saves the current map view as a PNG, rendered in the browser. */
  private async takeScreenshot(): Promise<void> {
    const blob = await this.map.screenshot();
    if (!this.alive) return;
    if (blob === null) {
      this.setSelectionMessage(t("screenshotFailed"), true);
      return;
    }
    const view = this.map.view;
    const stamp = new Date().toISOString().replace(/[:.]/g, "-").slice(0, 19);
    const dimension = this.dimension.replace(/[^A-Za-z0-9._-]+/g, "_") || "world";
    this.saveBlob(blob, "map-" + dimension + "-" + Math.round(view.cx) + "_" + Math.round(view.cz) + "-" + stamp + ".png");
  }

  /** Offers a generated file for download; the object URL is revoked shortly after, or when the panel unmounts. */
  private saveBlob(blob: Blob, name: string): void {
    const url = URL.createObjectURL(blob);
    const link = el("a", { attrs: { href: url, download: name, hidden: "" } });
    this.container.append(link);
    link.click();
    link.remove();
    const entry = {
      url,
      timer: window.setTimeout(() => {
        URL.revokeObjectURL(url);
        const index = this.downloads.indexOf(entry);
        if (index >= 0) this.downloads.splice(index, 1);
      }, 10_000),
    };
    this.downloads.push(entry);
  }

  // ---------------------------------------------------------------- selection radius and sum

  /** Expands the selection by a radius in chunks (the text comes from the number input). */
  private expandSelection(text: string): void {
    const radius = parseWholeNumber(text, 0, MAX_RADIUS);
    if (radius === null) {
      this.setSelectionMessage(fill(t("selRadiusInvalid"), { max: MAX_RADIUS }), true);
      return;
    }
    const outcome = this.currentSelection().addRadius(radius);
    switch (outcome.status) {
      case "ok":
        this.setSelectionMessage(fill(t("selRadiusDone"), { chunks: formatInt(outcome.added), radius }), false);
        break;
      case "unchanged":
        this.setSelectionMessage(t("selRadiusNothing"), false);
        break;
      case "inverted":
        this.setSelectionMessage(t("selRadiusInverted"), true);
        break;
      case "too_large":
        this.setSelectionMessage(t("selRadiusTooLarge"), true);
        break;
      case "invalid":
        this.setSelectionMessage(fill(t("selRadiusInvalid"), { max: MAX_RADIUS }), true);
        break;
    }
  }

  /** Stops a running sum and clears its display (the world, the dimension or the overlay changed). */
  private cancelSum(): void {
    this.sumController?.abort();
    this.sumController = null;
    if (this.sumState.kind !== "none") {
      this.sumState = { kind: "none" };
      this.renderSum();
      this.updateSelectionUi();
    }
  }

  private async startSum(): Promise<void> {
    if (this.sumController !== null) return;
    const selection = this.currentSelection();
    if (selection.isEmpty()) return;
    const resolved = this.overlayStore.resolvedActive();
    if (resolved === null) {
      this.setSelectionMessage(t("sumNoOverlay"), true);
      return;
    }
    this.setSelectionMessage("", false);
    const controller = new AbortController();
    this.sumController = controller;
    const label = overlayLabel(resolved.def);
    this.sumState = { kind: "running", done: 0, total: 0 };
    this.renderSum();
    this.updateSelectionUi();
    const outcome = await runSum({
      dimension: this.dimension,
      params: resolved.params,
      selection: selection.copy(),
      existing: this.regionList,
      peek: (rx, rz) => this.overlayValues.peekRegion(rx, rz),
      onProgress: (done, total) => {
        if (controller.signal.aborted) return;
        this.sumState = { kind: "running", done, total };
        this.renderSum();
      },
      signal: controller.signal,
    });
    if (!this.alive) return;
    // If the sum was cancelled because the map changed, the newer state stays as it is.
    if (this.sumController !== controller) return;
    this.sumController = null;
    this.sumState = { kind: "outcome", outcome, label, type: resolved.def.type };
    this.renderSum();
    this.updateSelectionUi();
  }

  private renderSum(): void {
    const host = this.ui?.sumHost;
    if (host === undefined) return;
    const state = this.sumState;
    if (state.kind === "none") {
      host.replaceChildren();
      return;
    }
    if (state.kind === "running") {
      const progress = state.total > 0 ? fill(t("sumProgress"), { done: formatInt(state.done), total: formatInt(state.total) }) : t("sumStarting");
      host.replaceChildren(el("p", { className: "hint", text: progress }), el("div", { className: "button-row" }, button(t("sumCancel"), () => this.sumController?.abort())));
      return;
    }
    const outcome = state.outcome;
    switch (outcome.kind) {
      case "cancelled":
        host.replaceChildren(el("p", { className: "hint", text: t("sumCancelled") }));
        return;
      case "too_many":
        host.replaceChildren(el("p", { className: "error", text: fill(t("sumTooMany"), { regions: formatInt(outcome.regions), max: formatInt(MAX_SUM_REGIONS) }), attrs: { role: "alert" } }));
        return;
      case "error":
        host.replaceChildren(el("p", { className: "error", text: errorText(outcome.code), attrs: { role: "alert" } }));
        return;
      case "done":
        host.replaceChildren(this.sumTable(outcome.stats, outcome.regions, state.label, state.type));
        return;
    }
  }

  private sumTable(stats: SumStats, regions: number, label: string, type: OverlayTypeName): HTMLElement {
    const lang = getLanguage();
    // Adding or averaging points in time has no unit; their minimum and maximum are still shown as dates.
    const plain = type === "TIMESTAMP";
    const value = (v: bigint | null, asPlain: boolean): string => (v === null ? "–" : asPlain ? v.toLocaleString(lang) : formatOverlayValue(type, v.toString(), lang));
    const rows: Array<[string, string]> = [[t("sumCount"), formatInt(stats.count)]];
    if (stats.missing > 0) rows.push([t("sumMissing"), formatInt(stats.missing)]);
    if (stats.count > 0) {
      const timeLike = type === "INHABITED_TIME" || type === "LAST_UPDATE";
      const average = averageText(stats, timeLike ? 0 : 2);
      rows.push([t("sumSum"), value(stats.sum, plain)]);
      rows.push([t("sumMin"), value(stats.min, false)]);
      rows.push([t("sumMax"), value(stats.max, false)]);
      rows.push([t("sumAverage"), average === null ? "–" : timeLike ? formatOverlayValue(type, average, lang) : formatDecimalText(average, lang)]);
    }
    rows.push([t("sumRegions"), formatInt(regions)]);
    const body = el("tbody", {}, ...rows.map(([name, text]) => el("tr", {}, el("th", { text: name, attrs: { scope: "row" } }), el("td", { text }))));
    const caption = el("caption", { text: fill(t("sumTitle"), { name: label }) });
    const wrap = el("div", { className: "sum-table" }, el("table", { className: "result-table" }, caption, body));
    if (stats.count === 0) wrap.append(el("p", { className: "hint", text: t("sumNoValues") }));
    return wrap;
  }

  // ---------------------------------------------------------------- writes at the next server start

  private async refreshScheduled(): Promise<void> {
    const result = await get<unknown>("/api/ops/scheduled");
    if (!this.alive) return;
    this.scheduled = result.ok ? parseScheduledList(result.data) : { enabled: false, scheduled: [] };
    this.updateScheduledUi();
  }

  private updateScheduledUi(): void {
    const ui = this.ui;
    if (ui === null) return;
    ui.scheduledSection.hidden = !this.scheduled.enabled;
    const nodes: Node[] = [];
    if (this.scheduledMessage !== "") nodes.push(el("p", { className: "error", text: this.scheduledMessage, attrs: { role: "alert" } }));
    if (this.scheduled.scheduled.length === 0) {
      nodes.push(el("p", { className: "hint", text: t("scheduledNone") }));
    } else {
      nodes.push(
        el(
          "ul",
          { className: "scheduled-items" },
          ...this.scheduled.scheduled.map((entry) =>
            el(
              "li",
              {},
              el("strong", { text: entry.description !== "" ? entry.description : entry.operation }),
              el("span", { className: "hint scheduled-meta", text: fill(t("scheduledMeta"), { dimension: entry.dimension, chunks: formatInt(entry.chunks), regions: formatInt(entry.units), owner: entry.owner, time: formatTime(entry.created) }) }),
              button(t("scheduledCancel"), () => void this.cancelScheduled(entry), { class: "danger" }),
            ),
          ),
        ),
      );
    }
    ui.scheduledHost.replaceChildren(...nodes);
  }

  private async cancelScheduled(entry: ScheduledWrite): Promise<void> {
    if (this.confirmFinish !== null) return;
    const what = entry.description !== "" ? entry.description : entry.operation;
    const confirmed = await this.askConfirm(t("scheduledCancelTitle"), fill(t("scheduledCancelQuestion"), { what, dimension: entry.dimension, chunks: formatInt(entry.chunks) }), t("scheduledCancelConfirm"));
    if (!confirmed || !this.alive) return;
    const result = await post<unknown>("/api/ops/scheduled/cancel", { id: entry.id });
    if (!this.alive) return;
    // An entry that is already gone (applied, or cancelled elsewhere) needs no message, only a fresh list.
    this.scheduledMessage = result.ok || result.error.code === "not_found" ? "" : errorText(result.error.code);
    await this.refreshScheduled();
  }

  /** A small confirmation dialog; resolves true only for the confirm button. */
  private askConfirm(title: string, question: string, confirmLabel: string): Promise<boolean> {
    return new Promise((resolve) => {
      const dialog = el("dialog", { className: "dialog", attrs: { "aria-labelledby": "confirm-title" } });
      let done = false;
      const finish = (ok: boolean): void => {
        if (done) return;
        done = true;
        this.confirmFinish = null;
        if (dialog.open) dialog.close();
        dialog.remove();
        resolve(ok);
      };
      this.confirmFinish = finish;
      dialog.append(
        el("h2", { text: title, attrs: { id: "confirm-title" } }),
        el("p", { text: question }),
        el("div", { className: "button-row" }, button(confirmLabel, () => finish(true), { class: "danger" }), button(t("cancel"), () => finish(false))),
      );
      dialog.addEventListener("cancel", (event) => {
        event.preventDefault();
        finish(false);
      });
      (this.ui?.shell ?? this.container).append(dialog);
      dialog.showModal();
    });
  }

  // ---------------------------------------------------------------- world writes

  /** Queries whether world writes are allowed; on failure they count as unavailable. */
  private async refreshOps(): Promise<void> {
    const result = await get<unknown>("/api/ops/status");
    if (!this.alive) return;
    this.opsStatus = result.ok ? parseOpsStatus(result.data) : null;
    this.updateOpsUi();
    this.updateSelectionUi();
  }

  private updateOpsUi(): void {
    const banner = this.ui?.opsBanner;
    if (banner === undefined) return;
    const status = this.opsStatus;
    if (status === null || status.writesEnabled) {
      banner.hidden = true;
      banner.textContent = "";
      return;
    }
    banner.hidden = false;
    banner.textContent =
      status.blockedReason === "" ? t("opsWritesDisabledNoReason") : fill(t("opsWritesDisabled"), { reason: status.blockedReason });
  }

  /** Starts exporting the chunks of the map selection, or of a filter result, as a ZIP download. */
  private startChunkExport(dimension: string, source: SelectionSource): void {
    if (this.exportFlow.active || (source.kind === "selection" && source.selection.isEmpty())) return;
    this.setSelectionMessage("", false);
    this.exportFlow.start(dimension, source);
    this.updateSelectionUi();
  }

  /**
   * Plans a world write. Asks the server for the state of writes right before, because it may have changed since the
   * panel was loaded; the confirmation dialog of the flow does the rest.
   */
  private async startWrite(start: WriteStart): Promise<void> {
    if (this.flow.active) return;
    this.setSelectionMessage("", false);
    await this.refreshOps();
    if (!this.alive) return;
    if (this.opsStatus === null) {
      this.setSelectionMessage(t("opsStatusUnavailable"), true);
      return;
    }
    if (!this.opsStatus.writesEnabled) return;
    this.flow.start(start);
    this.updateSelectionUi();
  }

  /** Plans the deletion of the map selection. */
  private async startDelete(): Promise<void> {
    const selection = this.currentSelection();
    if (selection.isEmpty()) return;
    await this.startWrite({ spec: { op: "delete", dimension: this.dimension, source: { kind: "selection", selection } }, origin: "selection", details: [] });
  }

  private async startDefrag(): Promise<void> {
    const selection = this.currentSelection();
    if (selection.isEmpty()) return;
    await this.startWrite({ spec: { op: "defragment", dimension: this.dimension, source: { kind: "selection", selection } }, origin: "selection", details: [[t("wfDetailTarget"), selectionText(selection.counts())]] });
  }

  /** Swaps the two selected chunks (the button is only enabled for exactly two). */
  private async startSwap(): Promise<void> {
    const pair = swapPair(this.currentSelection());
    if (pair === null) return;
    const [a, b] = pair;
    await this.startWrite({
      spec: { op: "swap", dimension: this.dimension, a, b },
      origin: "selection",
      details: [
        [t("wfSwapChunkA"), a.x + " / " + a.z],
        [t("wfSwapChunkB"), b.x + " / " + b.z],
      ],
    });
  }

  private openChange(): void {
    const selection = this.currentSelection();
    if (selection.isEmpty() || this.changeDialog.active || this.flow.active) return;
    this.changeDialog.open({ dimension: this.dimension, source: { kind: "selection", selection }, summary: selectionText(selection.counts()) });
  }

  /** Opens the chunk editor for the single selected chunk, else for the chunk last under the pointer. */
  private openNbtEditor(): void {
    if (this.nbtEditor.active || this.dimension === "") return;
    const chunk = singleChunk(this.currentSelection()) ?? this.lastCursorChunk;
    this.nbtEditor.open({ dimension: this.dimension, cx: chunk?.x ?? 0, cz: chunk?.z ?? 0 }, chunk !== null);
  }

  private async openImport(): Promise<void> {
    if (this.importDialog.active || this.flow.active) return;
    await this.refreshOps();
    if (!this.alive) return;
    this.importDialog.open();
  }

  /**
   * A write job ended (in any state): reload the map and region list. The selection is cleared only after a completed
   * delete of the map selection itself; the matches of a filter run are a separate selection, and every other
   * operation leaves the selection alone.
   */
  private writeFinished(operation: Operation, dimension: string, completed: boolean, origin: WriteOrigin): void {
    if (!this.alive) return;
    if (completed && operation === "delete" && origin === "selection") this.selectionFor(dimension).clear();
    // The settings dialogs below the flow are done after a completed write; after a failure they stay for a retry.
    if (completed && operation === "edit-chunk") this.nbtEditor.reloadAfterSave();
    if (completed) {
      this.changeDialog.close();
      this.importDialog.close();
    }
    if (dimension === this.dimension) void this.loadDimension(dimension, false);
  }

  private setSelectionMessage(text: string, isError: boolean): void {
    const node = this.ui?.selMessage;
    if (node === undefined) return;
    node.textContent = text;
    node.className = isError ? "sel-message error" : "sel-message";
    node.setAttribute("role", isError ? "alert" : "status");
  }

  // ---------------------------------------------------------------- CSV export and import

  private exportSelection(): void {
    const selection = this.currentSelection();
    if (selection.isEmpty()) return;
    const text = writeSelectionCsv(selection);
    const name = "selection-" + (this.dimension.replace(/[^A-Za-z0-9._-]+/g, "_") || "world") + ".csv";
    this.saveBlob(new Blob([text], { type: "text/csv;charset=utf-8" }), name);
    this.unsaved = false;
    this.setSelectionMessage(t("selExported"), false);
  }

  private async importFile(file: File): Promise<void> {
    this.setSelectionMessage("", false);
    const result = await readSelectionCsvFile(file);
    if (!this.alive) return;
    if (!result.ok) {
      this.setSelectionMessage(csvErrorMessage(result.error), true);
      return;
    }
    const target = this.currentSelection();
    let mode: ImportMode | null = "overwrite";
    if (!target.isEmpty()) mode = await this.askImportMode();
    if (!this.alive || mode === null) return;
    if (mode === "overwrite") target.replaceWith(result.selection);
    else if (mode === "merge") target.merge(result.selection);
    else target.subtract(result.selection);
    // Only an overwrite makes the selection identical to the file; after a merge or subtract it matches no file.
    this.unsaved = mode !== "overwrite";
    this.setSelectionMessage(t("selImported"), false);
  }

  private askImportMode(): Promise<ImportMode | null> {
    return new Promise((resolve) => {
      const dialog = el("dialog", { className: "dialog", attrs: { "aria-labelledby": "import-title" } });
      let done = false;
      const finish = (mode: ImportMode | null): void => {
        if (done) return;
        done = true;
        this.dialogFinish = null;
        if (dialog.open) dialog.close();
        dialog.remove();
        resolve(mode);
      };
      this.dialogFinish = finish;
      dialog.append(
        el("h2", { text: t("importTitle"), attrs: { id: "import-title" } }),
        el("p", { text: t("importQuestion") }),
        el(
          "div",
          { className: "button-row" },
          button(t("importOverwrite"), () => finish("overwrite")),
          button(t("importMerge"), () => finish("merge")),
          button(t("importSubtract"), () => finish("subtract")),
          button(t("cancel"), () => finish(null)),
        ),
      );
      dialog.addEventListener("cancel", (e) => {
        e.preventDefault();
        finish(null);
      });
      (this.ui?.shell ?? this.container).append(dialog);
      dialog.showModal();
    });
  }
}

/** Mounts the panel into the container; returns a function that unmounts it (stops timers, removes listeners). */
export function mountApp(container: HTMLElement, me: Me, callbacks: AppCallbacks): () => void {
  const app = new App(container, me, callbacks);
  app.start();
  return () => app.dispose();
}
