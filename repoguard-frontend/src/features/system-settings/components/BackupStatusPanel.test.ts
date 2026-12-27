import { createApp, defineComponent, h, nextTick, type App } from "vue";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { BackupStatus } from "@/types";
import Panel from "./BackupStatusPanel.vue";

/* eslint-disable vue/one-component-per-file -- Small UI stubs exercise the real panel and its async refresh lifecycle. */
const api = vi.hoisted(() => ({ fetch: vi.fn() }));
vi.mock("@/api/config", () => ({ fetchBackupStatus: api.fetch }));
let app: App | undefined;
let host: HTMLDivElement;
const flush = async () => { for (let i = 0; i < 6; i++) { await Promise.resolve(); await nextTick(); } };
const result = (status = "SUCCESS_RECORDED", checkedAt = "2026-10-09T08:00:00Z") => ({
  status, checkedAt, maxAgeHours: 48, retained: 3, archiveBytes: 1048576
}) as BackupStatus;
const deferred = <T>() => {
  let resolve!: (value: T) => void; let reject!: (reason: unknown) => void;
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
};
const mount = async () => {
  app = createApp(Panel);
  app.component("ElButton", defineComponent({ props: { loading: Boolean },
    setup: (props, { slots }) => () => h("button", { disabled: props.loading }, slots.default?.()) }));
  app.component("ElAlert", defineComponent({ props: { title: { type: String, default: "" }, type: { type: String, default: "" } },
    setup: (props) => () => h("div", { role: "alert", "data-type": props.type }, props.title) }));
  app.component("ElDescriptions", defineComponent({ setup: (_, { slots }) => () => h("dl", slots.default?.()) }));
  app.component("ElDescriptionsItem", defineComponent({ props: { label: { type: String, default: "" } },
    setup: (props, { slots }) => () => h("div", [props.label, slots.default?.()]) }));
  app.mount(host); await flush();
};
beforeEach(() => { vi.resetAllMocks(); host = document.createElement("div"); document.body.append(host); api.fetch.mockResolvedValue(result()); });
afterEach(() => { app?.unmount(); app = undefined; host.remove(); });

