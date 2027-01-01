import { expect, test, type Page, type Route } from "@playwright/test";

const csrfToken = "browser-workflow-csrf";
const alphaTaskId = 4101;
const betaTaskId = 4201;
const commitSha = "a".repeat(40);

type TenantKey = "alpha" | "beta";

type SeedState = {
  currentTenant: TenantKey;
  humanReviewPosts: number;
  manualReviewPosts: number;
  publishPosts: number;
  retryPosts: number;
  statusPolls: number;
  contractViolations: string[];
};

const apiEnvelope = (data: unknown, success = true, code = "OK", message = "OK") => ({
  success,
  code,
  message,
  data,
  timestamp: "2026-08-31T00:00:00Z"
});

const fulfillJson = (
  route: Route,
  data: unknown,
  options: { status?: number; headers?: Record<string, string>; code?: string; message?: string } = {}
) => route.fulfill({
  status: options.status ?? 200,
  contentType: "application/json",
  headers: options.headers,
  body: JSON.stringify(apiEnvelope(
    data,
    (options.status ?? 200) < 400,
    options.code,
    options.message
  ))
});

const tenantUser = (tenant: TenantKey) => ({
  id: tenant === "alpha" ? 101 : 201,
  username: `${tenant}-admin`,
  email: `${tenant}-admin@example.test`,
  role: "ADMIN",
  status: "ACTIVE"
});

const tenantTask = (tenant: TenantKey, overrides: Record<string, unknown> = {}) => {
  const alpha = tenant === "alpha";
  const status = String(overrides.status ?? "completed");
  return {
    id: alpha ? alphaTaskId : betaTaskId,
    prNumber: alpha ? 41 : 42,
    title: alpha ? "Alpha tenant review" : "Beta tenant review",
    repository: alpha ? "alpha-service" : "beta-service",
    organization: alpha ? "alpha-org" : "beta-org",
    commit: commitSha,
    branch: "feature/browser-contract",
    status,
    riskLevel: status === "failed" ? "high" : "medium",
    assessmentStatus: status === "failed" ? "failed" : "complete",
    mqRetries: 0,
    llmStatus: status === "failed" ? "failed" : "completed",
    source: "github_pr_picker",
    triggerSource: "github_pr_picker",
    createdAt: "2026-08-31 08:00:00",
    duration: "12 秒",
    humanReviewRequired: false,
    humanReviewStatus: "not_required",
    ...overrides
  };
};

const detailTask = (tenant: TenantKey, overrides: Record<string, unknown> = {}) => {
  const task = tenantTask(tenant, overrides);
  return {
    ...task,
    prUrl: `https://github.example.test/${task.organization}/${task.repository}/pull/${task.prNumber}`,
    findings: [],
    missingTests: [],
    changedFiles: [],
    findingTotal: 1,
    missingTestTotal: 0,
    changedFileTotal: 1,
    timeline: [{ label: "审查完成", time: "2026-08-31 08:00:12", status: "done" }],
    riskProfile: {
      score: 55,
      level: task.riskLevel,
      summary: "Browser seed risk profile",
      recommendHumanReview: Boolean(task.humanReviewRequired),
      humanReviewReason: "Stable browser contract",
      signals: [],
      highRiskFiles: []
    },
    prSummary: {
      overallRisk: task.riskLevel,
      summary: "Browser seed summary",
      mergeRecommendation: "Review before merge",
      recommendMerge: false,
      humanReviewRequired: Boolean(task.humanReviewRequired),
      keyRisks: [],
      focusFiles: [],
      githubCommentBody: ""
    },
    llm: {
      status: task.llmStatus,
      duration: task.duration,
      riskLevel: task.riskLevel,
      promptTokens: 0,
      completionTokens: 0,
      totalTokens: 0,
      estimatedCost: "0"
    },
    chunkedReview: {
      enabled: false,
      chunkCount: 0,
      aggregateRisk: task.riskLevel,
      aggregateFindings: 1,
      failedChunks: 0,
      reasons: []
    },
    rabbitMq: { deliveryCount: 1, retryCount: 0, consumeStatus: "ACKED" }
  };
};

