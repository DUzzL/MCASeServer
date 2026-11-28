// "Change fields" dialog (MCA Selector's field changer): one row per field type with a checkbox and a value input, the
// force toggle, a live preview of the generated change text and an advanced mode in which the text is typed directly.
// The dialog only builds the text; the server parses it when the plan is made (error bad_fields). The entered values
// are kept while the page is open, so a rejected text can be corrected after the flow dialog is closed.

import { FIELD_DEFS, SCRIPT_FIELD_DEFS, generateChangeText, type FieldDef, type FieldInput } from "./change-fields";
import { button, el } from "./dom";
import { fill, formatInt } from "./format";
import { t, type MessageKey } from "./i18n";
import { BIOMES, STATUSES } from "./registry";
import { MAX_SCRIPT_TEXT } from "./scripts";
import { scriptWarning } from "./step-up";
import { maxFieldsText, type SelectionSource } from "./write-ops";
import type { WriteStart } from "./write-flow";

export interface ChangeTarget {
  dimension: string;
  /** The map selection, or the stored result of a filter run. */
  source: SelectionSource;
  /** Short description of what the change applies to, e.g. the number of chunks. */
  summary: string;
}

export interface ChangeHost {
  /** Whether the server currently allows world writes. */
  canWrite: () => boolean;
  /** Starts the plan / confirmation flow. */
  startWrite: (start: WriteStart) => void;
  /** The dialog opened or closed. */
  onActiveChange: () => void;
}

const HINTS: Record<string, MessageKey> = {
  DataVersion: "chfDataVersion",
  InhabitedTime: "chfInhabitedTime",
  Timestamp: "chfTimestamp",
  Compression: "chfCompression",
  LastUpdate: "chfLastUpdate",
  Status: "chfStatus",
  Biome: "chfBiome",
  ReplaceBlocks: "chfReplaceBlocks",
  DeleteEntities: "chfDeleteEntities",
  DeleteSections: "chfDeleteSections",
  FixStatus: "chfFixStatus",
  FixHeightmaps: "chfFixHeightmaps",
  DeleteStructureReference: "chfDeleteStructureReference",
  PreventRetrogen: "chfPreventRetrogen",
  ForceBlend: "chfForceBlend",
  RemoveLightingInfo: "chfRemoveLightingInfo",
  LightPopulated: "chfLightPopulated",
  FixStructureReferences: "chfFixStructureReferences",
  Custom: "chfCustom",
  Script: "chfScript",
};

type ValueControl = HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement;

interface Row {
  def: FieldDef;
  check: HTMLInputElement;
  control: ValueControl | null;
}

function dataList(id: string, values: readonly string[]): HTMLDataListElement {
  return el("datalist", { attrs: { id } }, ...values.map((v) => el("option", { attrs: { value: v } })));
}

export class ChangeDialog {
  private dialog: HTMLDialogElement | null = null;
  private target: ChangeTarget | null = null;
  private rows: Row[] = [];
  private preview!: HTMLElement;
  private problems!: HTMLElement;
  private planButton!: HTMLButtonElement;
  private fieldset!: HTMLFieldSetElement;
  private scriptFieldset!: HTMLFieldSetElement;
  private advancedBox!: HTMLInputElement;
  private advancedText!: HTMLTextAreaElement;
  private forceBox!: HTMLInputElement;

  // Remembered between openings.
  private readonly inputs: Record<string, FieldInput> = {};
  private force = false;
  private advanced = false;
  private advancedValue = "";

  constructor(private readonly host: ChangeHost) {}

  get active(): boolean {
    return this.dialog !== null;
  }

  open(target: ChangeTarget): void {
    if (this.dialog !== null) return;
    this.target = target;
    this.dialog = this.build(target);
    document.body.append(this.dialog);
    this.dialog.showModal();
    this.host.onActiveChange();
    this.refresh();
    this.dialog.querySelector<HTMLElement>("input")?.focus();
  }

  dispose(): void {
    this.close();
  }

  close(): void {
    const dialog = this.dialog;
    this.dialog = null;
    this.target = null;
    this.rows = [];
    if (dialog !== null) {
      if (dialog.open) dialog.close();
      dialog.remove();
      this.host.onActiveChange();
    }
  }

  // ------------------------------------------------------------------ construction

