// Flow of every world write (delete, change fields, defragment, swap, import): plan (read-only job) -> confirmation
// dialog (summary, backup notice, password, TOTP, countdown) -> write job -> result. The whole flow lives in one modal
// dialog. Server-supplied strings (problems, warnings, details, job messages) are only ever set through textContent.

import { post } from "./api";
import { button, el, field, input, labelled } from "./dom";
import { fill, formatInt } from "./format";
import { errorText, t, type MessageKey } from "./i18n";
import { isActive, parseJob, type Job, type JobsController } from "./jobs";
import {
  formatCountdown,
  parsePlanResult,
  parseScheduledId,
  parseWriteResult,
  planDeadline,
  secondsLeft,
  type PlanResult,
  type WriteResult,
} from "./ops";
import { PLAN_STALE_MARKER } from "./nbt-model";
import { scriptRefusal } from "./scripts";
import { createStepUpPrompt } from "./step-up";
import { buildPlanBody, executeBody, restartSupported, type ExecuteMode, type Operation, type PlanSpec } from "./write-ops";

const TICK_MS = 1000;

type Phase = "planning" | "error" | "nothing" | "confirm" | "writing" | "result" | "scheduled";

/** Where the chunks come from: the map selection, or the result of a filter run. */
export type WriteOrigin = "selection" | "filter";

/** The texts that differ per operation. */
interface OpTexts {
  title: MessageKey;
  titleFilter: MessageKey;
  planning: MessageKey;
  nothingTitle: MessageKey;
  nothingText: MessageKey;
  summary: MessageKey;
  consequences: MessageKey;
  backupWarning: MessageKey;
  confirm: MessageKey;
  writing: MessageKey;
  cancelWrite: MessageKey;
  cancelWriteHint: MessageKey;
  doneTitle: MessageKey;
  doneText: MessageKey;
  doneTextFilter: MessageKey;
  failedTitle: MessageKey;
  partial: MessageKey;
}

/** Plan errors that planning again cannot fix: the request itself has to change. */
const REQUEST_ERRORS: ReadonlySet<string> = new Set(["bad_fields", "bad_import_source", "bad_nbt", "bad_ops_request", "bad_selection", "empty_selection", "nothing_to_change", "writes_blocked", "upload_not_found", "scripts_disabled", "scripts_require_step_up"]);

