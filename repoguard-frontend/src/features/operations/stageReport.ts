import type { EChartsOption } from "echarts";

const labels = {
  webhook: "Webhook", create: "创建任务", queue: "排队", diff_fetch: "获取代码", rules: "规则扫描",
  model: "模型请求", db_write: "写入结果", comment: "评论回写", notification: "通知"
};

function count(value: unknown, max = 50000) {
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value < 0 || value > max)
    throw new Error("数值超出范围");
  return value;
}

function record(value: unknown): Record<string, unknown> {
  if (!value || Array.isArray(value) || typeof value !== "object") throw new Error("结构无效");
  return value as Record<string, unknown>;
}

export function stageReport(text: string, now = Date.now()) {
  const data = record(JSON.parse(text));
  const start = count(data.startMs, now);
  const end = count(data.endMs, now);
  const stages = record(data.stages);
  if (data.schema !== "review-stages-v1" || !start || start >= end || end - start > 31 * 86400000
    || Object.keys(stages).length !== Object.keys(labels).length) throw new Error("时段或版本无效");
  const rows = Object.entries(labels).map(([key, label]) => {
    const row = record(stages[key]);
    const samples = count(row.samples);
    const rate = (raw: unknown, amount: unknown) => {
      const n = count(amount, samples);
      if (!samples && raw === null) return null;
      if (!samples || typeof raw !== "number" || !Number.isFinite(raw) || raw < 0 || raw > 100
        || Math.abs(raw - 100 * n / samples) > 0.000501) throw new Error("比例不一致");
      return raw;
    };
    const [p50, p95, p99] = [row.p50Ms, row.p95Ms, row.p99Ms].map(value =>
      !samples && value === null ? null : count(value, 31 * 86400000));
    if ((!samples && [p50, p95, p99].some(n => n !== null)) ||
      (p50 !== null && p95 !== null && p99 !== null && (p50 > p95 || p95 > p99))) throw new Error("分位数异常");
    return { label, samples, p50, p95, p99, failure: rate(row.failurePercent, row.failures),
      retry: rate(row.retryPercent, row.retries) };
  });
  const total = rows.reduce((sum, row) => sum + row.samples, 0);
  const tasks = count(data.tasks, total);
  if (!tasks || total + count(data.duplicates) > 50000) throw new Error("任务计数无效");
  const time = (ms: number) => new Date(ms).toLocaleString("zh-CN", { timeZone: "Asia/Shanghai", hour12: false });
  return { rows, tasks, range: time(start) + " 至 " + time(end), stale: now - end > 86400000 };
}

export function bars(labels: string[], series: [string, (number | null)[]][]): EChartsOption {
  return {
    color: ["#326bc2", "#188573", "#c77719"], tooltip: { trigger: "axis", renderMode: "richText" },
    grid: { top: 16, bottom: 14, left: 12, right: 20, containLabel: true },
    xAxis: { type: "value" }, yAxis: { type: "category", data: labels, inverse: true },
    series: series.map(([name, data]) => ({ name, data, type: "bar", barMaxWidth: 16 }))
  };
}
