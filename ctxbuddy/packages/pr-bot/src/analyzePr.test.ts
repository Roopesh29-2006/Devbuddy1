import assert from "node:assert/strict";
import path from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import {
  PR_COMMENT_MARKER,
  analyzePullRequest,
  classifyRiskLevel,
} from "./analyzePr.js";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const FIXTURES_DIR = path.resolve(__dirname, "..", "..", "..", "benchmarks", "fixtures");

describe("@ctx-compile/pr-bot blast-radius analysis", () => {
  it("classifies risk levels cleanly across complexity and hop thresholds", () => {
    assert.equal(classifyRiskLevel(0.2, 1), "LOW");
    assert.equal(classifyRiskLevel(0.5, 2), "MEDIUM");
    assert.equal(classifyRiskLevel(0.3, 5), "MEDIUM");
    assert.equal(classifyRiskLevel(0.75, 2), "HIGH");
    assert.equal(classifyRiskLevel(0.3, 12), "HIGH");
  });

  it("analyzes cross-file auth & middleware PR blast radius on fixtures", async () => {
    const report = await analyzePullRequest({
      repoPath: FIXTURES_DIR,
      changedFiles: ["src/auth.ts", "src/middleware.ts"],
      prTitle: "Extend wildcard RBAC scope verification across auth and middleware",
      tokenBudget: 3000,
    });

    assert.deepEqual(report.changedFiles, ["src/auth.ts", "src/middleware.ts"]);
    assert.ok(report.impactedSymbols > 0, "expected impactedSymbols > 0");
    assert.ok(report.crossFileHops > 0, "expected crossFileHops > 0");
    assert.ok(
      report.complexityScore >= 0 && report.complexityScore <= 1,
      `unexpected complexityScore ${report.complexityScore}`
    );
    assert.ok(
      ["LOW", "MEDIUM", "HIGH"].includes(report.riskLevel),
      `unexpected riskLevel ${report.riskLevel}`
    );
    assert.ok(
      report.recommendedModelTier === "fast" ||
        report.recommendedModelTier === "frontier"
    );
    assert.ok(report.usedTokens > 0 && report.usedTokens <= 3000);
    assert.ok(report.rawBaselineTokens >= report.usedTokens);
    assert.ok(report.tokensSaved >= 0);
    assert.ok(report.topSymbols.length > 0);

    // Markdown formatting checks
    assert.ok(report.formattedMarkdown.startsWith(PR_COMMENT_MARKER));
    assert.ok(report.formattedMarkdown.includes("| **Risk Level** |"));
    assert.ok(report.formattedMarkdown.includes("| **Token Savings** |"));
    assert.ok(
      report.formattedMarkdown.includes("<details>"),
      "expected collapsible <details> section"
    );
    assert.ok(report.formattedMarkdown.includes("`src/auth.ts`"));
  });

  it("classifies multi-service refund refactor PR as HIGH risk with Frontier recommendation", async () => {
    const report = await analyzePullRequest({
      repoPath: FIXTURES_DIR,
      changedFiles: ["src/orders.ts", "src/billing.ts", "src/webhooks.ts"],
      prTitle: "Refactor partial refund cascade across Orders, Billing, and Webhooks",
      tokenBudget: 3000,
    });

    assert.equal(report.riskLevel, "HIGH");
    assert.equal(report.recommendedModelTier, "frontier");
    assert.ok(report.savingsPercent > 0, "expected positive token savings");
  });
});
