import { expect, it, vi } from "vitest";
import { createApp, nextTick } from "vue";
import HostReport from "./HostReport.vue";
import { parseHostReport } from "./hostReport";

vi.mock("@/components/DeferredEChartPanel.vue", () => ({ default: { render: () => null } }));

const checks = Object.fromEntries(["backend", "backend-worker", "mysql", "rabbitmq", "edge"]
  .map(key => [key, { ok: 4, failed: 1, unknown: 2 }]));
const day = { date: "2026-12-30", expected: 10, sampled: 7, missing: 3, checks };

function snapshot() {
  const end = Date.parse(day.date + "T00:00:00+08:00") / 300000 + day.expected;
  return {
    today: day,
    yesterday: { ...day, date: "2026-12-29", expected: 288, missing: 281 },
    windows: [1, 6, 24].map(hours => ({
      hours, expected: hours * 12, sampled: 7, missing: hours * 12 - 7, startSlot: end - hours * 12, checks
    })),
    resources: Array.from({ length: 288 }, (_, i) => i < 281 ? null : [i === 281 ? null : 90, 1000, 9000]),
    diskDays: null
  };
}

it("checks the time range and refuses fabricated coverage and forecasts", () => {
  const input = snapshot();
  const report = parseHostReport(JSON.stringify(input));
  expect(report.periods[4].date).toBe("2026-12-29 00:50 至 2026-12-30 00:45");
  expect(report.trend?.points[280]).toBeNull();
  for (const change of [{ resources: [] }, { diskDays: 12 }, { windows: input.windows.reverse() }]) {
    expect(() => parseHostReport(JSON.stringify({ ...snapshot(), ...change }))).toThrow();
  }
});

it("switches periods and simulates thresholds using known samples only", async () => {
  const root = document.createElement("div");
  const app = createApp(HostReport);
  app.mount(root);
  const file = root.querySelector("input")!;
  Object.defineProperty(file, "files", { value: [{ size: 2000, text: async () => JSON.stringify(snapshot()) }] });
  file.dispatchEvent(new Event("change"));
  await Promise.resolve();
  await nextTick();
  expect(root.textContent).toContain("有效采样 6 次，越界 6 次");
  const change = async (index: number, value: string) => {
    const select = root.querySelectorAll("select")[index];
    select.value = value;
    select.dispatchEvent(new Event("change"));
    await nextTick();
  };
  await change(0, "2");
  expect(root.textContent).toContain("已采集 7 / 12");
  await change(1, "1");
  expect(root.textContent).toContain("有效采样 7 次，越界 0 次");
  const limit = root.querySelector<HTMLInputElement>('input[type="number"]')!;
  limit.value = "1024";
  limit.dispatchEvent(new Event("input"));
  await nextTick();
  expect(root.textContent).toContain("越界 7 次");
  await change(0, "1");
  expect(root.textContent).toContain("2026-12-29");
  expect(root.querySelector('input[type="number"]')).toBeNull();
  app.unmount();
});

it("keeps missing checks separate from failed and unknown samples", () => {
  const result = parseHostReport(JSON.stringify({ today: day, stale: true, latest: { secret: "never-render" } }));
  expect(result.stale).toBe(true);
  expect(result.rows[1]).toEqual({ name: "Worker", ok: 4, failed: 1, unknown: 2, reasons: "未记录原因" });
  expect(result.missing).toBe(3);
  expect(JSON.stringify(result)).not.toContain("never-render");
  expect(parseHostReport(JSON.stringify(day)).latency).toBe("—");
});

it("rejects partial or inconsistent exports", () => {
  for (const invalid of [{ missing: 2 }, { checks: {} }, { sampled: -1 }, { date: "2026-02-31" },
    { checks: { ...checks, mysql: { ok: 7, failed: 1, unknown: 0 } } }]) {
    expect(() => parseHostReport(JSON.stringify({ ...day, ...invalid }))).toThrow();
  }
});

it("explains unknown worker checks without rendering arbitrary diagnostic strings", () => {
  const parse = (unknownReasons?: Record<string, number>) => parseHostReport(JSON.stringify({
    ...day, checks: { ...checks, "backend-worker": { ...checks["backend-worker"], unknownReasons } }
  })).rows[1].reasons;
  expect(parse()).toBe("未记录原因");
  expect(parse({ starting: 1, inspect_timeout: 1 })).toBe("启动中 1、查询超时 1");
  expect(() => parse({ starting: 1 })).toThrow();
  expect(() => parse({ private: 2 })).toThrow();
});

it("validates incident boundaries against available samples", () => {
  const input = snapshot();
  const start = input.windows[0].startSlot + 5;
  const event = { service: "backend-worker", start, failed: 1, unknown: 2, recovery: start + 3,
    restarted: true, imageChanged: true };
  const parse = (changes = {}) => parseHostReport(JSON.stringify({ ...input,
    timeline: { events: [{ ...event, ...changes }], omitted: 0 } })).trend?.timeline;
  expect(parse()?.rows[0]).toMatchObject({ name: "Worker", minutes: 15, changes: "重新启动、镜像变化" });
  for (const invalid of [{ service: "secret" }, { start: start - 1 }, { recovery: null }, { failed: 10 }]) {
    expect(() => parse(invalid)).toThrow();
  }
});
