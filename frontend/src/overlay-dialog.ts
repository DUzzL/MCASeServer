// "Edit overlays" dialog (MCA Selector: Overlays bearbeiten, Ctrl+H): the list of overlay definitions with type, bounds,
// hues (colour pickers with a gradient preview), data, add / duplicate / delete, which one is shown on the map, and
// import / export in the format of MCA Selector's overlays.json. Texts typed by the user are only set through
// textContent or input values.

import { button, el, labelled } from "./dom";
import { fill, formatInt } from "./format";
import { t, type MessageKey } from "./i18n";
import {
  MAX_JSON_CHARS,
  MAX_OVERLAYS,
  OVERLAY_TYPES,
  hexToHue,
  hsbToRgb,
  parseOverlaysJson,
  rgbToHex,
  roundHue,
  typeInfo,
  writeOverlaysJson,
  type ImportEntryProblem,
  type ImportError,
  type ImportWarning,
  type OverlayDef,
} from "./overlay-model";
import type { OverlayStore } from "./overlay-store";
import { defErrorText, drawGradient, gradientCanvas, overlayLabel } from "./overlay-ui";

export interface OverlayDialogHost {
  store: OverlayStore;
  /** The dialog opened or closed. */
  onActiveChange: () => void;
  /** Offers a generated file for download. */
  saveFile: (blob: Blob, name: string) => void;
}

const COMMIT_DELAY_MS = 350;

const TYPE_HINTS: Record<string, MessageKey> = {
  INHABITED_TIME: "ovHintTime",
  LAST_UPDATE: "ovHintTime",
  TIMESTAMP: "ovHintDate",
  BLOCK_AMOUNT: "ovHintBlocks",
  PATH: "ovHintPath",
};

const PROBLEM_KEYS: Record<ImportEntryProblem, MessageKey> = {
  not_object: "ovImpNotObject",
  type_missing: "ovImpTypeMissing",
  type_invalid: "ovImpTypeInvalid",
  member_string: "ovImpMemberString",
  member_bool: "ovImpMemberBool",
  member_int: "ovImpMemberInt",
  member_number: "ovImpMemberNumber",
  member_array: "ovImpMemberArray",
  member_strings: "ovImpMemberStrings",
  text_too_long: "ovImpTextLong",
  too_many_values: "ovImpTooManyValues",
  data_invalid: "ovImpDataInvalid",
};

function importErrorText(error: ImportError): string {
  switch (error.code) {
    case "too_large":
      return t("ovImpTooLarge");
    case "invalid_json":
      return t("ovImpInvalidJson");
    case "not_array":
      return t("ovImpNotArray");
    case "too_many":
      return fill(t("ovImpTooMany"), { max: MAX_OVERLAYS });
    case "entry": {
      const member = error.member === undefined ? "" : ' "' + error.member + '"';
      const detail = error.detail === undefined || error.detail === "" ? "" : " (" + error.detail + ")";
      return fill(t("ovImpEntry"), { entry: error.entry }) + " " + t(PROBLEM_KEYS[error.problem]) + member + detail;
    }
  }
}

function warningText(warning: ImportWarning): string {
  return fill(t("ovImpScriptSkipped"), { entry: warning.entry });
}

interface RowView {
  id: string;
  element: HTMLElement;
  refresh: () => void;
}

export class OverlayDialog {
  private dialog: HTMLDialogElement | null = null;
  private list: HTMLElement | null = null;
  private radioNone: HTMLInputElement | null = null;
  private messages: HTMLElement | null = null;
  private choice: HTMLElement | null = null;
  private rows = new Map<string, RowView>();
  private unsubscribe: (() => void) | null = null;
  /** Debounced edits that have not been stored yet. */
  private readonly pendingCommits = new Set<() => void>();
  private pending: { overlays: OverlayDef[]; warnings: ImportWarning[] } | null = null;

  constructor(private readonly host: OverlayDialogHost) {}

  get active(): boolean {
    return this.dialog !== null;
  }

