import { createApp, nextTick, reactive } from "vue";
import { afterEach, expect, it, vi } from "vitest";
import OperationsBoard from "./OperationsBoard.vue";
import type { ReviewEfficiency } from "@/types";

vi.mock("@/components/DeferredEChartPanel.vue", () => ({ default: { render: () => null } }));

const total: ReviewEfficiency = {
  dimension: "total", label: "合计", tasks: 32, pullRequests: 4, calls: 66, uncertain: 1, missing: 0,
  accountedCost: "8.5", reused: 3, missed: 1, bypassed: 0, sameHead: 0, savedTokens: 0, p95Seconds: 12
};
const state = () => reactive({ loading: false, error: "", lastSuccessAt: "10:00", lastSuccessLabel: "7 天窗口" });

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

function render(efficiency: ReviewEfficiency[]) {
  const root = document.createElement("div");
  const healthState = state();
  const qualityState = state();
  const refresh = vi.fn();
  const app = createApp(OperationsBoard, {
    services: [{ name: "API", status: "UP" }], efficiency, quality: [], healthState, qualityState,
    limited: true, onRefresh: refresh
  });
  app.mount(root);
  const dialog = root.querySelector("dialog")!;
  dialog.showModal = () => dialog.setAttribute("open", "");
  root.querySelector("button")!.click();
  return { app, root, dialog, refresh, healthState, qualityState };
}

it("keeps unknown charges separate and identifies stale module data", async () => {
  const { app, dialog, qualityState } = render([total]);
  await nextTick();
  expect(dialog.textContent).toContain("75.0%");
  expect(dialog.textContent).toContain("12 秒");
  expect(dialog.textContent).toContain("数据不完整");
  expect(dialog.textContent).not.toContain("每 PR 均费");
  expect(dialog.textContent).toContain("2,000");
  qualityState.error = "请求失败";
  await nextTick();
  expect(dialog.textContent).toContain("请求失败");
  expect(dialog.textContent).toContain("上次成功数据");
  app.unmount();
});

it("only refreshes on opt-in, without overlap, while open and visible", async () => {
  vi.useFakeTimers();
  const hidden = vi.spyOn(document, "hidden", "get").mockReturnValue(false);
  const { app, dialog, refresh, healthState } = render([]);
  await nextTick();
  expect(dialog.textContent).toContain("暂无用量");
  vi.advanceTimersByTime(60000);
  expect(refresh).not.toHaveBeenCalled();
  const checkbox = dialog.querySelector("input")!;
  checkbox.checked = true;
  checkbox.dispatchEvent(new Event("change"));
  await nextTick();
  vi.advanceTimersByTime(60000);
  expect(refresh).toHaveBeenCalledTimes(1);
  healthState.loading = true;
  vi.advanceTimersByTime(60000);
  healthState.loading = false;
  hidden.mockReturnValue(true);
  vi.advanceTimersByTime(60000);
  hidden.mockReturnValue(false);
  dialog.dispatchEvent(new Event("close"));
  vi.advanceTimersByTime(60000);
  expect(refresh).toHaveBeenCalledTimes(1);
  app.unmount();
});
