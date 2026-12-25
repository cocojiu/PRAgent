import { expect, it } from "vitest";
import { budgetStopText, candidateFlow, diagnosticOutcome, findingText, inputSummary, locationText, removalText, sourceSummary, sampleStatus, truncationText } from "./diagnosticOutcome";

it("leaves unlabelled blind runs out of quality denominators", () => {
  const row = { status: "SUCCEEDED", blindDiagnostic: true, predictedFinding: true, expectedFinding: null, retainedFinding: true,
    llmFindingCount: 1, excludedModelCount: 0, ruleFindingCount: 0 };
  expect(diagnosticOutcome(row)).toBe("盲测 · 有保留发现，待评分");
  expect(diagnosticOutcome({ ...row, retainedFinding: false })).toBe("盲测 · 无保留发现，待评分");
  expect(findingText({ source: "LLM", dimension: "DATA", severity: "LOW", confidence: "MEDIUM",
    verification: "NOT_REQUIRED", lineNumber: 3 }, row)).toContain("待评分（仅观察，未复核）");
  expect(sourceSummary([row])).toEqual([]);
  expect(locationText(row)).toBe("");
});

it("separates rule location hits from model coverage and ignores unknown outcomes", () => {
  const row = { status: "SUCCEEDED", expectedFinding: true, llmFindingCount: 1, ruleFindingCount: 1,
    excludedModelCount: 0, modelLocationHit: false, ruleLocationHit: true };
  expect(locationText(row)).toBe("标注位置 · 模型未命中 · 规则命中");
  expect(sourceSummary([row, { ...row, status: "FAILED" }, { ...row, excludedModelCount: null },
    { ...row, expectedFinding: false, excludedModelCount: 1 }])).toEqual([
    "模型（排除无效候选后） · 正例有发现 1/1 · 命中标注位置 0/1 · 负例误报 0/1",
    "规则 · 正例有发现 1/1 · 命中标注位置 1/1 · 负例误报 1/1"
  ]);
  expect(sourceSummary([{ ...row, status: "FAILED" }])).toEqual([]);
  expect(locationText({ ...row, modelLocationHit: null })).toBe("");
});

it("shows file ordinals and suggests a manual output trial only for eligible limits", () => {
  const item = { stage: "CHUNK", reason: "length", outputLimit: 1024, fileOrdinals: [2, 5] };
  expect(truncationText(item)).toContain("#2、#5");
  expect(truncationText(item)).toContain("试用");
  expect(truncationText({ ...item, outputLimit: 2048 })).not.toContain("试用");
});

it.each([
  [true, true, "命中"], [true, false, "漏报"], [false, true, "误报"], [false, false, "符合预期"]
] as const)("compares label %s and prediction %s", (expectedFinding, predictedFinding, result) => {
  expect(diagnosticOutcome({ status: "SUCCEEDED", expectedFinding, predictedFinding })).toContain(result);
});

it("keeps missing, pending and failed observations out of the quality verdict", () => {
  expect(diagnosticOutcome({ status: "SUCCEEDED" })).toBe("未记录");
  expect(diagnosticOutcome({ status: "SUCCEEDED", predictedFinding: null, expectedFinding: false })).toBe("未记录");
  expect(diagnosticOutcome({ status: "RUNNING" })).toBe("待完成");
  for (const status of ["FAILED", "CANCELLED"]) {
    expect(diagnosticOutcome({ status, predictedFinding: true, expectedFinding: false })).toBe("无法判定");
  }
});

it("separates skipped samples from interrupted and failed reviews", () => {
  expect(sampleStatus({ status: "NOT_STARTED", failureCode: "BUDGET_EXHAUSTED" })).toBe("未执行");
  expect(sampleStatus({ status: "FAILED", failureCode: "BUDGET_EXHAUSTED" })).toBe("预算中断");
  expect(sampleStatus({ status: "FAILED", failureCode: "PARSE_FAILED" })).toBe("执行失败");
  expect(diagnosticOutcome({ status: "NOT_STARTED" })).toBe("无法判定");
});

it("shows only exceeded limits and separates admission from reconciliation", () => {
  const stop = { phase: "RESERVE", requiredTokens: 52000, maxTokens: 50000, requiredCost: 0.1, maxCost: 0.4 };
  expect(budgetStopText(stop)).toContain("未发送");
  expect(budgetStopText(stop)).toContain("52000 / 50000");
  expect(budgetStopText(stop)).not.toContain("¥");
  expect(budgetStopText({ ...stop, phase: "RECONCILE", requiredCost: 0.45 })).toContain("¥0.45 / ¥0.4");
  expect(budgetStopText({ ...stop, phase: "UNPRICED" })).toContain("单价");
});

