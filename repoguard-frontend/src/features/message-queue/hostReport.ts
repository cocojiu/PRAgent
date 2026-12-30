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

export function parseHostReport(text: string) {
  const input = object(JSON.parse(text));
  const data = object(input.today ?? input);
  const { date } = data;
  if (typeof date !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(date)
    || new Date(date).toISOString().slice(0, 10) !== date) throw new Error("日期无效");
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
    return { name, ok, failed, unknown };
  });
  const metric = (key: string) => data[key] == null ? "—" : count(data[key]).toLocaleString("zh-CN");
  return { date, expected, sampled, missing, rows, stale: input.stale === true,
    disk: metric("minDiskFreeMiB"), ram: metric("minRamFreeMiB"), latency: metric("edgeP95Ms") };
}
