// "Filter chunks" dialog (MCA Selector's filter): a filter text with live validation by the server, a tree builder that
// is kept in sync with the text, and actions that run the filter as a background job and then select, add, export or
// delete the matching chunks. The text is authoritative: whatever the client parser cannot show in the tree stays in
// the text, and the tree is hidden until the text can be shown again. Server supplied strings (messages, problems) are
// only ever set through textContent.

import { get, post } from "./api";
import { button, el } from "./dom";
import {
  FILTER_TYPES,
  MAX_DEPTH,
  OPERATORS,
  emptyGroup,
  errorSnippet,
  generateFilter,
  newCondition,
  parseFilter,
  tokenEnd,
  typeInfo,
  type ConditionNode,
  type FilterNode,
  type GroupNode,
} from "./filter-syntax";
import { fill, formatInt } from "./format";
import { errorText, t, type MessageKey } from "./i18n";
import { createLiveProgress, watchJob, type LiveProgress } from "./job-watch";
import type { Job, JobsController } from "./jobs";
import { parseFilterResult, parseFilterSelection, parseFilterValidation, type FilterResult, type FilterValidation } from "./ops";
import { MAX_SCRIPT_TEXT, SCRIPT_FILTERS, appendFilterTerm, scriptFilterTerm, scriptRefusal, usesScriptFilter, type ScriptFilterType } from "./scripts";
import {
  MAX_TRANSPORT_BYTES,
  SelectionDecodeError,
  decodeSelection,
  encodeSelection,
  encodedSelectionBytes,
  type ApplyMode,
  type Selection,
} from "./selection";
import { createStepUpPrompt, scriptWarning } from "./step-up";

export type FilterAction = "replace" | "add" | "subtract" | "export" | "image" | "delete" | "change";

export interface FilterHost {
  jobs: JobsController;
  /** Dimension of the map at the time the dialog opens. */
  dimension: () => string;
  dimensions: () => string[];
  /** The map selection of that dimension. */
  currentSelection: () => Selection;
  /** Whether the server currently allows world writes. */
  canDelete: () => boolean;
  /** Whether the user has a second factor (the step-up prompt for scripts then asks for the code). */
  totpEnabled: boolean;
  /** Applies a filter result to the map selection: replaces it, adds to it or subtracts from it. */
  applySelection: (result: Selection, mode: ApplyMode) => void;
  /**
   * Export, delete and field changes use the server-side result of the filter run (only its id is sent), so the matched
   * selection never has to travel through the browser.
   */
  exportResult: (dimension: string, resultId: string) => void;
  /** Opens the image export dialog for the matches (again only the result id travels). */
  imageResult: (dimension: string, resultId: string) => void;
  deleteResult: (dimension: string, resultId: string) => void;
  changeResult: (dimension: string, resultId: string, chunks: number) => void;
  /** The dialog opened or closed. */
  onActiveChange: () => void;
}

const STORAGE_KEY = "mcase.filter.text";
const VALIDATE_DEBOUNCE_MS = 400;
/** Longest filter text: 16 KiB, or 256 KiB when it contains scripts (the limits of the server). */
const MAX_TEXT = MAX_SCRIPT_TEXT;

const STATUS_VALUES = [
  "empty", "structure_starts", "structure_references", "biomes", "noise", "surface", "carvers", "liquid_carvers", "features",
  "light", "spawn", "heightmaps", "full", "initialize_light", "lighted", "mobs_spawned", "base", "carved", "decorated",
  "finalized", "fullchunk", "liquid_carved", "postprocessed", "terrain",
];
const COMPRESSION_VALUES = ["GZIP", "ZLIB", "UNCOMPRESSED", "LZ4", "GZIP_EXT", "ZLIB_EXT", "UNCOMPRESSED_EXT", "LZ4_EXT"];

