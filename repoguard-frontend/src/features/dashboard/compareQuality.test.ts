import { describe, expect, it } from "vitest";
import { compareQuality } from "./compareQuality";

const previous = { findings: 10, valid: 2, fixed: 1, falsePositive: 1, ignored: 2 };
const current = { ...previous, costYuan: 1.5, labeled: 10, missed: 1 };
const report = { dimension: "rule", name: "R1", previous, current };

describe("quality report", () => {
  it("separates coverage, decisions, fixes and independently labeled misses", () => {
    const rows = compareQuality([report, { ...report, dimension: "model" }, { ...report, dimension: "repository" }]);
    expect(rows).toHaveLength(6);
    expect(rows[0]).toMatchObject({ cost: "—", miss: "—", key: "规则 · R1" });
    expect(rows[1]).toMatchObject({ coverage: "60.0%", valid: "75.0%", adoption: "33.3%",
      falsePositive: "25.0%", miss: "10.0%", cost: "0.5" });
  });

  it("keeps empty denominators unknown", () => {
    const empty = { findings: 0, valid: 0, fixed: 0, falsePositive: 0, ignored: 0, costYuan: 0 };
    expect(compareQuality([{ ...report, current: empty }])[1]).toMatchObject({ coverage: "—", valid: "—", cost: "—" });
  });

  it("rejects inconsistent totals, duplicate groups and invalid dimensions", () => {
    expect(() => compareQuality([report, report])).toThrow();
    expect(() => compareQuality([{ ...report, dimension: "unknown" }])).toThrow();
    for (const patch of [{ missed: 12 }, { labeled: undefined }, { valid: 9 }, { costYuan: -2 }, { fixed: 0.5 }]) {
      expect(() => compareQuality([{ ...report, current: { ...current, ...patch } }])).toThrow();
    }
  });
});
