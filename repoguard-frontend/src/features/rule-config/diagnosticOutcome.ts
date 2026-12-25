import type { LlmEvaluationRun } from "@/types/llmModelRelease";

type Sample = NonNullable<LlmEvaluationRun["diagnostics"]>["samples"][number];

export function diagnosticOutcome(row: Pick<Sample, "status" | "expectedFinding" | "predictedFinding" | "retainedFinding" | "blindDiagnostic">) {
  if (row.status === "QUEUED" || row.status === "RUNNING") return "待完成";
  if (row.status !== "SUCCEEDED") return "无法判定";
  const { expectedFinding, predictedFinding } = row;
  if (row.blindDiagnostic && typeof row.retainedFinding === "boolean") {
    return row.retainedFinding ? "盲测 · 有保留发现，待评分" : "盲测 · 无保留发现，待评分";
  }
  if (typeof expectedFinding !== "boolean" || typeof predictedFinding !== "boolean") return "未记录";
  if (predictedFinding && row.retainedFinding === false) {
    return expectedFinding ? "漏报（仅有被排除的候选）" : "仅有被排除的候选（预期无）";
  }
  if (expectedFinding) return predictedFinding ? "命中（预期有，实际有）" : "漏报（预期有，实际无）";
  return predictedFinding ? "误报（预期无，实际有）" : "符合预期（均无发现）";
}

type Comparison = Pick<Sample, "status" | "expectedFinding" | "modelLocationHit" | "ruleLocationHit"
  | "llmFindingCount" | "ruleFindingCount" | "excludedModelCount">;

function hasLocations(row: Comparison) {
  return row.status === "SUCCEEDED" && row.expectedFinding === true
    && typeof row.modelLocationHit === "boolean" && typeof row.ruleLocationHit === "boolean";
}

export function locationText(row: Comparison) {
  if (!hasLocations(row)) return "";
  return "标注位置 · 模型" + (row.modelLocationHit ? "命中" : "未命中")
    + " · 规则" + (row.ruleLocationHit ? "命中" : "未命中");
}

export function sourceSummary(rows: Comparison[]) {
  const valid = rows.filter(r => r.status === "SUCCEEDED" && typeof r.expectedFinding === "boolean"
    && r.llmFindingCount != null && r.ruleFindingCount != null && r.excludedModelCount != null);
  if (!valid.length) return [];
  const positives = valid.filter(r => r.expectedFinding);
  const negatives = valid.filter(r => !r.expectedFinding);
  const located = positives.filter(hasLocations);
  function ratio(group: Comparison[], matches: (r: Comparison) => boolean) {
    return group.length ? group.filter(matches).length + "/" + group.length : "—";
  }
  return [true, false].map(model => {
    const found = (r: Comparison) => model
      ? Number(r.llmFindingCount) > Number(r.excludedModelCount) : Number(r.ruleFindingCount) > 0;
    return (model ? "模型（排除无效候选后）" : "规则") + " · 正例有发现 " + ratio(positives, found)
      + " · 命中标注位置 " + ratio(located, r => !!(model ? r.modelLocationHit : r.ruleLocationHit))
      + " · 负例误报 " + ratio(negatives, found);
  });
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
  const files = item.fileOrdinals?.length ? " · 涉及文件（最多 10 个）#" + item.fileOrdinals.join("、#") : "";
  const hint = item.stage === "CHUNK" && item.outputLimit === 1024 && ["length", "max_tokens", "max_output_tokens"].includes(item.reason)
    ? "。如使用 qwen3.7-plus，可核对预算后单独试用 2,048 Token 分块输出，重新运行会产生费用。" : "";
  return (stages[item.stage] ?? "未知阶段") + chunk + lines + input + " · " + item.reason
    + " · 返回输出 / 上限 " + (item.completionTokens ?? "未知") + " / " + item.outputLimit + thinking + files + hint;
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
  not_changed_line: "未匹配新增行", schema_incomplete: "候选必填信息不完整",
  weak_anchor: "空行或纯分隔符，缺少相邻新增代码引用，待人工核对"
}));

type Signal = NonNullable<Sample["findingSignals"]>[number];

const topics = new Map(Object.entries({
  READINESS: "服务就绪检查", AUTH: "身份认证", EMPTY: "空文件", COMPATIBILITY: "兼容性",
  COMPARISON: "摘要或校验和比较", RACE: "并发竞态", TIMEOUT: "超时", NULL_VALUE: "空值",
  RESTORE: "数据还原", STARTUP: "初始化", STRICT_EXIT: "非零状态退出", DECRYPT: "解密"
}));

export function inputSummary(row: Pick<Sample, "inputCounts">) {
  const c = row.inputCounts;
  if (!c) return "";
  const details = [
    ["空数组", c.emptyArrays], ["缺少 findings", c.missing], ["findings 为空值", c.nullFields],
    ["findings 类型错误", c.invalid], ["单对象转数组", c.singleObjects],
    ["丢弃非对象项", c.discarded], ["解析失败", c.failures]
  ] as const;
  if (!Number.isSafeInteger(c.raw) || c.raw < 0 || c.discarded > c.raw ||
      details.some(([, n]) => !Number.isSafeInteger(n) || n < 0)) return "";
  const summary = details.filter(([, n]) => n > 0).map(([label, n]) => label + " " + n);
  if (c.raw > 0 || c.emptyArrays > 0) summary.unshift("原始候选项 " + c.raw);
  return summary.join(" · ");
}