const TEXTS: Record<Operation, OpTexts> = {
  delete: {
    title: "flowTitle",
    titleFilter: "flowTitleFilter",
    planning: "flowPlanning",
    nothingTitle: "flowNothingTitle",
    nothingText: "flowNothingText",
    summary: "flowSummary",
    consequences: "flowConsequences",
    backupWarning: "flowBackupWarning",
    confirm: "flowConfirm",
    writing: "flowWriting",
    cancelWrite: "flowCancelWrite",
    cancelWriteHint: "flowCancelWriteHint",
    doneTitle: "flowResultDoneTitle",
    doneText: "flowResultDoneText",
    doneTextFilter: "flowResultDoneTextFilter",
    failedTitle: "flowResultFailedTitle",
    partial: "flowPartial",
  },
  change: {
    title: "wfChangeTitle",
    titleFilter: "wfChangeTitleFilter",
    planning: "wfChangePlanning",
    nothingTitle: "wfNothingTitle",
    nothingText: "wfChangeNothing",
    summary: "wfChangeSummary",
    consequences: "wfChangeConsequences",
    backupWarning: "wfBackupWarning",
    confirm: "wfChangeConfirm",
    writing: "wfChangeWriting",
    cancelWrite: "wfCancelWrite",
    cancelWriteHint: "wfCancelWriteHint",
    doneTitle: "wfChangeDoneTitle",
    doneText: "wfChangeDoneText",
    doneTextFilter: "wfChangeDoneText",
    failedTitle: "wfFailedTitle",
    partial: "wfPartial",
  },
  defragment: {
    title: "wfDefragTitle",
    titleFilter: "wfDefragTitle",
    planning: "wfDefragPlanning",
    nothingTitle: "wfNothingTitle",
    nothingText: "wfDefragNothing",
    summary: "wfDefragSummary",
    consequences: "wfDefragConsequences",
    backupWarning: "wfBackupWarning",
    confirm: "wfDefragConfirm",
    writing: "wfDefragWriting",
    cancelWrite: "wfCancelWrite",
    cancelWriteHint: "wfCancelWriteHint",
    doneTitle: "wfDefragDoneTitle",
    doneText: "wfDefragDoneText",
    doneTextFilter: "wfDefragDoneText",
    failedTitle: "wfFailedTitle",
    partial: "wfPartial",
  },
  swap: {
    title: "wfSwapTitle",
    titleFilter: "wfSwapTitle",
    planning: "wfSwapPlanning",
    nothingTitle: "wfNothingTitle",
    nothingText: "wfSwapNothing",
    summary: "wfSwapSummary",
    consequences: "wfSwapConsequences",
    backupWarning: "wfBackupWarning",
    confirm: "wfSwapConfirm",
    writing: "wfSwapWriting",
    cancelWrite: "wfCancelWrite",
    cancelWriteHint: "wfCancelWriteHint",
    doneTitle: "wfSwapDoneTitle",
    doneText: "wfSwapDoneText",
    doneTextFilter: "wfSwapDoneText",
    failedTitle: "wfFailedTitle",
    partial: "wfPartial",
  },
  "edit-chunk": {
    title: "wfEditTitle",
    titleFilter: "wfEditTitle",
    planning: "wfEditPlanning",
    nothingTitle: "wfNothingTitle",
    nothingText: "wfEditNothing",
    summary: "wfEditSummary",
    consequences: "wfEditConsequences",
    backupWarning: "wfBackupWarning",
    confirm: "wfEditConfirm",
    writing: "wfEditWriting",
    cancelWrite: "wfCancelWrite",
    cancelWriteHint: "wfCancelWriteHint",
    doneTitle: "wfEditDoneTitle",
    doneText: "wfEditDoneText",
    doneTextFilter: "wfEditDoneText",
    failedTitle: "wfFailedTitle",
    partial: "wfPartial",
  },
  import: {
    title: "wfImportTitle",
    titleFilter: "wfImportTitle",
    planning: "wfImportPlanning",
    nothingTitle: "wfNothingTitle",
    nothingText: "wfImportNothing",
    summary: "wfImportSummary",
    consequences: "wfImportConsequences",
    backupWarning: "wfBackupWarning",
    confirm: "wfImportConfirm",
    writing: "wfImportWriting",
    cancelWrite: "wfCancelWrite",
    cancelWriteHint: "wfCancelWriteHint",
    doneTitle: "wfImportDoneTitle",
    doneText: "wfImportDoneText",
    doneTextFilter: "wfImportDoneText",
    failedTitle: "wfFailedTitle",
    partial: "wfPartial",
  },
};

/** What to run: the request of the plan step, and rows that echo the client-side options in the confirmation. */
export interface WriteStart {
  spec: PlanSpec;
  origin: WriteOrigin;
  /** Options the server summary does not contain (field text, offsets, chunks to swap ...). */
  details: Array<[string, string]>;
  /**
   * For the chunk editor: called when the plan reports that the chunk changed since it was loaded (or the write found
   * it changed). The flow then refuses to continue and offers to go back to the editor.
   */
  onStale?: () => void;
}

export interface WriteFlowOptions {
  jobs: JobsController;
  /** Whether the current user has a second factor (the TOTP field is only shown then). */
  totpEnabled: boolean;
  /** A write job ended in any state. `completed` is true only for status "completed". */
  onFinished: (operation: Operation, dimension: string, completed: boolean, origin: WriteOrigin) => void;
  /** The server answered writes_blocked; the host should refresh its ops status. */
  onWritesBlocked: () => void;
  /** The flow opened or closed. */
  onActiveChange: () => void;
  /** Whether the server can apply writes at the next server start (GET /api/ops/scheduled said enabled). */
  restartAvailable: () => boolean;
  /** A write was scheduled for the next server start; the host refreshes its list. */
  onScheduled: () => void;
}

interface Live {
  progress: HTMLProgressElement;
  count: HTMLElement;
  message: HTMLElement;
  cancel: HTMLButtonElement;
}

function table(caption: string, rows: Array<[string, string]>): HTMLTableElement {
  const body = el("tbody", {}, ...rows.map(([name, value]) => el("tr", {}, el("th", { text: name, attrs: { scope: "row" } }), el("td", { text: value }))));
  return el("table", { className: "result-table" }, el("caption", { text: caption }), body);
}

