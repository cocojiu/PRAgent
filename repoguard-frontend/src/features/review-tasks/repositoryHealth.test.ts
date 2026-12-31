import { expect, it, vi } from "vitest";
import { createApp, h, nextTick, ref } from "vue";
import type { ReviewTask } from "@/types";
import { fetchReviews } from "@/api/reviews";
import RepositoryHealth from "./components/RepositoryHealth.vue";
import { repositoryHealth } from "./repositoryHealth";

const task = {
  id: 1, organization: "team", repository: "app", status: "completed", assessmentStatus: "complete",
  riskLevel: "low", mqRetries: 0, createdAt: "2026-01-01 00:00:00"
} as const;

it("compares equally sized consecutive samples, excludes active and superseded tasks and breaks ties by id", () => {
  const [report] = repositoryHealth([
    { ...task, id: 3, status: "failed", assessmentStatus: "failed", mqRetries: 2 },
    task, { ...task, id: 2, riskLevel: "critical" }, task,
    { ...task, id: 4, status: "superseded" }, { ...task, id: 5, status: "reviewing" }
  ]);
  expect(report.size).toBe(1);
  expect(report.rows[0].change).toBe("+100.0 个百分点");
  expect(report.rows[1].change).toBe("—");
  expect(report.rows[2]).toMatchObject({ previous: "1/1 · 100.0%", current: "—" });
  expect(report.rows[3].current).toBe("1/1 · 100.0%");
});

it("keeps owners separate and distinguishes absent data from zero", () => {
  const reports = repositoryHealth([task, { ...task, id: 2, organization: "other" },
    { ...task, id: 3, assessmentStatus: "partial", riskLevel: "high" }]);
  expect(reports.map(r => [r.repository, r.size])).toEqual([["team/app", 1], ["other/app", 0]]);
  expect(reports[0].rows[1].current).toBe("1/1 · 100.0%");
  expect(repositoryHealth([])).toEqual([]);
});

vi.mock("@/api/reviews", () => ({ fetchReviews: vi.fn() }));

it("loads only the selected repository on demand and clears the report when switching scope", async () => {
  vi.mocked(fetchReviews).mockResolvedValueOnce({
    total: 120, items: [task as ReviewTask, { ...task, id: 2 } as ReviewTask]
  });
  const repository = ref("app");
  const root = document.createElement("div");
  const app = createApp({ render: () => h(RepositoryHealth, { repository: repository.value }) });
  app.mount(root);
  try {
    expect(fetchReviews).not.toHaveBeenCalled();
    root.querySelector("button")?.click();
    await vi.waitFor(() => expect(root.textContent).toContain("仅显示首批样本"));
    expect(fetchReviews).toHaveBeenCalledWith({ page: 1, pageSize: 100, repository: "app" }, expect.anything());
    expect(root.textContent).toContain("team/app");
    repository.value = "other";
    await nextTick();
    expect(root.textContent).not.toContain("team/app");
    expect(root.querySelector("table")).toBeNull();
  } finally {
    app.unmount();
  }
});
