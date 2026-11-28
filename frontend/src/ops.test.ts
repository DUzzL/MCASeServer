import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  formatCountdown,
  parseExportResult,
  parseFilterResult,
  parseFilterSelection,
  parseFilterValidation,
  parseOpsStatus,
  parsePlanResult,
  parsePlanSummary,
  parseScheduledId,
  parseScheduledList,
  parseUpload,
  parseUploadBegin,
  parseUploadList,
  parseUploadReceived,
  parseWriteResult,
  planDeadline,
  secondsLeft,
} from "./ops";

describe("parseOpsStatus", () => {
  test("reads the fields", () => {
    assert.deepEqual(parseOpsStatus({ writesEnabled: true, blockedReason: "", planTtlSeconds: 300 }), {
      writesEnabled: true,
      blockedReason: "",
      planTtlSeconds: 300,
    });
  });

  test("anything unexpected means writes are disabled", () => {
    assert.equal(parseOpsStatus(null).writesEnabled, false);
    assert.equal(parseOpsStatus({ writesEnabled: "yes" }).writesEnabled, false);
  });
});

describe("parsePlanResult", () => {
  test("full plan", () => {
    const plan = parsePlanResult({
      operation: "delete",
      dimension: "minecraft:overworld",
      planId: "abc",
      expiresInSeconds: 300,
      regions: 2,
      chunks: 40,
      entityChunks: 3,
      poiChunks: 4,
      filesDeleted: 1,
      filesRewritten: 5,
      skippedRegions: 1,
      problems: ["r.0.0.mca: corrupt", 7],
    });
    assert.ok(plan !== null);
    assert.equal(plan.planId, "abc");
    assert.equal(plan.chunks, 40);
    assert.deepEqual(plan.problems, ["r.0.0.mca: corrupt"]);
  });

  test("empty planId is kept (nothing to delete)", () => {
    const plan = parsePlanResult({ planId: "", regions: 0, problems: [] });
    assert.ok(plan !== null);
    assert.equal(plan.planId, "");
  });

  test("missing planId is rejected", () => {
    assert.equal(parsePlanResult({ regions: 1 }), null);
    assert.equal(parsePlanResult(null), null);
  });
});

describe("parseWriteResult", () => {
  test("completed result", () => {
    const result = parseWriteResult({
      operation: "delete",
      opId: "del-1",
      dimension: "minecraft:the_nether",
      status: "completed",
      detail: "",
      regionsDone: 2,
      regionsPlanned: 2,
      chunksDeleted: 40,
      worldUnchanged: false,
      plan: { regions: 2, chunks: 40, problems: [] },
    });
    assert.ok(result !== null);
    assert.equal(result.status, "completed");
    assert.equal(result.chunksDeleted, 40);
    assert.equal(result.worldUnchanged, false);
    assert.equal(result.plan.regions, 2);
  });

  test("unknown status and missing worldUnchanged are treated conservatively", () => {
    const result = parseWriteResult({ status: "weird" });
    assert.ok(result !== null);
    assert.equal(result.status, "unknown");
    assert.equal(result.worldUnchanged, false);
  });

  test("no result", () => {
    assert.equal(parseWriteResult(undefined), null);
  });
});

describe("countdown", () => {
  test("formatCountdown", () => {
    assert.equal(formatCountdown(0), "0:00");
    assert.equal(formatCountdown(65), "1:05");
    assert.equal(formatCountdown(300), "5:00");
    assert.equal(formatCountdown(-4), "0:00");
  });

  test("secondsLeft rounds up and never goes negative", () => {
    assert.equal(secondsLeft(10_000, 9_001), 1);
    assert.equal(secondsLeft(10_000, 10_000), 0);
    assert.equal(secondsLeft(10_000, 20_000), 0);
  });

  test("planDeadline keeps a safety margin", () => {
    assert.equal(planDeadline(1000, 300), 1000 + 297_000);
    assert.equal(planDeadline(1000, 1), 1000);
  });
});

describe("parseFilterValidation", () => {
  test("valid filter with warnings", () => {
    const v = parseFilterValidation({ ok: true, canonical: "xPos >= 5", selectionOnly: false, warnings: [{ position: 3, message: "unknown block" }, 5] });
    assert.deepEqual(v, { ok: true, canonical: "xPos >= 5", selectionOnly: false, warnings: [{ position: 3, message: "unknown block" }] });
  });

  test("error with position", () => {
    assert.deepEqual(parseFilterValidation({ ok: false, position: 7, message: "bad" }), { ok: false, position: 7, message: "bad", code: "" });
  });

  test("unexpected shapes", () => {
    assert.equal(parseFilterValidation(null), null);
    assert.equal(parseFilterValidation({ canonical: "x" }), null);
    const v = parseFilterValidation({ ok: false, position: -4 });
    assert.ok(v !== null && !v.ok);
    assert.equal(v.position, 0);
  });
});

