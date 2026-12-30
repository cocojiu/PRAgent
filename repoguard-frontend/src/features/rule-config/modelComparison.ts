import { comparable } from "./evaluationHistory";
import { evaluationRate } from "./evaluationRate";
import { estimatedCostText } from "@/utils/estimatedCost";

const dimensions = ["datasetId", "datasetVersion", "sampleFingerprint", "sampleCount", "status", "expectedFindings"] as const;
const settings = ["promptVersion", "schemaVersion", "contextVersion", "chunkPolicyVersion", "ruleVersion",
  "codeRevision", "verifierVersion", "aggregationVersion", "temperature"];
const invalid = "请使用已授权、已脱敏且有效的完整 JSON 聚合报告。";

function count(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
}

function label(value: unknown): value is string {
  return typeof value === "string" && value.length <= 256 && !!value.trim();
}

function readReport(text: string) {
  let data: unknown;
  try {
    data = JSON.parse(text);
  } catch {
    throw new Error("JSON 解析失败，请重新选择工作台导出的文件。");
  }
  if (!data || typeof data !== "object") throw new Error(invalid);
  const row = data as Record<string, unknown>;
  const { provider, model, datasetId, datasetVersion, sampleFingerprint, sampleCount, status, blockers,
    authorized, lifecycleStatus, expectedFindings, predictedFindings, precision, recall, anchorRate,
    falsePositives, falseNegatives, totalTokens, totalCost, totalLatencyMs, metrics } = row;
  if (!label(provider) || !label(model) || !label(datasetId) || !label(datasetVersion)
    || !label(sampleFingerprint) || !label(status) || !count(sampleCount) || !Array.isArray(blockers)
    || !blockers.every(code => typeof code === "string") || authorized !== true || row.anonymized !== true
    || lifecycleStatus !== "ACTIVE" || row.authorizationRevokedAt != null || row.deletedAt != null
    || (row.expiresAt != null && (!label(row.expiresAt) || !(Date.parse(row.expiresAt) > Date.now())))
    || !comparable({ sampleFingerprint, sampleCount, status, blockers, authorized, lifecycleStatus })
    || !count(expectedFindings) || !count(predictedFindings) || !count(falsePositives) || !count(falseNegatives)
    || !count(row.truePositives) || row.truePositives + falsePositives !== predictedFindings
    || row.truePositives + falseNegatives !== expectedFindings || expectedFindings + falsePositives > sampleCount
    || !count(totalTokens) || !count(totalLatencyMs) || typeof totalCost !== "number" || !Number.isFinite(totalCost)
    || totalCost < 0 || typeof precision !== "number" || typeof recall !== "number" || typeof anchorRate !== "number"
    || [precision, recall, anchorRate].some(rate => rate < 0 || rate > 1)) throw new Error(invalid);
  if (Math.abs(precision - (predictedFindings ? row.truePositives / predictedFindings : 0)) > 0.000050001
    || Math.abs(recall - (expectedFindings ? row.truePositives / expectedFindings : 0)) > 0.000050001) {
    throw new Error(invalid);
  }
  const p95 = metrics && typeof metrics === "object" && "p95LatencyMs" in metrics ? metrics.p95LatencyMs : null;
  return {
    provider, model, datasetId, datasetVersion, sampleFingerprint, sampleCount, status, expectedFindings,
    falsePositives, falseNegatives, precision, recall, anchorRate, predictedFindings, totalTokens, totalCost,
    p95: count(p95) ? p95 : 0,
    versions: settings.map(key => row[key]),
    values: [
      evaluationRate(1 - (falsePositives + falseNegatives) / sampleCount, sampleCount),
      evaluationRate(precision, predictedFindings), evaluationRate(recall, expectedFindings),
      evaluationRate(anchorRate, predictedFindings), String(falsePositives), String(falseNegatives),
      count(p95) ? p95 + " ms" : "未记录", totalLatencyMs + " ms",
      totalTokens ? totalTokens.toLocaleString("zh-CN") : "未确认", estimatedCostText(totalCost)
    ]
  };
}

export function compareModels(first: string, second: string, sameModel = false) {
  const a = readReport(first);
  const b = readReport(second);
  if (dimensions.some(key => a[key] !== b[key])) {
    throw new Error("数据集、版本、样本指纹、数量、预期发现数或评估状态不一致。");
  }
  if ((a.provider === b.provider && a.model === b.model) !== sameModel) {
    throw new Error(sameModel ? "请选择同一模型的两份报告。" : "请选择两个不同模型的报告。");
  }
  const regressions = [];
  if (b.falsePositives > a.falsePositives) regressions.push("误报增加");
  if (b.falseNegatives > a.falseNegatives) regressions.push("漏报增加");
  if (b.recall < a.recall) regressions.push("召回率下降");
  if (a.predictedFindings && b.predictedFindings) {
    if (b.precision < a.precision) regressions.push("精确率下降");
    if (b.anchorRate < a.anchorRate) regressions.push("锚点命中率下降");
  }
  const change = (before: number, after: number) => {
    if (!before || !after) return "无法比较";
    const percent = (after / before - 1) * 100;
    return Number.isFinite(percent) ? percent.toFixed(1) + "%" : "无法比较";
  };
  const warning = a.versions.some((value, i) => value == null || value === "" || value !== b.versions[i]);
  const eligible = !sameModel && !warning && !regressions.length && a.status === "COMPLETED"
    && a.sampleCount >= 30 && a.expectedFindings > 0 && b.predictedFindings > 0
    && b.falseNegatives === 0 && b.precision >= 0.95 && b.anchorRate >= 0.95
    && b.totalCost > 0 && b.totalCost < a.totalCost && b.p95 > 0 && b.p95 <= a.p95;
  return {
    eligible,
    regressions,
    tokenChange: change(a.totalTokens, b.totalTokens),
    costChange: change(a.totalCost, b.totalCost),
    dataset: [a.datasetId, a.datasetVersion, a.sampleCount + " 个样本", a.status].join(" · "),
    models: [a, b].map((row, i) => (sameModel ? (i ? "候选组 " : "基准组 ") : "") + row.provider + " / " + row.model),
    warning,
    rows: ["准确率", "精确率", "召回率", "锚点命中率", "误报", "漏报", "P95 耗时", "累计耗时", "总 Token", "总估算费用"]
      .map((metric, i) => [metric, a.values[i], b.values[i]] as const)
  };
}
