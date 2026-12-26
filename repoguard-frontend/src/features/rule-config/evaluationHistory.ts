import type { LlmEvaluationReport } from "@/types";
import type { LlmEvaluationExport } from "@/types/llmModelRelease";
import { observedCount } from "./evaluationRate";

export function comparable(report: Pick<LlmEvaluationReport,
  "lifecycleStatus" | "authorized" | "status" | "sampleFingerprint" | "sampleCount" | "blockers">) {
  return report.lifecycleStatus === "ACTIVE" && report.authorized
    && ["COMPLETED", "PROVISIONAL"].includes(report.status)
    && /^[a-f0-9]{64}$/i.test(report.sampleFingerprint ?? "")
    && report.sampleCount > 0 && observedCount(report.sampleCount, report.blockers) === report.sampleCount
    && !report.blockers.some(code => code.startsWith("DATASET_FINGERPRINT_"));
}

export function reportHistory(reports: LlmEvaluationReport[], current: LlmEvaluationReport) {
  if (!comparable(current)) return [];
  const prior = reports.filter(row => row.id < current.id
    && row.provider === current.provider && row.model === current.model
    && row.datasetId === current.datasetId && row.datasetVersion === current.datasetVersion
    && row.status === current.status && row.sampleCount === current.sampleCount
    && row.sampleFingerprint === current.sampleFingerprint && comparable(row));
  return [current, ...prior.sort((a, b) => b.id - a.id).slice(0, 5)];
}

export function usageDelta(current: number, previous: number) {
  if (![current, previous].every(value => Number.isFinite(value) && value > 0)) return "无法比较";
  if (current === previous) return "持平";
  const change = Math.abs((current - previous) / previous * 100);
  return (current > previous ? "增加 " : "减少 ") + (change < 0.1 ? "不足 0.1%" : change.toFixed(1) + "%");
}

export function blockerSummary(report: LlmEvaluationReport) {
  return report.blockers.map(code => {
    if (code !== "TRANSPORT_FAILURE_RATE_ABOVE_5") return code;
    const rate = report.metrics?.transportFailureRate;
    if (rate == null || !Number.isFinite(rate) || rate < 0 || rate > 1) {
      return "历史门禁记录传输失败率超过 5%（具体比例未记录，无法复核）";
    }
    return rate > 0.05 ? "传输失败率超过 5%" : "传输失败门禁与记录比例不一致，请复核";
  }).join("；");
}

export function budgetHint(report: LlmEvaluationReport, tokens: number, cost: number) {
  if (!comparable(report)) return "";
  const exceeded = [];
  if (tokens > 0 && report.totalTokens > tokens) exceeded.push("Token");
  if (cost >= 0 && report.totalCost > cost) exceeded.push("估算费用");
  return exceeded.length
    ? "所选报告 #" + report.id + " 的" + exceeded.join("和") + "超过当前输入上限。仅供同配置复跑参考，建议先做指定样本诊断。"
    : "";
}

export async function checkExport(data: LlmEvaluationExport, id: number, format: "json" | "html") {
  if (data.reportId !== id || data.format !== format || !data.content || !/^[a-f0-9]{64}$/i.test(data.contentSha256)) {
    throw new Error("导出内容与所选报告不符，已取消下载");
  }
  if (!globalThis.crypto?.subtle) throw new Error("当前浏览器无法校验 SHA-256，已取消下载");
  const bytes = new TextEncoder().encode(data.content);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  const actual = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, "0")).join("");
  if (actual !== data.contentSha256.toLowerCase()) throw new Error("报告内容校验失败，已取消下载");
  return true;
}
