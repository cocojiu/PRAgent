import { describe, expect, it } from "vitest";
import { findingPolicyText, riskText } from "./risk";

describe("findingPolicyText", () => {
  it("shows the recorded mode separately from the blocking decision", () => {
    expect(findingPolicyText("observe", false)).toBe("仅观察 · 不计入任务风险");
    expect(findingPolicyText("COMMENT", false)).toBe("评论模式");
    expect(findingPolicyText("BLOCK", false)).toBe("阻断模式 · 未触发阻断");
    expect(findingPolicyText("BLOCK", true)).toBe("阻断模式 · 建议阻断");
    expect(findingPolicyText(undefined, true)).toBe("阻断建议");
    expect(findingPolicyText()).toBe("策略未记录");
  });
});

describe("riskText", () => {
  it("maps known risk levels to display labels", () => {
    expect(riskText("critical")).toBe("严重");
    expect(riskText("high")).toBe("高风险");
    expect(riskText("medium")).toBe("中风险");
    expect(riskText("low")).toBe("低风险");
    expect(riskText("info")).toBe("提示");
  });
});
