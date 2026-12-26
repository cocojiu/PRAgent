/// <reference types="node" />
import { createHash, webcrypto } from "node:crypto";
import { createApp, defineComponent, h, nextTick, type App } from "vue";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import type * as ConfigApi from "@/api/config";

/* eslint-disable vue/one-component-per-file -- Lightweight component stubs for this workbench test. */

const api = vi.hoisted(() => ({ load: vi.fn(), start: vi.fn(), cancel: vi.fn(), reports: vi.fn(), download: vi.fn() }));
vi.mock("@/api/config", async (original) => ({
  ...await original<typeof ConfigApi>(),
  exportLlmEvaluationReport: api.download,
  fetchLlmEvaluationRun: api.load,
  startLlmEvaluationRun: api.start,
  cancelLlmEvaluationRun: api.cancel,
  fetchLlmEvaluationReports: api.reports
}));
vi.mock("element-plus/es/components/message/index.mjs", () => ({ ElMessage: { success: vi.fn(), error: vi.fn() } }));
import Workbench from "./LlmEvaluationWorkbench.vue";

let app: App | null;
let host: HTMLDivElement;
const run = { runId: "saved-run", runKey: "saved-diagnostic", status: "COMPLETE", totalSamples: 2,
  completedSamples: 2, totalTokens: 19058, totalCost: 0.060352,
  diagnostics: { sampleIds: ["pr-89", "pr-97"], samples: [] } };
const flush = async () => { await Promise.resolve(); await nextTick(); await Promise.resolve(); await nextTick(); };
const load = async (id = " saved-run ") => {
  const input = host.querySelector<HTMLInputElement>('input[aria-label="已有运行 ID"]')!;
  input.value = id;
  input.dispatchEvent(new Event("input"));
  await nextTick();
  [...host.querySelectorAll("button")].find(button => button.textContent === "查看已有运行")!.click();
  await flush();
};

beforeEach(async () => {
  vi.useFakeTimers();
  vi.resetAllMocks();
  api.reports.mockResolvedValue([]);
  api.load.mockResolvedValue(run);
  host = document.createElement("div");
  document.body.append(host);
  app = createApp(Workbench);
  app.directive("loading", () => {});
  app.component("ElInput", defineComponent({ props: { modelValue: { type: String, default: "" } }, emits: ["update:modelValue"],
    setup: (props, { emit, attrs }) => () => h("input", { ...attrs, value: props.modelValue,
      onInput: (event: Event) => emit("update:modelValue", (event.target as HTMLInputElement).value) }) }));
  app.component("ElButton", defineComponent({ props: { loading: Boolean, disabled: Boolean },
    setup: (props, { slots }) => () => h("button", { disabled: props.loading || props.disabled }, slots.default?.()) }));
  app.component("ElAlert", defineComponent({ props: { title: { type: String, default: "" } },
    setup: (props, { slots }) => () => h("div", [props.title, slots.default?.()]) }));
  for (const name of ["ElTable", "ElTag"]) app.component(name, defineComponent({ setup: (_, { slots }) => () => h("div", slots.default?.()) }));
  app.component("ElSwitch", defineComponent({
    props: { modelValue: Boolean, activeText: { type: String, default: "" } }, emits: ["update:modelValue", "change"],
    setup: (props, { emit }) => () => h("button", { onClick: () => {
      emit("update:modelValue", !props.modelValue);
      emit("change", !props.modelValue);
    } }, props.activeText)
  }));
  for (const name of ["ElTableColumn", "ElInputNumber"]) app.component(name, defineComponent({ setup: () => () => null }));
  app.mount(host);
  await flush();
});
afterEach(() => { app?.unmount(); app = null; host.remove(); vi.useRealTimers(); });

