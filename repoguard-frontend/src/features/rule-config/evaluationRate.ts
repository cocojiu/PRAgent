import type { LlmEvaluationReport } from "@/types";

const bases = {
  precision: "predictedFindings",
  recall: "expectedFindings",
  anchorRate: "predictedFindings",
  duplicateRate: "predictedFindings",
  parseFailureRate: "sampleCount"
} as const;

type Metric = keyof typeof bases;
type ReportCounts = Pick<LlmEvaluationReport, Metric | (typeof bases)[Metric]> & { blockers?: string[] };

// Stored counts come from the manifest. The evaluator records actual/declared pairs on mismatch.
export function observedCount(declared: number, blockers: string[] | undefined, dimension = "SAMPLE") {
  if (!Number.isSafeInteger(declared) || declared < 0 || !Array.isArray(blockers)) return undefined;
  const prefix = `DATASET_${dimension}_COUNT_MISMATCH`;
  const mismatches = blockers.filter(code => code === prefix || code.startsWith(`${prefix}:`));
  if (!mismatches.length) return declared;
  if (mismatches.length !== 1) return undefined;
  const pair = /^(\d+)\/(\d+)$/.exec(mismatches[0]!.slice(prefix.length + 1));
  if (!pair || Number(pair[2]) !== declared || !Number.isSafeInteger(Number(pair[1]))) return undefined;
  return Number(pair[1]);
}

export function evaluationRate(value: number | undefined, base: number | undefined): string {
  if (base === undefined || !Number.isSafeInteger(base) || base < 0) return "未记录";
  if (base === 0) return "无法计算";
  if (value === undefined || !Number.isFinite(value) || value < 0 || value > 1) return "未记录";
  return `${(value * 100).toFixed(1)}%`;
}

export function reportRate(report: ReportCounts, metric: Metric): string {
  const base = metric === "parseFailureRate"
    ? observedCount(report.sampleCount, report.blockers)
    : report[bases[metric]];
  return evaluationRate(report[metric], base);
}