export class WriteFlow {
  private dialog: HTMLDialogElement | null = null;
  private body: HTMLElement | null = null;
  private phase: Phase = "planning";
  private dimension = "";
  private origin: WriteOrigin = "selection";
  private spec: PlanSpec | null = null;
  private details: Array<[string, string]> = [];
  private jobId = "";
  private live: Live | null = null;
  private plan: PlanResult | null = null;
  private deadline = 0;
  private tick: number | null = null;
  private onTick: (() => void) | null = null;
  private unsubscribe: (() => void) | null = null;
  private handled = false;
  private submitting = false;
  private onStale: (() => void) | null = null;
  private stale = false;

  constructor(private readonly options: WriteFlowOptions) {}

  private get texts(): OpTexts {
    return TEXTS[this.spec?.op ?? "delete"];
  }

  private get operation(): Operation {
    return this.spec?.op ?? "delete";
  }

  get active(): boolean {
    return this.dialog !== null;
  }

  /** Opens the dialog and starts planning the operation. */
  start(request: WriteStart): void {
    if (this.dialog !== null) return;
    this.spec = request.spec;
    this.dimension = request.spec.dimension;
    this.origin = request.origin;
    this.details = request.details;
    this.onStale = request.onStale ?? null;
    this.stale = false;
    const heading = el("h2", { text: t(request.origin === "filter" ? this.texts.titleFilter : this.texts.title), attrs: { id: "flow-title" } });
    this.body = el("div", { className: "flow-body" });
    const dialog = el("dialog", { className: "dialog flow-dialog", attrs: { "aria-labelledby": "flow-title" } }, heading, this.body);
    dialog.addEventListener("cancel", (e) => {
      e.preventDefault();
      this.escape();
    });
    this.dialog = dialog;
    document.body.append(dialog);
    dialog.showModal();
    this.unsubscribe = this.options.jobs.subscribe(() => this.onJobs());
    this.options.onActiveChange();
    void this.submitPlan();
  }

  dispose(): void {
    this.close();
  }

  // ------------------------------------------------------------------ plumbing

  private close(): void {
    this.stopTick();
    this.unsubscribe?.();
    this.unsubscribe = null;
    const dialog = this.dialog;
    this.dialog = null;
    this.body = null;
    this.live = null;
    this.plan = null;
    this.spec = null;
    this.onStale = null;
    this.stale = false;
    this.submitting = false;
    if (dialog !== null) {
      if (dialog.open) dialog.close();
      dialog.remove();
      this.options.onActiveChange();
    }
  }

  private escape(): void {
    switch (this.phase) {
      case "planning":
        this.cancelPlan();
        break;
      case "writing":
        break; // the write cannot be dismissed, only cancelled with the explicit button
      case "confirm":
        if (!this.submitting) this.close();
        break;
      default:
        this.close();
    }
  }

  private stopTick(): void {
    if (this.tick !== null) window.clearInterval(this.tick);
    this.tick = null;
    this.onTick = null;
  }

  /** Replaces the dialog content. */
  private show(phase: Phase, ...nodes: Node[]): void {
    this.stopTick();
    this.live = null;
    this.phase = phase;
    this.body?.replaceChildren(...nodes);
  }

  private subtitle(text: string, danger = false): HTMLElement {
    return el("h3", { className: danger ? "flow-subtitle flow-danger" : "flow-subtitle", text });
  }

  private focusFirst(selector: string): void {
    this.body?.querySelector<HTMLElement>(selector)?.focus();
  }

  // ------------------------------------------------------------------ planning

  private showPlanning(): void {
    const view = this.liveView(t(this.texts.planning), t("flowPlanningHint"), t("flowCancelPlan"), () => this.cancelPlan(), false);
    this.show("planning", ...view.nodes);
    this.live = view.live;
    this.focusFirst("button");
  }

