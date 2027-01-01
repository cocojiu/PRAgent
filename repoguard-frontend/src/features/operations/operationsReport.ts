function object(value: unknown) {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw new Error("报告格式错误");
  return value as Record<string, unknown>;
}

function sha(value: unknown) {
  if (typeof value !== "string" || !/^[a-f0-9]{40}$/.test(value)) throw new Error("版本无效");
  return value.slice(0, 12);
}

function count(value: unknown) {
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value < 0) throw new Error("计数无效");
  return value;
}

const services = ["backend", "backend-worker", "mysql", "rabbitmq", "edge"];

export function auditRows(text: string) {
  const entries = Object.entries(object(JSON.parse(text)));
  if (!entries.length || entries.length > 31) throw new Error("巡检范围无效");
  return entries.map(([date, raw]) => {
    const record = object(raw);
    if (!/^\d{4}-\d{2}-\d{2}$/.test(date) || new Date(date).toISOString().slice(0, 10) !== date)
      throw new Error("日期无效");
    if (record.result === "MISSED" && record.date === date) return { date, status: "漏跑", sampled: null, issues: "—" };
    const day = object(record.day);
    const sampled = count(day.sampled);
    const missing = count(day.missing);
    if (day.date !== date || day.expected !== 288 || sampled + missing !== 288) throw new Error("覆盖不一致");
    const affected = services.filter(name => {
      const check = object(object(day.checks)[name]);
      if (count(check.failed) + count(check.unknown) + count(check.ok) !== sampled) throw new Error("服务计数错误");
      return check.ok !== sampled;
    });
    const result = missing ? "INCOMPLETE" : affected.length ? "DEGRADED" : "OK";
    if (record.result !== result) throw new Error("回执不一致");
    return { date, sampled, issues: affected.join("、") || "—",
      status: missing ? "缺测 " + missing : affected.length ? "存在异常" : "正常" };
  }).sort((a, b) => b.date.localeCompare(a.date));
}

const metrics = {
  edgeP95Ms: "网关 P95 (ms)", peakCpuPercent: "CPU 峰值 (%)", minRamFreeMiB: "最低可用内存 (MiB)",
  reviewP95Ms: "审查 P95 (ms)", reviewFailurePercent: "审查失败率 (%)",
  ...Object.fromEntries(services.map(name => [name + "FailurePercent", name + " 失败率 (%)"]))
};

export function releaseReport(text: string) {
  const data = object(JSON.parse(text));
  const entries = data.reports === undefined ? [[String(data.hours), data] as const] : Object.entries(object(data.reports));
  const rows = entries.map(([key, value]) => {
    const item = object(value);
    const hours = count(item.hours);
    if (![1, 6, 24].includes(hours) || key !== String(hours)) throw new Error("时段错误");
    if (item.decision === "INSUFFICIENT_EVIDENCE") return { hours, status: "证据不足", changes: [] };
    const before = sha(item.before);
    const after = sha(item.after);
    const warnings = item.warnings;
    if (before === after || !Array.isArray(warnings) || warnings.some(w => !Object.hasOwn(metrics, w)))
      throw new Error("版本或指标错误");
    const changes = Object.entries(metrics).map(([id, label]) => {
      const metric = object(object(item.metrics)[id]);
      if (![metric.before, metric.after].every(n => typeof n === "number" && Number.isFinite(n) && n >= 0))
        throw new Error("指标无效");
      return { label, before: Number(metric.before), after: Number(metric.after), warning: warnings.includes(id) };
    });
    return { hours, before, after, changes, status: warnings.length ? "需人工复核" : "报告未提示退化" };
  });
  return { current: data.current == null ? "未记录" : sha(data.current), rows };
}