const installWorkflowSeedApi = async (page: Page) => {
  const state: SeedState = {
    currentTenant: "alpha",
    humanReviewPosts: 0,
    manualReviewPosts: 0,
    publishPosts: 0,
    retryPosts: 0,
    statusPolls: 0,
    contractViolations: []
  };
  let alphaDetail = detailTask("alpha");
  let published = false;

  const requireContract = (route: Route, method: string, csrfProtected = false) => {
    const request = route.request();
    if (request.method() !== method) {
      state.contractViolations.push(`${new URL(request.url()).pathname}: expected ${method}, received ${request.method()}`);
    }
    if (!request.headers()["x-trace-id"]) {
      state.contractViolations.push(`${new URL(request.url()).pathname}: missing trace header`);
    }
    if (csrfProtected && request.headers()["x-repoguard-csrf"] !== csrfToken) {
      state.contractViolations.push(`${new URL(request.url()).pathname}: missing CSRF header`);
    }
  };

  await page.route("**/api/**", async route => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname;

    if (path === "/api/v1/auth/login") {
      const account = String(request.postDataJSON()?.account ?? "");
      state.currentTenant = account.startsWith("beta-") ? "beta" : "alpha";
      await fulfillJson(route, {
        accessToken: `test-browser-${state.currentTenant}-credential`,
        tokenType: "Bearer",
        accessTokenExpiresInSeconds: 900,
        refreshTokenExpiresInSeconds: 604800,
        user: tenantUser(state.currentTenant)
      }, {
        headers: { "set-cookie": `repoguard_csrf_token=${csrfToken}; Path=/; SameSite=Strict` }
      });
      return;
    }

    if (path === "/api/v1/auth/me") {
      requireContract(route, "GET");
      await fulfillJson(route, tenantUser(state.currentTenant));
      return;
    }

    if (path === "/api/v1/auth/logout") {
      requireContract(route, "POST", true);
      await fulfillJson(route, null, {
        headers: { "set-cookie": "repoguard_csrf_token=; Path=/; Max-Age=0; SameSite=Strict" }
      });
      return;
    }

    if (path === "/api/v1/reviews") {
      requireContract(route, "GET");
      const item = state.currentTenant === "alpha" ? alphaDetail : tenantTask("beta");
      const pendingOnly = url.searchParams.get("status")?.toLowerCase() === "pending_human_review";
      const visible = !pendingOnly || (item.status === "pending_human_review" && item.humanReviewRequired && item.humanReviewStatus === "pending");
      await fulfillJson(route, { items: visible ? [item] : [], total: visible ? 1 : 0, hasMore: false, nextCursor: null });
      return;
    }

    if (path === "/api/v1/reviews/summary") {
      requireContract(route, "GET");
      const pendingOnly = url.searchParams.get("status")?.toLowerCase() === "pending_human_review";
      const visible = !pendingOnly || (alphaDetail.status === "pending_human_review" && alphaDetail.humanReviewRequired && alphaDetail.humanReviewStatus === "pending");
      await fulfillJson(route, { total: visible ? 1 : 0, highRisk: alphaDetail.status === "failed" ? 1 : 0, failed: alphaDetail.status === "failed" ? 1 : 0, averageDurationSeconds: 12 });
      return;
    }

    if (path === "/api/v1/reviews/repositories") {
      requireContract(route, "GET");
      await fulfillJson(route, [state.currentTenant === "alpha" ? "alpha-service" : "beta-service"]);
      return;
    }

    if (path === "/api/v1/reviews/github/pull-requests") {
      requireContract(route, "GET");
      await fulfillJson(route, {
        organization: "alpha-org",
        repository: "alpha-service",
        items: [{
          number: 41,
          title: "Alpha tenant review",
          branch: "feature/browser-contract",
          headSha: commitSha,
          author: "browser-seed",
          updatedAt: "2026-08-31 08:00:00"
        }]
      });
      return;
    }

    if (path === "/api/v1/reviews/manual") {
      requireContract(route, "POST");
      state.manualReviewPosts += 1;
      const payload = request.postDataJSON();
      if (payload.commit !== commitSha || payload.prNumber !== 41 || state.currentTenant !== "alpha") {
        state.contractViolations.push("manual review payload escaped the alpha seed contract");
      }
      await fulfillJson(route, {
        taskId: alphaTaskId,
        status: "completed",
        message: state.manualReviewPosts === 1 ? "审查任务已创建" : "已复用现有审查任务",
        existing: state.manualReviewPosts > 1,
        source: "github_pr_picker",
        triggerSource: state.manualReviewPosts > 1 ? "existing_reused" : "github_pr_picker"
      });
      return;
    }

    const detailMatch = path.match(/^\/api\/v1\/reviews\/(\d+)$/);
    if (detailMatch) {
      requireContract(route, "GET");
      const taskId = Number(detailMatch[1]);
      if (state.currentTenant === "beta" && taskId === alphaTaskId) {
        await fulfillJson(route, null, {
          status: 404,
          code: "TENANT_RESOURCE_NOT_FOUND",
          message: "租户资源不存在"
        });
        return;
      }
      await fulfillJson(route, taskId === alphaTaskId ? alphaDetail : detailTask("beta"));
      return;
    }

    if (path === `/api/v1/reviews/${alphaTaskId}/retry`) {
      requireContract(route, "POST");
      state.retryPosts += 1;
      alphaDetail = detailTask("alpha", { status: "pending", failureReason: undefined, failureSuggestion: undefined });
      await fulfillJson(route, { taskId: alphaTaskId, status: "pending", message: "任务已重新入队", retryCount: 1 });
      return;
    }

    if (path === `/api/v1/reviews/${alphaTaskId}/status`) {
      requireContract(route, "GET");
      state.statusPolls += 1;
      if (state.statusPolls === 1) {
        await fulfillJson(route, null, {
          status: 503,
          code: "POLL_DEPENDENCY_UNAVAILABLE",
          message: "轮询依赖暂时不可用"
        });
        return;
      }
      await fulfillJson(route, {
        id: alphaTaskId,
        status: "pending",
        riskLevel: "medium",
        assessmentStatus: "complete",
        llmStatus: "completed",
        duration: "12 秒",
        humanReviewRequired: false,
        humanReviewStatus: "not_required"
      });
      return;
    }

    if (path === `/api/v1/reviews/${alphaTaskId}/events`) {
      requireContract(route, "GET");
      // The opt-in build must retain polling when the server cannot stream.
      await route.fulfill({ status: 503, contentType: "text/plain", body: "fixture stream unavailable" });
      return;
    }

    if (path === `/api/v1/reviews/${alphaTaskId}/human-review`) {
      requireContract(route, "POST");
      state.humanReviewPosts += 1;
      const payload = request.postDataJSON();
      if (payload.action !== "approve") {
        state.contractViolations.push("human review action must be approve");
      }
      alphaDetail = detailTask("alpha", {
        status: "approved",
        humanReviewRequired: true,
        humanReviewStatus: "approved",
        humanReviewNote: payload.note,
        humanReviewBy: "alpha-admin",
        humanReviewedAt: "2026-08-31 08:05:00"
      });
      await fulfillJson(route, {
        taskId: alphaTaskId,
        status: "approved",
        humanReviewRequired: true,
        humanReviewStatus: "approved",
        humanReviewNote: payload.note,
        humanReviewBy: "alpha-admin",
        humanReviewedAt: "2026-08-31 08:05:00",
        message: "人工审查已通过"
      });
      return;
    }

    if (path === `/api/v1/reviews/${alphaTaskId}/github-comments/preview`) {
      requireContract(route, "GET");
      await fulfillJson(route, {
        taskId: alphaTaskId,
        prNumber: 41,
        prUrl: "https://github.example.test/alpha-org/alpha-service/pull/41",
        writebackCheck: {
          status: "ready",
          level: "success",
          taskOwner: "alpha-org",
          taskRepository: "alpha-service",
          configuredOwner: "alpha-org",
          configuredRepository: "alpha-service",
          repositoryMatched: true,
          tokenConfigured: true,
          connectionHealthy: true,
          messages: ["GitHub 回写契约已就绪"]
        },
        totalFindings: 1,
        commentableCount: 1,
        blockedCount: 0,
        publishedCount: published ? 1 : 0,
        itemTotal: 1,
        page: 1,
        pageSize: 10,
        commentableOnly: true,
        items: [{
          findingId: 9001,
          severity: "high",
          file: "src/TenantBoundary.java",
          line: 41,
          message: "Tenant boundary must remain fail-closed",
          recommendation: "Keep tenant predicates mandatory",
          commentBody: "Keep tenant predicates mandatory.",
          commentable: true,
          targetType: "line",
          published,
          publicationStatus: published ? "published" : undefined,
          feedbackStatus: "valid"
        }]
      });
      return;
    }

    if (path === `/api/v1/reviews/${alphaTaskId}/github-comments/publications/batches`) {
      requireContract(route, "GET");
      await fulfillJson(route, {
        taskId: alphaTaskId,
        total: published ? 1 : 0,
        page: 1,
        pageSize: 10,
        batches: published ? [{
          batchId: 7001,
          status: "completed",
          totalFindings: 1,
          attemptedCount: 1,
          succeededCount: 1,
          failedCount: 0,
          skippedCount: 0,
          createdAt: "2026-08-31 08:06:00",
          completedAt: "2026-08-31 08:06:01",
          itemsTotal: 1,
          hasMore: false,
          items: []
        }] : []
      });
      return;
    }

    if (path === `/api/v1/reviews/${alphaTaskId}/github-comments/publications/7001/items`) {
      requireContract(route, "GET");
      await fulfillJson(route, {
        taskId: alphaTaskId,
        batchId: 7001,
        total: 1,
        pageSize: 20,
        afterId: 0,
        hasMore: false,
        nextAfterId: null,
        items: [{ id: 8001, findingId: 9001, file: "src/TenantBoundary.java", line: 41,
          targetType: "line", success: true, status: "published", message: "评论已发布" }]
      });
      return;
    }

    if (path === `/api/v1/reviews/${alphaTaskId}/github-comments`) {
      requireContract(route, "POST");
      state.publishPosts += 1;
      published = true;
      await fulfillJson(route, {
        taskId: alphaTaskId,
        batchId: 7001,
        status: "completed",
        totalFindings: 1,
        attemptedCount: 1,
        succeededCount: 1,
        failedCount: 0,
        skippedCount: 0,
        items: [{
          findingId: 9001,
          file: "src/TenantBoundary.java",
          line: 41,
          targetType: "line",
          success: true,
          status: "published",
          message: "评论已发布"
        }]
      });
      return;
    }

    await route.fulfill({
      status: 503,
      contentType: "application/json",
      body: JSON.stringify(apiEnvelope(null, false, "BROWSER_SEED_NOT_IMPLEMENTED", `No seed contract for ${path}`))
    });
  });

  return {
    state,
    setAlphaDetail: (overrides: Record<string, unknown>) => {
      alphaDetail = detailTask("alpha", overrides);
    }
  };
};