describe("parseFilterResult", () => {
  test("full result", () => {
    const r = parseFilterResult({
      operation: "filter",
      dimension: "minecraft:overworld",
      filter: "xPos > 1",
      resultId: "ab12",
      chunksMatched: 5,
      chunksScanned: 9,
      chunksUnreadable: 1,
      chunksUnsupported: 2,
      regionsScanned: 3,
      regionsUnreadable: 0,
      problems: ["r.0.0: broken", 4],
    });
    assert.ok(r !== null);
    assert.equal(r.resultId, "ab12");
    assert.equal(r.chunksMatched, 5);
    assert.equal(r.chunksUnsupported, 2);
    assert.deepEqual(r.problems, ["r.0.0: broken"]);
  });

  test("needs a result id", () => {
    assert.equal(parseFilterResult({ chunksMatched: 1 }), null);
    assert.equal(parseFilterResult({ resultId: "" }), null);
    assert.equal(parseFilterResult(null), null);
  });

  test("selection answer", () => {
    assert.equal(parseFilterSelection({ selection: "AQAAAAAA" }), "AQAAAAAA");
    assert.equal(parseFilterSelection({ selection: 3 }), null);
    assert.equal(parseFilterSelection(null), null);
  });
});

describe("parseExportResult", () => {
  test("full result", () => {
    const r = parseExportResult({
      operation: "export",
      exportId: "ff00",
      dimension: "minecraft:the_nether",
      chunks: 100,
      files: 3,
      bytes: 4096,
      archiveBytes: 2048,
      problemCount: 2,
      problems: ["x"],
      expires: "2026-10-27T10:00:00Z",
    });
    assert.ok(r !== null);
    assert.equal(r.exportId, "ff00");
    assert.equal(r.archiveBytes, 2048);
    assert.equal(r.expires, "2026-10-27T10:00:00Z");
  });

  test("needs an export id", () => {
    assert.equal(parseExportResult({ chunks: 1 }), null);
    assert.equal(parseExportResult("x"), null);
  });
});

describe("write plans of the other operations", () => {
  test("units map to regions, warnings and counts are kept", () => {
    const plan = parsePlanResult({
      operation: "import",
      dimension: "minecraft:overworld",
      planId: "p1",
      expiresInSeconds: 300,
      units: 3,
      chunks: 120,
      filesDeleted: 0,
      filesRewritten: 9,
      skippedRegions: 1,
      problemCount: 4,
      problems: ["r.0.0: unreadable"],
      warningCount: 60,
      warnings: ["chunk 1,2: unsupported version", 5],
    });
    assert.ok(plan !== null);
    assert.equal(plan.regions, 3);
    assert.equal(plan.chunks, 120);
    assert.equal(plan.problemCount, 4);
    assert.deepEqual(plan.problems, ["r.0.0: unreadable"]);
    assert.equal(plan.warningCount, 60);
    assert.deepEqual(plan.warnings, ["chunk 1,2: unsupported version"]);
  });

  test("a nothing-to-do plan still carries its warnings", () => {
    const plan = parsePlanResult({ planId: "", units: 0, chunks: 0, warningCount: 1, warnings: ["all skipped"] });
    assert.ok(plan !== null);
    assert.equal(plan.planId, "");
    assert.deepEqual(plan.warnings, ["all skipped"]);
  });

  test("a delete plan keeps its regions and has no warnings", () => {
    const plan = parsePlanResult({ planId: "x", regions: 2, chunks: 5, problems: ["a"] });
    assert.ok(plan !== null);
    assert.equal(plan.regions, 2);
    assert.equal(plan.problemCount, 1);
    assert.equal(plan.warningCount, 0);
  });

  test("write result with chunksAffected", () => {
    const result = parseWriteResult({ operation: "change", status: "completed", regionsDone: 2, regionsPlanned: 2, chunksAffected: 77, worldUnchanged: false });
    assert.ok(result !== null);
    assert.equal(result.chunksAffected, 77);
    assert.equal(result.chunksDeleted, 0);
  });
});

