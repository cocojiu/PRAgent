import type { LlmEvaluationRun } from "@/types/llmModelRelease";

type Sample = NonNullable<LlmEvaluationRun["diagnostics"]>["samples"][number];

export function diagnosticOutcome(row: Pick<Sample, "status" | "expectedFinding" | "predictedFinding">) {
  if (row.status === "QUEUED" || row.status === "RUNNING") return "待完成";
  if (row.status !== "SUCCEEDED") return "无法判定";
  const { expectedFinding, predictedFinding } = row;
  if (typeof expectedFinding !== "boolean" || typeof predictedFinding !== "boolean") return "未记录";
  if (expectedFinding) return predictedFinding ? "命中（预期有，实际有）" : "漏报（预期有，实际无）";
  return predictedFinding ? "误报（预期无，实际有）" : "符合预期（均无发现）";
}
