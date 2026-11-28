// Background jobs: polling of GET /api/jobs (every 2 s while a job is active, otherwise every 15 s, paused while the
// page is hidden), submission and cancelling of statistics jobs, and the jobs panel with progress and result tables.

import { get, post } from "./api";
import { el } from "./dom";
import { formatBytes, formatInt, formatTime } from "./format";
import { errorText, t } from "./i18n";

export type JobState = "queued" | "running" | "cancelling" | "succeeded" | "failed" | "cancelled";

export interface StatsResult {
  dimension: string;
  deep: boolean;
  regions: number;
  chunks: number;
  bytes: number;
  problemChunks: number;
  problems: Array<[string, number]>;
  dataVersions: Array<[string, number]> | null;
  compression: Array<[string, number]> | null;
}

export interface Job {
  id: string;
  type: string;
  owner: string;
  state: JobState;
  done: number;
  total: number;
  message: string;
  created: string;
  finished: string;
  /** Parsed result of a statistics job; null for every other job type. */
  result: StatsResult | null;
  /** The result object exactly as the server sent it (null if there is none). */
  rawResult: unknown;
}

const ACTIVE_POLL_MS = 2000;
const IDLE_POLL_MS = 15000;
/** A tracked job missing from this many list responses is considered gone. */
const PENDING_MAX_MISSES = 3;
const STATES: readonly string[] = ["queued", "running", "cancelling", "succeeded", "failed", "cancelled"];

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function num(value: unknown): number {
  return typeof value === "number" && Number.isFinite(value) ? value : 0;
}

function str(value: unknown): string {
  return typeof value === "string" ? value : "";
}

function counts(value: unknown): Array<[string, number]> | null {
  if (!isRecord(value)) return null;
  return Object.entries(value).map(([key, n]): [string, number] => [key, num(n)]);
}

function parseResult(value: unknown): StatsResult | null {
  if (!isRecord(value)) return null;
  return {
    dimension: str(value["dimension"]),
    deep: value["deep"] === true,
    regions: num(value["regions"]),
    chunks: num(value["chunks"]),
    bytes: num(value["bytes"]),
    problemChunks: num(value["problemChunks"]),
    problems: counts(value["problems"]) ?? [],
    dataVersions: counts(value["dataVersions"]),
    compression: counts(value["compression"]),
  };
}

/** Defensive parse of one job snapshot (as returned by POST /api/ops/*, POST /api/jobs and in the job list). */
export function parseJob(raw: unknown): Job | null {
  if (!isRecord(raw)) return null;
  const id = str(raw["id"]);
  const state = str(raw["state"]);
  if (id === "" || !STATES.includes(state)) return null;
  const type = str(raw["type"]);
  const rawResult = isRecord(raw["result"]) ? raw["result"] : null;
  return {
    id,
    type,
    owner: str(raw["owner"]),
    state: state as JobState,
    done: num(raw["done"]),
    total: num(raw["total"]),
    message: str(raw["message"]),
    created: str(raw["created"]),
    finished: str(raw["finished"]),
    result: type.startsWith("stats") ? parseResult(rawResult) : null,
    rawResult,
  };
}

/** Defensive parse of the server's job list; unknown shapes are dropped. */
export function parseJobs(data: unknown): Job[] {
  if (!isRecord(data) || !Array.isArray(data["jobs"])) return [];
  const jobs: Job[] = [];
  for (const raw of data["jobs"] as unknown[]) {
    const job = parseJob(raw);
    if (job !== null) jobs.push(job);
  }
  jobs.sort((a, b) => (a.created < b.created ? 1 : a.created > b.created ? -1 : 0));
  return jobs;
}

export function isActive(job: Job): boolean {
  return job.state === "queued" || job.state === "running" || job.state === "cancelling";
}

export class JobsController {
  jobs: Job[] = [];
  private readonly listeners = new Set<() => void>();
  private timer: number | null = null;
  private inFlight = false;
  private alive = false;
  /** Jobs known from a submit response but not yet seen in the list; kept so a poll that started earlier cannot drop them. */
  private readonly pending = new Map<string, { job: Job; misses: number }>();
  private readonly onVisibility = (): void => {
    if (document.hidden) this.clearTimer();
    else void this.poll();
  };

  subscribe(listener: () => void): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  start(): void {
    this.alive = true;
    document.addEventListener("visibilitychange", this.onVisibility);
    void this.poll();
  }

  dispose(): void {
    this.alive = false;
    document.removeEventListener("visibilitychange", this.onVisibility);
    this.clearTimer();
    this.listeners.clear();
  }

  private clearTimer(): void {
    if (this.timer !== null) window.clearTimeout(this.timer);
    this.timer = null;
  }

  private schedule(): void {
    this.clearTimer();
    if (!this.alive || document.hidden) return;
    const delay = this.jobs.some(isActive) ? ACTIVE_POLL_MS : IDLE_POLL_MS;
    this.timer = window.setTimeout(() => void this.poll(), delay);
  }

