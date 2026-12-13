import type { LlmEvaluationReport } from "@/types";
import type { LlmEvaluationExport } from "@/types/llmModelRelease";
import { observedCount } from "./evaluationRate";

function comparable(report: LlmEvaluationReport) {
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

export async function checkExport(data: LlmEvaluationExport, id: number, format: "json" | "html") {
  if (data.reportId !== id || data.format !== format || !data.content || !/^[a-f0-9]{64}$/i.test(data.contentSha256)) {
    throw new Error("导出内容与所选报告不符，已取消下载");
  }
  if (!globalThis.crypto?.subtle) return false;
  const bytes = new TextEncoder().encode(data.content);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  const actual = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, "0")).join("");
  if (actual !== data.contentSha256.toLowerCase()) throw new Error("报告内容校验失败，已取消下载");
  return true;
}