  private async submitPlan(): Promise<void> {
    this.handled = false;
    this.jobId = "";
    if (this.spec === null) return;
    // The body is built per attempt: a selection is encoded from its current state, a filter result is only an id.
    const built = buildPlanBody(this.spec);
    if (!built.ok) {
      this.showError(t("flowPlanFailedTitle"), built.reason === "too_large" ? t("flowTooLarge") : errorText("bad_ops_request"), false);
      return;
    }
    this.showPlanning();
    const result = await post<unknown>("/api/ops/plan", built.body);
    if (result.ok) {
      const job = parseJob(result.data);
      if (this.dialog === null) {
        // The user cancelled before the job id was known: cancel the job that was created meanwhile.
        if (job !== null) void this.options.jobs.cancel(job.id);
        return;
      }
      const tracked = job === null ? null : this.options.jobs.track(result.data);
      if (tracked === null) {
        this.showError(t("flowPlanFailedTitle"), errorText("generic"), true);
        return;
      }
      this.watch(tracked);
      return;
    }
    if (this.dialog === null) return;
    if (result.error.code === "writes_blocked") this.options.onWritesBlocked();
    const code = result.error.code;
    // Scripts need a recent password confirmation: ask for it here and plan again.
    if (scriptRefusal(code) === "step-up") {
      this.showStepUp();
      return;
    }
    // A filter result that is gone cannot be planned again; the filter has to run again.
    const text = code === "bad_selection" && this.origin === "filter" ? t("flowFilterResultGone") : errorText(code);
    this.showError(t("flowPlanFailedTitle"), text, !REQUEST_ERRORS.has(code));
  }

  /** Scripts in the request: confirm the password (the warning is part of the prompt), then plan again. */
  private showStepUp(): void {
    const prompt = createStepUpPrompt({ totpEnabled: this.options.totpEnabled, confirmLabel: t("stepUpConfirmReplan"), onDone: () => void this.submitPlan() });
    this.show("error", this.subtitle(errorText("scripts_require_step_up")), prompt.element, el("div", { className: "button-row" }, button(t("flowClose"), () => this.close())));
    prompt.focus();
  }

  private cancelPlan(): void {
    if (this.jobId === "") {
      this.close();
      return;
    }
    const live = this.live;
    if (live !== null) live.cancel.disabled = true;
    void this.options.jobs.cancel(this.jobId);
  }

  private showError(title: string, text: string, canReplan: boolean): void {
    const buttons = el("div", { className: "button-row" });
    if (canReplan) buttons.append(button(t("flowReplan"), () => void this.submitPlan()));
    buttons.append(button(t("flowClose"), () => this.close()));
    this.show("error", this.subtitle(title, true), el("p", { className: "error", text, attrs: { role: "alert" } }), buttons);
    this.focusFirst("button");
  }

  // ------------------------------------------------------------------ job watching

  private watch(job: Job): void {
    this.jobId = job.id;
    this.handled = false;
    this.applyJob(job);
  }

  private onJobs(): void {
    if (this.dialog === null || this.jobId === "") return;
    const job = this.options.jobs.jobs.find((j) => j.id === this.jobId);
    if (job !== undefined) this.applyJob(job);
  }

  private applyJob(job: Job): void {
    const live = this.live;
    if (live !== null) {
      if (job.total > 0) {
        live.progress.max = job.total;
        live.progress.value = Math.min(job.done, job.total);
        live.count.textContent = this.phase === "writing" ? fill(t("flowRegionsProgress"), { done: formatInt(job.done), total: formatInt(job.total) }) : formatInt(job.done) + " / " + formatInt(job.total);
      } else {
        live.progress.removeAttribute("value");
        live.count.textContent = "";
      }
      live.message.textContent = job.message;
      live.cancel.disabled = job.state === "cancelling";
    }
    if (isActive(job) || this.handled) return;
    this.handled = true;
    if (this.phase === "planning") this.planFinished(job);
    else if (this.phase === "writing") this.writeFinished(job);
  }

  /** Progress view shared by planning and writing. Returns the nodes of the view and registers `live`. */
  private liveView(title: string, hint: string, cancelLabel: string, onCancel: () => void, danger: boolean, cancelHint = ""): { nodes: Node[]; live: Live } {
    const progress = el("progress", { attrs: { max: "1", "aria-label": t("jobProgress") } });
    const count = el("span", { className: "job-progress-text" });
    const message = el("p", { className: "job-message", attrs: { role: "status", "aria-live": "polite" } });
    const cancel = button(cancelLabel, onCancel);
    const nodes: Node[] = [
      this.subtitle(title, danger),
      el("p", { className: "hint", text: hint }),
      el("div", { className: "job-progress" }, progress, count),
      message,
      el("div", { className: "button-row" }, cancel),
    ];
    if (cancelHint !== "") nodes.push(el("p", { className: "hint", text: cancelHint }));
    return { nodes, live: { progress, count, message, cancel } };
  }