  open(): void {
    if (this.dialog !== null) return;
    const heading = el("h2", { text: t("ovTitle"), attrs: { id: "overlay-title" } });
    this.radioNone = el("input", { attrs: { type: "radio", name: "overlay-active", value: "" } });
    this.radioNone.addEventListener("change", () => {
      if (this.radioNone?.checked === true) this.host.store.setActive(null);
    });
    const none = el("label", { className: "overlay-none" }, this.radioNone, el("span", { text: t("ovNone") }));
    this.list = el("ul", { className: "overlay-list" });
    this.messages = el("div", { className: "overlay-messages", attrs: { role: "status", "aria-live": "polite" } });
    this.choice = el("div", { className: "overlay-choice" });
    this.choice.hidden = true;

    const typeSelect = el("select", { attrs: { name: "new-type" } });
    for (const type of OVERLAY_TYPES) typeSelect.append(el("option", { text: type.display, attrs: { value: type.name } }));
    const add = button(t("ovAdd"), () => {
      const created = this.host.store.add(typeSelect.value as OverlayDef["type"]);
      if (created === null) {
        this.say(fill(t("ovTooMany"), { max: MAX_OVERLAYS }), true);
        return;
      }
      this.say("", false);
      this.renderList();
      this.rows.get(created.id)?.element.querySelector<HTMLElement>('[data-field="rawMin"]')?.focus();
    });
    const fileInput = el("input", { className: "visually-hidden", attrs: { type: "file", accept: ".json,application/json", tabindex: "-1", "aria-label": t("ovImport") } });
    fileInput.addEventListener("change", () => {
      const file = fileInput.files?.[0];
      fileInput.value = "";
      if (file !== undefined) void this.importFile(file);
    });
    const importButton = button(t("ovImport"), () => fileInput.click(), { title: t("ovImportHint") });
    const exportButton = button(t("ovExport"), () => this.exportFile(), { title: t("ovExportHint") });
    const close = button(t("flowClose"), () => this.close());

    const dialog = el(
      "dialog",
      { className: "dialog flow-dialog overlay-dialog", attrs: { "aria-labelledby": "overlay-title" } },
      heading,
      el("p", { className: "hint", text: t("ovIntro") }),
      none,
      this.list,
      el("div", { className: "overlay-add" }, labelled(t("ovNewType"), typeSelect), add),
      el("div", { className: "button-row" }, importButton, exportButton, fileInput),
      el("p", { className: "hint", text: t("ovZoneHint") }),
      this.choice,
      this.messages,
      el("div", { className: "button-row" }, close),
    );
    dialog.addEventListener("cancel", (e) => {
      e.preventDefault();
      this.close();
    });
    this.dialog = dialog;
    document.body.append(dialog);
    dialog.showModal();
    this.renderList();
    this.unsubscribe = this.host.store.subscribe(() => this.syncActive());
    this.host.onActiveChange();
    (this.list.querySelector<HTMLElement>("input, select") ?? close).focus();
  }

  close(): void {
    this.flush();
    this.unsubscribe?.();
    this.unsubscribe = null;
    const dialog = this.dialog;
    this.dialog = null;
    this.list = null;
    this.radioNone = null;
    this.messages = null;
    this.choice = null;
    this.pending = null;
    this.rows.clear();
    if (dialog !== null) {
      if (dialog.open) dialog.close();
      dialog.remove();
      this.host.onActiveChange();
    }
  }

  dispose(): void {
    this.close();
  }

  // ------------------------------------------------------------------ list

  private say(text: string, isError: boolean, lines: string[] = []): void {
    const node = this.messages;
    if (node === null) return;
    node.replaceChildren();
    if (text !== "") node.append(el("p", { className: isError ? "error" : "hint", text, attrs: isError ? { role: "alert" } : {} }));
    if (lines.length > 0) node.append(el("ul", { className: "flow-problems" }, ...lines.map((line) => el("li", { text: line }))));
  }

  /** Runs pending debounced edits now, so that nothing typed is lost when the dialog closes. */
  private flush(): void {
    for (const commit of [...this.pendingCommits]) commit();
    this.pendingCommits.clear();
  }

  private renderList(): void {
    const list = this.list;
    if (list === null) return;
    this.rows.clear();
    list.replaceChildren();
    const defs = this.host.store.list();
    if (defs.length === 0) list.append(el("li", { className: "hint", text: t("ovEmpty") }));
    for (const def of defs) {
      const row = this.buildRow(def.id);
      this.rows.set(def.id, row);
      list.append(row.element);
    }
    this.syncActive();
  }

