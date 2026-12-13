import type { RiskLevel } from "@/types";

export function findingPolicyText(mode?: string, blocking?: boolean) {
  switch (mode?.trim().toUpperCase()) {
    case "OBSERVE": return "仅观察 · 不计入任务风险";
    case "COMMENT": return "评论模式";
    case "BLOCK": return blocking ? "阻断模式 · 建议阻断" : "阻断模式 · 未触发阻断";
    default: return blocking ? "阻断建议" : "策略未记录";
  }
}

const riskLabelMap: Record<RiskLevel, string> = {
  critical: "严重",
  high: "高风险",
  medium: "中风险",
  low: "低风险",
  info: "提示"
};

export const riskText = (risk: RiskLevel) => riskLabelMap[risk] ?? risk;