  /** Polls now (also resets the schedule). */
  async poll(): Promise<void> {
    if (!this.alive || this.inFlight || document.hidden) return;
    this.clearTimer();
    this.inFlight = true;
    const result = await get<unknown>("/api/jobs");
    this.inFlight = false;
    if (!this.alive) return;
    if (result.ok) {
      const parsed = parseJobs(result.data);
      for (const [id, entry] of this.pending) {
        if (parsed.some((p) => p.id === id) || ++entry.misses > PENDING_MAX_MISSES) this.pending.delete(id);
        else parsed.unshift(entry.job);
      }
      this.jobs = parsed;
      for (const listener of this.listeners) listener();
    }
    this.schedule();
  }

  /** Submits a statistics job; returns null on success or the error code. */
  async submitStats(dimension: string, deep: boolean): Promise<string | null> {
    const result = await post<unknown>("/api/jobs", { type: "stats", dimension, deep });
    if (!result.ok) return result.error.code;
    void this.poll();
    return null;
  }

  /**
   * Registers a job snapshot returned by a submit call (the job is shown and polled at the fast rate immediately) and
   * returns the parsed job, or null if the snapshot is malformed.
   */
  track(snapshot: unknown): Job | null {
    const job = parseJob(snapshot);
    if (job === null) return null;
    this.pending.set(job.id, { job, misses: 0 });
    this.jobs = [job, ...this.jobs.filter((j) => j.id !== job.id)];
    for (const listener of this.listeners) listener();
    this.clearTimer();
    void this.poll();
    this.schedule();
    return job;
  }

  async cancel(id: string): Promise<string | null> {
    const result = await post<unknown>("/api/jobs/cancel", { id });
    if (!result.ok) return result.error.code;
    void this.poll();
    return null;
  }
}

// ------------------------------------------------------------------ view

interface Item {
  root: HTMLLIElement;
  title: HTMLElement;
  meta: HTMLElement;
  stateText: HTMLElement;
  progress: HTMLProgressElement;
  progressText: HTMLElement;
  message: HTMLElement;
  cancel: HTMLButtonElement;
  resultHost: HTMLElement;
  resultBuilt: boolean;
}

function typeLabel(type: string): string {
  if (type === "stats") return t("jobStats");
  if (type === "stats-deep") return t("jobStatsDeep");
  if (type === "plan-delete") return t("jobPlanDelete");
  if (type === "delete") return t("jobDelete");
  if (type === "plan-change") return t("jobPlanChange");
  if (type === "change") return t("jobChange");
  if (type === "plan-defragment") return t("jobPlanDefragment");
  if (type === "defragment") return t("jobDefragment");
  if (type === "plan-swap") return t("jobPlanSwap");
  if (type === "swap") return t("jobSwap");
  if (type === "plan-import") return t("jobPlanImport");
  if (type === "import") return t("jobImport");
  if (type === "upload") return t("jobUpload");
  if (type === "filter") return t("jobFilter");
  if (type === "export") return t("jobExport");
  if (type === "image") return t("jobImage");
  return type;
}

function stateLabel(state: JobState): string {
  switch (state) {
    case "queued":
      return t("jobStateQueued");
    case "running":
      return t("jobStateRunning");
    case "cancelling":
      return t("jobStateCancelling");
    case "succeeded":
      return t("jobStateSucceeded");
    case "failed":
      return t("jobStateFailed");
    case "cancelled":
      return t("jobStateCancelled");
  }
}

function table(caption: string, head: string[], rows: string[][]): HTMLTableElement {
  const thead = el("thead", {}, el("tr", {}, ...head.map((h) => el("th", { text: h, attrs: { scope: "col" } }))));
  const tbody = el("tbody", {}, ...rows.map((row) => el("tr", {}, ...row.map((cell, i) => (i === 0 ? el("th", { text: cell, attrs: { scope: "row" } }) : el("td", { text: cell }))))));
  return el("table", { className: "result-table" }, el("caption", { text: caption }), thead, tbody);
}

function distribution(caption: string, entries: Array<[string, number]>, numericKeys: boolean): HTMLTableElement {
  const total = entries.reduce((sum, [, n]) => sum + n, 0);
  const sorted = [...entries].sort((a, b) => (numericKeys ? Number(a[0]) - Number(b[0]) : b[1] - a[1]));
  const rows = sorted.map(([key, n]) => [key, formatInt(n), total > 0 ? ((n / total) * 100).toFixed(1) + " %" : "–"]);
  return table(caption, [t("resultKind"), t("resultCount"), t("resultShare")], rows);
}

