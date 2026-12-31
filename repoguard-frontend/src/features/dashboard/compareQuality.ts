type Counts = {
  findings: number;
  valid: number;
  fixed: number;
  falsePositive: number;
  ignored: number;
  costYuan?: number;
  labeled?: number;
  missed?: number;
};

const dimensions = { model: "模型", repository: "仓库", rule: "规则" };
const count = (n: unknown): n is number => typeof n === "number" && Number.isSafeInteger(n) && n >= 0 && n <= 1e9;
const object = (data: unknown): data is Record<string, unknown> =>
  typeof data === "object" && data !== null && !Array.isArray(data);
const ratio = (part: number, total: number) => total ? (100 * part / total).toFixed(1) + "%" : "—";

function validCounts(data: unknown): data is Counts {
  if (!object(data)) return false;
  const { findings, valid, fixed, falsePositive, ignored, labeled, missed, costYuan } = data;
  return count(findings) && count(valid) && count(fixed) && count(falsePositive) && count(ignored)
    && valid + fixed + falsePositive + ignored <= findings
    && ((labeled === undefined && missed === undefined) || (count(labeled) && count(missed) && missed <= labeled))
    && (costYuan === undefined || (typeof costYuan === "number" && costYuan >= 0 && costYuan <= 1e9));
}

function summarize(row: Counts) {
  const accepted = row.valid + row.fixed;
  const judged = accepted + row.falsePositive;
  return {
    findings: row.findings,
    coverage: ratio(judged + row.ignored, row.findings),
    judged,
    valid: ratio(accepted, judged),
    falsePositive: ratio(row.falsePositive, judged),
    adoption: ratio(row.fixed, accepted),
    miss: ratio(row.missed ?? 0, row.labeled ?? 0),
    cost: accepted && row.costYuan !== undefined
      ? (row.costYuan / accepted).toLocaleString("zh-CN", { maximumFractionDigits: 6 }) : "—"
  };
}

export function compareQuality(input: unknown) {
  if (!Array.isArray(input) || !input.length || input.length > 500) throw new Error("报告应含 1 至 500 个分组");
  const keys = new Set<string>();
  return input.flatMap((item: unknown) => {
    if (!object(item)) throw new Error("分组格式错误");
    const { dimension, name, previous, current } = item;
    if ((dimension !== "model" && dimension !== "repository" && dimension !== "rule")
      || typeof name !== "string" || !name.trim() || name.length > 100
      || !validCounts(previous) || !validCounts(current)) throw new Error("维度或计数不正确");
    const key = dimensions[dimension] + " · " + name.trim();
    if (keys.has(key)) throw new Error("分组重复");
    keys.add(key);
    return [
      { key, period: "上期", ...summarize(previous) },
      { key, period: "本期", ...summarize(current) }
    ];
  });
}
