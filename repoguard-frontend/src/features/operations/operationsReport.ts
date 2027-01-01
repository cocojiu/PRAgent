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

export const metrics = {
  edgeP95Ms: "网关 P95 (ms)", peakCpuPercent: "CPU 峰值 (%)", minRamFreeMiB: "最低可用内存 (MiB)",
  reviewP95Ms: "审查 P95 (ms)", reviewFailurePercent: "审查失败率 (%)",
  ...Object.fromEntries(services.map(name => [name + "FailurePercent", name + " 失败率 (%)"]))
};

function degraded(id: string, before: number, delta: number) {
  if (id.endsWith("FailurePercent")) return delta > 0;
  if (id === "peakCpuPercent") return delta >= 10;
  if (id === "minRamFreeMiB") return delta < 0 && -delta * 5 >= before;
  return delta > 0 && delta * 5 >= before;
}

export function releaseReport(text: string, now = Date.now()) {
  let identity: string | undefined;
  let end = 0;
  let simulation = false;
  const data = object(JSON.parse(text));
  const entries = data.reports === undefined ? [[String(data.hours), data] as const] : Object.entries(object(data.reports));
  const rows = entries.map(([key, value]) => {
    const item = object(value);
    const hours = count(item.hours);
    if (![1, 6, 24].includes(hours) || key !== String(hours)) throw new Error("时段错误");
    simulation ||= item.simulation === true;
    if (item.decision === "INSUFFICIENT_EVIDENCE") return { hours, status: "证据不足", changes: [] };
    const cut = count(item.cutoverSlot);
    const starts = item.startSlots;
    const samples = item.samples;
    if (!Array.isArray(samples) || samples.length !== 2 || samples.some(n => count(n) < 20 || n > 10000)
      || !Array.isArray(starts) || starts.length !== 2 || count(starts[0]) + hours * 12 > cut
      || count(starts[1]) <= cut || (data.cutover !== undefined && data.cutover !== cut))
      throw new Error("时间或样本不一致");
    const finish = starts[1] + hours * 12;
    if (finish > Math.floor(now / 300000)) throw new Error("窗口尚未结束");
    end = Math.max(end, finish);
    const pair = JSON.stringify([item.before, item.after, cut, starts[0] + hours * 12, starts[1]]);
    if ((identity && identity !== pair) || (data.current != null && data.current !== item.after))
      throw new Error("跨窗口版本不一致");
    identity = pair;
    const before = sha(item.before);
    const after = sha(item.after);
    const warnings = item.warnings;
    if (item.before === item.after || !Array.isArray(warnings) || new Set(warnings).size !== warnings.length
      || warnings.some(w => typeof w !== "string" || !Object.hasOwn(metrics, w))
      || Object.keys(object(item.metrics)).length !== Object.keys(metrics).length
      || (item.decision !== undefined && item.decision !== (warnings.length ? "REVIEW_ROLLBACK" : "NO_REGRESSION")))
      throw new Error("版本或指标错误");
    const precision = item.precision === undefined ? 1 : item.precision;
    if (precision !== 1 && precision !== 2) throw new Error("未知精度");
    let ambiguous = false;
    const changes = Object.entries(metrics).map(([id, label]) => {
      const metric = object(object(item.metrics)[id]);
      if (![metric.before, metric.after].every(n => typeof n === "number" && Number.isFinite(n) && n >= 0))
        throw new Error("指标无效");
      const left = Number(metric.before);
      const right = Number(metric.after);
      const max = id.endsWith("Percent") ? 100 : id === "reviewP95Ms" ? 86400000 : 1e12;
      if (Math.max(left, right) > max || typeof metric.delta !== "number" || !Number.isFinite(metric.delta)
        || Math.abs(right - left - metric.delta) > 0.00101) throw new Error("变化量不一致");
      let warning = degraded(id, left, right - left);
      if (precision === 2) {
        if (metric.delta !== right - left) throw new Error("原始精度不一致");
        if (id.endsWith("FailurePercent")) {
          if (!Array.isArray(metric.failed) || metric.failed.length !== 2) throw new Error("缺少失败数");
          const reviews = id === "reviewFailurePercent";
          const [a, b] = reviews ? samples : [hours * 12, hours * 12];
          const [x, y] = metric.failed.map(count);
          if (x > a || y > b || (reviews && (a - x < 20 || b - y < 20))
            || left !== 100 * x / a || right !== 100 * y / b) throw new Error("失败率与计数不符");
          warning = y * a > x * b;
        }
      } else if ((id === "reviewFailurePercent" && samples[0] !== samples[1] && metric.delta === 0 && left > 0)
        || (id === "peakCpuPercent" && Math.abs(metric.delta - 10) <= 0.0005)) {
        ambiguous = true;
        return { label, before: left, after: right, warning: warnings.includes(id) };
      }
      if (warning !== warnings.includes(id)) throw new Error("告警与指标不一致");
      return { label, before: left, after: right, warning };
    });
    return { hours, before, after, changes,
      status: ambiguous ? "证据不足，旧报告精度有限" : warnings.length ? "需人工复核" : "报告未提示退化" };
  });
  const trust = simulation || data.simulation === true ? "模拟数据" : "内容已校验，来源未验证";
  const freshness = !end ? "缺少有效窗口" : now - end * 300000 > 86400000 ? "历史窗口已过期" : "窗口结束未超过 24 小时";
  return { current: data.current == null ? "未记录" : sha(data.current), rows, trust, freshness };
}