/** Per type: the hint line below the row, a short example for the placeholder and the id of a suggestion list. */
const TYPE_HELP: Record<string, { hint: MessageKey; example: string; list?: string }> = {
  InhabitedTime: { hint: "fhInhabitedTime", example: "5 minutes" },
  LastUpdate: { hint: "fhLastUpdate", example: "2 days" },
  Timestamp: { hint: "fhTimestamp", example: "2024-01-31 12:00" },
  DataVersion: { hint: "fhDataVersion", example: "4000" },
  xPos: { hint: "fhXPos", example: "0" },
  yPos: { hint: "fhYPos", example: "-4" },
  zPos: { hint: "fhZPos", example: "0" },
  Palette: { hint: "fhPalette", example: "minecraft:diamond_ore" },
  Biome: { hint: "fhBiome", example: "minecraft:plains" },
  Entities: { hint: "fhEntities", example: "minecraft:villager" },
  Structures: { hint: "fhStructures", example: "village" },
  "#Entities": { hint: "fhEntityAmount", example: "100" },
  "#ProtoEntities": { hint: "fhProtoEntityAmount", example: "0" },
  "#TileEntities": { hint: "fhTileEntityAmount", example: "50" },
  Status: { hint: "fhStatus", example: "full", list: "filter-list-status" },
  Compression: { hint: "fhCompression", example: "ZLIB", list: "filter-list-compression" },
  LightPopulated: { hint: "fhLightPopulated", example: "0", list: "filter-list-bool" },
  Circle: { hint: "fhCircle", example: "0;0;10" },
  Border: { hint: "fhBorder", example: "0", list: "filter-list-border" },
  PlayerLocation: { hint: "fhPlayerLocation", example: "minecraft:overworld", list: "filter-list-dimension" },
  PlayerSpawn: { hint: "fhPlayerSpawn", example: "minecraft:overworld", list: "filter-list-dimension" },
  Selection: { hint: "fhSelection", example: "current", list: "filter-list-selection" },
};

type Validation =
  | { kind: "pending" }
  | { kind: "request-failed"; text: string; message: string }
  | { kind: "result"; text: string; value: FilterValidation };

function timeZone(): string | undefined {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || undefined;
  } catch {
    return undefined;
  }
}

function loadText(): string {
  try {
    const stored = localStorage.getItem(STORAGE_KEY);
    return stored !== null && stored.length <= MAX_TEXT ? stored : "";
  } catch {
    return "";
  }
}

function saveText(text: string): void {
  try {
    localStorage.setItem(STORAGE_KEY, text);
  } catch {
    // Remembering the text is best effort only.
  }
}

function table(caption: string, rows: Array<[string, string]>): HTMLTableElement {
  const body = el("tbody", {}, ...rows.map(([name, value]) => el("tr", {}, el("th", { text: name, attrs: { scope: "row" } }), el("td", { text: value }))));
  return el("table", { className: "result-table" }, el("caption", { text: caption }), body);
}

function dataList(id: string, values: readonly string[]): HTMLDataListElement {
  return el("datalist", { attrs: { id } }, ...values.map((v) => el("option", { attrs: { value: v } })));
}

export class FilterDialog {
  private dialog: HTMLDialogElement | null = null;

  private tree: GroupNode = emptyGroup();
  private treeInSync = true;
  private focusNode: FilterNode | null = null;
  private validation: Validation = { kind: "pending" };
  private validateTimer: number | null = null;
  private validateSeq = 0;

  private running = false;
  private cancelRequested = false;
  private jobId = "";
  private runDimension = "";
  private live: LiveProgress | null = null;
  private stopWatching: (() => void) | null = null;

  private textarea!: HTMLTextAreaElement;
  private validationBox!: HTMLElement;
  private treeHost!: HTMLElement;
  private treeNotice!: HTMLElement;
  private editor!: HTMLFieldSetElement;
  private onlySelected!: HTMLInputElement;
  private optionHint!: HTMLElement;
  private actionButtons!: Record<FilterAction, HTMLButtonElement>;
  private corruptButtons!: { select: HTMLButtonElement; add: HTMLButtonElement };
  private actionHint!: HTMLElement;
  private progressHost!: HTMLElement;
  private resultHost!: HTMLElement;

  constructor(private readonly host: FilterHost) {}

  get active(): boolean {
    return this.dialog !== null;
  }

  open(): void {
    if (this.dialog !== null) return;
    this.dialog = this.build();
    document.body.append(this.dialog);
    this.dialog.showModal();
    this.host.onActiveChange();
    this.textChanged(true);
    this.textarea.focus();
  }

  dispose(): void {
    this.close(true);
  }

  private close(force = false): void {
    if (this.running && !force) return;
    if (this.running) this.cancelJob();
    this.stopWatching?.();
    this.stopWatching = null;
    if (this.validateTimer !== null) window.clearTimeout(this.validateTimer);
    this.validateTimer = null;
    this.validateSeq++;
    const dialog = this.dialog;
    this.dialog = null;
    this.running = false;
    this.live = null;
    if (dialog !== null) {
      if (dialog.open) dialog.close();
      dialog.remove();
      this.host.onActiveChange();
    }
  }

  // ------------------------------------------------------------------ construction