  // ------------------------------------------------------------------ plan result

  private planFinished(job: Job): void {
    if (job.state === "cancelled") {
      this.close();
      return;
    }
    if (job.state === "failed") {
      this.showError(t("flowPlanFailedTitle"), job.message !== "" ? job.message : errorText("generic"), true);
      return;
    }
    const plan = parsePlanResult(job.rawResult);
    if (plan === null) {
      this.showError(t("flowPlanFailedTitle"), errorText("generic"), true);
      return;
    }
    // The server flags a stale chunk; the text match is the fallback for servers that do not send the flag.
    this.stale = this.onStale !== null && (plan.stale || plan.problems.some((p) => p.includes(PLAN_STALE_MARKER)));
    if (plan.planId === "") {
      this.showNothing(plan);
      return;
    }
    this.plan = plan;
    this.deadline = planDeadline(performance.now(), plan.expiresInSeconds);
    this.showConfirm(plan);
  }

  /** Skipped regions, problems and warnings of a plan. The server lists only the first of each. */
  private problemList(plan: PlanResult): Node[] {
    const nodes: Node[] = [];
    if (plan.skippedRegions > 0) {
      nodes.push(el("p", { className: "flow-warning-text", text: fill(t("flowSkipped") + ": {n}. ", { n: formatInt(plan.skippedRegions) }) + t("flowSkippedText") }));
    }
    const list = (summary: string, hint: string, items: string[], total: number): Node => {
      const children: Node[] = [el("summary", { text: summary + " (" + formatInt(total) + ")" })];
      if (hint !== "") children.push(el("p", { className: "hint", text: hint }));
      children.push(el("ul", { className: "flow-problems" }, ...items.map((p) => el("li", { text: p }))));
      if (total > items.length) children.push(el("p", { className: "hint", text: fill(t("flowListTruncated"), { shown: formatInt(items.length), total: formatInt(total) }) }));
      return el("details", { attrs: { open: "" } }, ...children);
    };
    if (this.stale) nodes.push(this.staleNotice());
    if (plan.problems.length > 0) nodes.push(list(t("flowProblems"), "", plan.problems, plan.problemCount));
    if (plan.warnings.length > 0) nodes.push(list(t("flowWarnings"), t("flowWarningsHint"), plan.warnings, plan.warningCount));
    return nodes;
  }

  /** Notice and way back to the chunk editor when the chunk changed since it was loaded. */
  private staleNotice(): Node {
    return el(
      "div",
      { className: "flow-backup flow-strong", attrs: { role: "alert" } },
      el("p", { text: t("wfEditStale") }),
      el("div", { className: "button-row" }, button(t("wfEditBack"), () => this.backToEditor())),
    );
  }

  private backToEditor(): void {
    const callback = this.onStale;
    this.close();
    callback?.();
  }

  private showNothing(plan: PlanResult): void {
    this.show(
      "nothing",
      this.subtitle(t(this.texts.nothingTitle)),
      el("p", { text: t(this.texts.nothingText) }),
      ...this.problemList(plan),
      el("div", { className: "button-row" }, button(t("flowClose"), () => this.close())),
    );
    this.focusFirst("button");
  }

  // ------------------------------------------------------------------ confirmation

