import type { ReviewEfficiency } from "@/types";
import { costNumber, yuan } from "./reviewEfficiency";

export function boardTrend(days: ReviewEfficiency[], limited: boolean) {
  if (limited || days.length < 2) return "";
  const [prior, last] = [...days].sort((a, b) => a.label.localeCompare(b.label)).slice(-2);
  if (![prior, last].every(row => /^\d{4}-\d\d-\d\d$/.test(row.label)
    && Number.isFinite(Date.parse(row.label)) && new Date(row.label).toISOString().startsWith(row.label)
    && !row.uncertain && !row.missing)) return "";
  if (Date.parse(last.label) - Date.parse(prior.label) !== 86400000) return "";
  const a = costNumber(prior.accountedCost);
  const b = costNumber(last.accountedCost);
  if (a === null || b === null) return "";
  const delta = last.calls - prior.calls;
  const price = b === a ? "持平" : (b > a ? "增加 " : "减少 ") + yuan(Math.abs(b - a));
  return last.label + " 对比 " + prior.label + " · 调用变化 " + (delta > 0 ? "+" : "") + delta
    + " 次，已记费用" + price + "（按任务创建日，末日可能尚未结束）";
}