  private build(): HTMLDialogElement {
    this.tree = emptyGroup();
    this.treeInSync = true;
    this.validation = { kind: "pending" };
    this.running = false;
    this.cancelRequested = false;
    this.jobId = "";

    this.textarea = el("textarea", {
      className: "filter-text",
      attrs: {
        name: "filter-text",
        rows: "4",
        spellcheck: "false",
        autocomplete: "off",
        autocapitalize: "none",
        autocorrect: "off",
        maxlength: String(MAX_TEXT),
        "aria-label": t("filterTextLabel"),
        "aria-describedby": "filter-validation",
      },
    });
    this.textarea.value = loadText();
    this.textarea.addEventListener("input", () => this.textChanged(false));

    this.validationBox = el("div", { className: "filter-validation", attrs: { id: "filter-validation", role: "status", "aria-live": "polite" } });

    const clearText = button(t("filterClear"), () => {
      this.textarea.value = "";
      this.textChanged(true);
      this.textarea.focus();
    });
    const examples = el(
      "details",
      { className: "filter-help" },
      el("summary", { text: t("filterSyntaxTitle") }),
      el("p", { text: t("filterSyntaxIntro") }),
      el("ul", {}, ...(["filterSyntaxRules", "filterSyntaxValues", "filterSyntaxDurations"] as const).map((k) => el("li", { text: t(k) }))),
      el("p", { text: t("filterExamplesTitle") }),
      el(
        "ul",
        { className: "filter-examples" },
        ...(["DataVersion >= 4000 AND Status = full", 'InhabitedTime < "1 minute" AND !(Palette intersects "minecraft:chest,minecraft:spawner")', "xPos < 0 AND zPos < 0", "Selection = current AND Biome contains minecraft:plains"] as const).map((example) => {
          const use = button(t("filterUseExample"), () => {
            this.textarea.value = example;
            this.textChanged(true);
            this.textarea.focus();
          });
          return el("li", {}, el("code", { text: example }), use);
        }),
      ),
    );

    const composer = this.buildScriptComposer();
    this.treeNotice = el("p", { className: "hint filter-tree-notice", text: t("filterTreeOutOfSync"), attrs: { role: "status" } });
    this.treeHost = el("div", { className: "filter-tree" });

    this.onlySelected = el("input", { attrs: { type: "checkbox", name: "only-selected" } });
    this.onlySelected.addEventListener("change", () => this.updateActions());
    this.optionHint = el("p", { className: "hint" });

    const makeAction = (action: FilterAction, label: MessageKey, extra: Record<string, string> = {}): HTMLButtonElement => button(t(label), () => void this.run(action), extra);
    this.actionButtons = {
      replace: makeAction("replace", "filterActionReplace"),
      add: makeAction("add", "filterActionAdd"),
      subtract: makeAction("subtract", "filterActionSubtract"),
      export: makeAction("export", "filterActionExport"),
      image: makeAction("image", "filterActionImage"),
      delete: makeAction("delete", "filterActionDelete", { class: "danger" }),
      change: makeAction("change", "filterActionChange", { class: "danger" }),
    };
    this.corruptButtons = {
      select: button(t("corruptSelect"), () => void this.run("replace", true), { title: t("corruptSelectHint") }),
      add: button(t("corruptAdd"), () => void this.run("add", true)),
    };
    this.actionHint = el("p", { className: "hint", attrs: { role: "status" } });
    const closeButton = button(t("flowClose"), () => this.close());

    this.editor = el(
      "fieldset",
      { className: "filter-editor" },
      el("legend", { className: "visually-hidden", text: t("filterTitle") }),
      el("p", { className: "hint", text: t("filterIntro") }),
      el("h3", { className: "flow-subtitle", text: t("filterTextTitle") }),
      this.textarea,
      el("div", { className: "button-row" }, clearText),
      this.validationBox,
      examples,
      composer,
      el("h3", { className: "flow-subtitle", text: t("filterTreeTitle") }),
      this.treeNotice,
      this.treeHost,
      el("h3", { className: "flow-subtitle", text: t("filterOptionsTitle") }),
      el("label", { className: "check" }, this.onlySelected, el("span", { text: t("filterOnlySelected") })),
      this.optionHint,
      el("h3", { className: "flow-subtitle", text: t("filterActionsTitle") }),
      el("div", { className: "button-row filter-actions" }, this.actionButtons.replace, this.actionButtons.add, this.actionButtons.subtract, this.actionButtons.export, this.actionButtons.image, this.actionButtons.change, this.actionButtons.delete, closeButton),
      this.actionHint,
      el("h3", { className: "flow-subtitle", text: t("corruptTitle") }),
      el("p", { className: "hint", text: t("corruptIntro") }),
      el("div", { className: "button-row" }, this.corruptButtons.select, this.corruptButtons.add),
    );

    this.progressHost = el("div", { className: "filter-progress" });
    this.resultHost = el("div", { className: "filter-result", attrs: { "aria-live": "polite" } });

    const lists = [
      dataList("filter-list-status", STATUS_VALUES),
      dataList("filter-list-compression", COMPRESSION_VALUES),
      dataList("filter-list-bool", ["0", "1"]),
      dataList("filter-list-border", ["0", "1", "2", "3", "4", "5", "6", "7", "8"]),
      dataList("filter-list-dimension", this.host.dimensions()),
      dataList("filter-list-selection", ["current"]),
    ];

    const dialog = el(
      "dialog",
      { className: "dialog flow-dialog filter-dialog", attrs: { "aria-labelledby": "filter-title" } },
      el("h2", { text: t("filterTitle"), attrs: { id: "filter-title" } }),
      this.editor,
      this.progressHost,
      this.resultHost,
      ...lists,
    );
    dialog.addEventListener("cancel", (e) => {
      e.preventDefault();
      if (!this.running) this.close();
      else if (this.live !== null) this.cancelJob();
    });
    return dialog;
  }