  /** Radio buttons follow the store (N and O change the active overlay while the dialog is open). */
  private syncActive(): void {
    const active = this.host.store.active();
    if (this.radioNone !== null) this.radioNone.checked = active === null;
    for (const row of this.rows.values()) row.refresh();
  }

  private buildRow(id: string): RowView {
    const store = this.host.store;
    const current = (): OverlayDef => store.get(id) ?? { id, type: "DATA_VERSION", active: false, rawMin: "", rawMax: "", minHue: 0, maxHue: 0, rawData: "" };
    const def = current();
    const info = typeInfo(def.type);

    const radio = el("input", { attrs: { type: "radio", name: "overlay-active", value: id } });
    radio.addEventListener("change", () => {
      if (radio.checked) store.setActive(id);
    });
    const title = el("strong", { className: "overlay-item-title" });
    const duplicate = button(t("ovDuplicate"), () => {
      const copy = store.duplicate(id);
      if (copy === null) {
        this.say(fill(t("ovTooMany"), { max: MAX_OVERLAYS }), true);
        return;
      }
      this.say("", false);
      this.renderList();
    });
    const remove = button(t("ovDelete"), () => {
      store.remove(id);
      this.renderList();
    });

    const type = el("select", { attrs: { name: "type", "data-field": "type" } });
    for (const option of OVERLAY_TYPES) type.append(el("option", { text: option.display, attrs: { value: option.name } }));
    type.value = def.type;
    type.addEventListener("change", () => {
      store.update(id, { type: type.value as OverlayDef["type"] });
      this.renderList();
      this.rows.get(id)?.element.querySelector<HTMLElement>('[data-field="type"]')?.focus();
    });

    const textInput = (field: "rawMin" | "rawMax" | "rawData", maxLength: number): HTMLInputElement => {
      const input = el("input", { attrs: { type: "text", name: field, autocomplete: "off", spellcheck: "false", maxlength: String(maxLength), "data-field": field } });
      input.value = def[field];
      let timer: number | null = null;
      const commit = (): void => {
        if (timer !== null) {
          window.clearTimeout(timer);
          timer = null;
        }
        this.pendingCommits.delete(commit);
        if (store.get(id) === undefined) return;
        store.update(id, { [field]: input.value });
        this.rows.get(id)?.refresh();
      };
      input.addEventListener("input", () => {
        if (timer !== null) window.clearTimeout(timer);
        timer = window.setTimeout(commit, COMMIT_DELAY_MS);
        this.pendingCommits.add(commit);
      });
      input.addEventListener("change", commit);
      return input;
    };
    const minInput = textInput("rawMin", 256);
    const maxInput = textInput("rawMax", 256);
    const dataInput = info.data === "none" ? null : textInput("rawData", 4096);

    const hueInput = (field: "minHue" | "maxHue"): HTMLInputElement => {
      const input = el("input", { attrs: { type: "color", name: field, "data-field": field } });
      input.value = rgbToHex(hsbToRgb(def[field]));
      input.addEventListener("input", () => {
        const hue = hexToHue(input.value);
        if (hue === null || store.get(id) === undefined) return;
        store.update(id, { [field]: roundHue(hue) });
        this.rows.get(id)?.refresh();
      });
      return input;
    };
    const minHue = hueInput("minHue");
    const maxHue = hueInput("maxHue");
    const preview = gradientCanvas(256, 14, "overlay-gradient");
    const errors = el("ul", { className: "overlay-errors error", attrs: { "aria-live": "polite" } });

    const minField = labelled(t("ovMin"), minInput);
    const maxField = labelled(t("ovMax"), maxInput);
    const fields: Node[] = [labelled(t("ovType"), type), minField, maxField];
    if (dataInput !== null) fields.push(labelled(info.data === "blocks" ? t("ovBlocks") : t("ovPath"), dataInput));
    const hintKey = TYPE_HINTS[def.type];
    const hint = hintKey === undefined ? null : el("p", { className: "hint overlay-hint", text: t(hintKey) });
    const colours = el(
      "div",
      { className: "overlay-colours" },
      labelled(t("ovColourMin"), minHue),
      preview,
      labelled(t("ovColourMax"), maxHue),
    );

    const element = el(
      "li",
      { className: "overlay-item" },
      el("div", { className: "overlay-item-head" }, el("label", { className: "overlay-pick" }, radio, title), el("span", { className: "overlay-item-actions" }, duplicate, remove)),
      el("div", { className: "overlay-fields" }, ...fields),
      ...(hint === null ? [] : [hint]),
      colours,
      errors,
    );

    const refresh = (): void => {
      const now = current();
      const validation = store.validate(now);
      title.textContent = overlayLabel(now);
      radio.checked = now.active;
      radio.disabled = !validation.ok;
      radio.title = validation.ok ? "" : t("ovInvalidNoShow");
      radio.setAttribute("aria-label", t("ovShowOnMap") + ": " + overlayLabel(now));
      drawGradient(preview, now.minHue, now.maxHue);
      preview.setAttribute("aria-label", t("ovGradient"));
      errors.replaceChildren();
      const bad = new Set<string>();
      if (!validation.ok) {
        for (const error of validation.errors) {
          errors.append(el("li", { text: defErrorText(error) }));
          bad.add(error.field);
        }
      }
      minInput.setAttribute("aria-invalid", String(bad.has("min")));
      maxInput.setAttribute("aria-invalid", String(bad.has("max")));
      dataInput?.setAttribute("aria-invalid", String(bad.has("data")));
      element.classList.toggle("overlay-invalid", !validation.ok);
    };
    const view: RowView = { id, element, refresh };
    refresh();
    return view;
  }

