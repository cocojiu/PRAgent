import { expect, it } from "vitest";
import { parseHostReport } from "./hostReport";

const checks = Object.fromEntries(["backend", "backend-worker", "mysql", "rabbitmq", "edge"]
  .map(key => [key, { ok: 4, failed: 1, unknown: 2 }]));
const day = { date: "2026-12-30", expected: 10, sampled: 7, missing: 3, checks };

it("keeps missing checks separate from failed and unknown samples", () => {
  const result = parseHostReport(JSON.stringify({ today: day, stale: true, latest: { secret: "never-render" } }));
  expect(result.stale).toBe(true);
  expect(result.rows[1]).toEqual({ name: "Worker", ok: 4, failed: 1, unknown: 2 });
  expect(result.missing).toBe(3);
  expect(JSON.stringify(result)).not.toContain("never-render");
  expect(parseHostReport(JSON.stringify(day)).latency).toBe("—");
});

it("rejects partial or inconsistent exports", () => {
  for (const invalid of [{ missing: 2 }, { checks: {} }, { sampled: -1 }, { date: "2026-02-31" },
    { checks: { ...checks, mysql: { ok: 7, failed: 1, unknown: 0 } } }]) {
    expect(() => parseHostReport(JSON.stringify({ ...day, ...invalid }))).toThrow();
  }
});
