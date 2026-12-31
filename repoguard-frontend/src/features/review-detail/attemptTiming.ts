import type { ReviewExecutionAttempt } from "@/types";

// Both API timestamps represent server wall time. Avoid browser time zone and DST conversion.
function timestamp(text?: string) {
  const parts = /^(\d{4}-\d\d-\d\d)[T ](\d\d:\d\d:\d\d)(?:\.(\d{1,9}))?$/.exec(text ?? "");
  if (!parts) return NaN;
  const iso = parts[1] + "T" + parts[2] + "." + (parts[3] ?? "").padEnd(3, "0").slice(0, 3) + "Z";
  const value = Date.parse(iso);
  return Number.isFinite(value) && new Date(value).toISOString() === iso ? value : NaN;
}

export function elapsed(start?: string, end?: string) {
  const ms = timestamp(end) - timestamp(start);
  return ms >= 0 ? ms : null;
}

export function durationLabel(ms?: number | null) {
  if (ms == null || !Number.isSafeInteger(ms) || ms < 0) return "—";
  return ms < 1000 ? ms + " 毫秒" : ms / 1000 + " 秒";
}

export function attemptTiming(attempt: ReviewExecutionAttempt) {
  const status = attempt.status.toUpperCase();
  const running = status === "RUNNING";
  const pending = status === "QUEUED" || status === "PENDING";
  const interrupted = ["ABANDONED", "FAILED", "SUPERSEDED"].includes(status);
  const execution = attempt.totalMs;
  const rows = [
    { label: "获取代码", ms: attempt.diffFetchMs },
    { label: "规则与模型审查", ms: attempt.reviewMs },
    { label: "状态写入", ms: attempt.persistMs }
  ];
  const known = rows.every(row => durationLabel(row.ms) !== "—");
  const sum = rows.reduce((acc, row) => acc + (row.ms ?? 0), 0);
  const comparable = !running && !pending && !interrupted && known && execution != null
    && Number.isSafeInteger(execution) && execution >= sum && execution > 0;
  return {
    wait: durationLabel(elapsed(attempt.queuedAt, attempt.startedAt)),
    execution: pending ? "尚未开始" : running ? "执行中" : interrupted && execution === 0 ? "—" : durationLabel(execution),
    stages: rows.map(({ label, ms }) => ({
      label, duration: pending ? "未执行" : running ? "待结算" : interrupted && ms === 0 ? "—" : durationLabel(ms),
      share: comparable && ms != null ? Math.round(1000 * ms / execution) / 10 : null
    }))
  };
}
