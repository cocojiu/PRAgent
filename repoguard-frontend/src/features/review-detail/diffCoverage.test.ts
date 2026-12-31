import { expect, it } from "vitest";
import { timelineLabelText } from "./reviewDetailDisplayMappers";

it("distinguishes input coverage from actual model review", () => {
  expect(timelineLabelText("补丁覆盖 100.0%")).toContain("仅统计拉取时");
  expect(timelineLabelText("补丁覆盖 未知，请人工复核")).toContain("核对缺失文件");
  expect(timelineLabelText("GitHub diff fetched")).toBe("已拉取 GitHub Diff");
});
