import type { LlmEvaluationRun } from "@/types/llmModelRelease";

type Sample = NonNullable<LlmEvaluationRun["diagnostics"]>["samples"][number];

export function diagnosticOutcome(row: Pick<Sample, "status" | "expectedFinding" | "predictedFinding" | "retainedFinding">) {
  if (row.status === "QUEUED" || row.status === "RUNNING") return "待完成";
  if (row.status !== "SUCCEEDED") return "无法判定";
  const { expectedFinding, predictedFinding } = row;
  if (typeof expectedFinding !== "boolean" || typeof predictedFinding !== "boolean") return "未记录";
  if (predictedFinding && row.retainedFinding === false) {
    return expectedFinding ? "漏报（仅有被排除的候选）" : "仅有被排除的候选（预期无）";
  }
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
  const chunk = item.stage === "CHUNK" && item.chunkIndex != null && item.chunkTotal != null
    ? " · 第 " + item.chunkIndex + " / " + item.chunkTotal + " 块" : "";
  const lines = item.changedLines == null ? "" : " · 增删 " + item.changedLines + " 行";
  const input = item.promptTokens == null ? "" : " · 输入 " + item.promptTokens;
  return (stages[item.stage] ?? "未知阶段") + chunk + lines + input + " · " + item.reason
    + " · 返回输出 / 上限 " + (item.completionTokens ?? "未知") + " / " + item.outputLimit + thinking;
}

const labels = new Map(Object.entries({
  LLM: "模型", RULE: "规则", HIGH: "高", MEDIUM: "中", LOW: "低", CRITICAL: "严重",
  SECURITY: "安全", CORRECTNESS: "正确性", RELIABILITY: "可靠性", DATA: "数据",
  CONCURRENCY: "并发", OPERABILITY: "可运维性", NOT_REQUIRED: "无需复核", VERIFIED: "复核通过",
  PENDING: "待复核", REJECTED: "复核未通过", UNCERTAIN: "复核存疑", UNAVAILABLE: "复核不可用",
  PRECHECK_REJECTED: "预检未通过", LIMIT_EXCEEDED: "超过复核上限"
}));

const anchorReasons = new Map(Object.entries({
  missing: "未提供可用行号", invalid: "行号无效", file_not_in_diff: "文件不在补丁中",
  not_changed_line: "未匹配新增行", schema_incomplete: "候选必填信息不完整"
}));

type Signal = NonNullable<Sample["findingSignals"]>[number];

function disposition(item: Signal, sample?: Pick<Sample, "status" | "retainedFinding">) {
  if (sample?.status !== "SUCCEEDED" || typeof sample.retainedFinding !== "boolean" || item.source !== "LLM") return "";
  if (!item.lineNumber || item.lineNumber <= 0 || ["PRECHECK_REJECTED", "REJECTED"].includes(item.verification)) {
    return "已排除 · ";
  }
  if (!sample.retainedFinding) return "";
  return item.verification === "NOT_REQUIRED" ? "计入对比（仅观察，未复核） · " : "计入对比 · ";
}

export function findingText(item: Signal, sample?: Pick<Sample, "status" | "retainedFinding">) {
  const file = item.fileOrdinal ? "文件 #" + item.fileOrdinal : "文件未匹配";
  const reported = Number.isSafeInteger(item.reportedLine) && (item.reportedLine ?? 0) > 0
    ? "模型原报第 " + item.reportedLine + " 行（未验证）" : "行号未知";
  const position = item.lineNumber ? "第 " + item.lineNumber + " 行" : reported;
  const reason = anchorReasons.get(item.anchorReason ?? "");
  const line = reason ? position + " · " + reason : position;
  return disposition(item, sample) + [labels.get(item.source) ?? "来源未知", labels.get(item.dimension) ?? "维度未知",
    file, line, "严重度" + (labels.get(item.severity) ?? "未知"),
    "置信度" + (labels.get(item.confidence) ?? "未知"), labels.get(item.verification) ?? "复核状态未知"].join(" · ");
}
