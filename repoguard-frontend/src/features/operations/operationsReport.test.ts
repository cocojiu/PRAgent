import { expect, it } from "vitest";
import { auditRows, releaseReport } from "./operationsReport";
import { canAccessRouteMeta } from "@/router/accessPolicy";

const services = ["backend", "backend-worker", "mysql", "rabbitmq", "edge"];
const date = "2027-01-01";

it("distinguishes missed audits, gaps, and degraded service from complete evidence", () => {
  const checks = Object.fromEntries(services.map(key => [key, { ok: 288, unknown: 0, failed: 0 }]));
  const day = { date, checks, sampled: 288, expected: 288, missing: 0 };
  const parse = (result: string) => auditRows(JSON.stringify({ [date]: { day, result } }))[0];
  expect(parse("OK").status).toBe("正常");
  checks["backend-worker"] = { ok: 287, unknown: 1, failed: 0 };
  expect(() => parse("OK")).toThrow();
  expect(parse("DEGRADED").issues).toBe("backend-worker");
  day.sampled--;
  day.missing++;
  services.forEach(key => { checks[key] = { ok: 287, unknown: 0, failed: 0 }; });
  expect(parse("INCOMPLETE").status).toBe("缺测 1");
  expect(auditRows(JSON.stringify({ [date]: { date, result: "MISSED" } }))[0].status).toBe("漏跑");
  expect(() => auditRows("{}")).toThrow();
  expect(() => auditRows('{"2027-02-30":{}}')).toThrow();
});

it("allows only known metrics, versions and periods in release comparisons", () => {
  const metrics = Object.fromEntries(["edgeP95Ms", "peakCpuPercent", "minRamFreeMiB", "reviewP95Ms",
    "reviewFailurePercent", ...services.map(s => s + "FailurePercent")].map(k => [k, { before: 1, after: 1, delta: 0 }]));
  metrics.edgeP95Ms = { before: 1, after: 2, delta: 1 };
  const report = { hours: 1, before: "a".repeat(40), after: "b".repeat(40), metrics, warnings: ["edgeP95Ms"],
    samples: [20, 20], startSlots: [100, 113], cutoverSlot: 112 };
  const parse = (change = {}) => releaseReport(JSON.stringify({ ...report, ...change }));
  expect(parse().rows[0].changes[0].warning).toBe(true);
  expect(() => parse({ warnings: [] })).toThrow();
  const stable = { ...metrics, edgeP95Ms: { before: 1, after: 1, delta: 0 } };
  expect(parse({ metrics: stable, warnings: [] }).rows[0].status).toContain("未提示");
  expect(parse({ simulation: true }).trust).toContain("模拟");
  expect(parse().trust).toContain("来源未验证");
  expect(parse().freshness).toContain("过期");
  for (const change of [{ decision: "NO_REGRESSION" }, { samples: [19, 30] }, { startSlots: [101, 113] },
    { current: "b".repeat(39) + "a" }, { metrics: stable }, { warnings: ["edgeP95Ms", "edgeP95Ms"] },
    { metrics: { ...metrics, edgeP95Ms: { before: 1, after: 2, delta: 9 } } }]) {
    expect(() => parse(change)).toThrow();
  }
  const later = { ...report, hours: 6, startSlots: [40, 113] };
  for (const change of [{ before: "a".repeat(39) + "b" }, { cutoverSlot: 111 }])
    expect(() => parse({ reports: { 1: report, 6: { ...later, ...change } } })).toThrow();
  for (const change of [{ before: "private" }, { hours: 3 }, { warnings: ["private"] }, { metrics: {} }]) {
    expect(() => parse(change)).toThrow();
  }
  const data = { current: report.after, reports: { 1: report, 6: { hours: 6, decision: "INSUFFICIENT_EVIDENCE" } } };
  expect(releaseReport(JSON.stringify(data)).rows[1].status).toBe("证据不足");
});

it("resolves sub-millipercent regressions from counts and flags legacy ambiguity", () => {
  const metrics = Object.fromEntries(["edgeP95Ms", "peakCpuPercent", "minRamFreeMiB", "reviewP95Ms",
    "reviewFailurePercent", ...services.map(s => s + "FailurePercent")].map(k =>
    [k, { before: 0, after: 0, delta: 0, ...(k.endsWith("FailurePercent") ? { failed: [0, 0] } : {}) }]));
  const report = { hours: 1, before: "a".repeat(40), after: "b".repeat(40), samples: [1000, 999],
    startSlots: [100, 113], cutoverSlot: 112, warnings: ["reviewFailurePercent"] };
  const parse = (metric: unknown, precision = 2) => releaseReport(JSON.stringify({ ...report, precision,
    metrics: { ...metrics, reviewFailurePercent: metric } })).rows[0];
  const raw = { before: 0.1, after: 100 / 999, delta: 100 / 999 - 0.1, failed: [1, 1] };
  expect(parse(raw).status).toBe("需人工复核");
  expect(() => parse({ ...raw, failed: [1, 2] })).toThrow();
  expect(parse({ before: 0.1, after: 0.1, delta: 0 }, 1).status).toContain("证据不足");
});

it("blocks tenant and rule managers from the platform view", () => {
  const meta = { requiresAuth: true, requiresManage: true, requiresRole: ["ADMIN", "PLATFORM_ADMIN"] };
  for (const role of ["TENANT_ADMIN", "RULE_ADMIN", "ADMIN", "PLATFORM_ADMIN"]) {
    expect(canAccessRouteMeta(meta, { authenticated: true, managementAllowed: true, enterpriseEnabled: true, role }))
      .toBe(["ADMIN", "PLATFORM_ADMIN"].includes(role));
  }
});
