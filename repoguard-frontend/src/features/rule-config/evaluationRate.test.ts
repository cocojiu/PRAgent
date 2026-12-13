import { describe, expect, it } from "vitest";
import { createApp } from "vue";
import type { LlmEvaluationReport } from "@/types";
import Metrics from "./components/LlmEvaluationReportMetrics.vue";
import { evaluationRate, reportRate } from "./evaluationRate";

const emptyPredictions = {
  sampleCount: 2, expectedFindings: 1, predictedFindings: 0,
  precision: 0, recall: 0, anchorRate: 0, duplicateRate: 0, parseFailureRate: 0
};

describe("evaluation report rates", () => {
  it("renders the denominator explanation alongside execution failures", () => {
    const report = { ...emptyPredictions, id: 1, metrics: { transportFailures: 1, transportFailureRate: 0.5 } };
    const host = document.createElement("div");
    const app = createApp(Metrics, { report: report as LlmEvaluationReport });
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
