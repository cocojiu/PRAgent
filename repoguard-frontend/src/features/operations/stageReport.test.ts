import { expect, it } from "vitest";
import { bars, stageReport } from "./stageReport";

const blank = { samples: 0, failures: 0, retries: 0, failurePercent: null, retryPercent: null,
  p50Ms: null, p95Ms: null, p99Ms: null };
const model = { samples: 2, failures: 1, retries: 0, failurePercent: 50, retryPercent: 0, p50Ms: 2, p95Ms: 5, p99Ms: 5 };
const stages = Object.fromEntries(["webhook", "create", "queue", "diff_fetch", "rules", "model",
  "db_write", "comment", "notification"].map(k => [k, blank]));
const parse = (change = {}) => stageReport(JSON.stringify({ schema: "review-stages-v1", tasks: 1, duplicates: 0,
  startMs: 1, endMs: 100, stages: { ...stages, model: { ...model, ...change } } }), 100000000);

it("keeps absent phases empty and marks expired windows", () => {
  const result = parse();
  expect(result.stale).toBe(true);
  expect(result.rows[0].failure).toBeNull();
  expect(result.rows[5].failure).toBe(50);
  expect(bars(["模型"], [["P95", [5]]]).series).toHaveLength(1);
});

it("rejects impossible durations and conflicting failure counts", () => {
  for (const change of [{ p99Ms: 4 }, { p50Ms: -1 }, { failurePercent: 0 }, { retries: 3 }, { samples: true }])
    expect(() => parse(change)).toThrow();
});
