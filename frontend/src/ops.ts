// Types and defensive parsers for the world-writing endpoints (/api/ops/*). Pure data code without DOM or i18n, so it
// can be unit-tested with node. Everything coming from the server is treated as untrusted shape-wise.

export interface OpsStatus {
  writesEnabled: boolean;
  blockedReason: string;
  planTtlSeconds: number;
}

/**
 * What a write would change, as computed by the planning job (also embedded in the write result). Delete plans report
 * `regions` plus entity and POI chunk counts; the other operations report `units` (one per region coordinate), which is
 * mapped to `regions` here, and have warnings (e.g. chunks skipped because of an unsupported version).
 */
export interface PlanSummary {
  regions: number;
  chunks: number;
  entityChunks: number;
  poiChunks: number;
  filesDeleted: number;
  filesRewritten: number;
  skippedRegions: number;
  /** The chunk editor's chunk changed since it was loaded (machine-readable; older servers only have the text). */
  stale: boolean;
  /** The first problems (the server lists at most 50). */
  problems: string[];
  /** All problems found, also those not listed. */
  problemCount: number;
  warnings: string[];
  warningCount: number;
}

export interface PlanResult extends PlanSummary {
  dimension: string;
  /** Empty if there is nothing to delete (no plan was stored on the server). */
  planId: string;
  expiresInSeconds: number;
}

export type WriteStatus = "completed" | "changed_since_plan" | "cancelled" | "aborted" | "failed" | "not_started";

export interface WriteResult {
  opId: string;
  dimension: string;
  /** "unknown" if the server sent a status this client does not know. */
  status: WriteStatus | "unknown";
  detail: string;
  regionsDone: number;
  regionsPlanned: number;
  /** Chunks removed by a delete (0 for the other operations). */
  chunksDeleted: number;
  /** Chunks changed by every other operation (0 for a delete). */
  chunksAffected: number;
  /** Conservative: false whenever the server did not say that nothing was written. */
  worldUnchanged: boolean;
  plan: PlanSummary;
}

const WRITE_STATUSES: readonly string[] = ["completed", "changed_since_plan", "cancelled", "aborted", "failed", "not_started"];
/** Safety margin subtracted from the plan lifetime to account for polling delay between plan creation and display. */
export const PLAN_EXPIRY_MARGIN_SECONDS = 3;

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function num(value: unknown): number {
  return typeof value === "number" && Number.isFinite(value) ? value : 0;
}

function str(value: unknown): string {
  return typeof value === "string" ? value : "";
}

export function parseOpsStatus(data: unknown): OpsStatus {
  if (!isRecord(data)) return { writesEnabled: false, blockedReason: "", planTtlSeconds: 0 };
  return {
    writesEnabled: data["writesEnabled"] === true,
    blockedReason: str(data["blockedReason"]),
    planTtlSeconds: num(data["planTtlSeconds"]),
  };
}

export function parsePlanSummary(value: unknown): PlanSummary {
  const raw = isRecord(value) ? value : {};
  const problems = strings(raw["problems"]);
  const warnings = strings(raw["warnings"]);
  return {
    regions: "regions" in raw ? num(raw["regions"]) : num(raw["units"]),
    chunks: num(raw["chunks"]),
    entityChunks: num(raw["entityChunks"]),
    poiChunks: num(raw["poiChunks"]),
    filesDeleted: num(raw["filesDeleted"]),
    filesRewritten: num(raw["filesRewritten"]),
    skippedRegions: num(raw["skippedRegions"]),
    stale: raw["stale"] === true,
    problems,
    problemCount: Math.max(num(raw["problemCount"]), problems.length),
    warnings,
    warningCount: Math.max(num(raw["warningCount"]), warnings.length),
  };
}

/** Result of a finished plan job (`plan-delete`, `plan-change`, ...); null if it has no usable shape. */
export function parsePlanResult(value: unknown): PlanResult | null {
  if (!isRecord(value) || typeof value["planId"] !== "string") return null;
  return {
    ...parsePlanSummary(value),
    dimension: str(value["dimension"]),
    planId: value["planId"],
    expiresInSeconds: num(value["expiresInSeconds"]),
  };
}