it("renders saved finding details only for samples with signals", async () => {
  api.load.mockResolvedValueOnce({ ...run, diagnostics: { ...run.diagnostics, samples: [
    { sampleId: "pr-89", status: "SUCCEEDED", predictedFinding: true, retainedFinding: true, findingSignals: [
      { source: "LLM", dimension: "DATA", severity: "HIGH", confidence: "MEDIUM",
        verification: "VERIFIED", fileOrdinal: 2, lineNumber: 42 }
    ] },
    { sampleId: "pr-97", status: "SUCCEEDED", predictedFinding: true }
  ] } });
  await load();
  const details = host.querySelectorAll<HTMLDetailsElement>(".evaluation-run-panel details");
  expect(details).toHaveLength(1);
  expect(details[0]?.querySelector("li")?.textContent).toContain("计入对比");
  expect([...host.querySelectorAll(".run-limit span")].map(el => el.textContent)).toEqual([
    "最大并发", "最大 Token 数", "最大估算费用（元）", "最长运行时间（秒）"
  ]);
  expect(details[0]?.querySelector("summary")?.textContent).toContain("pr-89 · 发现详情");
  details[0]?.querySelector("summary")?.click();
  expect(details[0]?.open).toBe(true);
  expect(details[0]?.querySelector("li")?.textContent).toContain("文件 #2 · 第 42 行");
  expect(api.start).not.toHaveBeenCalled();
});

it("opts into compact prompts only for selected samples and resets on leaving diagnostics", async () => {
  const click = async (text: string) => {
    [...host.querySelectorAll("button")].find(button => button.textContent === text)!.click();
    await flush();
  };
  const toggle = "指定样本诊断（不生成质量报告）";
  api.start.mockResolvedValue({ ...run, diagnostics: { ...run.diagnostics, extendedChunkOutput: true, promptVersion: "review-prompt-v5-compact-v1" } });
  await click(toggle);
  const input = host.querySelector<HTMLInputElement>('input[aria-label="诊断样本 ID"]')!;
  expect(host.textContent).toContain("同批样本共享令牌和费用上限");
  input.value = "pr-78,pr-67";
  input.dispatchEvent(new Event("input"));
  await click("试用 2,048 Token 分块输出");
  await click("试用精简提示（仅主审和分块）");
  await click("启动诊断");
  expect(api.start.mock.calls[0]?.[0]).toMatchObject({ compactPrompt: true, extendedChunkOutput: true, sampleIds: ["pr-78", "pr-67"] });
  expect(host.textContent).toContain("分块输出上限 2,048 Token，思考预算 256 Token");
  expect(host.textContent).toContain("主审与分块提示版本：review-prompt-v5-compact-v1");
  await click(toggle);
  await click("启动评估");
  expect(api.start).toHaveBeenCalledTimes(2);
  expect(api.start.mock.calls[1]?.[0].compactPrompt).toBeUndefined();
  await click(toggle);
  await click("启动诊断");
  expect(api.start).toHaveBeenCalledTimes(3);
  expect(api.start.mock.calls[1]?.[0].extendedChunkOutput).toBeUndefined();
  expect(api.start.mock.calls[2]?.[0].extendedChunkOutput).toBeUndefined();
  expect(api.start.mock.calls[2]?.[0].compactPrompt).toBeUndefined();
});

it("reads saved diagnostics without starting a run or polling terminal results", async () => {
  await load();
  expect(api.load).toHaveBeenCalledWith("saved-run", { signal: expect.any(AbortSignal) });
  expect(host.textContent).toContain("saved-diagnostic：COMPLETE");
  expect(host.textContent).toContain("历史记录未提供");
  expect(host.textContent).toContain("19058 tokens");
  expect(host.textContent).toContain("运行 ID：saved-run");
  await vi.advanceTimersByTimeAsync(6000);
  expect(api.load).toHaveBeenCalledTimes(1);
  expect(api.start).not.toHaveBeenCalled();
});

it("rejects blank IDs and clears stale results when loading fails", async () => {
  await load(" ");
  expect(api.load).not.toHaveBeenCalled();
  expect(host.textContent).toContain("请输入有效的已有运行 ID");
  await load();
  api.load.mockRejectedValueOnce(new Error("运行不存在或无访问权限"));
  await load("missing-run");
  expect(host.textContent).toContain("运行不存在或无访问权限");
  expect(host.textContent).not.toContain("saved-diagnostic：COMPLETE");
  expect(api.start).not.toHaveBeenCalled();
});