  private showConfirm(plan: PlanResult): void {
    const rows: Array<[string, string]> = [[t("resultDimension"), plan.dimension !== "" ? plan.dimension : this.dimension], ...this.details];
    rows.push([t("resultRegions"), formatInt(plan.regions)]);
    rows.push([this.operation === "delete" ? t("resultChunks") : t("wfChunksAffected"), formatInt(plan.chunks)]);
    if (this.operation === "delete") {
      rows.push([t("flowEntityChunks"), formatInt(plan.entityChunks)]);
      rows.push([t("flowPoiChunks"), formatInt(plan.poiChunks)]);
    }
    rows.push([t("flowFilesDeleted"), formatInt(plan.filesDeleted)]);
    rows.push([t("flowFilesRewritten"), formatInt(plan.filesRewritten)]);
    rows.push([t("flowSkipped"), formatInt(plan.skippedRegions)]);
    rows.push([t("flowProblems"), formatInt(plan.problemCount)]);
    if (this.operation !== "delete") rows.push([t("flowWarnings"), formatInt(plan.warningCount)]);
    const summary = table(t(this.texts.summary), rows);

    // When to run: now (maintenance mode) or at the next server start (only if the server supports it for this plan).
    let mode: ExecuteMode = "now";
    const restartOffered = this.options.restartAvailable();
    const restartPossible = restartOffered && this.spec !== null && restartSupported(this.spec);
    const nowChoice = el("input", { attrs: { type: "radio", name: "run-mode", value: "now" } });
    nowChoice.checked = true;
    const laterChoice = el("input", { attrs: { type: "radio", name: "run-mode", value: "restart" } });
    laterChoice.disabled = !restartPossible;
    const consequences = el("p", { className: "flow-consequences", text: t(this.texts.consequences) });
    const modeBox = el(
      "fieldset",
      { className: "flow-mode" },
      el("legend", { className: "flow-subtitle", text: t("runModeTitle") }),
      labelled(t("runModeNow"), nowChoice, "check"),
      labelled(t("runModeRestart"), laterChoice, "check"),
    );
    if (restartOffered && !restartPossible) modeBox.append(el("p", { className: "hint", text: t("runModeRestartUnsupported") }));
    const chooseMode = (next: ExecuteMode): void => {
      mode = next;
      consequences.textContent = t(next === "restart" ? "runRestartConsequences" : this.texts.consequences);
    };

    const backup = el("input", { attrs: { type: "checkbox", name: "backup-confirmed" } });
    const password = input("password", "password", "current-password", { required: "", maxlength: "1024" });
    const totp = this.options.totpEnabled
      ? input("text", "totp", "one-time-code", { inputmode: "numeric", pattern: "[0-9]{6}", maxlength: "6", required: "" })
      : null;
    const expiry = el("p", { className: "flow-expiry", attrs: { role: "timer" } });
    const errorLine = el("p", { className: "error", attrs: { role: "alert" } });
    const confirm = button(t(this.texts.confirm), () => undefined, { type: "submit", class: "danger" });
    const confirmLabel = (): string => t(mode === "restart" ? "runRestartConfirm" : this.texts.confirm);
    const cancel = button(t("cancel"), () => this.close());
    const replan = button(t("flowReplan"), () => void this.submitPlan());
    replan.hidden = true;

    let errorBase = "";
    let retryUntil = 0;
    const refresh = (): void => {
      const left = secondsLeft(this.deadline, performance.now());
      const expired = left <= 0;
      const now = performance.now();
      const waiting = retryUntil > now;
      expiry.textContent = expired ? t("flowExpired") : fill(t("flowExpiresIn"), { time: formatCountdown(left) });
      expiry.className = expired ? "flow-expiry error" : "flow-expiry";
      errorLine.textContent = waiting ? errorBase + " " + fill(t("flowRetryIn"), { seconds: Math.ceil((retryUntil - now) / 1000) }) : errorBase;
      const complete = !this.stale && backup.checked && password.value !== "" && (totp === null || /^[0-9]{6}$/.test(totp.value.trim()));
      confirm.disabled = this.submitting || expired || waiting || !complete;
      backup.disabled = this.submitting || expired;
      nowChoice.disabled = this.submitting || expired;
      laterChoice.disabled = !restartPossible || this.submitting || expired;
      confirm.textContent = confirmLabel();
      password.disabled = this.submitting || expired;
      if (totp !== null) totp.disabled = this.submitting || expired;
      cancel.disabled = this.submitting;
      replan.hidden = !expired;
      if (expired) password.value = "";
    };
    for (const control of [backup, password, ...(totp === null ? [] : [totp])]) {
      control.addEventListener("input", refresh);
      control.addEventListener("change", refresh);
    }
    for (const choice of [nowChoice, laterChoice]) {
      choice.addEventListener("change", () => {
        if (choice.checked) chooseMode(choice === laterChoice ? "restart" : "now");
        refresh();
      });
    }

    const form = el(
      "form",
      { className: "flow-form", attrs: { autocomplete: "off" } },
      ...(restartOffered ? [modeBox] : []),
      el("div", { className: "flow-backup", attrs: { role: "group", "aria-labelledby": "flow-backup-title" } },
        el("strong", { text: t("flowBackupTitle"), attrs: { id: "flow-backup-title" } }),
        el("p", { text: t(this.texts.backupWarning) }),
        labelled(t("flowBackupConfirm"), backup, "check"),
      ),
      el("p", { className: "hint", text: t("flowPasswordHint") }),
      field(t("password"), password),
      ...(totp === null ? [] : [field(t("flowTotp"), totp)]),
      expiry,
      errorLine,
      el("div", { className: "button-row" }, confirm, cancel, replan),
    );
    form.addEventListener("submit", (event) => {
      event.preventDefault();
      if (confirm.disabled || this.plan === null) return;
      const planId = this.plan.planId;
      const pw = password.value;
      const code = totp === null ? "" : totp.value.trim();
      // Clear the secrets right away; they are never kept longer than the request needs.
      password.value = "";
      if (totp !== null) totp.value = "";
      this.submitting = true;
      errorBase = "";
      refresh();
      void this.execute(planId, pw, code, mode).then((outcome) => {
        this.submitting = false;
        if (this.dialog === null || this.phase !== "confirm") return;
        if (outcome.retryAfterSeconds > 0) retryUntil = performance.now() + outcome.retryAfterSeconds * 1000;
        errorBase = outcome.error;
        refresh();
        password.focus();
      });
    });

    this.show(
      "confirm",
      this.subtitle(t(this.texts.confirm), true),
      summary,
      ...this.problemList(plan),
      consequences,
      form,
    );
    this.onTick = refresh;
    this.tick = window.setInterval(() => this.onTick?.(), TICK_MS);
    refresh();
    this.focusFirst('input[type="checkbox"]');
  }

