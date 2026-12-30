import { createApp, nextTick } from "vue";
import { expect, it, vi } from "vitest";
import Comparison from "./components/LlmModelComparison.vue";
import { compareModels } from "./modelComparison";

const report = (model: string, changes: Record<string, unknown> = {}) => JSON.stringify({
  model, provider: "offline", datasetId: "fixture", datasetVersion: "v1", sampleFingerprint: "b".repeat(64),
  status: "COMPLETED", lifecycleStatus: "ACTIVE", authorized: true, anonymized: true, blockers: [],
  sampleCount: 10, expectedFindings: 5, predictedFindings: 5, truePositives: 4, falsePositives: 1, falseNegatives: 1,
  precision: 0.8, recall: 0.8, anchorRate: 1, totalTokens: 500, totalCost: 0.01, totalLatencyMs: 750,
  metrics: { p95LatencyMs: 123 }, createdBy: "not-for-display", ...changes
});
const first = report("a");

it("only shortlists lower-cost alternatives with complete aligned evidence and no regression", () => {
  const settings = { promptVersion: "1", schemaVersion: "1", contextVersion: "1", chunkPolicyVersion: "1",
    ruleVersion: "1", codeRevision: "1", verifierVersion: "1", aggregationVersion: "1", temperature: 0,
    sampleCount: 30, predictedFindings: 5, truePositives: 5, falsePositives: 0, falseNegatives: 0, precision: 1, recall: 1 };
  const baseline = report("base", settings);
  const candidate = (changes = {}) => report("next", { ...settings, totalCost: 0.005, ...changes });
  expect(compareModels(baseline, candidate()).eligible).toBe(true);
  for (const change of [{ metrics: null }, { anchorRate: 0.9 }, { promptVersion: "2" }, { totalCost: 0 }]) {
    expect(compareModels(baseline, candidate(change)).eligible).toBe(false);
  }
  expect(compareModels(baseline, baseline, true).eligible).toBe(false);
});
const second = report("b", { predictedFindings: 4, falsePositives: 0, precision: 1, totalCost: 0, metrics: null });

it("compares aggregate accuracy, time and usage without retaining operator data", () => {
  const result = compareModels(first, second);
  expect(result.warning).toBe(true);
  expect(result.rows).toContainEqual(["准确率", "80.0%", "90.0%"]);
  expect(result.rows).toContainEqual(["精确率", "80.0%", "100.0%"]);
  expect(result.rows).toContainEqual(["P95 耗时", "123 ms", "未记录"]);
  expect(result.rows).toContainEqual(["总估算费用", "¥0.010000（估算）", "未计价或无可确认费用"]);
  expect(JSON.stringify(result)).not.toContain("not-for-display");
});

it("compares same-model runs explicitly and flags quality loss even with lower cost", () => {
  const changed = report("a", { truePositives: 3, falseNegatives: 2, predictedFindings: 4, precision: 0.75,
    recall: 0.6, totalTokens: 400, totalCost: 0.005 });
  const result = compareModels(first, changed, true);
  expect(result.regressions).toEqual(["漏报增加", "召回率下降", "精确率下降"]);
  expect(result.costChange).toBe("-50.0%");
  expect(result.tokenChange).toBe("-20.0%");
  expect(compareModels(first, second).costChange).toBe("无法比较");
  expect(() => compareModels(first, second, true)).toThrow();
  expect(() => compareModels(first, report("b", { precision: 0.7 }))).toThrow();
});

it("rejects incompatible, invalid or unauthorized pairs", () => {
  for (const changes of [{ model: "a" }, { sampleFingerprint: "a".repeat(64) }, { lifecycleStatus: "FROZEN" },
    { expiresAt: "2001-01-01" }, { sampleCount: 11 }, { datasetVersion: "old" }, { authorized: false },
    { anonymized: false }, { precision: 2 }, { falsePositives: 3 }, { blockers: ["DATASET_SAMPLE_COUNT_MISMATCH:8/10"] }]) {
    expect(() => compareModels(first, report("b", changes))).toThrow();
  }
  expect(() => compareModels(first, "private text")).toThrow("JSON");
});

it("clears the previous result and ignores late reads after clearing", async () => {
  const host = document.createElement("div");
  const app = createApp(Comparison);
  document.body.append(host);
  app.mount(host);
  const input = host.querySelector<HTMLInputElement>('input[type="file"]')!;
  const select = (files: unknown[]) => {
    Object.defineProperty(input, "files", { configurable: true, value: files });
    input.dispatchEvent(new Event("change"));
  };
  const file = { size: 500, text: async () => first };
  try {
    select([file, { size: 500, text: async () => second }]);
    await vi.waitFor(() => expect(host.textContent).toContain("90.0%"));
    const mode = host.querySelector<HTMLInputElement>('input[type="checkbox"]')!;
    mode.click();
    await nextTick();
    expect(host.querySelector("table")).toBeNull();
    select([{ ...file, name: "baseline.json" }, { size: 500, name: "candidate.json",
      text: async () => report("a", { anchorRate: 0.5 }) }]);
    await vi.waitFor(() => expect(host.textContent).toContain("锚点命中率下降"));
    expect(host.textContent).toContain("基准组「baseline.json」");
    host.querySelector<HTMLButtonElement>("p button")!.click();
    await nextTick();
    expect(host.textContent).toContain("基准组「candidate.json」");
    expect(host.querySelector("[role=alert]")).toBeNull();
    mode.click();
    select([file, { size: 1024 ** 2 + 1 }]);
    await nextTick();
    expect(host.querySelector("table")).toBeNull();
    expect(host.querySelector("[role=alert]")).toBeTruthy();
    let finish!: (text: string) => void;
    const delayed = new Promise<string>(resolve => { finish = resolve; });
    select([file, { size: 500, text: () => delayed }]);
    await nextTick();
    host.querySelector("button")!.click();
    finish(second);
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(host.querySelector("table")).toBeNull();
  } finally {
    app.unmount();
    host.remove();
  }
});
