import type { ReviewTask } from "@/types";

type Task = Pick<ReviewTask, "id" | "organization" | "repository" | "createdAt" | "status" |
  "assessmentStatus" | "riskLevel" | "mqRetries">;

function measures(tasks: Task[]) {
  const assessed = tasks.filter(t => t.status !== "failed" && t.riskLevel);
  return [
    ["任务失败", tasks.filter(t => t.status === "failed").length, tasks.length],
    ["部分审查", tasks.filter(t => t.assessmentStatus === "partial").length,
      tasks.filter(t => t.assessmentStatus === "complete" || t.assessmentStatus === "partial").length],
    ["高危或严重", assessed.filter(t => t.riskLevel === "high" || t.riskLevel === "critical").length, assessed.length],
    ["消息重试", tasks.filter(t => t.mqRetries > 0).length, tasks.length]
  ] as const;
}

const format = (count: number, total: number) => total ? count + "/" + total + " · " +
  (100 * count / total).toFixed(1) + "%" : "—";

export function repositoryHealth(tasks: Task[]) {
  const groups = new Map<string, Task[]>();
  const seen = new Set<number>();
  for (const task of tasks) {
    if (seen.has(task.id) || !task.createdAt || !task.repository ||
      !["failed", "completed", "fallback", "pending_human_review", "approved", "changes_requested", "rejected"]
        .includes(task.status)) continue;
    seen.add(task.id);
    const key = task.repository.includes("/") ? task.repository : task.organization + "/" + task.repository;
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key)?.push(task);
  }

  return Array.from(groups, ([repository, group]) => {
    group.sort((a, b) => b.createdAt.localeCompare(a.createdAt) || b.id - a.id);
    const size = Math.floor(group.length / 2);
    const latest = measures(group.slice(0, size));
    const prior = measures(group.slice(size, 2 * size));
    const rows = latest.map(([label, count, total], i) => {
      const [, before, base] = prior[i];
      const delta = total && base ? 100 * (count / total - before / base) : null;
      return { label, current: format(count, total), previous: format(before, base),
        change: delta === null ? "—" : (delta > 0 ? "+" : "") + delta.toFixed(1) + " 个百分点" };
    });
    return { repository, size, rows, latestAt: group[0].createdAt, earliestAt: group[2 * size - 1]?.createdAt };
  });
}