it("resumes status polling for an active run and stops at completion", async () => {
  api.load.mockResolvedValueOnce({ ...run, status: "RUNNING" });
  await load();
  await flush();
  await vi.advanceTimersByTimeAsync(6000);
  expect(api.load).toHaveBeenCalledTimes(2);
  expect(host.textContent).toContain("saved-diagnostic：COMPLETE");
  expect(api.start).not.toHaveBeenCalled();
});

it("does not resume polling after an in-flight read completes on an unmounted page", async () => {
  let finish!: (value: typeof run) => void;
  api.load.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  await load();
  app!.unmount();
  app = null;
  finish({ ...run, status: "RUNNING" });
  await flush();
  await vi.advanceTimersByTimeAsync(6000);
  expect(api.load).toHaveBeenCalledTimes(1);
  expect(api.start).not.toHaveBeenCalled();
});

it("keeps only one poll in flight when a status request is slow", async () => {
  let finish!: (value: typeof run) => void;
  api.load.mockResolvedValueOnce({ ...run, status: "RUNNING" });
  api.load.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  await load();
  await vi.advanceTimersByTimeAsync(10000);
  expect(api.load).toHaveBeenCalledTimes(2);
  finish(run);
  await flush();
  await vi.advanceTimersByTimeAsync(6000);
  expect(host.textContent).toContain("saved-diagnostic：COMPLETE");
  expect(api.load).toHaveBeenCalledTimes(2);
});

it("ignores a start response after the page is unmounted", async () => {
  let finish!: (value: typeof run) => void;
  api.start.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  [...host.querySelectorAll("button")].find(button => button.textContent === "启动评估")!.click();
  await flush();
  app!.unmount();
  app = null;
  finish({ ...run, status: "RUNNING" });
  await flush();
  await vi.advanceTimersByTimeAsync(6000);
  expect(api.load).not.toHaveBeenCalled();
});

it("resumes polling when cancelling a running evaluation fails", async () => {
  api.load.mockResolvedValue({ ...run, status: "RUNNING" });
  api.cancel.mockRejectedValueOnce(new Error("temporary failure"));
  await load();
  [...host.querySelectorAll("button")].find(button => button.textContent === "取消运行")!.click();
  await flush();
  const previousCalls = api.load.mock.calls.length;
  api.load.mockResolvedValueOnce(run);
  await vi.advanceTimersByTimeAsync(4000);
  expect(api.load.mock.calls.length).toBeGreaterThan(previousCalls);
  expect(host.textContent).toContain("saved-diagnostic：COMPLETE");
});

it("does not allow an old running response to overwrite cancellation", async () => {
  let finish!: (value: typeof run) => void;
  api.load.mockResolvedValueOnce({ ...run, status: "RUNNING" });
  api.load.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  api.cancel.mockResolvedValueOnce({ ...run, status: "CANCELLED" });
  await load();
  const signal = api.load.mock.calls[1]![1].signal as AbortSignal;
  [...host.querySelectorAll("button")].find(button => button.textContent === "取消运行")!.click();
  await flush();
  expect(signal.aborted).toBe(true);
  finish({ ...run, status: "RUNNING" });
  await flush();
  await vi.advanceTimersByTimeAsync(6000);
  expect(host.textContent).toContain("saved-diagnostic：CANCELLED");
  expect(api.load).toHaveBeenCalledTimes(2);
});

it("ignores an old poll when switching to another saved run", async () => {
  let finish!: (value: typeof run) => void;
  const other = { ...run, runId: "other-run", runKey: "other-diagnostic" };
  api.load.mockResolvedValueOnce({ ...run, status: "RUNNING" });
  api.load.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  api.load.mockResolvedValueOnce(other);
  await load();
  await load("other-run");
  finish({ ...run, status: "RUNNING" });
  await flush();
  expect(host.textContent).toContain("other-diagnostic：COMPLETE");
  expect(host.textContent).not.toContain("saved-diagnostic：RUNNING");
});