  /** Advanced: a multi-line editor for a Custom or Script condition that is appended to the filter text. */
  private buildScriptComposer(): HTMLElement {
    const type = el("select", { attrs: { name: "script-type", "aria-label": t("scriptFilterType") } });
    for (const info of SCRIPT_FILTERS) type.append(el("option", { text: info.name, attrs: { value: info.name } }));
    const comparator = el("select", { attrs: { name: "script-comparator", "aria-label": t("filterComparator") } });
    const code = el("textarea", {
      className: "filter-text script-text",
      attrs: { name: "script-code", rows: "6", spellcheck: "false", autocomplete: "off", autocapitalize: "none", autocorrect: "off", maxlength: String(MAX_TEXT), "aria-label": t("scriptCodeLabel") },
    });
    const hint = el("p", { className: "hint" });
    const refresh = (): void => {
      const info = SCRIPT_FILTERS.find((f) => f.name === type.value);
      comparator.replaceChildren(...(info?.comparators ?? []).map((c) => el("option", { text: c, attrs: { value: c } })));
      hint.textContent = type.value === "Script" ? t("scriptHintScriptFilter") : t("scriptHintCustomFilter");
      code.placeholder = type.value === "Script" ? "def filter(chunk) {\n  return chunk.dataVersion >= 4000\n}" : "dataVersion >= 4000 && chunkX > 0";
    };
    type.addEventListener("change", refresh);
    refresh();
    const insert = button(t("scriptInsert"), () => {
      const trimmed = code.value.trim();
      if (trimmed === "") {
        code.focus();
        return;
      }
      const term = scriptFilterTerm(type.value as ScriptFilterType, comparator.value, trimmed);
      this.textarea.value = appendFilterTerm(this.textarea.value, term);
      code.value = "";
      this.textChanged(true);
      this.textarea.focus();
    });
    return el(
      "details",
      { className: "filter-help script-composer" },
      el("summary", { text: t("scriptComposerTitle") }),
      scriptWarning(),
      el("div", { className: "filter-row-controls" }, type, comparator),
      code,
      hint,
      el("div", { className: "button-row" }, insert),
    );
  }

  // ------------------------------------------------------------------ text and tree sync

  /** The text changed (typing, tree edit, example, clear). `immediate` skips the validation delay. */
  private textChanged(immediate: boolean): void {
    const text = this.textarea.value;
    saveText(text);
    const parsed = parseFilter(text);
    if (parsed.ok) {
      this.tree = parsed.root;
      this.treeInSync = true;
    } else {
      this.treeInSync = false;
    }
    this.renderTree();
    this.scheduleValidation(immediate);
  }

  /** The tree changed: write it into the text. The tree itself is not rebuilt from the text. */
  private treeEdited(rebuild: boolean): void {
    const text = generateFilter(this.tree);
    this.textarea.value = text;
    saveText(text);
    if (rebuild) this.renderTree();
    this.scheduleValidation(false);
  }

  private scheduleValidation(immediate: boolean): void {
    this.validation = { kind: "pending" };
    this.renderValidation();
    this.updateActions();
    if (this.validateTimer !== null) window.clearTimeout(this.validateTimer);
    const seq = ++this.validateSeq;
    const delay = immediate ? 0 : VALIDATE_DEBOUNCE_MS;
    this.validateTimer = window.setTimeout(() => {
      this.validateTimer = null;
      void this.validate(seq);
    }, delay);
  }

  private async validate(seq: number): Promise<void> {
    const text = this.textarea.value;
    const body: { text: string; zone?: string } = { text };
    const zone = timeZone();
    if (zone !== undefined) body.zone = zone;
    const result = await post<unknown>("/api/filter/validate", body);
    if (this.dialog === null || seq !== this.validateSeq) return;
    if (!result.ok) {
      this.validation = { kind: "request-failed", text, message: errorText(result.error.code) };
    } else {
      const value = parseFilterValidation(result.data);
      this.validation = value === null ? { kind: "request-failed", text, message: errorText("generic") } : { kind: "result", text, value };
    }
    this.renderValidation();
    this.updateActions();
  }

