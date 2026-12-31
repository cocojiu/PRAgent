import { expect, it, vi } from "vitest";
import type { ReviewExecutionAttempt } from "@/types";
import { createApp, h, nextTick, ref } from "vue";
import TaskDiagnosis from "./components/TaskDiagnosis.vue";
import type { ReviewTask } from "@/types";
import { fetchReviewExecutionAttempts } from "@/api/reviews";
import { currentBudget, diagnose } from "./diagnose";

const failed = { id: 1, status: "failed", failureCategory: "github_rate_limited", mqRetries: 2 } as const;

it("groups distinct affected tasks and never treats retries as proof of a queue failure", () => {
  const groups = diagnose([failed, failed,
    { ...failed, id: 2, failureCategory: "llm_timeout" },
    { ...failed, id: 3, failureCategory: "review_database_error" },
    { ...failed, id: 4, status: "superseded" },
    { ...failed, id: 5, failureCategory: "untrusted data" }
  ]);
  expect(groups[0]).toMatchObject({ category: "retries", ids: [1, 2, 3, 5] });
  expect(groups.map(row => row.category)).toEqual(["retries", "github", "model", "database", "other"]);
  expect(JSON.stringify(groups)).not.toContain("untrusted data");
});

it("requires one current attempt for the selected task before confirming budget exhaustion", () => {
  const row = { taskId: 2, current: true, failureCategory: "execution_budget_exhausted" } as ReviewExecutionAttempt;
  expect(currentBudget(2, [row])).toBe(true);
  expect(currentBudget(1, [row])).toBe(false);
  expect(currentBudget(2, [{ ...row, current: false }])).toBe(false);
  expect(currentBudget(2, [row, row])).toBe(false);
  const partial = { ...failed, assessmentStatus: "partial", status: "fallback", mqRetries: 0 } as const;
  expect(diagnose([partial])[0].category).toBe("partial");
  expect(diagnose([partial], new Set([1]))[0].category).toBe("budget");
});

vi.mock("@/api/reviews", () => ({ fetchReviewExecutionAttempts: vi.fn() }));

it("only reads attempts on demand and discards a late response after a page change", async () => {
  let finish!: (rows: ReviewExecutionAttempt[]) => void;
  const pending = new Promise<ReviewExecutionAttempt[]>(resolve => { finish = resolve; });
  vi.mocked(fetchReviewExecutionAttempts).mockReturnValueOnce(pending);
  const tasks = ref<ReviewTask[]>([{ id: 1, status: "fallback", assessmentStatus: "partial" } as ReviewTask]);
  const root = document.createElement("div");
  const app = createApp({ render: () => h(TaskDiagnosis, { tasks: tasks.value }) });
  app.mount(root);
  try {
    expect(fetchReviewExecutionAttempts).not.toHaveBeenCalled();
    root.querySelector("button")?.click();
    expect(fetchReviewExecutionAttempts).toHaveBeenCalledTimes(1);
    tasks.value = [{ id: 2, status: "failed", failureCategory: "github_rate_limited" } as ReviewTask];
    await nextTick();
    finish([{ taskId: 1, current: true, failureCategory: "execution_budget_exhausted" } as ReviewExecutionAttempt]);
    await pending;
    await nextTick();
    expect(root.textContent).toContain("GitHub 限流");
    expect(root.textContent).not.toContain("预算耗尽");
  } finally {
    app.unmount();
  }
});