it("labels output caps by stage without treating missing counts as zero", () => {
  const item = { stage: "VERIFICATION", reason: "length", outputLimit: 1200, thinkingBudget: 600 };
  expect(truncationText({ ...item, stage: "CHUNK", chunkIndex: 2, chunkTotal: 3,
    promptTokens: 5080, changedLines: 13, completionTokens: 1027, outputLimit: 1024, thinkingBudget: 256 }))
    .toContain("分块审查 · 第 2 / 3 块 · 增删 13 行 · 输入 5080 · length · 返回输出 / 上限 1027 / 1024，思考预算 256");
  expect(truncationText(item)).toBe("高风险复核 · length · 返回输出 / 上限 未知 / 1200，思考预算 600");
  expect(truncationText({ ...item, stage: "REVIEW", completionTokens: 0 })).toContain("主审 · length · 返回输出 / 上限 0 /");
  expect(truncationText({ ...item, stage: "CHUNK", thinkingBudget: null })).toBe("分块审查 · length · 返回输出 / 上限 未知 / 1200");
});

it("shows structured finding locations and treats missing anchors as unknown", () => {
  const item = { source: "LLM", dimension: "DATA", severity: "HIGH", confidence: "MEDIUM", verification: "VERIFIED" };
  expect(findingText({ ...item, fileOrdinal: 2, lineNumber: 42 }))
    .toBe("模型 · 数据 · 文件 #2 · 第 42 行 · 严重度高 · 置信度中 · 复核通过");
  expect(findingText(item)).toContain("文件未匹配 · 行号未知");
  expect(findingText({ ...item, dimension: "secret" })).not.toContain("secret");
});

it("separates discarded candidates from hits and false alarms without guessing for legacy rows", () => {
  const row = { status: "SUCCEEDED", predictedFinding: true, expectedFinding: false };
  expect(diagnosticOutcome(row)).toContain("误报");
  expect(diagnosticOutcome({ ...row, retainedFinding: false })).toContain("仅有被排除");
  expect(diagnosticOutcome({ ...row, retainedFinding: false, expectedFinding: true })).toContain("漏报");
  expect(diagnosticOutcome({ ...row, retainedFinding: true })).toContain("误报");
});

it("marks rejected coordinates and only renders known reasons", () => {
  const item = { source: "LLM", dimension: "DATA", severity: "HIGH", confidence: "MEDIUM",
    verification: "PRECHECK_REJECTED", reportedLine: 42, anchorReason: "not_changed_line" };
  expect(findingText(item)).toContain("模型原报第 42 行（未验证） · 未匹配新增行");
  expect(findingText({ ...item, anchorReason: "secret" })).not.toContain("secret");
  expect(findingText({ ...item, anchorReason: "weak_anchor", lineNumber: 148 },
    { status: "SUCCEEDED", retainedFinding: false })).toContain("已排除 · 模型");
  expect(findingText({ ...item, anchorReason: "weak_anchor", lineNumber: 148 })).toContain("第 148 行 · 空行或纯分隔符");
  expect(findingText({ ...item, anchorReason: "schema_incomplete", lineNumber: 7 })).toContain("第 7 行 · 候选必填信息不完整");
});

it("distinguishes retained observations and excluded anchors without relabeling older runs", () => {
  const row = { status: "SUCCEEDED", retainedFinding: true };
  const item = { source: "LLM", dimension: "CORRECTNESS", severity: "LOW", confidence: "MEDIUM",
    verification: "NOT_REQUIRED", fileOrdinal: 6, lineNumber: 146 };
  expect(findingText(item, row)).toContain("计入对比（仅观察，未复核）");
  expect(findingText({ ...item, lineNumber: null, reportedLine: 62 }, row)).toContain("已排除");
  for (const verification of ["REJECTED", "PRECHECK_REJECTED"]) {
    expect(findingText({ ...item, verification }, row)).toContain("已排除");
  }
  expect(findingText({ ...item, verification: "VERIFIED" }, row)).toMatch(/^计入对比 · /);
  expect(findingText({ ...item, source: "RULE" }, row)).not.toContain("仅观察");
  expect(findingText(item, { status: "SUCCEEDED" })).not.toContain("计入");
  expect(findingText(item, { ...row, status: "FAILED" })).not.toContain("计入");
});