export function candidateFlow(row: Pick<Sample, "status" | "candidateCounts" | "llmFindingCount" | "excludedModelCount">) {
  const counts = row.candidateCounts;
  if (row.status !== "SUCCEEDED" || !counts) return "";
  const { parsed, scored, afterVerification } = counts;
  const total = row.llmFindingCount;
  const excluded = row.excludedModelCount;
  if (total == null || excluded == null || excluded > total ||
      ![parsed, scored, afterVerification, total, excluded].every(n => Number.isSafeInteger(n) && n >= 0)) return "";
  if (!parsed && !scored && !afterVerification && !total) return "解析后无模型候选";
  return "模型候选数（各分块合计） · 解析后 " + parsed + " → 评分去重后 " + scored +
    " → 复核后 " + afterVerification + " → 汇总后 " + total + " → 诊断保留 " + (total - excluded);
}

const matchReasons = new Map(Object.entries({
  NO_PATCH: "缺少对应补丁", NO_EVIDENCE: "未提供可用证据", NO_ADDITION: "原报行不在新增代码中",
  NO_QUOTE: "附近没有符合条件的完整代码引用", MULTIPLE_QUOTES: "证据匹配多条新增代码",
  NOT_ASSIGNMENT: "证据行不是可识别的变量赋值", REASSIGNED: "变量在补丁中多次赋值",
  MULTIPLE_COMPARISONS: "存在多个相关比较", NO_COMPARISON: "未找到支持的后续比较"
}));

export function removalText(item: NonNullable<Sample["removedCandidates"]>[number]) {
  const parts = [item.fileOrdinal ? "文件 #" + item.fileOrdinal : "文件未匹配",
    item.lineNumber ? "第 " + item.lineNumber + " 行" : "行号未知"];
  const topic = topics.get(item.issueCategory ?? "");
  if (topic) parts.push(topic);
  if (item.rejected) parts.push("复核明确拒绝");
  if (item.evidenceSupported === false) parts.push("证据不足");
  if (item.preconditionsSatisfied === false) parts.push("前提不成立");
  if (item.addedLineValid === false) parts.push("新增行无效");
  if (item.protectionPresent) parts.push("已有保护措施");
  return parts.join(" · ");
}

function hintText(item: Signal) {
  if (item.source !== "LLM") return "";
  const issue = topics.get(item.issueCategory ?? "");
  const trigger = topics.get(item.triggerCategory ?? "");
  const line = item.evidenceLine;
  const parts = [];
  if (issue) parts.push("问题线索：" + issue);
  if (trigger) parts.push("触发条件线索：" + trigger);
  if (line && Number.isSafeInteger(line) && line > 0 && item.lineNumber && item.lineNumber > 0 &&
      Math.abs(line - item.lineNumber) <= 2 && !["PRECHECK_REJECTED", "REJECTED"].includes(item.verification)) {
    parts.push(line === item.lineNumber ? "证据与原报行一致" : "证据指向第 " + line + " 行（保留原报行，待核对）");
    const decision = item.decisionLine;
    if (item.issueCategory === "COMPARISON" && decision && Number.isSafeInteger(decision) && decision > line) {
      parts.push("比较判定候选：第 " + decision + " 行（待核对，不改评分）");
    }
  }
  const reason = matchReasons.get(item.matchReason ?? "");
  if (reason) parts.push("定位提示：" + reason);
  return parts.length ? " · " + parts.join(" · ") : "";
}

function disposition(item: Signal, sample?: Pick<Sample, "status" | "retainedFinding" | "blindDiagnostic">) {
  if (sample?.status !== "SUCCEEDED" || typeof sample.retainedFinding !== "boolean" || item.source !== "LLM") return "";
  if (!item.lineNumber || item.lineNumber <= 0 || ["PRECHECK_REJECTED", "REJECTED"].includes(item.verification)) {
    return "已排除 · ";
  }
  if (!sample.retainedFinding) return "";
  if (sample.blindDiagnostic) {
    return item.verification === "NOT_REQUIRED" ? "待评分（仅观察，未复核） · " : "待评分 · ";
  }
  return item.verification === "NOT_REQUIRED" ? "计入对比（仅观察，未复核） · " : "计入对比 · ";
}

export function findingText(item: Signal, sample?: Pick<Sample, "status" | "retainedFinding" | "blindDiagnostic">) {
  const file = item.fileOrdinal ? "文件 #" + item.fileOrdinal : "文件未匹配";
  const reported = Number.isSafeInteger(item.reportedLine) && (item.reportedLine ?? 0) > 0
    ? "模型原报第 " + item.reportedLine + " 行（未验证）" : "行号未知";
  const position = item.lineNumber ? "第 " + item.lineNumber + " 行" : reported;
  const reason = anchorReasons.get(item.anchorReason ?? "");
  const line = reason ? position + " · " + reason : position;
  return disposition(item, sample) + [labels.get(item.source) ?? "来源未知", labels.get(item.dimension) ?? "维度未知",
    file, line, "严重度" + (labels.get(item.severity) ?? "未知"),
    "置信度" + (labels.get(item.confidence) ?? "未知"), labels.get(item.verification) ?? "复核状态未知"].join(" · ") + hintText(item);
}
