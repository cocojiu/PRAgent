import { expect, it } from "vitest";
import { budgetTrend, compareCosts } from "./costInsights";

const days = ["1", "3", "5"].map((accountedCost, i) => ({
  dimension: "day" as const, label: "2024-02-0" + (i + 1), tasks: 1, pullRequests: 1, calls: 1, uncertain: 0,
  missing: 0, accountedCost, reused: 0, missed: 0, sameHead: 0, bypassed: 0, savedTokens: 0
}));
it("projects the leap month from consecutive completed days only", () => {
  const today = "2024-02-04";
  expect(budgetTrend([...days, { ...days[0], label: today }], false, today))
    .toMatchObject({ forecast: 87, typical: 2, spike: true });
  expect(budgetTrend(days, true, today)).toBeNull();
  expect(budgetTrend(days, false, "2024-02-05")).toBeNull();
  expect(budgetTrend(days.slice(1), false, today)).toBeNull();
  expect(budgetTrend([...days, { ...days[0], label: today, uncertain: 1 }], false, "2024-02-05")).toBeNull();
});

it("stops at older gaps or unsettled days without dropping the usable suffix", () => {
  const today = "2024-02-04";
  for (const older of [{ label: "2024-01-30" }, { label: "2024-01-31", missing: 1 }]) {
    const rows = [{ ...days[0], ...older }, ...days].reverse();
    expect(budgetTrend(rows, false, today)).toEqual(budgetTrend(days, false, today));
  }
  const fortnight = Array.from({ length: 16 }, (_, i) => ({
    ...days[0], label: new Date(Date.parse(today) - (i + 1) * 86400000).toISOString().slice(0, 10)
  }));
  expect(budgetTrend(fortnight, false, today)?.days).toBe(14);
  expect(budgetTrend([...days, days[2]], false, today)).toBeNull();
});

const scope = { tenant: "t", repository: "repo", currency: "CNY", cohort: "a", model: "m" };
const full = ["a", "b", "c"].map(caseId => ({ ...scope, caseId, costMicros: 100 }));
const input = (incremental: unknown) => JSON.stringify({ ...scope, full, incremental });
it("pairs unordered cases, ranks outliers, and preserves increased costs", () => {
  const stats = compareCosts(input([{ ...full[2], costMicros: 400 }, full[1], full[0]]));
  expect(stats.saving).toBe(-100);
  expect(stats.top[0]).toMatchObject({ id: "c", unusual: true, baseline: 100 });
  const zero = full.map(row => ({ ...row, costMicros: 0 }));
  expect(compareCosts(JSON.stringify({ ...scope, full: zero, incremental: zero })).saving).toBeNull();
});
it("rejects scope mismatch, unsafe amounts and missing or duplicate cases", () => {
  for (const change of [{ tenant: "x" }, { repository: "x" }, { currency: "USD" }, { caseId: "b" },
    { costMicros: -1 }, { costMicros: Number.MAX_SAFE_INTEGER }, { caseId: "z" }]) {
    expect(() => compareCosts(input([{ ...full[0], ...change }, ...full.slice(1)]))).toThrow();
  }
  expect(() => compareCosts(input([]))).toThrow();
});
