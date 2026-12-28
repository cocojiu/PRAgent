import { describe, expect, it } from "vitest";
import type { ReviewEfficiency } from "@/types";
import { averageCost, costNumber, efficiencyTrend, hitRate, qualityWarning, yuan } from "./reviewEfficiency";

const point: ReviewEfficiency = {
  dimension: "day", label: "2026-12-28", tasks: 5, pullRequests: 2, calls: 8, uncertain: 0, missing: 0,
  accountedCost: "0.400000", reused: 1, missed: 3, sameHead: 4, bypassed: 2, savedTokens: 120
};

it("compares task-weighted equal windows only with sufficient evidence", () => {
  const day = { date: "12-25", taskCount: 30, parseSuccessRate: "95%", fallbackRate: "1%", partialFallbackRate: "5%" };
  expect(qualityWarning([])).toBe("");
  expect(qualityWarning([day, { ...day, taskCount: 29 }])).toContain("不足");
  expect(qualityWarning([day, { ...day, fallbackRate: "—" }])).toContain("数据不完整");
  expect(qualityWarning([day, { ...day, parseSuccessRate: "90%", fallbackRate: "6%" }]))
    .toContain("解析率下降 5.0 个百分点，兜底率上升 5.0 个百分点");
  expect(qualityWarning([day, day, day, day, { ...day, taskCount: 1, partialFallbackRate: "99%" }])).toBe("");
});

describe("review efficiency", () => {
  it("uses distinct PRs and only eligible lookups", () => {
    expect(hitRate(point)).toBe("25.0%");
    expect(hitRate({ ...point, missed: 0, reused: 0 })).toBe("—");
    expect(averageCost(point)).toBe(0.2);
    expect(averageCost({ ...point, accountedCost: "0" })).toBe(0);
    expect(averageCost({ ...point, missing: 1 })).toBeNull();
    expect(averageCost({ ...point, uncertain: 1 })).toBeNull();
    expect(averageCost({ ...point, pullRequests: 0 })).toBeNull();
  });

  it("keeps unmeasured days separate from zero", () => {
    const options = efficiencyTrend([point, { ...point, missing: 5, accountedCost: null }]);
    const series = options.series as Array<{ data: unknown[] }>;
    expect(series.map(row => row.data)).toEqual([[8, null], [0.4, null]]);
    expect(yuan(0.0000001)).toBe("< ¥0.000001");
    expect(yuan(costNumber("0"))).toBe("¥0.00");
    for (const value of [null, undefined, "", " ", "-1", "2 CNY", "Infinity"]) {
      expect(yuan(costNumber(value))).toBe("—");
    }
  });
});
