import { expect, it } from "vitest";
import { history, trajectory } from "./releaseTrends";
import { metrics } from "./operationsReport";

const sha = (n: number) => n.toString(16).padStart(40, "0");
function release(n: number) {
  const cutover = 100 * n;
  const values = Object.fromEntries(Object.keys(metrics).map(key => [key,
    key === "reviewP95Ms" ? { before: 100 + n, after: 101 + n, delta: 1 }
      : key === "minRamFreeMiB" ? { before: 500 - n, after: 499 - n, delta: -1 }
        : { before: 0, after: 0, delta: 0 }]));
  return { cutover, reports: { 1: { hours: 1, before: sha(n), after: sha(n + 1), metrics: values,
    cutoverSlot: cutover, startSlots: [cutover - 12, cutover + 1], samples: [20, 20], warnings: [] } } };
}
function series(earlier: unknown[], key = "reviewP95Ms", hours = 1) {
  const data = JSON.stringify({ ...release(11), history: earlier });
  return trajectory(history(data), hours, Object.keys(metrics).indexOf(key));
}

it("compares ten adjacent releases in the same window and reverses free RAM direction", () => {
  const rows = series(Array.from({ length: 10 }, (_, i) => release(i + 1)));
  expect(rows).toHaveLength(10);
  expect(rows[1].note).not.toContain("连续三次");
  expect(rows[2].note).toContain("连续三次");
  expect(series([release(9), release(10)], "minRamFreeMiB")[2].note).toContain("连续三次");
  expect(series([release(9), release(10)], "reviewP95Ms", 6)[2].after).toBeNull();
});

it("never connects missing windows, non-adjacent full SHAs or reversed history", () => {
  for (const earlier of [[release(8), release(10)], [release(9), { cutover: 1000, reports: {} }]]) {
    expect(series(earlier)[2].note).not.toContain("连续三次");
  }
  expect(() => series([release(10), release(9)])).toThrow();
  expect(() => series([release(9), release(9)])).toThrow();
  expect(() => series(Array(11).fill(release(1)))).toThrow();
});
