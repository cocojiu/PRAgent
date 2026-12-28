import type { EChartsOption } from "echarts";
import type { LlmQualityTrendPoint, ReviewEfficiency } from "@/types";

export function qualityWarning(days: LlmQualityTrendPoint[]) {
  const size = Math.floor(days.length / 2);
  if (!size) return "";
  const windows = [days.slice(-2 * size, -size), days.slice(-size)];
  const totals = windows.map(rows => rows.reduce((sum, row) => sum + row.taskCount, 0));
  if (totals.some(count => count < 30)) return "两段时间内各需至少 30 个任务，当前样本不足。";
  const warnings: string[] = [];
  for (const [field, label, direction] of [
    ["parseSuccessRate", "解析率下降", -1], ["fallbackRate", "兜底率上升", 1],
    ["partialFallbackRate", "补位率上升", 1]
  ] as const) {
    const rates = windows.map((rows, i) => rows.reduce((sum, row) => {
      if (!row.taskCount) return sum;
      const rate = /^\d+(?:\.\d+)?%$/.test(row[field]) ? Number(row[field].slice(0, -1)) : NaN;
      return sum + row.taskCount * (rate <= 100 ? rate : NaN);
    }, 0) / totals[i]);
    const change = (rates[1] - rates[0]) * direction;
    if (!Number.isFinite(change)) warnings.push(label.slice(0, -2) + "数据不完整");
    else if (change >= 5 - 1e-9) warnings.push(label + " " + change.toFixed(1) + " 个百分点");
  }
  return warnings.length ? `最近 ${size} 天与此前 ${size} 天相比，${warnings.join("，")}。请复核任务和模型分布。` : "";
}

export const costNumber = (value?: string | null): number | null =>
  value && /^\d+(?:\.\d+)?$/.test(value) && Number.isFinite(Number(value)) ? Number(value) : null;

export const yuan = (amount: number | null) =>
  amount === null ? "—" : amount > 0 && amount < 0.000001 ? "< ¥0.000001" :
    "¥" + amount.toLocaleString("zh-CN", { minimumFractionDigits: 2, maximumFractionDigits: 6 });

export const hitRate = (row: ReviewEfficiency) => {
  const lookups = row.reused + row.missed;
  return lookups > 0 ? ((100 * row.reused) / lookups).toFixed(1) + "%" : "—";
};

export const averageCost = (row: ReviewEfficiency) => {
  const cost = costNumber(row.accountedCost);
  if (row.missing || row.uncertain || !row.pullRequests || cost === null) return null;
  return cost / row.pullRequests;
};

export const efficiencyTrend = (days: ReviewEfficiency[]): EChartsOption => ({
  color: ["#2563eb", "#0d9488"],
  grid: { left: 10, right: 14, top: 44, bottom: 12, containLabel: true },
  tooltip: { trigger: "axis", renderMode: "richText" },
  xAxis: { type: "category", data: days.map(day => day.label.slice(5)) },
  yAxis: [
    { type: "value", name: "调用次数", minInterval: 1, splitLine: { lineStyle: { color: "#e8eef6" } } },
    { type: "value", name: "已记费用（元）", splitLine: { show: false } }
  ],
  series: [
    { name: "调用次数", type: "bar", barMaxWidth: 28, data: days.map(day => day.missing === day.tasks ? null : day.calls) },
    { name: "已记费用（元）", type: "line", yAxisIndex: 1, data: days.map(day => costNumber(day.accountedCost)) }
  ]
});
