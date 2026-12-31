import { expect, it } from "vitest";
import { longestRun, resourceTrend } from "./resourceTrend";

const day = Array.from({ length: 288 }, (_, i) => [20, 1000 - i, 2400 - Math.floor(i / 12) * 10]);

it("estimates stable decline without extrapolating a single disk rotation", () => {
  expect(resourceTrend(day, false)).toMatchObject({ memoryDelta: -276, days: 9 });
  const rotation = day.map((p, i) => [p[0], p[1], i < 144 ? 5000 : 1000]);
  expect(resourceTrend(rotation, false).days).toBeNull();
  expect(resourceTrend([...day].reverse(), false).days).toBeNull();
  expect(resourceTrend([...day.slice(0, -1), [20, 90, 0]], false).days).toBe(9);
});

it("keeps gaps and stale snapshots out of projections", () => {
  const gap = resourceTrend(day.map((p, i) => i >= 10 && i <= 12 ? null : p), false);
  expect(gap).toEqual({ gap: { start: 10, count: 3 }, memoryDelta: null, days: null });
  expect(resourceTrend(day, true).days).toBeNull();
  expect(longestRun([true, false, true, true])).toEqual({ start: 2, count: 2 });
});
