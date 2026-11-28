import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { Selection } from "./selection";
import { addRegionValues, averageText, emptySum, formatDecimalText, regionsToSum } from "./selection-sum";

function values(fill: string | null = null): Array<string | null> {
  return Array.from({ length: 1024 }, () => fill);
}

function chunks(...cs: Array<[number, number]>): Selection {
  const s = new Selection();
  for (const [x, z] of cs) s.selectChunks(x, z, x, z, true);
  return s;
}

describe("addRegionValues", () => {
  test("adds only the selected chunks of a partial region", () => {
    const list = values("1");
    list[0] = "10"; // chunk (0,0)
    list[33] = "100"; // chunk (1,1)
    list[1023] = "1000"; // chunk (31,31), not selected
    const stats = emptySum();
    addRegionValues(stats, chunks([0, 0], [1, 1], [5, 5]), 0, 0, list);
    assert.equal(stats.sum, 10n + 100n + 1n);
    assert.equal(stats.count, 3);
    assert.equal(stats.missing, 0);
    assert.equal(stats.min, 1n);
    assert.equal(stats.max, 100n);
  });

  test("values index x + z * 32 of the region, also for negative chunks", () => {
    const list = values();
    list[32 * 31 + 31] = "7"; // local (31,31) = chunk (-1,-1) of region (-1,-1)
    const stats = emptySum();
    addRegionValues(stats, chunks([-1, -1]), -1, -1, list);
    assert.equal(stats.sum, 7n);
    assert.equal(stats.count, 1);
  });

  test("chunks without a value are counted separately and do not touch the sum", () => {
    const list = values();
    list[0] = "5";
    list[1] = "oops";
    const stats = emptySum();
    addRegionValues(stats, chunks([0, 0], [1, 0], [2, 0]), 0, 0, list);
    assert.equal(stats.sum, 5n);
    assert.equal(stats.count, 1);
    assert.equal(stats.missing, 2);
    assert.equal(stats.min, 5n);
  });

  test("64 bit values do not lose precision", () => {
    const list = values();
    list[0] = "9007199254740993";
    list[1] = "9007199254740993";
    list[2] = "-9223372036854775808";
    list[3] = "9223372036854775807";
    const stats = emptySum();
    addRegionValues(stats, chunks([0, 0], [1, 0], [2, 0], [3, 0]), 0, 0, list);
    assert.equal(stats.sum, 9007199254740993n * 2n - 1n);
    assert.equal(stats.min, -9223372036854775808n);
    assert.equal(stats.max, 9223372036854775807n);
    assert.equal(stats.count, 4);
  });

  test("a full region adds all 1024 values", () => {
    const s = new Selection();
    s.selectRegions(2, -3, 2, -3, true);
    const stats = emptySum();
    addRegionValues(stats, s, 2, -3, values("3"));
    assert.equal(stats.sum, 3072n);
    assert.equal(stats.count, 1024);
  });

  test("an inverted selection counts everything except the excluded chunks", () => {
    const s = chunks([0, 0], [1, 0]);
    s.invert();
    const stats = emptySum();
    addRegionValues(stats, s, 0, 0, values("2"));
    assert.equal(stats.count, 1022);
    assert.equal(stats.sum, 2044n);
    // a region that is not mentioned at all is fully selected
    const other = emptySum();
    addRegionValues(other, s, 4, 4, values("1"));
    assert.equal(other.count, 1024);
  });

  test("a region without selected chunks adds nothing", () => {
    const stats = emptySum();
    addRegionValues(stats, chunks([40, 40]), 0, 0, values("9"));
    assert.deepEqual(stats, emptySum());
  });

  test("statistics accumulate over several regions", () => {
    const s = chunks([0, 0], [32, 0]);
    const stats = emptySum();
    const a = values();
    a[0] = "4";
    const b = values();
    b[0] = "-6";
    addRegionValues(stats, s, 0, 0, a);
    addRegionValues(stats, s, 1, 0, b);
    assert.equal(stats.sum, -2n);
    assert.equal(stats.min, -6n);
    assert.equal(stats.max, 4n);
    assert.equal(stats.count, 2);
  });
});

describe("regionsToSum", () => {
  const existing: Array<[number, number]> = [[0, 0], [1, 0], [-1, -1], [5, 5]];

  test("only existing regions with selected chunks, in the given order", () => {
    assert.deepEqual(regionsToSum(chunks([0, 0], [33, 1], [200, 200]), existing), [[0, 0], [1, 0]]);
    assert.deepEqual(regionsToSum(new Selection(), existing), []);
  });

  test("an inverted selection counts every existing region except fully excluded ones", () => {
    const s = new Selection();
    s.selectRegions(1, 0, 1, 0, true);
    s.invert();
    assert.deepEqual(regionsToSum(s, existing), [[0, 0], [-1, -1], [5, 5]]);
    const partial = chunks([0, 0]);
    partial.invert();
    assert.deepEqual(regionsToSum(partial, existing), existing);
  });
});

describe("averageText", () => {
  function stats(sum: bigint, count: number): ReturnType<typeof emptySum> {
    return { sum, count, missing: 0, min: null, max: null };
  }

  test("exact decimals, rounded half away from zero", () => {
    assert.equal(averageText(stats(10n, 4), 2), "2.50");
    assert.equal(averageText(stats(10n, 3), 2), "3.33");
    assert.equal(averageText(stats(20n, 3), 2), "6.67");
    assert.equal(averageText(stats(5n, 2), 0), "3");
    assert.equal(averageText(stats(-5n, 2), 0), "-3");
    assert.equal(averageText(stats(-1n, 3), 2), "-0.33");
    assert.equal(averageText(stats(-1n, 3000), 2), "0.00");
    assert.equal(averageText(stats(0n, 5), 2), "0.00");
  });

  test("big sums stay exact", () => {
    assert.equal(averageText(stats(9007199254740993n * 3n, 3), 0), "9007199254740993");
  });

  test("no values, no average", () => {
    assert.equal(averageText(emptySum(), 2), null);
  });
});

describe("formatDecimalText", () => {
  test("groups the whole part and keeps the decimals", () => {
    assert.equal(formatDecimalText("1234567.50", "en"), "1,234,567.50");
    assert.equal(formatDecimalText("-1234.05", "en"), "-1,234.05");
    assert.equal(formatDecimalText("1234.50", "de"), "1.234,50");
    assert.equal(formatDecimalText("42", "en"), "42");
    assert.equal(formatDecimalText("n/a", "en"), "n/a");
  });
});
