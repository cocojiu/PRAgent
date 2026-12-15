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

type BudgetStop = NonNullable<NonNullable<LlmEvaluationRun["diagnostics"]>["budgetStop"]>;

export function budgetStopText(stop: BudgetStop) {
  if (stop.phase === "UNPRICED") return "缺少有效的模型单价，已停止调用。请检查输入和输出单价。";
  const limits = [];
  if (stop.requiredTokens > stop.maxTokens) limits.push("Token " + stop.requiredTokens + " / " + stop.maxTokens);
  if (stop.requiredCost > stop.maxCost) limits.push("估算费用 ¥" + stop.requiredCost + " / ¥" + stop.maxCost);
  const stage = stop.phase === "RESERVE" ? "下一次请求预留不足，该请求未发送" : "用量结算超出预算";
  return stage + "。触发时累计所需 / 上限：" + limits.join("，") + "。仅反映本次检查，不代表整批所需预算。";
}

export function sampleStatus(row: Pick<Sample, "status" | "failureCode">) {
  if (row.status === "NOT_STARTED") return "未执行";
  if (row.status === "FAILED") return row.failureCode === "BUDGET_EXHAUSTED" ? "预算中断" : "执行失败";
  return row.status;
}

export function truncationText(item: NonNullable<Sample["truncations"]>[number]) {
  const stages: Record<string, string> = { REVIEW: "主审", CHUNK: "分块审查", VERIFICATION: "高风险复核" };
  const thinking = item.thinkingBudget == null ? "" : "，思考预算 " + item.thinkingBudget;
  return (stages[item.stage] ?? "未知阶段") + " · " + item.reason
    + " · 返回输出 / 上限 " + (item.completionTokens ?? "未知") + " / " + item.outputLimit + thinking;
}
