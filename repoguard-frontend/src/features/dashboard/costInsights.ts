import type { ReviewEfficiency } from "@/types";
import { averageCost, costNumber } from "./reviewEfficiency";

export function budgetTrend(rows: ReviewEfficiency[], limited: boolean, today: string) {
  if (limited) return null;
  const midnight = Date.parse(today);
  if (!Number.isFinite(midnight)) return null;
  const costs: number[] = [];
  const averages: number[] = [];
  for (let offset = 1; offset <= 14; offset++) {
    const date = new Date(midnight - offset * 86400000).toISOString().slice(0, 10);
    const matches = rows.filter(item => item.label === date);
    if (matches.length !== 1) break;
    const row = matches[0];
    const cost = costNumber(row.accountedCost);
    const average = averageCost(row);
    if (average === null || cost === null) break;
    costs.push(cost);
    averages.push(average);
  }
  if (costs.length < 3) return null;
  const last = averages[0];
  const history = averages.slice(1).sort((a, b) => a - b);
  const middle = history.length >> 1;
  const typical = (history[middle] + history[(history.length - 1) >> 1]) / 2;
  const monthDays = new Date(Date.UTC(Number(today.slice(0, 4)), Number(today.slice(5, 7)), 0)).getUTCDate();
  const mean = costs.reduce((sum, value) => sum + value, 0) / costs.length;
  return { days: costs.length, forecast: mean * monthDays, last, typical, spike: typical > 0 && last >= typical * 2 };
}

function scope(data: Record<string, unknown>) {
  return ["tenant", "repository", "cohort", "model", "currency"].map(field => {
    const value = data[field];
    if (typeof value !== "string" || !value || value.length > 128 || value.trim() !== value || /\p{C}/u.test(value))
      throw new Error("无效范围");
    return value;
  });
}

export function compareCosts(text: string) {
  const data = JSON.parse(text);
  const fields = scope(data);
  const read = (rows: Record<string, unknown>[]) => {
    if (!Array.isArray(rows) || !rows.length || rows.length > 10000) throw new Error("无效样本");
    const costs = new Map<string, number>();
    let total = 0;
    for (const row of rows) {
      const id = row.caseId;
      const cost = row.costMicros;
      if (scope(row).some((field, i) => field !== fields[i]) || typeof id !== "string" || !id || id.length > 128
        || id.trim() !== id || /\p{C}/u.test(id) || costs.has(id) || typeof cost !== "number"
        || !Number.isSafeInteger(cost) || cost < 0 || !Number.isSafeInteger(total + cost)) throw new Error("无效费用");
      costs.set(id, cost);
      total += cost;
    }
    return { costs, total };
  };
  const full = read(data.full);
  const trial = read(data.incremental);
  if (full.costs.size !== trial.costs.size || [...full.costs.keys()].some(id => !trial.costs.has(id)))
    throw new Error("样本不匹配");
  const sorted = [...trial.costs].sort((a, b) => b[1] - a[1]);
  const middle = sorted.length >> 1;
  const median = (sorted[middle][1] + sorted[(sorted.length - 1) >> 1][1]) / 2;
  return {
    currency: fields[4], model: fields[3], count: sorted.length,
    full: full.total, trial: trial.total,
    saving: full.total ? (full.total - trial.total) / full.total * 100 : null,
    top: sorted.slice(0, 5).map(([id, amount]) => ({
      id, amount, baseline: full.costs.get(id)!, unusual: sorted.length >= 3 && median > 0 && amount >= median * 2
    }))
  };
}