  private build(target: ChangeTarget): HTMLDialogElement {
    this.rows = [...FIELD_DEFS, ...SCRIPT_FIELD_DEFS].map((def) => this.buildRow(def));
    this.preview = el("code", { className: "change-preview", attrs: { "aria-live": "polite" } });
    this.problems = el("p", { className: "hint", attrs: { role: "status" } });

    this.forceBox = el("input", { attrs: { type: "checkbox", name: "force" } });
    this.forceBox.checked = this.force;
    this.forceBox.addEventListener("change", () => {
      this.force = this.forceBox.checked;
      this.refresh();
    });

    this.advancedBox = el("input", { attrs: { type: "checkbox", name: "advanced" } });
    this.advancedBox.checked = this.advanced;
    this.advancedBox.addEventListener("change", () => {
      this.advanced = this.advancedBox.checked;
      // Entering the text mode starts from the text the form generates; leaving it drops the typed text.
      if (this.advanced) this.advancedValue = generateChangeText(this.inputs).text;
      this.advancedText.value = this.advancedValue;
      this.refresh();
      if (this.advanced) this.advancedText.focus();
    });
    this.advancedText = el("textarea", {
      className: "filter-text change-text",
      attrs: { name: "change-text", rows: "4", spellcheck: "false", autocomplete: "off", autocapitalize: "none", autocorrect: "off", maxlength: String(MAX_SCRIPT_TEXT), "aria-label": t("chAdvancedLabel") },
    });
    this.advancedText.value = this.advancedValue;
    this.advancedText.addEventListener("input", () => {
      this.advancedValue = this.advancedText.value;
      this.refresh();
    });

    this.planButton = button(t("chPlan"), () => this.plan(), { class: "danger" });
    const close = button(t("cancel"), () => this.close());

    this.fieldset = el(
      "fieldset",
      { className: "change-fields" },
      el("legend", { className: "flow-subtitle", text: t("chFieldsTitle") }),
      ...this.rows.filter((row) => row.def.kind !== "script").map((row) => this.rowElement(row)),
    );
    this.scriptFieldset = el(
      "fieldset",
      { className: "change-fields change-script-fields" },
      el("legend", { className: "flow-subtitle", text: t("chScriptsTitle") }),
      scriptWarning(),
      ...this.rows.filter((row) => row.def.kind === "script").map((row) => this.rowElement(row)),
    );
    const scripts = el("details", { className: "filter-help script-composer" }, el("summary", { text: t("chScriptsSummary") }), this.scriptFieldset);
    // A remembered script keeps its section open.
    scripts.open = SCRIPT_FIELD_DEFS.some((def) => this.inputs[def.name]?.enabled === true);

    const dialog = el(
      "dialog",
      { className: "dialog flow-dialog wf-dialog", attrs: { "aria-labelledby": "change-title" } },
      el("h2", { text: t("chTitle"), attrs: { id: "change-title" } }),
      el("p", { className: "hint", text: t("chIntro") }),
      el("p", { className: "wf-target", text: fill(t("chTarget"), { target: target.summary, dimension: target.dimension }) }),
      this.fieldset,
      scripts,
      el("h3", { className: "flow-subtitle", text: t("chModeTitle") }),
      el("label", { className: "check" }, this.forceBox, el("span", { text: t("chForce") })),
      el("p", { className: "hint", text: t("chForceHint") }),
      el("h3", { className: "flow-subtitle", text: t("chPreviewTitle") }),
      this.preview,
      this.problems,
      el("label", { className: "check" }, this.advancedBox, el("span", { text: t("chAdvanced") })),
      el("p", { className: "hint", text: t("chAdvancedHint") }),
      this.advancedText,
      el("div", { className: "button-row" }, this.planButton, close),
      dataList("change-list-status", STATUSES),
      dataList("change-list-biome", BIOMES),
    );
    dialog.addEventListener("cancel", (e) => {
      e.preventDefault();
      this.close();
    });
    return dialog;
  }