const login = async (page: Page, tenant: TenantKey = "alpha") => {
  await page.goto("/login");
  await page.getByPlaceholder("请输入用户名或邮箱").fill(`${tenant}-admin`);
  await page.getByPlaceholder("请输入密码").fill("Browser-Only-Password!1");
  await page.getByRole("button", { name: "登录", exact: true }).click();
  await expect(page).toHaveURL(/\/repoguard\/overview$/);
};

const logout = async (page: Page) => {
  await page.locator("button.user").click();
  await page.getByRole("menuitem", { name: "退出登录" }).click();
  await expect(page).toHaveURL(/\/login$/);
};

test("dashboard shows measured costs and switches to repository breakdown", async ({ page }) => {
  await installWorkflowSeedApi(page);
  let probes = 0;
  await page.route("**/api/v1/system/health/summary", route => {
    probes++;
    return fulfillJson(route, [{ name: "Offline API", status: "UP" }]);
  });
  const row = { tasks: 5, pullRequests: 2, calls: 8, uncertain: 0, missing: 0, accountedCost: "0.4",
    p50Seconds: 6, p95Seconds: 42, reused: 1, missed: 3, sameHead: 1, bypassed: 2, savedTokens: 120, savedCost: "0.05" };
  await page.route("**/api/v1/dashboard/**", route => {
    const path = new URL(route.request().url()).pathname;
    if (path.endsWith("/llm-quality")) return fulfillJson(route, {
      byModel: [], byRepository: [], trend: [1, 2].map(day => ({ date: "12-0" + day, taskCount: 30, parseSuccessRate: "90%",
        fallbackRate: day === 1 ? "1%" : "9%", partialFallbackRate: "0%" })), efficiencyLimited: false,
      efficiency: [
        { ...row, dimension: "total", label: "all" },
        { ...row, dimension: "day", label: "2026-12-28" },
        { ...row, dimension: "model", label: "offline-model" },
        { ...row, dimension: "repository", label: "alpha/demo" }
      ]
    });
    return fulfillJson(route, path.endsWith("/rules") ? { ruleHits: [], failedRules: [] } : []);
  });
  await login(page);
  const panel = page.locator("article.efficiency");
  await expect(panel).toContainText("offline-model", { timeout: 15000 });
  await expect(page.getByText(/兜底率上升 8.0 个百分点/)).toBeVisible();
  await expect(panel.locator("dl")).toContainText("¥0.20");
  await expect(panel.locator("dl")).toContainText("25.0%");
  await panel.getByText("按仓库", { exact: true }).click();
  await expect(panel).toContainText("alpha/demo");
  await expect(panel).not.toContainText("offline-model");
  await page.getByRole("button", { name: "打开综合监控大屏" }).click();
  const board = page.getByRole("dialog", { name: "审查运行概览" });
  await expect(board).toContainText("Offline API");
  await expect(board).toContainText("42 秒");
  await expect(board).toContainText("¥0.40");
  await expect(board).toContainText("兜底率上升 8.0 个百分点");
  await expect(board.locator("canvas")).toHaveCount(2);
  const previous = probes;
  await board.getByRole("button", { name: "刷新数据" }).click();
  await expect.poll(() => probes).toBe(previous + 1);
  await page.setViewportSize({ width: 390, height: 844 });
  await expect.poll(() => board.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
  await page.keyboard.press("Escape");
  await expect(board).not.toBeVisible();
  await expect.poll(() => panel.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
});

test("repository policy hides prior proposals on switch and disables expired activation", async ({ page }) => {
  await installWorkflowSeedApi(page);
  const writes: string[] = [];
  await page.route("**/api/v1/config/repository-policy/suppressions**", async route => {
    const url = new URL(route.request().url());
    if (route.request().method() !== "GET") {
      writes.push(url.pathname);
      return fulfillJson(route, null);
    }
    const proposal = {
      id: 42, organization: "octo-org", repository: "repo-a", status: "PROPOSED",
      ruleId: "RG-JAVA-001", fileGlob: "src/**", reason: "fixture A", operator: "alpha-admin",
      expiresAt: "2099-01-01T00:00:00Z", hitCount: 0, previewHitCount: 1,
      createdAt: "2026-01-01T00:00:00", updatedAt: "2026-01-01T00:00:00"
    };
    return fulfillJson(route, url.searchParams.get("repository") === "repo-a"
      ? [proposal, { ...proposal, id: 43, reason: "expired A", expiresAt: "2000-01-01T00:00:00Z" }]
      : []);
  });
  await login(page);
  await page.goto("/repoguard/rules");
  const panel = page.locator(".repository-policy-card");
  await panel.getByPlaceholder("例如 octo-org").fill("octo-org");
  const repository = panel.getByPlaceholder("例如 repo-guard");
  await repository.fill("repo-a");
  await panel.getByRole("button", { name: /刷\s*新/ }).click();
  const actions = panel.getByRole("button", { name: /激\s*活/ });
  await expect(actions).toHaveCount(2);
  await expect(actions.first()).toBeEnabled();
  await expect(actions.last()).toBeDisabled();
  await repository.fill("repo-b");
  await expect(actions).toHaveCount(0);
  await expect(panel.getByText("fixture A")).toHaveCount(0);
  expect(writes).toEqual([]);
});

test("personal pending queue uses server filters and refreshes after returning from detail without writes", async ({ page }) => {
  const seed = await installWorkflowSeedApi(page);
  seed.setAlphaDetail({ status: "pending_human_review", humanReviewRequired: true, humanReviewStatus: "pending" });
  const requests: URL[] = [];
  page.on("request", request => {
    const url = new URL(request.url());
    if (url.pathname === "/api/v1/reviews" || url.pathname === "/api/v1/reviews/summary") requests.push(url);
  });
  await login(page);
  await page.goto("/repoguard/tasks");
  await page.getByRole("tab", { name: "待人工复核", exact: true }).click();
  await expect(page).toHaveURL(/review=pending/);
  await expect(page.getByText("Alpha tenant review", { exact: true })).toBeVisible();
  for (const path of ["/api/v1/reviews", "/api/v1/reviews/summary"]) {
    await expect.poll(() => requests.some(url => url.pathname === path && url.searchParams.get("status")?.toLowerCase() === "pending_human_review")).toBe(true);
  }
  await page.reload();
  await expect(page.getByRole("tab", { name: "待人工复核", exact: true })).toHaveAttribute("aria-selected", "true");
  await page.getByRole("button", { name: "查看", exact: true }).click();
  await expect(page).toHaveURL(new RegExp(`/tasks/${alphaTaskId}$`));
  seed.setAlphaDetail({ status: "approved", humanReviewRequired: true, humanReviewStatus: "approved" });
  await page.goBack();
  await expect(page).toHaveURL(/review=pending/);
  await expect(page.getByText("暂无符合条件的审查任务", { exact: true })).toBeVisible();
  await page.getByRole("tab", { name: "全部任务", exact: true }).click();
  await expect(page.getByText("Alpha tenant review", { exact: true })).toBeVisible();
  expect(seed.state.humanReviewPosts).toBe(0);
  expect(seed.state.manualReviewPosts).toBe(0);
  expect(seed.state.publishPosts).toBe(0);
  expect(seed.state.retryPosts).toBe(0);
  expect(seed.state.contractViolations).toEqual([]);
});

test("tenant login switch keeps list data isolated and rejects a cross-tenant deep link", async ({ page }) => {
  const seed = await installWorkflowSeedApi(page);
  await login(page, "alpha");
  await page.goto("/repoguard/tasks");
  await expect(page.getByText("Alpha tenant review", { exact: true })).toBeVisible();
  await expect(page.getByText("Beta tenant review", { exact: true })).toHaveCount(0);

  await logout(page);
  await login(page, "beta");
  await page.goto("/repoguard/tasks");
  await expect(page.getByText("Beta tenant review", { exact: true })).toBeVisible();
  await expect(page.getByText("Alpha tenant review", { exact: true })).toHaveCount(0);

  await page.goto(`/repoguard/tasks/${alphaTaskId}`);
  await expect(page.getByText("租户资源不存在", { exact: true })).toBeVisible();
  await expect(page.getByText("Alpha tenant review", { exact: true })).toHaveCount(0);
  expect(seed.state.contractViolations).toEqual([]);
});

test("manual review creation reuses the same commit instead of creating a duplicate", async ({ page }) => {
  const seed = await installWorkflowSeedApi(page);
  await login(page);

  for (let attempt = 1; attempt <= 2; attempt += 1) {
    await page.goto("/repoguard/tasks");
    await page.getByRole("button", { name: "新建审查任务" }).click();
    await expect(page.getByRole("dialog", { name: "选择 GitHub PR" })).toBeVisible();
    await expect(page.getByText("#41 Alpha tenant review", { exact: true })).toBeVisible();
    await page.getByRole("button", { name: "创建审查任务" }).click();
    await expect(page).toHaveURL(new RegExp(`/repoguard/tasks/${alphaTaskId}$`));
    await expect(page.getByRole("heading", { name: /PR #41 - Alpha tenant review/ })).toBeVisible();
  }

  expect(seed.state.manualReviewPosts).toBe(2);
  expect(seed.state.contractViolations).toEqual([]);
});

test("failed review retries once and surfaces polling backoff", async ({ page }) => {
  const seed = await installWorkflowSeedApi(page);
  seed.setAlphaDetail({
    status: "failed",
    failureReason: "上游模型暂时不可用",
    failureSuggestion: "恢复依赖后重试"
  });
  await login(page);
  await page.goto(`/repoguard/tasks/${alphaTaskId}`);
  await expect(page.getByText("上游模型暂时不可用", { exact: true }).first()).toBeVisible();

  await page.getByRole("button", { name: "重试", exact: true }).last().click();
  await page.getByRole("button", { name: "确认重试" }).click();

  await expect.poll(() => seed.state.retryPosts).toBe(1);
  await expect(page.getByText("等待中", { exact: true }).first()).toBeVisible();
  await expect(page.getByText("自动刷新失败：请求失败", { exact: true })).toBeVisible({ timeout: 7_000 });
  expect(seed.state.statusPolls).toBe(1);
  expect(seed.state.contractViolations).toEqual([]);
});

test("human approval is single-submit and unlocks GitHub preview and publication", async ({ page }) => {
  const seed = await installWorkflowSeedApi(page);
  seed.setAlphaDetail({
    status: "pending_human_review",
    humanReviewRequired: true,
    humanReviewStatus: "pending",
    humanReviewNote: "高风险发现需要人工确认"
  });
  await login(page);
  await page.goto(`/repoguard/tasks/${alphaTaskId}`);

  await page.getByRole("button", { name: "通过审查" }).click();
  await page.getByPlaceholder("可选：记录通过原因").fill("已核验租户边界");
  await page.getByRole("button", { name: "提交", exact: true }).click();
  await expect(page.getByText("人工通过", { exact: true }).first()).toBeVisible();
  await expect(page.getByRole("button", { name: "通过审查" })).toBeDisabled();
  expect(seed.state.humanReviewPosts).toBe(1);

  await page.getByRole("button", { name: "加载预览" }).click();
  await expect(page.getByText("Keep tenant predicates mandatory.", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "回写到 GitHub" }).click();
  await page.getByRole("button", { name: "确认回写" }).click();

  await expect.poll(() => seed.state.publishPosts).toBe(1);
  await expect(page.getByText("回写历史", { exact: true })).toBeVisible();
  await expect(page.getByText("评论已发布", { exact: true }).first()).toBeVisible();
  await page.getByRole("button", { name: /查看明细/ }).click();
  await expect(page.getByText("第 1 页，共 1 条", { exact: true })).toBeVisible();
  await page.screenshot({ path: test.info().outputPath("github-history-expanded.png"), fullPage: true });
  await page.getByRole("button", { name: /收起明细/ }).click();
  await expect(page.getByText("第 1 页，共 1 条", { exact: true })).toHaveCount(0);
  expect(seed.state.contractViolations).toEqual([]);
});

test("SSE progress refreshes the terminal review without putting credentials in URLs", async ({ page }) => {
  test.skip(process.env.VITE_REVIEW_PROGRESS_STREAM !== "true", "requires the opt-in SSE build");
  const seed = await installWorkflowSeedApi(page);
  seed.setAlphaDetail({ status: "pending" });
  let streamed = 0;
  let refreshAfterEvent = 0;
  await page.route(`**/api/v1/reviews/${alphaTaskId}/events`, async route => {
    const request = route.request();
    expect(new URL(request.url()).search).toBe("");
    const headers = await request.allHeaders();
    expect(headers.accept).toContain("text/event-stream");
    expect(headers["x-trace-id"]).toBeTruthy();
    // A full page navigation uses the cookie session; the access token stays in memory.
    expect(headers.cookie).toContain(`repoguard_csrf_token=${csrfToken}`);
    streamed += 1;
    seed.setAlphaDetail({ status: "completed" });
    await route.fulfill({ status: 200, contentType: "text/event-stream",
      body: "id: 1\nevent: progress\ndata: {}\n\n" });
  });
  await page.route(`**/api/v1/reviews/${alphaTaskId}/status`, async route => {
    expect(streamed).toBeGreaterThan(0);
    refreshAfterEvent += 1;
    await fulfillJson(route, { id: alphaTaskId, status: "completed", riskLevel: "medium",
      assessmentStatus: "complete", llmStatus: "completed", duration: "12 秒",
      humanReviewRequired: false, humanReviewStatus: "not_required" });
  });
  await login(page);
  await page.goto(`/repoguard/tasks/${alphaTaskId}`);
  await expect.poll(() => streamed).toBe(1);
  await expect.poll(() => refreshAfterEvent).toBe(1);
  await expect(page.getByText("已完成", { exact: true }).first()).toBeVisible();
  expect(seed.state.contractViolations).toEqual([]);
});

test("operations center reads health, backup and local evidence without posting reports", async ({ page }) => {
  await installWorkflowSeedApi(page);
  await page.route("**/api/v1/system/health/summary", route => fulfillJson(route, [{ name: "Fixture API", status: "UP" }]));
  await page.route("**/api/v1/system/backup-status", route => fulfillJson(route, { status: "DISABLED" }));
  await page.route("**/api/v1/dashboard/**", route => fulfillJson(route,
    route.request().url().includes("llm-quality") ? { byModel: [], byRepository: [], trend: [], efficiency: [] } : []));
  await login(page);
  await page.goto("/repoguard/operations");
  const main = page.locator(".ops");
  await expect(main).toContainText("Fixture API");
  await main.getByRole("button", { name: "备份与恢复" }).click();
  await expect(main).toContainText("未配置状态数据源");
  const leaks: string[] = [];
  page.on("request", request => {
    if (request.postData()?.includes("local-marker") || request.url().includes("local-marker")) leaks.push(request.method());
  });
  await main.getByRole("button", { name: "巡检历史" }).click();
  const date = "2027-01-01";
  await main.getByLabel(/选择主机日报回执/).setInputFiles({ name: "audit.json", mimeType: "application/json",
    buffer: Buffer.from(JSON.stringify({ [date]: { date, result: "MISSED", note: "local-marker" } })) });
  await expect(main.getByText("漏跑")).toBeVisible();
  await main.getByRole("button", { name: "发布对比" }).click();
  await main.getByLabel(/选择发布观察器/).setInputFiles({ name: "release.json", mimeType: "application/json",
    buffer: Buffer.from(JSON.stringify({ current: "a".repeat(40), cutover: 200, history: [{ cutover: 100, reports: {} }],
      reports: { 1: { hours: 1, decision: "INSUFFICIENT_EVIDENCE" } } })) });
  await expect(main.getByRole("table", { name: "多版本对比明细" })).toContainText("无可比证据");
  await main.getByLabel("观察窗口").selectOption({ label: "6 小时" });
  await expect(main).toContainText("证据不足");
  await main.getByRole("button", { name: "阶段耗时" }).click();
  const empty = { samples: 0, failures: 0, retries: 0, p50Ms: null, p95Ms: null, p99Ms: null,
    failurePercent: null, retryPercent: null };
  const stages = Object.fromEntries(["webhook", "create", "queue", "diff_fetch", "rules", "model",
    "db_write", "comment", "notification"].map(key => [key, empty]));
  await main.getByLabel("选择阶段耗时报告").setInputFiles({ name: "local-marker.json", mimeType: "application/json",
    buffer: Buffer.from(JSON.stringify({ schema: "review-stages-v1", tasks: 1, startMs: 1, endMs: 2, duplicates: 0,
      stages: { ...stages, model: { ...empty, samples: 1, p50Ms: 123, p95Ms: 123, p99Ms: 123,
        failurePercent: 0, retryPercent: 0 } } })) });
  await expect(main.getByRole("table", { name: "阶段耗时明细" })).toContainText("123");
  await expect(main).toContainText("历史数据已超过");
  expect(leaks).toEqual([]);
});