  /** Sends the execute request. Resolves with an error text if the dialog stays in the confirmation phase. */
  private async execute(planId: string, password: string, totp: string, mode: ExecuteMode): Promise<{ error: string; retryAfterSeconds: number }> {
    const result = await post<unknown>("/api/ops/execute", executeBody(planId, password, totp, mode));
    if (this.dialog === null) return { error: "", retryAfterSeconds: 0 };
    if (result.ok && mode === "restart") {
      // A scheduled write is not a job: there is nothing to watch, and the world was not touched.
      const scheduledId = parseScheduledId(result.data);
      if (scheduledId === null) return { error: errorText("generic"), retryAfterSeconds: 0 };
      this.options.onScheduled();
      this.showScheduled();
      return { error: "", retryAfterSeconds: 0 };
    }
    if (result.ok) {
      const job = parseJob(result.data) === null ? null : this.options.jobs.track(result.data);
      if (job === null) return { error: errorText("generic"), retryAfterSeconds: 0 };
      this.showWriting(job);
      return { error: "", retryAfterSeconds: 0 };
    }
    const code = result.error.code;
    if (code === "plan_not_found") {
      this.showPlanGone();
      return { error: "", retryAfterSeconds: 0 };
    }
    // restart_not_supported / too_many_scheduled are checked before the plan is used: the plan stays valid and the
    // error is shown in the confirmation, where "run now" is still possible.
    if (code === "writes_blocked") this.options.onWritesBlocked();
    return { error: errorText(code), retryAfterSeconds: code === "rate_limited" ? Math.max(1, result.error.retryAfterSeconds) : 0 };
  }

  private showPlanGone(): void {
    this.show(
      "error",
      this.subtitle(t("flowPlanFailedTitle"), true),
      el("p", { className: "error", text: t("flowPlanGone"), attrs: { role: "alert" } }),
      el("div", { className: "button-row" }, button(t("flowReplan"), () => void this.submitPlan()), button(t("flowClose"), () => this.close())),
    );
    this.focusFirst("button");
  }

  /** The write waits for the next server start. */
  private showScheduled(): void {
    this.show(
      "scheduled",
      this.subtitle(t("runScheduledTitle")),
      el("p", { className: "flow-ok", text: t("runScheduledText") }),
      el("p", { className: "hint", text: t("runScheduledHint") }),
      el("div", { className: "button-row" }, button(t("flowClose"), () => this.close())),
    );
    this.focusFirst("button");
  }