  private renderValidation(): void {
    const v = this.validation;
    const nodes: Node[] = [];
    if (v.kind === "pending") {
      nodes.push(el("p", { className: "hint", text: t("filterChecking") }));
    } else if (v.kind === "request-failed") {
      nodes.push(el("p", { className: "error", text: t("filterCheckFailed") + " " + v.message, attrs: { role: "alert" } }));
    } else if (!v.value.ok && scriptRefusal(v.value.code) !== null) {
      // Not a syntax error: scripts are off, or the session has to confirm its password first.
      nodes.push(...this.refusalNodes(v.value.code, () => this.scheduleValidation(true)));
    } else if (!v.value.ok) {
      const text = v.text;
      const position = Math.min(v.value.position, text.length);
      const snippet = errorSnippet(text, position);
      const goto = button(t("filterGotoError"), () => {
        this.textarea.focus();
        this.textarea.setSelectionRange(position, tokenEnd(text, position));
      });
      nodes.push(
        el("p", { className: "error", text: fill(t("filterErrorAt"), { n: position + 1, message: v.value.message }), attrs: { role: "alert" } }),
        el("pre", { className: "filter-snippet", text: snippet.line + "\n" + " ".repeat(snippet.caret) + "^" }),
        el("div", { className: "button-row" }, goto),
      );
    } else {
      const ok = v.value;
      if (v.text.trim() === "") {
        nodes.push(el("p", { className: "flow-warning-text", text: t("filterEmptyMatchesAll") }));
      } else {
        nodes.push(el("p", { className: "flow-ok", text: t("filterValid") }));
        nodes.push(el("p", { className: "filter-canonical" }, el("span", { text: t("filterCanonical") + ": " }), el("code", { text: ok.canonical })));
      }
      if (ok.selectionOnly) nodes.push(el("p", { className: "hint", text: t("filterSelectionOnly") }));
      if (ok.warnings.length > 0) {
        nodes.push(
          el(
            "div",
            { className: "filter-warnings" },
            el("strong", { text: t("filterWarnings") }),
            el("ul", {}, ...ok.warnings.map((w) => el("li", { text: fill(t("filterWarningAt"), { n: Math.min(w.position, v.text.length) + 1, message: w.message }) }))),
          ),
        );
      }
    }
    this.validationBox.replaceChildren(...nodes);
  }

  /** The explanation for a refused script, with the password prompt if a confirmation helps; `retry` runs after it. */
  private refusalNodes(code: string, retry: () => void): Node[] {
    if (scriptRefusal(code) === "disabled") return [el("p", { className: "error", text: errorText("scripts_disabled"), attrs: { role: "alert" } })];
    const prompt = createStepUpPrompt({ totpEnabled: this.host.totpEnabled, onDone: retry });
    return [prompt.element];
  }

  // ------------------------------------------------------------------ tree builder

  private renderTree(): void {
    this.treeNotice.hidden = this.treeInSync;
    this.treeHost.hidden = !this.treeInSync;
    if (!this.treeInSync) {
      this.treeHost.replaceChildren();
      return;
    }
    this.treeHost.replaceChildren(this.renderGroup(this.tree, null, 0));
    this.focusNode = null;
  }

  private renderGroup(group: GroupNode, parent: GroupNode | null, depth: number): HTMLElement {
    const head = el("div", { className: "filter-group-head" });
    if (parent !== null) {
      const negate = el("input", { attrs: { type: "checkbox", name: "group-negated" } });
      negate.checked = group.negated;
      negate.addEventListener("change", () => {
        group.negated = negate.checked;
        this.treeEdited(false);
      });
      head.append(el("label", { className: "check" }, negate, el("span", { text: t("filterNegate") })));
    } else {
      head.append(el("strong", { text: t("filterRootGroup") }));
    }
    const add = button(t("filterAddFilter"), () => {
      const node = newCondition();
      group.terms.push({ operator: "AND", node });
      this.focusNode = node;
      this.treeEdited(true);
    });
    const addGroup = button(t("filterAddGroup"), () => {
      const inner = emptyGroup();
      const node = newCondition();
      inner.terms.push({ operator: "AND", node });
      group.terms.push({ operator: "AND", node: inner });
      this.focusNode = node;
      this.treeEdited(true);
    });
    addGroup.disabled = depth >= MAX_DEPTH;
    head.append(add, addGroup);

    const list = el("div", { className: "filter-terms" });
    group.terms.forEach((term, index) => {
      const item = el("div", { className: "filter-term" });
      if (index > 0) {
        const op = el("select", { className: "filter-operator", attrs: { name: "operator", "aria-label": t("filterOperator") } });
        for (const o of OPERATORS) op.append(el("option", { text: o === "AND" ? t("filterAnd") : t("filterOr"), attrs: { value: o } }));
        op.value = term.operator;
        op.addEventListener("change", () => {
          term.operator = op.value === "OR" ? "OR" : "AND";
          this.treeEdited(false);
        });
        item.append(op);
      }
      const remove = button("×", () => {
        group.terms.splice(index, 1);
        this.treeEdited(true);
      }, { "aria-label": t("filterRemove"), title: t("filterRemove"), class: "filter-remove" });
      if (term.node.kind === "group") {
        item.append(this.renderGroup(term.node, group, depth + 1), remove);
      } else {
        item.append(this.renderCondition(term.node), remove);
      }
      list.append(item);
    });
    if (group.terms.length === 0) list.append(el("p", { className: "hint", text: t("filterGroupEmpty") }));
    return el("div", { className: parent === null ? "filter-group filter-root" : "filter-group", attrs: { role: "group", "aria-label": parent === null ? t("filterRootGroup") : t("filterGroup") } }, head, list);
  }