/** Readable result of a statistics job. */
export function buildResult(result: StatsResult): HTMLElement {
  const summary = table(
    t("resultSummary"),
    [t("resultKind"), t("resultValue")],
    [
      [t("resultDimension"), result.dimension],
      [t("resultRegions"), formatInt(result.regions)],
      [t("resultChunks"), formatInt(result.chunks)],
      [t("resultBytes"), formatBytes(result.bytes)],
      [t("resultProblemChunks"), formatInt(result.problemChunks)],
    ],
  );
  const parts: HTMLElement[] = [summary];
  if (result.problems.length > 0) parts.push(distribution(t("resultProblems"), result.problems, false));
  else parts.push(el("p", { className: "hint", text: t("resultNoProblems") }));
  if (result.dataVersions !== null && result.dataVersions.length > 0) parts.push(distribution(t("resultDataVersions"), result.dataVersions, true));
  if (result.compression !== null && result.compression.length > 0) parts.push(distribution(t("resultCompression"), result.compression, false));
  return el("div", { className: "result" }, ...parts);
}

export interface JobsView {
  element: HTMLElement;
  destroy: () => void;
}

/** Jobs panel body. The current dimension is read when a button is pressed. */
export function createJobsView(controller: JobsController, currentDimension: () => string): JobsView {
  const items = new Map<string, Item>();
  const error = el("p", { className: "error", attrs: { role: "alert" } });
  const shallow = el("button", { text: t("jobStats"), attrs: { type: "button", title: t("jobStatsHint") } });
  const deep = el("button", { text: t("jobStatsDeep"), attrs: { type: "button", title: t("jobStatsDeepHint") } });
  const list = el("ul", { className: "job-list", attrs: { "aria-label": t("jobsTitle") } });
  const empty = el("p", { className: "hint", text: t("jobsEmpty") });
  const element = el("div", { className: "jobs" }, el("div", { className: "button-row" }, shallow, deep), error, list, empty);
  let alive = true;

  const submit = (isDeep: boolean): void => {
    const dimension = currentDimension();
    if (dimension === "") return;
    error.textContent = "";
    shallow.disabled = true;
    deep.disabled = true;
    void controller.submitStats(dimension, isDeep).then((code) => {
      if (!alive) return;
      shallow.disabled = false;
      deep.disabled = false;
      if (code !== null) error.textContent = errorText(code);
    });
  };
  shallow.addEventListener("click", () => submit(false));
  deep.addEventListener("click", () => submit(true));

  const createItem = (job: Job): Item => {
    const title = el("strong", { className: "job-title" });
    const stateText = el("span", { className: "job-state" });
    const meta = el("span", { className: "job-meta" });
    const progress = el("progress", { attrs: { max: "1", "aria-label": t("jobProgress") } });
    const progressText = el("span", { className: "job-progress-text" });
    const message = el("span", { className: "job-message" });
    const cancel = el("button", { text: t("jobCancel"), attrs: { type: "button" } });
    cancel.addEventListener("click", () => {
      cancel.disabled = true;
      void controller.cancel(job.id).then((code) => {
        if (alive && code !== null) error.textContent = errorText(code);
      });
    });
    const resultHost = el("div", { className: "job-result" });
    const root = el(
      "li",
      { className: "job" },
      el("div", { className: "job-head" }, title, stateText),
      meta,
      el("div", { className: "job-progress" }, progress, progressText),
      message,
      cancel,
      resultHost,
    );
    return { root, title, meta, stateText, progress, progressText, message, cancel, resultHost, resultBuilt: false };
  };

  const render = (): void => {
    const seen = new Set<string>();
    let previous: HTMLElement | null = null;
    for (const job of controller.jobs) {
      seen.add(job.id);
      let item = items.get(job.id);
      if (item === undefined) {
        item = createItem(job);
        items.set(job.id, item);
      }
      item.title.textContent = typeLabel(job.type);
      item.stateText.textContent = stateLabel(job.state);
      item.stateText.dataset["state"] = job.state;
      item.meta.textContent = [job.owner, formatTime(job.created)].filter((s) => s !== "").join(" · ");
      if (job.total > 0) {
        item.progress.max = job.total;
        item.progress.value = Math.min(job.done, job.total);
      } else {
        item.progress.removeAttribute("value"); // indeterminate
      }
      item.progressText.textContent = job.total > 0 ? formatInt(job.done) + " / " + formatInt(job.total) : "";
      item.message.textContent = job.message;
      const active = isActive(job);
      item.cancel.hidden = !active;
      item.cancel.disabled = job.state === "cancelling";
      item.progress.hidden = !active && job.state !== "succeeded";
      if (job.state === "succeeded" && job.result !== null && !item.resultBuilt) {
        item.resultBuilt = true;
        const details = el("details", {}, el("summary", { text: t("jobResult") }), buildResult(job.result));
        item.resultHost.replaceChildren(details);
      }
      // Keep the DOM order equal to the list order without touching nodes that are already in place.
      const expectedNext: Element | null = previous === null ? list.firstElementChild : previous.nextElementSibling;
      if (expectedNext !== item.root) list.insertBefore(item.root, expectedNext);
      previous = item.root;
    }
    for (const [id, item] of items) {
      if (!seen.has(id)) {
        item.root.remove();
        items.delete(id);
      }
    }
    empty.hidden = controller.jobs.length > 0;
  };

  const unsubscribe = controller.subscribe(render);
  render();
  return {
    element,
    destroy: () => {
      alive = false;
      unsubscribe();
    },
  };
}