  // ------------------------------------------------------------------ writing

  private showWriting(job: Job): void {
    const view = this.liveView(t(this.texts.writing), t("flowWritingHint"), t(this.texts.cancelWrite), () => this.cancelWrite(), true, t(this.texts.cancelWriteHint));
    this.show("writing", ...view.nodes);
    this.live = view.live;
    this.watch(job);
    this.focusFirst("button");
  }

  private cancelWrite(): void {
    const live = this.live;
    if (live !== null) live.cancel.disabled = true;
    if (this.jobId !== "") void this.options.jobs.cancel(this.jobId);
  }

  private writeFinished(job: Job): void {
    const result = parseWriteResult(job.rawResult);
    this.options.onFinished(this.operation, this.dimension, result !== null && result.status === "completed", this.origin);
    this.showResult(job, result);
  }

  // ------------------------------------------------------------------ result

  private resultChunks(result: WriteResult): number {
    return this.operation === "delete" ? result.chunksDeleted : result.chunksAffected;
  }

  private showResult(job: Job, result: WriteResult | null): void {
    const nodes: Node[] = [];
    let canReplan = false;
    // The write result decides; the job state only matters if there is none (a late cancel still yields "completed").
    const status = result === null ? "unknown" : result.status;
    const unchanged = result !== null && result.worldUnchanged;
    let title: string;
    let danger = true;
    switch (status) {
      case "completed":
        title = t(this.texts.doneTitle);
        danger = false;
        nodes.push(el("p", { className: "flow-ok", text: t(this.origin === "filter" ? this.texts.doneTextFilter : this.texts.doneText) }));
        break;
      case "changed_since_plan":
        title = t("flowResultChangedTitle");
        canReplan = this.onStale === null;
        nodes.push(el("p", { text: t("flowResultChangedText") }));
        if (this.onStale !== null) nodes.push(this.staleNotice());
        break;
      case "cancelled":
        title = t("flowResultCancelledTitle");
        danger = false;
        nodes.push(el("p", { text: t("flowResultCancelledText") }));
        break;
      case "aborted":
        title = t("flowResultAbortedTitle");
        nodes.push(el("p", { text: t("flowResultCancelledText") }));
        break;
      case "not_started":
        title = t("flowResultNotRunTitle");
        break;
      case "failed":
        title = t(this.texts.failedTitle);
        break;
      default:
        title = t("flowResultUnknownTitle");
    }
    if (status !== "completed") {
      if (unchanged) {
        nodes.push(el("p", { className: "flow-ok", text: t("flowUnchanged") }));
      } else if (result !== null && result.regionsDone > 0) {
        nodes.push(el("p", { className: "flow-warning-text", text: fill(t(this.texts.partial), { done: formatInt(result.regionsDone), total: formatInt(result.regionsPlanned), chunks: formatInt(this.resultChunks(result)) }) }));
      }
      // A failure (or an outcome that is not known) with a possibly changed world needs a strong hint.
      if (!unchanged && (status === "failed" || status === "unknown" || status === "not_started")) {
        nodes.push(el("p", { className: "flow-backup flow-strong", text: t("flowChangedWarning"), attrs: { role: "alert" } }));
      }
    }
    if (result !== null && result.detail !== "") nodes.push(el("p", { text: t("flowDetail") + ": " + result.detail }));
    if (status !== "completed" && job.message !== "" && (result === null || job.message !== result.detail)) {
      nodes.push(el("p", { className: "hint", text: t("flowJobMessage") + ": " + job.message }));
    }
    if (result !== null) {
      nodes.push(
        table(t("flowResultSummary"), [
          [t("flowRegionsDone"), formatInt(result.regionsDone) + " / " + formatInt(result.regionsPlanned)],
          [this.operation === "delete" ? t("flowChunksDeleted") : t("wfChunksAffected"), formatInt(this.resultChunks(result))],
        ]),
      );
    }
    const buttons = el("div", { className: "button-row" });
    if (canReplan) buttons.append(button(t("flowReplan"), () => void this.submitPlan()));
    buttons.append(button(t("flowClose"), () => this.close()));
    this.show("result", this.subtitle(title, danger), ...nodes, buttons);
    this.focusFirst("button");
  }
}
