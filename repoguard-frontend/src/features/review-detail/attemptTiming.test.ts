import { expect, it } from "vitest";
import { attemptTiming, durationLabel, elapsed } from "./attemptTiming";

const attempt = {
  id: 3, taskId: 7, generation: 1, attemptNo: 1, current: true, status: "SUCCESS",
  queuedAt: "2026-01-01 23:59:59", startedAt: "2026-01-02T00:00:01.123456",
  diffFetchMs: 100, reviewMs: 850, persistMs: 0, totalMs: 1000
};

it("separates initial waiting from execution and counts only measured stages", () => {
  const timing = attemptTiming(attempt);
  expect(timing.wait).toBe("2.123 秒");
  expect(timing.execution).toBe("1 秒");
  expect(timing.stages.map(item => item.share)).toEqual([10, 85, 0]);
  expect(timing.stages[2].duration).toBe("0 毫秒");
});

it("distinguishes pending work and running placeholders from completed zero durations", () => {
  const zero = { ...attempt, totalMs: 0, diffFetchMs: 0, reviewMs: 0 };
  const running = attemptTiming({ ...zero, status: "RUNNING" });
  expect(running.execution).toBe("执行中");
  expect(running.stages.every(stage => stage.duration === "待结算" && stage.share === null)).toBe(true);
  expect(attemptTiming({ ...zero, status: "QUEUED" }).execution).toBe("尚未开始");
  expect(attemptTiming({ ...zero, status: "ABANDONED" }).execution).toBe("—");
  expect(attemptTiming({ ...zero, status: "COMPLETED" }).execution).toBe("0 毫秒");
});

it("does not invent durations or percentages for inconsistent or partial records", () => {
  for (const changes of [{ reviewMs: undefined }, { totalMs: 0 }, { totalMs: 500 }, { persistMs: -1 }]) {
    expect(attemptTiming({ ...attempt, ...changes }).stages.every(item => item.share === null)).toBe(true);
  }
  expect(durationLabel(null)).toBe("—");
  expect(elapsed(attempt.startedAt, attempt.queuedAt)).toBeNull();
  expect(elapsed("2026-02-30 00:00:00", "2026-04-01 00:00:00")).toBeNull();
  expect(elapsed(attempt.startedAt)).toBeNull();
});
