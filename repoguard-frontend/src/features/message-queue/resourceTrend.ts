type Point = (number | null)[] | null;

function median(items: number[]) {
  const sorted = [...items].sort((a, b) => a - b);
  return (sorted[(items.length - 1) >> 1] + sorted[items.length >> 1]) / 2;
}

export function longestRun(flags: boolean[]) {
  let start = -1, count = 0, current = 0;
  flags.forEach((flag, index) => {
    current = flag ? current + 1 : 0;
    if (current > count) {
      count = current;
      start = index - count + 1;
    }
  });
  return { start, count };
}

export function resourceTrend(points: Point[], stale: boolean) {
  const gap = longestRun(points.map(row => !row));
  const unavailable = { gap, memoryDelta: null, days: null };
  if (stale || gap.count || points.length !== 288) return unavailable;
  const hourly = (column: number) => Array.from({ length: 24 }, (_, hour) =>
    median(points.slice(hour * 12, hour * 12 + 12).map(p => p![column]!)));
  const ram = hourly(1);
  const memoryDelta = ram[23] - ram[0];
  const disk = hourly(2);
  // Median of all pairwise slopes resists isolated spikes and one-off file rotations.
  const rates = disk.flatMap((value, i) => disk.slice(i + 1).map((next, j) => (value - next) / (j + 1)));
  const rate = median(rates);
  const consistent = rates.filter(n => n > 0).length >= rates.length * 0.75;
  const days = consistent && rate > 0 && disk[23] < disk[0]
    ? Math.round(disk[23] * 10 / (24 * rate)) / 10 : null;
  return { gap, memoryDelta, days };
}