  private renderCondition(node: ConditionNode): HTMLElement {
    const type = el("select", { attrs: { name: "filter-type", "aria-label": t("filterType") } });
    for (const info of FILTER_TYPES) type.append(el("option", { text: info.name, attrs: { value: info.name } }));
    type.value = node.type;
    const comparator = el("select", { attrs: { name: "filter-comparator", "aria-label": t("filterComparator") } });
    const value = el("input", {
      className: "filter-value",
      attrs: { type: "text", name: "filter-value", autocomplete: "off", autocapitalize: "none", spellcheck: "false", "aria-label": t("filterValue") },
    });
    value.value = node.value;
    const hint = el("p", { className: "hint filter-hint" });

    const refresh = (): void => {
      const info = typeInfo(node.type);
      comparator.replaceChildren(...(info?.comparators ?? []).map((c) => el("option", { text: c, attrs: { value: c } })));
      comparator.value = node.comparator;
      const help = TYPE_HELP[node.type];
      value.placeholder = help?.example ?? "";
      if (help?.list !== undefined) value.setAttribute("list", help.list);
      else value.removeAttribute("list");
      hint.textContent = help === undefined ? "" : t(help.hint);
    };
    refresh();

    type.addEventListener("change", () => {
      node.type = type.value;
      const info = typeInfo(node.type);
      if (info !== undefined && !info.comparators.includes(node.comparator)) node.comparator = info.comparators[0] ?? "=";
      refresh();
      this.treeEdited(false);
    });
    comparator.addEventListener("change", () => {
      node.comparator = comparator.value;
      this.treeEdited(false);
    });
    value.addEventListener("input", () => {
      node.value = value.value;
      this.treeEdited(false);
    });

    const row = el("div", { className: "filter-row" }, el("div", { className: "filter-row-controls" }, type, comparator, value), hint);
    if (this.focusNode === node) queueMicrotask(() => type.focus());
    return row;
  }

  // ------------------------------------------------------------------ state of the buttons

