import { metrics, releaseReport } from "./operationsReport";

const dimensions = Object.keys(metrics);
export const indicators = Object.values(metrics);
type Point = { cutover: number; before: string; after: string;
  values: { before: number; after: number; warning: boolean }[] };
type Period = { cutover: number; points: Map<number, Point> };

export function history(text: string, now = Date.now()): Period[] {
  const data = JSON.parse(text);
  if (!Object.hasOwn(data, "history")) return [];
  if (!Array.isArray(data.history) || data.history.length > 10) throw new Error("历史长度异常");
  if (data.cutover == null && data.history.length === 0) return [];
  let last = -1;
  const periods: Period[] = [];
  for (const entry of [...data.history, data]) {
    if (!Number.isSafeInteger(entry.cutover) || entry.cutover <= last || entry.cutover > now / 300000
      || !entry.reports || typeof entry.reports !== "object" || Array.isArray(entry.reports))
      throw new Error("发布时间异常");
    last = entry.cutover;
    const points = new Map<number, Point>();
    for (const row of releaseReport(JSON.stringify(entry), now).rows) {
      if (!row.changes.length || row.status.includes("证据不足")) continue;
      const raw = entry.reports[row.hours];
      if (raw.cutoverSlot !== last || entry.simulation === true || raw.simulation === true) continue;
      points.set(row.hours, { cutover: last, before: raw.before, after: raw.after, values: row.changes });
    }
    periods.push({ cutover: last, points });
  }
  return periods.slice(-10);
}

export function trajectory(periods: Period[], hours: number, metric: number) {
  const memory = dimensions[metric] === "minRamFreeMiB";
  let previous: Point | undefined;
  let streak = 0;
  return periods.map(({ cutover, points }) => {
    const point = points.get(hours);
    const date = new Date(cutover * 300000).toLocaleString("zh-CN", { timeZone: "Asia/Shanghai", hour12: false });
    if (!point) {
      previous = undefined;
      streak = 0;
      return { date, version: "—", before: null, after: null, note: "无可比证据" };
    }
    const value = point.values[metric];
    const linked = previous?.after === point.before && previous.before !== point.after
      && cutover - previous.cutover > hours * 12;
    const worse = (a: number, b: number) => memory ? b < a : b > a;
    const rising = !!previous && linked && worse(previous.values[metric].after, value.after);
    streak = worse(value.before, value.after) ? (rising ? streak + 1 : 1) : 0;
    const note = streak >= 3 ? "连续三次退化，人工评估回退" : value.warning ? "单次退化，人工复核"
      : previous && !linked ? "版本或窗口不连续" : streak ? "持续观察" : "未提示退化";
    previous = point;
    return { date, version: point.after.slice(0, 12), fullVersion: point.after, before: value.before, after: value.after, note };
  });
}