  private buildRow(def: FieldDef): Row {
    const saved = this.inputs[def.name] ?? { enabled: false, value: "" };
    this.inputs[def.name] = saved;
    const check = el("input", { attrs: { type: "checkbox", name: "use-" + def.name, "aria-label": def.name } });
    check.checked = saved.enabled;
    let control: ValueControl | null = null;
    const label = t("chValue") + " " + def.name;
    switch (def.kind) {
      case "flag":
        break;
      case "choice": {
        const select = el("select", { attrs: { name: "value-" + def.name, "aria-label": label } });
        select.append(el("option", { text: "", attrs: { value: "" } }));
        for (const option of def.options ?? []) select.append(el("option", { text: option, attrs: { value: option } }));
        control = select;
        break;
      }
      case "script":
        control = el("textarea", { className: "filter-text script-text", attrs: { name: "value-" + def.name, rows: "6", spellcheck: "false", autocomplete: "off", autocapitalize: "none", autocorrect: "off", placeholder: def.example, "aria-label": label } });
        break;
      case "blocks":
        control = el("textarea", { attrs: { name: "value-" + def.name, rows: "3", spellcheck: "false", autocomplete: "off", autocapitalize: "none", placeholder: def.example, "aria-label": label } });
        break;
      default: {
        const attrs: Record<string, string> = { type: "text", name: "value-" + def.name, autocomplete: "off", spellcheck: "false", autocapitalize: "none", placeholder: def.example, "aria-label": label };
        if (def.kind === "int" || def.kind === "long") attrs["inputmode"] = def.min !== undefined && def.min >= 0 ? "numeric" : "text";
        if (def.name === "Status") attrs["list"] = "change-list-status";
        if (def.name === "Biome") attrs["list"] = "change-list-biome";
        control = el("input", { attrs });
      }
    }
    if (control !== null) control.value = saved.value;
    const update = (): void => {
      saved.enabled = check.checked;
      saved.value = control === null ? "" : control.value;
      this.refresh();
    };
    check.addEventListener("change", () => {
      update();
      if (check.checked) control?.focus();
    });
    control?.addEventListener("input", update);
    control?.addEventListener("change", update);
    return { def, check, control };
  }

  private rowElement(row: Row): HTMLElement {
    const hint = HINTS[row.def.name];
    const head = el("label", { className: "check change-name" }, row.check, el("span", { text: row.def.name }));
    const children: Node[] = [head];
    if (row.control !== null) children.push(row.control);
    if (hint !== undefined) children.push(el("p", { className: "hint change-hint", text: t(hint) + (row.def.onlyExisting ? " " + t("chOnlyExisting") : "") }));
    return el("div", { className: "change-row" }, ...children);
  }

  // ------------------------------------------------------------------ state

  /** The text that would be sent, or "" if there is none yet. */
  private currentText(): string {
    return this.advanced ? this.advancedValue.trim() : generateChangeText(this.inputs).text;
  }

  private refresh(): void {
    if (this.dialog === null) return;
    for (const row of this.rows) {
      const on = row.check.checked;
      if (row.control !== null) row.control.disabled = !on || this.advanced;
    }
    this.fieldset.disabled = this.advanced;
    this.scriptFieldset.disabled = this.advanced;
    this.advancedText.hidden = !this.advanced;
    const generated = generateChangeText(this.inputs);
    const text = this.currentText();
    this.preview.textContent = text === "" ? t("chPreviewEmpty") : text;
    this.preview.className = text === "" ? "change-preview change-preview-empty" : "change-preview";
    let problem = "";
    if (!this.advanced && generated.invalid.length > 0) problem = fill(t("chIncomplete"), { fields: generated.invalid.join(", ") });
    else if (text.length > maxFieldsText(text)) problem = t("chTooLong");
    this.problems.textContent = problem;
    this.planButton.disabled = text === "" || problem !== "" || !this.host.canWrite();
    this.planButton.title = this.host.canWrite() ? "" : t("opsDeleteBlockedHint");
  }

  private plan(): void {
    const target = this.target;
    const text = this.currentText();
    if (target === null || text === "" || this.planButton.disabled) return;
    const details: Array<[string, string]> = [
      [t("chDetailTarget"), target.summary],
      [t("chDetailFields"), text],
      [t("chDetailMode"), this.force ? t("chModeForce") : t("chModeChange")],
    ];
    this.host.startWrite({
      spec: { op: "change", dimension: target.dimension, source: target.source, fields: text, force: this.force },
      origin: target.source.kind === "filter" ? "filter" : "selection",
      details,
    });
  }

  /** Number of chunks text helper for the callers (filter result size). */
  static filterSummary(chunks: number): string {
    return fill(t("chTargetFilter"), { chunks: formatInt(chunks) });
  }
}