/** Result of a finished write job (`delete`, `change`, ...; also present on failed jobs); null if there is none. */
export function parseWriteResult(value: unknown): WriteResult | null {
  if (!isRecord(value)) return null;
  const status = str(value["status"]);
  return {
    opId: str(value["opId"]),
    dimension: str(value["dimension"]),
    status: WRITE_STATUSES.includes(status) ? (status as WriteStatus) : "unknown",
    detail: str(value["detail"]),
    regionsDone: num(value["regionsDone"]),
    regionsPlanned: num(value["regionsPlanned"]),
    chunksDeleted: num(value["chunksDeleted"]),
    chunksAffected: num(value["chunksAffected"]),
    worldUnchanged: value["worldUnchanged"] === true,
    plan: parsePlanSummary(value["plan"]),
  };
}

/** Whole seconds left until the deadline (never negative). Both values are in milliseconds. */
export function secondsLeft(deadlineMs: number, nowMs: number): number {
  return Math.max(0, Math.ceil((deadlineMs - nowMs) / 1000));
}

/** m:ss */
export function formatCountdown(seconds: number): string {
  const total = Math.max(0, Math.floor(seconds));
  const s = total % 60;
  return Math.floor(total / 60) + ":" + (s < 10 ? "0" : "") + s;
}

/** Deadline (ms on the caller's clock) of a plan whose lifetime was reported as expiresInSeconds when it was seen. */
export function planDeadline(seenAtMs: number, expiresInSeconds: number): number {
  return seenAtMs + Math.max(0, expiresInSeconds - PLAN_EXPIRY_MARGIN_SECONDS) * 1000;
}

// ------------------------------------------------------------------ filter and export

export interface FilterWarning {
  position: number;
  message: string;
}

export type FilterValidation =
  | { ok: true; canonical: string; selectionOnly: boolean; warnings: FilterWarning[] }
  /** `code` is set for refusals that are not syntax errors: "scripts_disabled" or "scripts_require_step_up". */
  | { ok: false; position: number; message: string; code: string };

/** Answer of POST /api/filter/validate; null if it has no usable shape. */
export function parseFilterValidation(data: unknown): FilterValidation | null {
  if (!isRecord(data)) return null;
  if (data["ok"] === true) {
    const warnings: FilterWarning[] = [];
    if (Array.isArray(data["warnings"])) {
      for (const w of data["warnings"] as unknown[]) {
        if (isRecord(w)) warnings.push({ position: num(w["position"]), message: str(w["message"]) });
      }
    }
    return { ok: true, canonical: str(data["canonical"]), selectionOnly: data["selectionOnly"] === true, warnings };
  }
  if (data["ok"] === false) return { ok: false, position: Math.max(0, Math.floor(num(data["position"]))), message: str(data["message"]), code: str(data["code"]) };
  return null;
}

export interface FilterResult {
  resultId: string;
  filter: string;
  dimension: string;
  /** The run selected the corrupt chunks instead of applying a filter text. */
  corrupt: boolean;
  chunksMatched: number;
  chunksScanned: number;
  chunksUnreadable: number;
  /** Chunks in an older storage format the filter cannot read. */
  chunksUnsupported: number;
  regionsScanned: number;
  regionsUnreadable: number;
  problems: string[];
}

function strings(value: unknown): string[] {
  return Array.isArray(value) ? (value as unknown[]).filter((p): p is string => typeof p === "string") : [];
}

/** Result of a finished "filter" job; null if it has no usable shape. */
export function parseFilterResult(value: unknown): FilterResult | null {
  if (!isRecord(value) || typeof value["resultId"] !== "string" || value["resultId"] === "") return null;
  return {
    resultId: value["resultId"],
    filter: str(value["filter"]),
    dimension: str(value["dimension"]),
    corrupt: value["corrupt"] === true,
    chunksMatched: num(value["chunksMatched"]),
    chunksScanned: num(value["chunksScanned"]),
    chunksUnreadable: num(value["chunksUnreadable"]),
    chunksUnsupported: num(value["chunksUnsupported"]),
    regionsScanned: num(value["regionsScanned"]),
    regionsUnreadable: num(value["regionsUnreadable"]),
    problems: strings(value["problems"]),
  };
}

/** Answer of GET /api/filter/result: the base64 selection, or null. */
export function parseFilterSelection(data: unknown): string | null {
  return isRecord(data) && typeof data["selection"] === "string" ? data["selection"] : null;
}

export interface ExportResult {
  exportId: string;
  dimension: string;
  chunks: number;
  files: number;
  bytes: number;
  archiveBytes: number;
  problemCount: number;
  problems: string[];
  /** ISO instant after which the archive is deleted. */
  expires: string;
}

