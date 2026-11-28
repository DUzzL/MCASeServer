// Helpers for dialogs that run one background job: a progress view with a cancel button and a watcher that follows the
// job through the shared polling of JobsController. Server supplied strings are only set through textContent.

import { button, el } from "./dom";
import { formatInt } from "./format";
import { t } from "./i18n";
import { isActive, type Job, type JobsController } from "./jobs";

export interface LiveProgress {
  element: HTMLElement;
  cancel: HTMLButtonElement;
  /** Shows the progress and message of the job. */
  update: (job: Job) => void;
}

/** Progress bar, counter, server message and a cancel button. */
export function createLiveProgress(cancelLabel: string, onCancel: () => void): LiveProgress {
  const progress = el("progress", { attrs: { max: "1", "aria-label": t("jobProgress") } });
  const count = el("span", { className: "job-progress-text" });
  const message = el("p", { className: "job-message", attrs: { role: "status", "aria-live": "polite" } });
  const cancel = button(cancelLabel, onCancel);
  const element = el("div", { className: "live-progress" }, el("div", { className: "job-progress" }, progress, count), message, el("div", { className: "button-row" }, cancel));
  const update = (job: Job): void => {
    if (job.total > 0) {
      progress.max = job.total;
      progress.value = Math.min(job.done, job.total);
      count.textContent = formatInt(job.done) + " / " + formatInt(job.total);
    } else {
      progress.removeAttribute("value"); // indeterminate
      count.textContent = "";
    }
    message.textContent = job.message;
    cancel.disabled = job.state === "cancelling";
  };
  return { element, cancel, update };
}

/**
 * Follows one job. `onChange` is called with every new snapshot of it; `onDone` once when it is no longer active.
 * Returns a function that stops watching.
 */
export function watchJob(jobs: JobsController, first: Job, onChange: (job: Job) => void, onDone: (job: Job) => void): () => void {
  let finished = false;
  let unsubscribe: (() => void) | null = null;
  const apply = (job: Job): void => {
    if (finished) return;
    onChange(job);
    if (isActive(job)) return;
    finished = true;
    unsubscribe?.();
    unsubscribe = null;
    onDone(job);
  };
  unsubscribe = jobs.subscribe(() => {
    const job = jobs.jobs.find((j) => j.id === first.id);
    if (job !== undefined) apply(job);
  });
  apply(first);
  return () => {
    finished = true;
    unsubscribe?.();
    unsubscribe = null;
  };
}
