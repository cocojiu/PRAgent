import { describe, expect, it } from "vitest";
import { createApp } from "vue";
import Metrics from "./components/LlmEvaluationReportMetrics.vue";
import { evaluationRate, observedCount, reportRate } from "./evaluationRate";

const emptyPredictions = {
  sampleCount: 2, blockers: [], expectedFindings: 1, predictedFindings: 0,
  precision: 0, recall: 0, anchorRate: 0, duplicateRate: 0, parseFailureRate: 0
};

describe("evaluation report rates", () => {
  it("renders the denominator explanation alongside execution failures", () => {
    const report = { ...emptyPredictions, id: 1, metrics: { transportFailures: 1, transportFailureRate: 0.5 } };
    const host = document.createElement("div");
    const app = createApp(Metrics, { report });
    app.mount(host);
    try {
      expect(host.textContent).toContain("没有样本产生发现");
      expect(host.textContent).toContain("无法计算 / 0.0%");
      expect(host.textContent).toContain("请核对失败记录");
      expect(host.textContent).toContain("1 / 50.0%");
    } finally {
      app.unmount();
    }
  });

  it("uses the observed sample count for costs and reports mismatched splits", () => {
    const report = {
      ...emptyPredictions, sampleCount: 4, totalTokens: 123, totalCost: 0.03,
      sourceRepositoryCount: 2, fixedRegressionSamples: 3, rollingObservationSamples: 1,
      blockers: ["DATASET_SAMPLE_COUNT_MISMATCH:2/4", "DATASET_FIXED_SPLIT_COUNT_MISMATCH:1/3",
        "DATASET_REPOSITORY_COUNT_MISMATCH:1/2", "DATASET_FINGERPRINT_MISMATCH"]
    };
    const host = document.createElement("div");
    const app = createApp(Metrics, { report });
    app.mount(host);
    try {
      expect(host.textContent).toContain("2 / 4");
      expect(host.textContent).toContain("1 / 3");
      expect(host.textContent).toContain("样本指纹与清单不一致");
      expect(host.querySelectorAll("strong")).toHaveLength(3);
      expect(host.textContent).toContain("61.5 / ¥0.015000（估算）");
    } finally {
      app.unmount();
    }
  });

  it("does not infer a valid denominator from incomplete or conflicting evidence", () => {
    const mismatch = "DATASET_SAMPLE_COUNT_MISMATCH:1/2";
    expect(observedCount(2, undefined)).toBeUndefined();
    expect(observedCount(2, [])).toBe(2);
    expect(observedCount(2, [mismatch, mismatch])).toBeUndefined();
    expect(observedCount(4, [mismatch])).toBeUndefined();
    expect(observedCount(2, ["DATASET_SAMPLE_COUNT_MISMATCH:bad"])).toBeUndefined();
    expect(observedCount(2, ["DATASET_SAMPLE_COUNT_MISMATCH:3/2"])).toBe(3);
    expect(reportRate({ ...emptyPredictions, blockers: ["DATASET_SAMPLE_COUNT_MISMATCH:0/2"] },
      "parseFailureRate")).toBe("无法计算");
  });

  it.each([
    [0, 0, "无法计算 / 无法计算"],
    [2, 0, "0.0 / 未计价或无可确认费用"],
    [2, 0.000001, "0.0 / 低于 ¥0.000001（估算）"]
  ] as const)("renders average usage for %i observations at cost %f", (sampleCount, totalCost, expected) => {
    const host = document.createElement("div");
    const app = createApp(Metrics, { report: { ...emptyPredictions, sampleCount, totalCost, totalTokens: 0 } });
    app.mount(host);
    try {
      expect(host.textContent).toContain(expected);
      expect(host.textContent).not.toContain("¥0.000000");
    } finally {
      app.unmount();
    }
  });

  it("distinguishes a missed positive from rates without predictions", () => {
    expect(reportRate(emptyPredictions, "recall")).toBe("0.0%");
    expect(reportRate(emptyPredictions, "parseFailureRate")).toBe("0.0%");
    for (const metric of ["precision", "anchorRate", "duplicateRate"] as const) {
      expect(reportRate(emptyPredictions, metric)).toBe("无法计算");
    }
  });

  it("keeps measurable zero precision when there are only false positives", () => {
    const report = { ...emptyPredictions, expectedFindings: 0, predictedFindings: 1 };
    expect(reportRate(report, "precision")).toBe("0.0%");
    expect(reportRate(report, "recall")).toBe("无法计算");
  });

  it("handles missing, invalid and empty counts without inventing a rate", () => {
    expect(evaluationRate(undefined, 2)).toBe("未记录");
    expect(evaluationRate(0, undefined)).toBe("未记录");
    expect(evaluationRate(Number.NaN, 2)).toBe("未记录");
    expect(evaluationRate(1.1, 2)).toBe("未记录");
    expect(evaluationRate(0, -1)).toBe("未记录");
    expect(evaluationRate(0, 0)).toBe("无法计算");
    expect(evaluationRate(0.3333, 3)).toBe("33.3%");
  });
});