  // ------------------------------------------------------------------ import and export

  private exportFile(): void {
    const defs = this.host.store.list();
    if (defs.length === 0) {
      this.say(t("ovNothingToExport"), true);
      return;
    }
    const text = writeOverlaysJson(defs, this.host.store.epoch);
    this.host.saveFile(new Blob([text], { type: "application/json;charset=utf-8" }), "overlays.json");
    this.say(fill(t("ovExported"), { n: formatInt(defs.length) }), false);
  }

  private async importFile(file: File): Promise<void> {
    this.say("", false);
    this.hideChoice();
    if (file.size > MAX_JSON_CHARS * 4) {
      this.say(t("ovImpTooLarge"), true);
      return;
    }
    let text: string;
    try {
      text = await file.text();
    } catch {
      this.say(t("ovImpReadFailed"), true);
      return;
    }
    if (this.dialog === null) return;
    const result = parseOverlaysJson(text, this.host.store.epoch);
    if (!result.ok) {
      this.say(importErrorText(result.error), true);
      return;
    }
    const warnings = result.warnings.map(warningText);
    if (result.overlays.length === 0) {
      this.say(t("ovImpNone"), false, warnings);
      return;
    }
    if (this.host.store.size === 0) {
      this.applyImport(result.overlays, "replace", warnings);
      return;
    }
    this.pending = { overlays: result.overlays, warnings: result.warnings };
    const count = formatInt(result.overlays.length);
    this.choice?.replaceChildren(
      el("p", { text: fill(t("ovImpChoice"), { n: count }) }),
      el(
        "div",
        { className: "button-row" },
        button(t("ovImpReplace"), () => this.confirmImport("replace")),
        button(t("ovImpAppend"), () => this.confirmImport("append")),
        button(t("cancel"), () => {
          this.pending = null;
          this.hideChoice();
        }),
      ),
    );
    if (this.choice !== null) this.choice.hidden = false;
    this.choice?.querySelector<HTMLElement>("button")?.focus();
    if (warnings.length > 0) this.say("", false, warnings);
  }

  private hideChoice(): void {
    if (this.choice === null) return;
    this.choice.hidden = true;
    this.choice.replaceChildren();
  }

  private confirmImport(mode: "replace" | "append"): void {
    const pending = this.pending;
    this.pending = null;
    this.hideChoice();
    if (pending === null) return;
    this.applyImport(pending.overlays, mode, pending.warnings.map(warningText));
  }

  private applyImport(overlays: OverlayDef[], mode: "replace" | "append", warnings: string[]): void {
    const store = this.host.store;
    if (mode === "replace") store.replaceAll(overlays);
    else if (!store.append(overlays)) {
      this.say(fill(t("ovTooMany"), { max: MAX_OVERLAYS }), true);
      return;
    }
    this.renderList();
    this.say(fill(t("ovImported"), { n: formatInt(overlays.length) }), false, warnings);
  }
}
