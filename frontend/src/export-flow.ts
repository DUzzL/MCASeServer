// "Export selected chunks" flow: export job (read only, builds a ZIP on the server) -> summary with a download link. One
// modal dialog. Server supplied strings (problems, messages) are only ever set through textContent.

import { post, resourceUrl } from "./api";
import { button, el } from "./dom";
import { fill, formatBytes, formatInt, formatTime } from "./format";
import { errorText, t } from "./i18n";
import { createLiveProgress, watchJob, type LiveProgress } from "./job-watch";
import type { Job, JobsController } from "./jobs";
import { parseExportResult, type ExportResult } from "./ops";
import { selectionFields, type SelectionSource } from "./write-ops";

export interface ExportFlowOptions {
  jobs: JobsController;
  /** The flow opened or closed. */
  onActiveChange: () => void;
}

type Phase = "running" | "error" | "result";

function table(caption: string, rows: Array<[string, string]>): HTMLTableElement {
  const body = el("tbody", {}, ...rows.map(([name, value]) => el("tr", {}, el("th", { text: name, attrs: { scope: "row" } }), el("td", { text: value }))));
  return el("table", { className: "result-table" }, el("caption", { text: caption }), body);
}

export class ExportFlow {
  private dialog: HTMLDialogElement | null = null;
  private body: HTMLElement | null = null;
  private phase: Phase = "running";
  private dimension = "";
  private jobId = "";
  private cancelRequested = false;
  private live: LiveProgress | null = null;
  private stopWatching: (() => void) | null = null;

  constructor(private readonly options: ExportFlowOptions) {}

  get active(): boolean {
    return this.dialog !== null;
  }

  /** Opens the dialog and starts exporting the selection, or the matches of a filter run (only the result id is sent). */
  start(dimension: string, source: SelectionSource): void {
    if (this.dialog !== null || (source.kind === "selection" && source.selection.isEmpty())) return;
    this.dimension = dimension;
    this.jobId = "";
    this.cancelRequested = false;
    const heading = el("h2", { text: t("exportTitle"), attrs: { id: "export-title" } });
    this.body = el("div", { className: "flow-body" });
    const dialog = el("dialog", { className: "dialog flow-dialog", attrs: { "aria-labelledby": "export-title" } }, heading, this.body);
    dialog.addEventListener("cancel", (e) => {
      e.preventDefault();
      if (this.phase === "running") this.cancel();
      else this.close();
    });
    this.dialog = dialog;
    document.body.append(dialog);
    dialog.showModal();
    this.options.onActiveChange();
    const part = selectionFields(source);
    if (!part.ok) {
      this.showError(t("flowTooLarge"));
      return;
    }
    void this.submit(part.fields);
  }

  dispose(): void {
    this.close();
  }

  private close(): void {
    this.stopWatching?.();
    this.stopWatching = null;
    const dialog = this.dialog;
    this.dialog = null;
    this.body = null;
    this.live = null;
    if (dialog !== null) {
      if (dialog.open) dialog.close();
      dialog.remove();
      this.options.onActiveChange();
    }
  }

  private show(phase: Phase, ...nodes: Node[]): void {
    this.phase = phase;
    this.live = null;
    this.body?.replaceChildren(...nodes);
  }

  private focusFirst(selector: string): void {
    this.body?.querySelector<HTMLElement>(selector)?.focus();
  }

  private cancel(): void {
    if (this.live !== null) this.live.cancel.disabled = true;
    if (this.jobId === "") {
      // The job id is not known yet; the job is cancelled as soon as the server has answered.
      this.cancelRequested = true;
      return;
    }
    void this.options.jobs.cancel(this.jobId);
  }

  private showRunning(): void {
    const live = createLiveProgress(t("exportCancel"), () => this.cancel());
    this.show("running", el("p", { className: "hint", text: t("exportRunningHint") }), live.element);
    this.live = live;
    this.focusFirst("button");
  }

  private showError(text: string, title = t("exportFailedTitle")): void {
    this.show(
      "error",
      el("h3", { className: "flow-subtitle flow-danger", text: title }),
      el("p", { className: "error", text, attrs: { role: "alert" } }),
      el("div", { className: "button-row" }, button(t("flowClose"), () => this.close())),
    );
    this.focusFirst("button");
  }

  private async submit(selection: Record<string, string>): Promise<void> {
    this.showRunning();
    const result = await post<unknown>("/api/export", { dimension: this.dimension, ...selection });
    if (this.dialog === null) return;
    if (!result.ok) {
      this.showError(result.error.code === "bad_selection" && selection["filterResultId"] !== undefined ? t("flowFilterResultGone") : errorText(result.error.code));
      return;
    }
    const job = this.options.jobs.track(result.data);
    if (job === null) {
      this.showError(errorText("generic"));
      return;
    }
    this.jobId = job.id;
    if (this.cancelRequested) void this.options.jobs.cancel(job.id);
    this.stopWatching = watchJob(
      this.options.jobs,
      job,
      (j) => this.live?.update(j),
      (j) => this.finished(j),
    );
  }

  private finished(job: Job): void {
    if (this.dialog === null) return;
    if (job.state === "cancelled") {
      this.show(
        "error",
        el("h3", { className: "flow-subtitle", text: t("exportCancelledTitle") }),
        el("p", { text: t("exportCancelledText") }),
        el("div", { className: "button-row" }, button(t("flowClose"), () => this.close())),
      );
      this.focusFirst("button");
      return;
    }
    if (job.state === "failed") {
      this.showError(job.message !== "" ? job.message : errorText("generic"));
      return;
    }
    const result = parseExportResult(job.rawResult);
    if (result === null) {
      this.showError(errorText("generic"));
      return;
    }
    this.showResult(result);
  }

  private showResult(result: ExportResult): void {
    const nodes: Node[] = [el("h3", { className: "flow-subtitle", text: t("exportDoneTitle") })];
    if (result.chunks === 0) {
      nodes.push(el("p", { className: "flow-warning-text", text: t("exportEmpty") }));
    } else {
      nodes.push(el("p", { text: t("exportContents") }));
    }
    nodes.push(
      table(t("exportSummary"), [
        [t("resultDimension"), result.dimension !== "" ? result.dimension : this.dimension],
        [t("resultChunks"), formatInt(result.chunks)],
        [t("exportFiles"), formatInt(result.files)],
        [t("exportDataBytes"), formatBytes(result.bytes)],
        [t("exportArchiveBytes"), formatBytes(result.archiveBytes)],
        [t("exportProblemCount"), formatInt(result.problemCount)],
        [t("exportExpires"), result.expires !== "" ? formatTime(result.expires) : "–"],
      ]),
    );
    if (result.problemCount > 0 || result.problems.length > 0) {
      nodes.push(
        el(
          "details",
          { attrs: { open: "" } },
          el("summary", { text: fill(t("exportProblems"), { n: formatInt(result.problemCount) }) }),
          el("p", { className: "hint", text: t("exportProblemsHint") }),
          el("ul", { className: "flow-problems" }, ...result.problems.map((p) => el("li", { text: p }))),
        ),
      );
    }
    const buttons = el("div", { className: "button-row" });
    if (result.chunks > 0) {
      const link = el("a", {
        className: "button-link",
        text: t("exportDownload"),
        attrs: { href: resourceUrl("/api/exports/download", { id: result.exportId }), download: "" },
      });
      buttons.append(link);
    }
    buttons.append(button(t("flowClose"), () => this.close()));
    nodes.push(buttons);
    nodes.push(el("p", { className: "hint", text: t("exportRetention") }));
    this.show("result", ...nodes);
    this.focusFirst("a, button");
  }
}
