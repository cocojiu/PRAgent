import { createApp } from "vue";
import { expect, it } from "vitest";
import type { ReviewAttemptComparison } from "@/types";
import Card from "./ReviewDetailAttemptComparisonCard.vue";

function render(comparable: boolean) {
  const comparison: ReviewAttemptComparison = {
    comparable, taskId: 7, baselineAttemptId: 2, candidateAttemptId: 3, comparabilityReason: "",
    summary: { newCount: 0, persistingCount: 0, resolvedCount: 1, regressedCount: 1, unmatchedCount: 0, total: 2 },
    findings: { total: 2, items: [
      { id: 14, attemptId: 3, baselineFindingId: 11, status: "REGRESSED", feedbackStatus: "false_positive",
        confidence: 1, reason: "", comparisonVersion: "1", category: "quality", severity: "HIGH", message: "candidate" },
      { id: 12, attemptId: 2, status: "RESOLVED", feedbackStatus: "fixed",
        confidence: 1, reason: "", comparisonVersion: "1", category: "quality", severity: "LOW", message: "history" }
    ] }
  };
  const root = document.createElement("div");
  const app = createApp(Card, { attempts: [], comparison, loading: false, error: "", page: 1, pageSize: 20 });
  const placeholder = () => null;
  for (const name of ["el-alert", "el-skeleton", "el-button", "el-pagination"]) app.component(name, placeholder);
  app.mount(root);
  const text = root.textContent;
  app.unmount();
  return text;
}

it("only relates feedback to the previous revision when attempts are comparable", () => {
  const text = render(true);
  expect(text).toContain("上版发现 #11");
  expect(text).toContain("回归项已标记误报");
  expect(text).toContain("历史反馈 · 已修复");
  expect(render(false)).not.toContain("上版发现");
});