/** Result of a finished "export" job; null if it has no usable shape. */
export function parseExportResult(value: unknown): ExportResult | null {
  if (!isRecord(value) || typeof value["exportId"] !== "string" || value["exportId"] === "") return null;
  return {
    exportId: value["exportId"],
    dimension: str(value["dimension"]),
    chunks: num(value["chunks"]),
    files: num(value["files"]),
    bytes: num(value["bytes"]),
    archiveBytes: num(value["archiveBytes"]),
    problemCount: num(value["problemCount"]),
    problems: strings(value["problems"]),
    expires: str(value["expires"]),
  };
}

// ------------------------------------------------------------------ uploads

export type UploadState = "receiving" | "checking" | "ready" | "failed" | "unknown";

export interface UploadInfo {
  uploadId: string;
  name: string;
  size: number;
  received: number;
  state: UploadState;
  detail: string;
  files: number;
  regions: number;
  created: string;
}

const UPLOAD_STATES: readonly string[] = ["receiving", "checking", "ready", "failed"];

/** One upload as listed by GET /api/uploads (and returned by a finished "upload" job); null without an id. */
export function parseUpload(value: unknown): UploadInfo | null {
  if (!isRecord(value) || typeof value["uploadId"] !== "string" || value["uploadId"] === "") return null;
  const state = str(value["state"]);
  return {
    uploadId: value["uploadId"],
    name: str(value["name"]),
    size: num(value["size"]),
    received: num(value["received"]),
    state: UPLOAD_STATES.includes(state) ? (state as UploadState) : "unknown",
    detail: str(value["detail"]),
    files: num(value["files"]),
    regions: num(value["regions"]),
    created: str(value["created"]),
  };
}

/** Answer of GET /api/uploads. */
export function parseUploadList(data: unknown): UploadInfo[] {
  if (!isRecord(data) || !Array.isArray(data["uploads"])) return [];
  const list: UploadInfo[] = [];
  for (const raw of data["uploads"] as unknown[]) {
    const upload = parseUpload(raw);
    if (upload !== null) list.push(upload);
  }
  return list;
}

/** Answer of POST /api/uploads/begin; null if the id or a positive piece size is missing. */
export function parseUploadBegin(data: unknown): { uploadId: string; pieceBytes: number } | null {
  if (!isRecord(data) || typeof data["uploadId"] !== "string" || data["uploadId"] === "") return null;
  const pieceBytes = num(data["pieceBytes"]);
  return pieceBytes > 0 ? { uploadId: data["uploadId"], pieceBytes: Math.floor(pieceBytes) } : null;
}

/** Answer of POST /api/uploads/chunk: the number of bytes the server has now; -1 if missing. */
export function parseUploadReceived(data: unknown): number {
  return isRecord(data) && typeof data["received"] === "number" && Number.isFinite(data["received"]) ? data["received"] : -1;
}

// ------------------------------------------------------------------ writes applied at the next server start

/** One write that waits for the next server start (GET /api/ops/scheduled). */
export interface ScheduledWrite {
  id: string;
  operation: string;
  dimension: string;
  /** Server-side description of the operation, as stored with the entry. */
  description: string;
  owner: string;
  /** ISO instant of the scheduling. */
  created: string;
  units: number;
  chunks: number;
}

export interface ScheduledList {
  /** False if the server does not support (or has switched off) writes at the next start. */
  enabled: boolean;
  scheduled: ScheduledWrite[];
}

/** Answer of GET /api/ops/scheduled; "disabled" for anything that does not have the expected shape. */
export function parseScheduledList(data: unknown): ScheduledList {
  if (!isRecord(data) || data["enabled"] !== true) return { enabled: false, scheduled: [] };
  const scheduled: ScheduledWrite[] = [];
  if (Array.isArray(data["scheduled"])) {
    for (const raw of data["scheduled"] as unknown[]) {
      if (!isRecord(raw) || typeof raw["id"] !== "string" || raw["id"] === "") continue;
      scheduled.push({
        id: raw["id"],
        operation: str(raw["operation"]),
        dimension: str(raw["dimension"]),
        description: str(raw["description"]),
        owner: str(raw["owner"]),
        created: str(raw["created"]),
        units: num(raw["units"]),
        chunks: num(raw["chunks"]),
      });
    }
  }
  return { enabled: true, scheduled };
}

/** Id of the entry created by POST /api/ops/execute with mode "restart"; null if the answer has none. */
export function parseScheduledId(data: unknown): string | null {
  return isRecord(data) && typeof data["scheduledId"] === "string" && data["scheduledId"] !== "" ? data["scheduledId"] : null;
}
