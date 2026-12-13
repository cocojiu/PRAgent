import type { LlmEvaluationReport } from "@/types";

const bases = {
  precision: "predictedFindings",
  recall: "expectedFindings",
  anchorRate: "predictedFindings",
  duplicateRate: "predictedFindings",
  parseFailureRate: "sampleCount"
} as const;

type Metric = keyof typeof bases;
type ReportCounts = Pick<LlmEvaluationReport, Metric | (typeof bases)[Metric]>;

export function evaluationRate(value: number | undefined, base: number | undefined): string {
  if (base === undefined || !Number.isSafeInteger(base) || base < 0) return "未记录";
  if (base === 0) return "无法计算";
  if (value === undefined || !Number.isFinite(value) || value < 0 || value > 1) return "未记录";
  return `${(value * 100).toFixed(1)}%`;
}

export function reportRate(report: ReportCounts, metric: Metric): string {
  return evaluationRate(report[metric], report[bases[metric]]);
}