it("bounds transient error retries and retains the last successful state", async () => {
  api.load.mockResolvedValueOnce({ ...run, status: "RUNNING" });
  api.load.mockRejectedValue(new Error("temporarily unavailable"));
  await load();
  await vi.advanceTimersByTimeAsync(120000);
  expect(api.load).toHaveBeenCalledTimes(5);
  expect(host.textContent).toContain("saved-diagnostic：RUNNING");
  expect(host.textContent).toContain("状态更新");
  expect(host.textContent).toContain("temporarily unavailable");
  api.load.mockResolvedValue(run);
  [...host.querySelectorAll("button")].find(button => button.textContent === "刷新运行状态")!.click();
  await flush();
  expect(host.textContent).toContain("saved-diagnostic：COMPLETE");
});

it("pauses in a hidden page and reads once when visible again", async () => {
  api.load.mockResolvedValue({ ...run, status: "RUNNING" });
  await load();
  const descriptor = Object.getOwnPropertyDescriptor(document, "hidden");
  try {
    Object.defineProperty(document, "hidden", { configurable: true, value: true });
    document.dispatchEvent(new Event("visibilitychange"));
    const before = api.load.mock.calls.length;
    await vi.advanceTimersByTimeAsync(10000);
    expect(api.load).toHaveBeenCalledTimes(before);
    api.load.mockResolvedValueOnce(run);
    Object.defineProperty(document, "hidden", { configurable: true, value: false });
    document.dispatchEvent(new Event("visibilitychange"));
    await flush();
    expect(api.load).toHaveBeenCalledTimes(before + 1);
    expect(host.textContent).toContain("saved-diagnostic：COMPLETE");
  } finally {
    if (descriptor) Object.defineProperty(document, "hidden", descriptor);
    else Reflect.deleteProperty(document, "hidden");
  }
});

it("does not regress a terminal run when manually refreshing its state", async () => {
  await load();
  api.load.mockResolvedValueOnce({ ...run, status: "RUNNING" });
  [...host.querySelectorAll("button")].find(button => button.textContent === "刷新运行状态")!.click();
  await flush();
  await vi.advanceTimersByTimeAsync(6000);
  expect(host.textContent).toContain("saved-diagnostic：COMPLETE");
  expect(api.load).toHaveBeenCalledTimes(2);
});

it.each(["json", "html"])("downloads only verified %s bytes and rejects altered content", async format => {
  api.reports.mockResolvedValueOnce([{ id: 10, status: "PROVISIONAL", lifecycleStatus: "ACTIVE",
    blockers: ["TRANSPORT_FAILURE_RATE_ABOVE_5"], metrics: {}, sampleCount: 20 }]);
  const click = (name: string) => [...host.querySelectorAll("button")].find(b => b.textContent === name)!.click();
  click("刷新报告");
  await flush();
  expect(host.textContent).toContain("无法复核");
  const content = format === "json" ? '{"id":10,"name":"样本"}' : "<p>样本</p>";
  const result = { reportId: 10, format, content, contentSha256: createHash("sha256").update(content).digest("hex") };
  api.download.mockResolvedValueOnce(result).mockResolvedValueOnce({ ...result, content: content + "!" });
  const save = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
  const create = vi.fn(() => "blob:verified");
  vi.stubGlobal("crypto", webcrypto);
  vi.stubGlobal("URL", { createObjectURL: create, revokeObjectURL: vi.fn() });
  try {
    vi.useRealTimers();
    click("导出 " + format.toUpperCase());
    await vi.waitFor(() => expect(save).toHaveBeenCalledOnce());
    expect((save.mock.instances[0] as HTMLAnchorElement).download).toBe("repoguard-evaluation-10." + format);
    expect(create).toHaveBeenCalledWith(expect.objectContaining({ size: new TextEncoder().encode(content).length }));
    click("导出 " + format.toUpperCase());
    const { ElMessage } = await import("element-plus/es/components/message/index.mjs");
    await vi.waitFor(() => expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining("校验失败")));
    expect(create).toHaveBeenCalledOnce();
    expect(save).toHaveBeenCalledOnce();
  } finally {
    save.mockRestore();
    vi.unstubAllGlobals();
  }
});
