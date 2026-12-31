import type { ReviewExecutionAttempt, ReviewTask } from "@/types";

type Task = Pick<ReviewTask, "id" | "status" | "assessmentStatus" | "failureCategory" | "mqRetries">;
const policies = {
  github: ["GitHub 限流", "先看任务建议中的等待时间，再检查接口配额。"],
  model: ["模型超时", "核对模型可用性、分片大小与请求超时。"],
  database: ["数据库访问失败", "核查连接池、慢查询与锁等待。"],
  budget: ["执行预算耗尽", "打开执行记录确认耗尽阶段，优先缩小审查范围。"],
  queue: ["消息投递失败", "核对投递确认、消费状态与死信记录。"],
  retries: ["有消息重试记录", "查看消息消费记录。重试本身不能证明队列故障。"],
  partial: ["部分审查", "核对当前执行的预算与输入缺失情况。"],
  other: ["其他失败", "打开任务详情核查失败建议与当前执行记录。"]
} as const;
type Category = keyof typeof policies;

export function currentBudget(taskId: number, attempts: ReviewExecutionAttempt[]) {
  const rows = attempts.filter(row => row.taskId === taskId && row.current);
  return rows.length === 1 && rows[0].failureCategory === "execution_budget_exhausted";
}

function classify(task: Task, budgets: Set<number>): Category | undefined {
  if (task.status === "superseded") return;
  if (task.assessmentStatus === "partial") return budgets.has(task.id) ? "budget" : "partial";
  if (task.status !== "failed") return;
  switch (task.failureCategory) {
    case "github_rate_limited": return "github";
    case "llm_timeout": return "model";
    case "review_database_error": return "database";
    case "execution_budget_exhausted": return "budget";
    case "publish_failed": return "queue";
    default: return "other";
  }
}

export function diagnose(tasks: Task[], budgets = new Set<number>()) {
  const groups = new Map<Category, Set<number>>();
  const add = (category: Category, id: number) => {
    if (!groups.has(category)) groups.set(category, new Set());
    groups.get(category)?.add(id);
  };
  for (const task of tasks) {
    const category = classify(task, budgets);
    if (category) add(category, task.id);
    if (task.status !== "superseded" && task.mqRetries > 0) add("retries", task.id);
  }
  return Array.from(groups, ([category, ids]) => ({
    category, label: policies[category][0], advice: policies[category][1], ids: [...ids]
  })).sort((a, b) => b.ids.length - a.ids.length);
}
