const services = {
  backend: "API", "backend-worker": "Worker", mysql: "MySQL", rabbitmq: "RabbitMQ", edge: "本机网关"
};

function count(value: unknown): number {
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value < 0) throw new Error("无效计数");
  return value;
}

function object(value: unknown) {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw new Error("缺少报告");
  return value as Record<string, unknown>;
}

function dayLabel(data: Record<string, unknown>) {
  const { date } = data;
  if (typeof date !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(date)
    || new Date(date).toISOString().slice(0, 10) !== date) throw new Error("日期无效");
  return date;
}

const reasonLabels = new Map([
  ["starting", "启动中"], ["no_healthcheck", "未配置健康检查"], ["inspect_timeout", "查询超时"],
  ["inspect_error", "查询失败"], ["unrecognized", "状态未识别"], ["unspecified", "未记录原因"]
]);

function reasonText(value: unknown, unknown: number) {
  if (value === undefined) return unknown ? "未记录原因" : "—";
  let total = 0;
  const parts = Object.entries(object(value)).map(([code, amount]) => {
    const label = reasonLabels.get(code);
    if (!label || !count(amount)) throw new Error("未知原因无效");
    total += count(amount);
    return label + " " + amount;
  });
  if (total !== unknown) throw new Error("未知原因数量不匹配");
  return parts.join("、") || "—";
}

function summary(data: Record<string, unknown>, date: string) {
  const expected = count(data.expected);
  const sampled = count(data.sampled);
  const missing = count(data.missing);
  if (!expected || expected > 288 || expected !== sampled + missing) throw new Error("覆盖范围不一致");
  const checks = object(data.checks);
  const rows = Object.entries(services).map(([key, name]) => {
    const item = object(checks[key]);
    const ok = count(item.ok);
    const failed = count(item.failed);
    const unknown = count(item.unknown);
    if (ok + failed + unknown !== sampled) throw new Error("样本数不一致");
    return { name, ok, failed, unknown, reasons: reasonText(item.unknownReasons, unknown) };
  });
  const metric = (key: string) => data[key] == null ? "—" : count(data[key]).toLocaleString("zh-CN");
  return { date, expected, sampled, missing, rows,
    disk: metric("minDiskFreeMiB"), ram: metric("minRamFreeMiB"), latency: metric("edgeP95Ms") };
}

function decimal(value: unknown) {
  if (typeof value !== "number" || !Number.isFinite(value) || value < 0) throw new Error("无效指标");
  return value;
}

function slotTime(slot: number) {
  return new Date((slot * 300 + 28800) * 1000).toISOString().slice(0, 16).replace("T", " ");
}

function incidents(value: unknown, end: number, samples: unknown[]) {
  if (value === undefined) return null;
  const data = object(value);
  if (!Array.isArray(data.events) || data.events.length > 24) throw new Error("事件数量无效");
  const rows = data.events.map(item => {
    const event = object(item);
    const first = count(event.start);
    const failed = count(event.failed);
    const unknown = count(event.unknown);
    const next = first + failed + unknown;
    const present = (slot: number) => !!samples[slot - end + 288];
    if (typeof event.service !== "string" || !Object.hasOwn(services, event.service)
      || typeof event.restarted !== "boolean" || typeof event.imageChanged !== "boolean"
      || first < end - 288 || next > end || next <= first
      || event.recovery !== (present(next) ? next : null)) throw new Error("事件时间无效");
    for (let slot = first; slot < next; slot++) if (!present(slot)) throw new Error("事件跨越缺测");
    const changes = [event.restarted && "重新启动", event.imageChanged && "镜像变化"].filter(Boolean);
    if (Array.isArray(event.signals)) {
      for (const [code, label] of [["oom_killed", "内存溢出"], ["cpu_high", "CPU 高"],
        ["memory_low", "内存低"], ["disk_low", "磁盘低"], ["stopped", "已停止"], ["unhealthy", "健康检查失败"],
        ...reasonLabels]) {
        if (event.signals.includes(code)) changes.push(label);
      }
    }
    if (event.context === "maintenance_lock") changes.push("维护锁");
    if (event.exitCode != null) changes.push("退出码 " + count(event.exitCode));
    if (event.restartCount != null) changes.push("累计重启 " + count(event.restartCount));
    return { name: services[event.service as keyof typeof services], first: slotTime(first),
      failed, unknown, minutes: (next - first) * 5, changes: changes.join("、") || "—",
      recovery: event.recovery === null ? (next === end ? "截止时未恢复" : "后续缺测") : slotTime(next) };
  });
  return { rows, omitted: count(data.omitted) };
}

export function parseHostReport(text: string) {
  const input = object(JSON.parse(text));
  const data = object(input.today ?? input);
  const today = summary(data, dayLabel(data));
  const periods = [{ ...today, label: "日报", start: 0 }];
  const base = { ...today, periods, stale: input.stale === true };
  if (input.windows === undefined && input.resources === undefined) return { ...base, trend: null };
  if (!Array.isArray(input.windows) || input.windows.length !== 3 ||
    !Array.isArray(input.resources) || input.resources.length !== 288) throw new Error("窗口不完整");
  const points = input.resources.map(p => {
    if (p === null) return null;
    if (!Array.isArray(p) || p.length !== 3 || (p[0] !== null && decimal(p[0]) > 100)) throw new Error("无效采样");
    return [p[0] === null ? null : decimal(p[0]), count(p[1]), count(p[2])];
  });
  const midnight = Date.parse(today.date + "T00:00:00+08:00") / 300000;
  const end = midnight + today.expected;
  const yesterday = object(input.yesterday);
  if (dayLabel(yesterday) !== slotTime(midnight - 1).slice(0, 10) || yesterday.expected !== 288)
    throw new Error("昨日报告不匹配");
  periods.push({ ...summary(yesterday, dayLabel(yesterday)), label: "昨日", start: 0 });
  input.windows.forEach((value, index) => {
    const item = object(value);
    const hours = [1, 6, 24][index];
    const start = end - hours * 12;
    if (item.hours !== hours || item.startSlot !== start || item.expected !== hours * 12 ||
      item.sampled !== points.slice(-hours * 12).filter(Boolean).length) throw new Error("窗口不匹配");
    const range = slotTime(start) + " 至 " + slotTime(end - 1);
    periods.push({ ...summary(item, range), label: `近 ${hours} 小时`, start });
  });
  const days = input.diskDays == null ? null : decimal(input.diskDays);
  if (days !== null && points.includes(null)) throw new Error("缺测无法预测");
  return { ...base, trend: { timeline: incidents(input.timeline, end, points), points, days, times: points.map((_, i) => slotTime(end - 288 + i).slice(5)) } };
}