  private referencesSelection(text: string): boolean {
    return /(^|[\s(!])Selection\s/.test(text);
  }

  private updateActions(): void {
    if (this.dialog === null) return;
    const text = this.textarea.value;
    const v = this.validation;
    const valid = v.kind === "result" && v.text === text && v.value.ok;
    const selectionOnly = valid && v.kind === "result" && v.value.ok && v.value.selectionOnly;
    const selection = this.host.currentSelection();
    const hasSelection = !selection.isEmpty();
    const needsSelection = this.referencesSelection(text);
    this.onlySelected.disabled = !hasSelection;
    if (!hasSelection) this.onlySelected.checked = false;
    this.optionHint.textContent = hasSelection ? t("filterOptionsHint") : t("filterOptionsNoSelection");
    const blocked = !valid || (needsSelection && !hasSelection);
    const canDelete = this.host.canDelete();
    this.actionButtons.replace.disabled = blocked;
    this.actionButtons.add.disabled = blocked;
    this.actionButtons.subtract.disabled = blocked || !hasSelection;
    this.actionButtons.export.disabled = blocked || selectionOnly;
    this.actionButtons.image.disabled = blocked || selectionOnly;
    this.actionButtons.delete.disabled = blocked || selectionOnly || !canDelete;
    this.actionButtons.change.disabled = blocked || selectionOnly || !canDelete;
    this.corruptButtons.select.disabled = false;
    this.corruptButtons.add.disabled = false;
    let hint = "";
    if (valid && needsSelection && !hasSelection) hint = t("filterNeedsSelection");
    else if (selectionOnly) hint = t("filterSelectionOnlyActions");
    else if (valid && !canDelete) hint = t("opsDeleteBlockedHint");
    this.actionHint.textContent = hint;
  }

  // ------------------------------------------------------------------ running

  private setRunning(running: boolean): void {
    this.running = running;
    this.editor.disabled = running;
    if (!running) this.updateActions();
  }

  private showMessage(text: string, kind: "error" | "info"): void {
    this.progressHost.replaceChildren();
    const p = el("p", { className: kind === "error" ? "error" : "hint", text, attrs: { role: kind === "error" ? "alert" : "status" } });
    this.resultHost.replaceChildren(p);
    this.resultHost.scrollIntoView({ block: "nearest" });
  }

  private cancelJob(): void {
    if (this.live !== null) this.live.cancel.disabled = true;
    if (this.jobId === "") {
      this.cancelRequested = true;
      return;
    }
    void this.host.jobs.cancel(this.jobId);
  }

  /** Runs the filter text, or with `corrupt` the "select corrupt chunks" scan (the text is ignored then). */
  private async run(action: FilterAction, corrupt = false): Promise<void> {
    if (this.running || this.dialog === null) return;
    const text = this.textarea.value;
    const dimension = this.host.dimension();
    const selection = this.host.currentSelection();
    const onlySelected = this.onlySelected.checked && !selection.isEmpty();
    const body: Record<string, unknown> = corrupt ? { dimension, corrupt: true } : { dimension, text };
    const zone = timeZone();
    if (zone !== undefined && !corrupt) body["zone"] = zone;
    if ((onlySelected || (!corrupt && this.referencesSelection(text))) && !selection.isEmpty()) {
      if (encodedSelectionBytes(selection) > MAX_TRANSPORT_BYTES) {
        this.showMessage(t("flowTooLarge"), "error");
        return;
      }
      body["selection"] = encodeSelection(selection);
    }
    if (onlySelected) body["onlySelected"] = true;

    this.setRunning(true);
    this.cancelRequested = false;
    this.jobId = "";
    this.runDimension = dimension;
    this.resultHost.replaceChildren();
    const live = createLiveProgress(t("filterCancel"), () => this.cancelJob());
    this.live = live;
    this.progressHost.replaceChildren(el("p", { className: "hint", text: t("filterRunning") }), live.element);
    live.cancel.focus();
    this.progressHost.scrollIntoView({ block: "nearest" });

    const result = await post<unknown>("/api/filter/run", body);
    if (this.dialog === null) return;
    if (!result.ok) {
      this.finishRun();
      if (scriptRefusal(result.error.code) !== null) {
        // The text contains a script the server refused: explain, and after a password confirmation run it again.
        this.progressHost.replaceChildren();
        this.resultHost.replaceChildren(...this.refusalNodes(result.error.code, () => void this.run(action, corrupt)));
        this.resultHost.scrollIntoView({ block: "nearest" });
        return;
      }
      this.showMessage(errorText(result.error.code), "error");
      return;
    }
    const job = this.host.jobs.track(result.data);
    if (job === null) {
      this.finishRun();
      this.showMessage(errorText("generic"), "error");
      return;
    }
    this.jobId = job.id;
    if (this.cancelRequested) void this.host.jobs.cancel(job.id);
    this.stopWatching = watchJob(
      this.host.jobs,
      job,
      (j) => this.live?.update(j),
      (j) => void this.jobFinished(j, action, corrupt),
    );
  }

  private finishRun(): void {
    this.stopWatching?.();
    this.stopWatching = null;
    this.live = null;
    this.progressHost.replaceChildren();
    this.setRunning(false);
    this.updateActions();
  }

  private async jobFinished(job: Job, action: FilterAction, corrupt: boolean): Promise<void> {
    if (this.dialog === null) return;
    this.finishRun();
    if (job.state === "cancelled") {
      this.showMessage(t("filterCancelled"), "info");
      return;
    }
    if (job.state === "failed") {
      this.showMessage(job.message !== "" ? job.message : errorText("generic"), "error");
      return;
    }
    const result = parseFilterResult(job.rawResult);
    if (result === null) {
      this.showMessage(errorText("generic"), "error");
      return;
    }
    this.showResult(result);
    if (result.chunksMatched === 0) {
      this.resultHost.prepend(el("p", { className: corrupt ? "flow-ok" : "flow-warning-text", text: t(corrupt ? "corruptNone" : "filterNothingMatched") }));
      return;
    }
    if (action !== "replace" && action !== "add" && action !== "subtract") {
      // Export, delete and field changes refer to the stored result by id.
      this.apply(action, null, result);
      return;
    }
    // Block the buttons while the selection is fetched and applied.
    this.setRunning(true);
    try {
      const fetched = await get<unknown>("/api/filter/result?id=" + encodeURIComponent(result.resultId));
      if (this.dialog === null) return;
      if (!fetched.ok) {
        this.resultHost.prepend(el("p", { className: "error", text: errorText(fetched.error.code), attrs: { role: "alert" } }));
        return;
      }
      const encoded = parseFilterSelection(fetched.data);
      let matched: Selection | null = null;
      if (encoded !== null) {
        try {
          matched = decodeSelection(encoded);
        } catch (e) {
          if (!(e instanceof SelectionDecodeError)) throw e;
        }
      }
      if (matched === null) {
        this.resultHost.prepend(el("p", { className: "error", text: errorText("bad_selection"), attrs: { role: "alert" } }));
        return;
      }
      this.apply(action, matched, result);
      if (corrupt || result.corrupt) this.suggestDeletion(result);
    } finally {
      if (this.dialog !== null) this.setRunning(false);
    }
  }

  private apply(action: FilterAction, matched: Selection | null, result: FilterResult): void {
    const chunks = formatInt(matched === null ? result.chunksMatched : matched.counts().chunks);
    switch (action) {
      case "replace":
        if (matched !== null) this.host.applySelection(matched, "replace");
        this.resultHost.prepend(el("p", { className: "flow-ok", text: fill(t("filterAppliedReplace"), { chunks }) }));
        break;
      case "add":
        if (matched !== null) this.host.applySelection(matched, "add");
        this.resultHost.prepend(el("p", { className: "flow-ok", text: fill(t("filterAppliedAdd"), { chunks }) }));
        break;
      case "subtract":
        if (matched !== null) this.host.applySelection(matched, "subtract");
        this.resultHost.prepend(el("p", { className: "flow-ok", text: fill(t("filterAppliedSubtract"), { chunks }) }));
        break;
      case "export":
        this.resultHost.prepend(el("p", { className: "hint", text: t("filterExportStarted") }));
        this.host.exportResult(this.runDimension, result.resultId);
        break;
      case "image":
        this.resultHost.prepend(el("p", { className: "hint", text: t("filterImageStarted") }));
        this.host.imageResult(this.runDimension, result.resultId);
        break;
      case "delete":
        this.resultHost.prepend(el("p", { className: "hint", text: t("filterDeleteStarted") }));
        this.host.deleteResult(this.runDimension, result.resultId);
        break;
      case "change":
        this.resultHost.prepend(el("p", { className: "hint", text: t("filterChangeStarted") }));
        this.host.changeResult(this.runDimension, result.resultId, result.chunksMatched);
        break;
    }
  }

  /** After a corrupt-chunk scan: offer to delete the chunks that were found, through the normal delete flow. */
  private suggestDeletion(result: FilterResult): void {
    const nodes: Node[] = [el("p", { className: "hint", text: t("corruptDeleteHint") })];
    if (result.regionsUnreadable > 0) nodes.push(el("p", { className: "hint", text: t("corruptRegionsHint") }));
    const remove = button(t("corruptDelete"), () => this.host.deleteResult(result.dimension !== "" ? result.dimension : this.runDimension, result.resultId), { class: "danger" });
    remove.disabled = !this.host.canDelete();
    nodes.push(el("div", { className: "button-row" }, remove));
    this.resultHost.append(...nodes);
  }

  private showResult(result: FilterResult): void {
    const nodes: Node[] = [
      table(t("filterResultTitle"), [
        [t("filterMatched"), formatInt(result.chunksMatched)],
        [t("filterScanned"), formatInt(result.chunksScanned)],
        [t("filterUnreadable"), formatInt(result.chunksUnreadable)],
        [t("filterUnsupported"), formatInt(result.chunksUnsupported)],
        [t("filterRegionsScanned"), formatInt(result.regionsScanned)],
        [t("filterRegionsUnreadable"), formatInt(result.regionsUnreadable)],
      ]),
    ];
    if (result.chunksUnsupported > 0) nodes.push(el("p", { className: "hint", text: t("filterUnsupportedHint") }));
    if (!result.corrupt && (result.chunksUnreadable > 0 || result.regionsUnreadable > 0)) nodes.push(el("p", { className: "flow-warning-text", text: t("filterUnreadableHint") }));
    if (result.problems.length > 0) {
      nodes.push(
        el("details", { attrs: { open: "" } }, el("summary", { text: t("filterProblems") + " (" + formatInt(result.problems.length) + ")" }), el("ul", { className: "flow-problems" }, ...result.problems.map((p) => el("li", { text: p })))),
      );
    }
    this.resultHost.replaceChildren(...nodes);
    this.resultHost.scrollIntoView({ block: "nearest" });
  }
}

