import { createApp } from "vue";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { LlmEvaluationReport } from "@/types";
import History from "./components/LlmEvaluationHistory.vue";
import { blockerSummary, budgetHint, checkExport, reportHistory, usageDelta } from "./evaluationHistory";

const report = (id: number, changes: Partial<LlmEvaluationReport> = {}) => ({
  id, model: "example", provider: "provider", datasetId: "fixed", datasetVersion: "v1",
  sampleFingerprint: "a".repeat(64), status: "COMPLETED", lifecycleStatus: "ACTIVE", authorized: true,
  sampleCount: 2, blockers: [], totalCost: 0.1, totalTokens: 100, precision: 1, recall: 0,
  expectedFindings: 1, predictedFindings: 1, ...changes
} as LlmEvaluationReport);

const historyApp = (current: LlmEvaluationReport, reports: LlmEvaluationReport[]) =>
  createApp(History, { current, reports });

describe("evaluation history", () => {
  it("filters incomparable runs and orders by ID relative to the selection", () => {
    const rows = [report(20), report(1), report(2, { model: "other" }), report(3, { sampleCount: 3 }),
      report(4, { datasetVersion: "v2" }), report(5, { sampleFingerprint: "b".repeat(64) }),
      report(6, { blockers: ["DATASET_SAMPLE_COUNT_MISMATCH:1/2"] }),
      report(7, { blockers: ["DATASET_FINGERPRINT_MISMATCH"] }),
      report(8, { lifecycleStatus: "DELETED" }), report(9), report(10, { authorized: false })];
    expect(reportHistory(rows, report(11)).map(row => row.id)).toEqual([11, 9, 1]);
    expect(reportHistory(rows, report(11, { sampleFingerprint: "" }))).toEqual([]);
    expect(reportHistory(Array.from({ length: 12 }, (_, i) => report(i)), report(12))).toHaveLength(6);
  });

  it("shows the prior comparable run and treats unknown cost separately", () => {
    const host = document.createElement("div");
    const app = historyApp(report(2, { totalTokens: 75, totalCost: 0 }), [report(1)]);
    app.mount(host);
    try {
      expect(host.textContent).toContain("减少 25.0%");
      expect(host.textContent).toContain("估算费用无法比较");
      expect(host.querySelectorAll("tbody tr")).toHaveLength(2);
    } finally {
      app.unmount();
    }
    expect(usageDelta(12, 10)).toBe("增加 20.0%");
    expect(usageDelta(0, 0)).toBe("无法比较");
    expect(usageDelta(1, 1)).toBe("持平");
  });
});

describe("report export", () => {
  const data = { reportId: 1, content: "样本", format: "json", contentSha256: "00".repeat(32) };
  afterEach(() => { vi.unstubAllGlobals(); });

  it("checks metadata and the UTF-8 digest before download", async () => {
    const digest = vi.fn().mockResolvedValue(new ArrayBuffer(32));
    vi.stubGlobal("crypto", { subtle: { digest } });
    await expect(checkExport(data, 1, "json")).resolves.toBe(true);
    expect(digest).toHaveBeenCalledWith("SHA-256", new TextEncoder().encode(data.content));
    await expect(checkExport(data, 2, "json")).rejects.toThrow("不符");
    await expect(checkExport(data, 1, "html")).rejects.toThrow("不符");
    await expect(checkExport({ ...data, contentSha256: "ff".repeat(32) }, 1, "json")).rejects.toThrow("校验失败");
  });

  it("reports when Web Crypto is unavailable", async () => {
    vi.stubGlobal("crypto", {});
    await expect(checkExport(data, 1, "json")).rejects.toThrow("已取消下载");
  });
});

it("distinguishes legacy blockers from current measurements without changing release eligibility", () => {
  const legacy = report(10, { blockers: ["TRANSPORT_FAILURE_RATE_ABOVE_5"] });
  expect(blockerSummary(legacy)).toContain("无法复核");
  expect(legacy.blockers).toEqual(["TRANSPORT_FAILURE_RATE_ABOVE_5"]);
  for (const [rate, text] of [[0, "不一致"], [0.1, "超过"]] as const) {
    legacy.metrics = { transportFailureRate: rate } as LlmEvaluationReport["metrics"];
    expect(blockerSummary(legacy)).toContain(text);
  }
});

it("compares configured limits and flags joint quality and usage regressions", () => {
  const prior = report(9, { falsePositives: 0, totalTokens: 62401, codeRevision: "69856eb4" });
  const current = report(10, { falsePositives: 3, totalTokens: 175278, totalCost: 0.495072, codeRevision: "fc536592" });
  expect(budgetHint(current, 100000, 0.4)).toContain("Token和估算费用");
  expect(budgetHint(current, 175278, 0.5)).toBe("");
  expect(budgetHint(current, 175278, 0)).toContain("估算费用");
  expect(budgetHint({ ...current, authorized: false }, 1, 1)).toBe("");
  const host = document.createElement("div");
  const app = historyApp(current, [prior, current]);
  app.mount(host);
  try {
    expect(host.textContent).toContain("误报样本从 0 增至 3");
    expect(host.textContent).toContain("112877 Token");
    expect(host.textContent).toContain("69856eb4 → fc536592");
  } finally {
    app.unmount();
  }
});
