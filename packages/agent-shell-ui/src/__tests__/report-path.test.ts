import { describe, expect, it } from "vitest";
import { isReportArtifactPath } from "@ontomato/contracts/agent-artifact-markdown";

describe("report path detection", () => {
  it("matches only outputs/reports/<name>/report.md paths", () => {
    expect(isReportArtifactPath("outputs/reports/q4-sales/report.md")).toBe(true);
    expect(isReportArtifactPath("outputs/reports/nested/dir/report.md")).toBe(true);
    expect(isReportArtifactPath("outputs/reports/summary.md")).toBe(false);
    expect(isReportArtifactPath("outputs/notes.md")).toBe(false);
    expect(isReportArtifactPath("inputs/reports/a/report.md")).toBe(false);
    expect(isReportArtifactPath("outputs/chart.chart.json")).toBe(false);
  });
});