describe("uploads", () => {
  test("begin needs an id and a positive piece size", () => {
    assert.deepEqual(parseUploadBegin({ uploadId: "ab", pieceBytes: 3145728 }), { uploadId: "ab", pieceBytes: 3145728 });
    assert.equal(parseUploadBegin({ uploadId: "ab" }), null);
    assert.equal(parseUploadBegin({ uploadId: "", pieceBytes: 5 }), null);
    assert.equal(parseUploadBegin(null), null);
  });

  test("received count of a piece", () => {
    assert.equal(parseUploadReceived({ received: 1024 }), 1024);
    assert.equal(parseUploadReceived({}), -1);
    assert.equal(parseUploadReceived(null), -1);
  });

  test("list of uploads with states", () => {
    const list = parseUploadList({
      uploads: [
        { uploadId: "a", name: "x.zip", size: 10, received: 10, state: "ready", detail: "", files: 4, regions: 2, created: "2026-01-01T00:00:00Z" },
        { uploadId: "b", state: "weird" },
        { name: "no id" },
        7,
      ],
    });
    assert.equal(list.length, 2);
    assert.equal(list[0]?.state, "ready");
    assert.equal(list[0]?.regions, 2);
    assert.equal(list[1]?.state, "unknown");
    assert.deepEqual(parseUploadList({}), []);
    assert.equal(parseUpload({ uploadId: "z", state: "checking" })?.state, "checking");
  });
});

describe("stale flag of the plan summary", () => {
  test("is read from the boolean field and defaults to false", () => {
    assert.equal(parsePlanSummary({ units: 1, chunks: 1, stale: true, problems: ["x"] }).stale, true);
    assert.equal(parsePlanSummary({ units: 1, chunks: 1, stale: false }).stale, false);
    assert.equal(parsePlanSummary({ regions: 2, chunks: 5 }).stale, false);
    assert.equal(parsePlanSummary({ stale: "true" }).stale, false);
    assert.equal(parsePlanSummary(null).stale, false);
  });

  test("a plan result and the plan inside a write result carry it", () => {
    const plan = parsePlanResult({ planId: "p1", units: 1, chunks: 1, stale: true });
    assert.ok(plan !== null);
    assert.equal(plan.stale, true);
    const write = parseWriteResult({ status: "changed_since_plan", plan: { units: 1, chunks: 1, stale: true } });
    assert.ok(write !== null);
    assert.equal(write.plan.stale, true);
  });
});

describe("filter refusals and corrupt scans", () => {
  test("validation keeps the script refusal code", () => {
    const v = parseFilterValidation({ ok: false, position: 0, message: "scripts disabled", code: "scripts_require_step_up" });
    assert.ok(v !== null && !v.ok);
    assert.equal(v.code, "scripts_require_step_up");
    const plain = parseFilterValidation({ ok: false, position: 3, message: "syntax" });
    assert.ok(plain !== null && !plain.ok);
    assert.equal(plain.code, "");
  });

  test("a corrupt-chunk result is marked", () => {
    const base = { resultId: "ab12", chunksMatched: 2, dimension: "minecraft:overworld" };
    assert.equal(parseFilterResult({ ...base, corrupt: true })?.corrupt, true);
    assert.equal(parseFilterResult(base)?.corrupt, false);
  });
});

describe("writes scheduled for the next server start", () => {
  test("list with entries; malformed entries are dropped", () => {
    const list = parseScheduledList({
      enabled: true,
      scheduled: [
        { id: "s1", operation: "delete", dimension: "minecraft:overworld", description: "Chunks löschen", owner: "Alex", created: "2026-01-01T00:00:00Z", units: 3, chunks: 120 },
        { id: "", operation: "delete" },
        { operation: "change" },
        "junk",
      ],
    });
    assert.equal(list.enabled, true);
    assert.equal(list.scheduled.length, 1);
    assert.deepEqual(list.scheduled[0], {
      id: "s1",
      operation: "delete",
      dimension: "minecraft:overworld",
      description: "Chunks löschen",
      owner: "Alex",
      created: "2026-01-01T00:00:00Z",
      units: 3,
      chunks: 120,
    });
  });

  test("disabled or unexpected answers count as not supported", () => {
    assert.deepEqual(parseScheduledList({ enabled: false, scheduled: [] }), { enabled: false, scheduled: [] });
    assert.deepEqual(parseScheduledList(null), { enabled: false, scheduled: [] });
    assert.deepEqual(parseScheduledList({ scheduled: [{ id: "x" }] }), { enabled: false, scheduled: [] });
    assert.deepEqual(parseScheduledList({ enabled: true }), { enabled: true, scheduled: [] });
  });

  test("scheduled id of the execute answer", () => {
    assert.equal(parseScheduledId({ scheduledId: "abc" }), "abc");
    assert.equal(parseScheduledId({ scheduledId: "" }), null);
    assert.equal(parseScheduledId({ id: "abc" }), null);
    assert.equal(parseScheduledId(null), null);
  });
});