it("shows stage counts only when measured, keeping rules out of the model total", () => {
  const row = { status: "SUCCEEDED", llmFindingCount: 2, excludedModelCount: 1,
    candidateCounts: { parsed: 4, scored: 3, afterVerification: 3 } };
  expect(candidateFlow(row)).toContain("解析后 4 → 评分去重后 3 → 复核后 3 → 汇总后 2 → 诊断保留 1");
  expect(candidateFlow({ ...row, candidateCounts: null })).toBe("");
  expect(candidateFlow({ ...row, status: "FAILED" })).toBe("");
  expect(candidateFlow({ ...row, llmFindingCount: 0, excludedModelCount: 0,
    candidateCounts: { parsed: 0, scored: 0, afterVerification: 0 } })).toBe("解析后无模型候选");
});

it("keeps the original anchor and ignores arbitrary model text", () => {
  const item = { source: "LLM", dimension: "DATA", severity: "LOW", confidence: "HIGH", verification: "VERIFIED",
    issueCategory: "COMPATIBILITY", triggerCategory: "DECRYPT", lineNumber: 289, evidenceLine: 287 };
  const text = findingText(item);
  for (const part of ["第 289 行", "证据指向第 287 行", "兼容性", "解密"]) expect(text).toContain(part);
  expect(findingText({ ...item, lineNumber: 287 })).toContain("证据与原报行一致");
  expect(findingText({ ...item, issueCategory: "PRIVATE", triggerCategory: "PRIVATE" })).not.toContain("PRIVATE");
  expect(findingText({ ...item, verification: "REJECTED" })).not.toContain("证据指向");
  expect(findingText({ ...item, evidenceLine: 430 })).not.toContain("证据指向");
});

it("distinguishes explicit empty arrays from malformed and missing responses", () => {
  const counts = { raw: 0, emptyArrays: 0, missing: 0, nullFields: 0, invalid: 0,
    singleObjects: 0, discarded: 0, failures: 0 };
  expect(inputSummary({})).toBe("");
  expect(inputSummary({ inputCounts: { ...counts, emptyArrays: 1 } })).toBe("原始候选项 0 · 空数组 1");
  expect(inputSummary({ inputCounts: { ...counts, missing: 1 } })).toBe("缺少 findings 1");
  expect(inputSummary({ inputCounts: { ...counts, failures: 1 } })).toBe("解析失败 1");
  expect(inputSummary({ inputCounts: { ...counts, raw: 3, discarded: 2 } })).toBe("原始候选项 3 · 丢弃非对象项 2");
  expect(inputSummary({ inputCounts: { ...counts, discarded: 1 } })).toBe("");
});

it("keeps comparison suggestions distinct from the reported evidence", () => {
  const item = { source: "LLM", dimension: "DATA", severity: "MEDIUM", confidence: "HIGH",
    verification: "VERIFIED", issueCategory: "COMPARISON", lineNumber: 286, evidenceLine: 286, decisionLine: 371 };
  expect(findingText(item)).toContain("第 286 行");
  expect(findingText(item)).toContain("比较判定候选：第 371 行");
  expect(findingText({ ...item, evidenceLine: null })).not.toContain("比较判定候选");
  expect(findingText({ ...item, decisionLine: 285 })).not.toContain("比较判定候选");
  expect(findingText({ ...item, verification: "REJECTED" })).not.toContain("比较判定候选");
});

it("explains removals without rendering arbitrary categories", () => {
  const item = { fileOrdinal: 1, lineNumber: 340, issueCategory: "PRIVATE", rejected: true,
    evidenceSupported: false, preconditionsSatisfied: false, addedLineValid: true, protectionPresent: false };
  expect(removalText(item)).toBe("文件 #1 · 第 340 行 · 复核明确拒绝 · 证据不足 · 前提不成立");
  expect(removalText({ ...item, rejected: false, evidenceSupported: true, preconditionsSatisfied: true,
    protectionPresent: true })).toBe("文件 #1 · 第 340 行 · 已有保护措施");
});

it("shows only known evidence mismatch reasons and preserves old reports", () => {
  const item = { source: "LLM", dimension: "DATA", severity: "MEDIUM", confidence: "HIGH", verification: "VERIFIED" };
  expect(findingText({ ...item, matchReason: "NO_QUOTE" })).toContain("完整代码引用");
  expect(findingText({ ...item, matchReason: "MULTIPLE_QUOTES" })).toContain("多条新增代码");
  expect(findingText({ ...item, matchReason: "PRIVATE" })).toBe(findingText(item));
});