describe("backup record refresh", () => {
  it.each([
    [1, 10, 2000, "已匹配"],
    [2, 10, 2000, "执行失败"],
    [3, -86400, 2000, "未按时触发"],
    [3, null, 2000, "未按时触发"],
    [0, 10, 2000, "证据不足"],
    [4, 10, 300, "运行中"],
    [1, 10, 9000, "记录过期"],
    [1, -86400, 2000, "证据不足"]
  ] as const)("shows timer evidence %s independently of manual success at %s / %s", async (timerResult, offset, age, expected) => {
    const timerDue = Date.parse("2026-10-08T12:00:00Z") / 1000;
    const now = timerDue + (timerResult === 4 ? 400 : 10000);
    api.fetch.mockResolvedValueOnce({ ...result("SUCCESS_RECORDED", new Date(now * 1000).toISOString()), metrics: {
      sampled: now, integrity: 1, inspected: now, timerDue, timerAt: offset == null ? 0 : timerDue + offset,
      timerChecked: now - age, timerResult
    } });
    await mount();
    const panel = host.querySelector('[aria-label="灾备健康"]')!;
    expect(panel.textContent).toContain("定时执行");
    expect(panel.textContent).toContain(expected);
    expect(panel.textContent).toContain("本地完整性通过");
  });
  it("separates dated verification evidence from storage projections and PITR coverage", async () => {
    const now = Date.parse(result().checkedAt) / 1000;
    api.fetch.mockResolvedValueOnce({ ...result(), metrics: {
      sampled: now, free: 1073741824, inspected: now, integrity: 1, schema: 110,
      recoverySeconds: 61, rto: 60, lossSeconds: 0, rpo: 0, drills: 4, met: 3,
      binlogAt: now - 8000, binlogOk: 1, offsiteAt: now - 20, offsiteOk: 0,
      at0: now, size0: 1024, duration0: 20, space0: 1073741824,
      at1: now - 86400, size1: 512, duration1: 10, space1: 1342177280
    } });
    await mount();
    const panel = host.querySelector('[aria-label="灾备健康"]')!;
    expect(panel.textContent).toContain("记录过期");
    expect(panel.textContent).toContain("失败");
    expect(panel.textContent).toContain("未验证");
    expect(panel.textContent).toContain("2 天");
    expect(panel.textContent).toContain("V110");
    expect(panel.textContent).toContain("75.0%");
    expect(panel.textContent).toContain("超出恢复目标");
    expect(panel.querySelectorAll("tbody tr")).toHaveLength(2);
  });
  it("distinguishes a legacy snapshot from a recorded rehearsal and an expired one", async () => {
    await mount();
    expect(host.textContent).toContain("缺少隔离恢复演练成功记录");
    api.fetch.mockResolvedValueOnce({ ...result(), restoreVerified: true });
    host.querySelector("button")!.click(); await flush();
    expect(host.textContent).toContain("该次备份已通过隔离恢复演练");
    expect(host.textContent).not.toContain("缺少隔离恢复演练成功记录");
    api.fetch.mockResolvedValueOnce({ ...result("STALE"), restoreVerified: true });
    host.querySelector("button")!.click(); await flush();
    expect(host.textContent).toContain("备份已过期");
  });

  it("retains the last query while refreshing and after failure with an explicit stale label", async () => {
    await mount(); const previousText = host.querySelector("dl")!.textContent;
    const pending = deferred<BackupStatus>(); api.fetch.mockReturnValueOnce(pending.promise);
    host.querySelector("button")!.click(); await flush();
    expect(host.querySelector("dl")!.textContent).toBe(previousText);
    expect(host.textContent).toContain("当前显示上次查询结果"); expect(host.textContent).toContain("尚未确认最新状态");
    expect(host.querySelector("button")!.disabled).toBe(true);
    pending.reject(new Error("read offline")); await flush();
    expect(host.textContent).toContain("read offline"); expect(host.querySelector("dl")!.textContent).toBe(previousText);
    expect(host.textContent).toContain("上次查询结果：最近执行记录成功");
    expect(host.querySelector("button")!.disabled).toBe(false);
    expect(host.textContent).toContain("执行记录成功不等于备份可恢复");
  });

  it("replaces the retained record and clears its warning after a successful query", async () => {
    await mount(); api.fetch.mockRejectedValueOnce(new Error("offline"));
    host.querySelector("button")!.click(); await flush();
    api.fetch.mockResolvedValueOnce(result("FAILED", "2026-10-09T09:00:00Z"));
    host.querySelector("button")!.click(); await flush();
    expect(host.textContent).toContain("最近执行失败"); expect(host.textContent).not.toContain("当前显示上次查询结果");
    expect(host.textContent).not.toContain("offline"); expect(host.textContent).not.toContain("最近执行记录成功");
    expect(host.querySelector("dl")!.textContent).toContain("17:00:00");
  });

  it("does not invent a last successful query when the initial read fails", async () => {
    api.fetch.mockRejectedValueOnce(new Error("first read offline")); await mount();
    expect(host.querySelector("dl")).toBeNull(); expect(host.textContent).toContain("first read offline");
    expect(host.textContent).not.toContain("当前显示上次查询结果");
  });

  it("refreshes on a minute boundary and stops after unmount", async () => {
    vi.useFakeTimers();
    try {
      await mount();
      expect(api.fetch).toHaveBeenCalledTimes(1);
      api.fetch.mockResolvedValueOnce(result("STALE"));
      await vi.advanceTimersByTimeAsync(60000);
      expect(host.textContent).toContain("备份已过期");
      app!.unmount(); app = undefined;
      await vi.advanceTimersByTimeAsync(60000);
      expect(api.fetch).toHaveBeenCalledTimes(2);
    } finally { vi.useRealTimers(); }
  });

  it("aborts the read on unmount and ignores its late result", async () => {
    const pending = deferred<BackupStatus>(); api.fetch.mockReturnValueOnce(pending.promise); await mount();
    const signal = api.fetch.mock.calls[0]![0].signal as AbortSignal;
    app!.unmount(); app = undefined; expect(signal.aborted).toBe(true);
    pending.resolve(result()); await flush(); expect(host.textContent).toBe("");
  });
});
