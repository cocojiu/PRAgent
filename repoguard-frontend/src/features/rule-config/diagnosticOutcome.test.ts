import { expect, it } from "vitest";
import { diagnosticOutcome } from "./diagnosticOutcome";

it.each([
  [true, true, "命中"], [true, false, "漏报"], [false, true, "误报"], [false, false, "符合预期"]
] as const)("compares label %s and prediction %s", (expectedFinding, predictedFinding, result) => {
  expect(diagnosticOutcome({ status: "SUCCEEDED", expectedFinding, predictedFinding })).toContain(result);
});

it("keeps missing, pending and failed observations out of the quality verdict", () => {
  expect(diagnosticOutcome({ status: "SUCCEEDED" })).toBe("未记录");
  expect(diagnosticOutcome({ status: "SUCCEEDED", predictedFinding: null, expectedFinding: false })).toBe("未记录");
  expect(diagnosticOutcome({ status: "RUNNING" })).toBe("待完成");
  for (const status of ["FAILED", "CANCELLED"]) {
    expect(diagnosticOutcome({ status, predictedFinding: true, expectedFinding: false })).toBe("无法判定");
  }
});
