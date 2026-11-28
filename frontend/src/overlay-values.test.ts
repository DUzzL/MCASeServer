import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { formatOverlayValue } from "./overlay-model";
import { localIndex, parseRegionValues } from "./overlay-values";

function values(fill: string | null = null): Array<string | null> {
  return Array.from({ length: 1024 }, () => fill);
}

describe("localIndex", () => {
  test("x + z * 32 within the region, also for negative chunks", () => {
    assert.equal(localIndex(0, 0), 0);
    assert.equal(localIndex(1, 0), 1);
    assert.equal(localIndex(0, 1), 32);
    assert.equal(localIndex(31, 31), 1023);
    assert.equal(localIndex(32, 32), 0);
    assert.equal(localIndex(-1, -1), 1023);
    assert.equal(localIndex(-32, -31), 32);
  });
});

describe("parseRegionValues", () => {
  test("keeps decimal strings (64 bit) and nulls", () => {
    const list = values();
    list[5] = "9223372036854775807";
    list[6] = "-12";
    const parsed = parseRegionValues({ status: "ok", values: list, unreadable: 0, unsupported: 0 });
    assert.ok(parsed !== null);
    assert.equal(parsed.values.length, 1024);
    assert.equal(parsed.values[5], "9223372036854775807");
    assert.equal(parsed.values[6], "-12");
    assert.equal(parsed.values[7], null);
  });

  test("anything else is refused", () => {
    assert.equal(parseRegionValues(null), null);
    assert.equal(parseRegionValues([]), null);
    assert.equal(parseRegionValues({}), null);
    assert.equal(parseRegionValues({ values: values().slice(1) }), null);
    assert.equal(parseRegionValues({ values: [...values().slice(1), 5] }), null);
    assert.equal(parseRegionValues({ values: [...values().slice(1), "1e5"] }), null);
    assert.equal(parseRegionValues({ values: [...values().slice(1), "x"] }), null);
  });
});

describe("formatOverlayValue", () => {
  test("durations show ticks as time, dates as local date, counts with separators", () => {
    assert.equal(formatOverlayValue("INHABITED_TIME", "72000", "en"), "1 h (72,000 ticks)");
    assert.equal(formatOverlayValue("LAST_UPDATE", "1200", "en"), "1 min (1,200 ticks)");
    assert.equal(formatOverlayValue("ENTITY_AMOUNT", "1234567", "en"), "1,234,567");
    assert.equal(formatOverlayValue("DATA_VERSION", "4325", "de"), "4.325");
    assert.equal(formatOverlayValue("PATH", "-5", "en"), "-5");
    assert.equal(formatOverlayValue("BLOCK_AMOUNT", "9223372036854775807", "en"), "9,223,372,036,854,775,807");
    assert.ok(formatOverlayValue("TIMESTAMP", "1700000000", "en").includes("2023"));
  });

  test("text that is not a number is returned unchanged", () => {
    assert.equal(formatOverlayValue("ENTITY_AMOUNT", "abc", "en"), "abc");
  });
});
