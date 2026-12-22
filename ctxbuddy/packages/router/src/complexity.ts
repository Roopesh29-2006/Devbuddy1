import { routeStep, type CompileResult } from "@ctx-compile/compiler";
import {
  DEFAULT_COMPLEXITY_THRESHOLD,
  DEFAULT_FAST_MODEL,
  DEFAULT_FRONTIER_MODEL,
  getModelPricing,
  type ModelTier,
  type RoutingDecision,
} from "./types.js";

export interface ComplexityRouteOptions {
  fastModel?: string;
  frontierModel?: string;
  complexityThreshold?: number;
  estimatedOutputTokens?: number;
}

const HIGH_COMPLEXITY_KEYWORDS: Array<{ pattern: RegExp; label: string }> = [
  { pattern: /\brefactor(?:ing)?\b/i, label: "refactor" },
  { pattern: /\barchitect(?:ure|ural)?\b/i, label: "architecture" },
  { pattern: /\bmigrat(?:e|ion)\b/i, label: "migration" },
  { pattern: /\bredesign\b/i, label: "redesign" },
  { pattern: /\brewrite\b/i, label: "rewrite" },
  { pattern: /\bmulti[- ]?file\b/i, label: "multi-file" },
  { pattern: /\bcross[- ]?file\b/i, label: "cross-file" },
  { pattern: /\bdistributed\b/i, label: "distributed" },
  { pattern: /\bconcurren(?:cy|t)\b/i, label: "concurrency" },
  { pattern: /\brace condition\b/i, label: "race condition" },
  { pattern: /\bsecurity audit\b/i, label: "security audit" },
  { pattern: /\bbreaking change\b/i, label: "breaking change" },
  { pattern: /\bend[- ]?to[- ]?end\b/i, label: "end-to-end" },
];

const LOCALIZED_KEYWORDS =
  /\b(typo|rename|docstring|comment|format|explain|what does|add guard|log|minor fix|small fix)\b/i;

export function estimateTokenCostUsd(
  inputTokens: number,
  outputTokens: number,
  model: string,
  tier: ModelTier
): number {
  const pricing = getModelPricing(model, tier);
  const inputCost = (Math.max(0, inputTokens) / 1_000_000) * pricing.inputPer1M;
  const outputCost =
    (Math.max(0, outputTokens) / 1_000_000) * pricing.outputPer1M;
  return Number((inputCost + outputCost).toFixed(6));
}

export function scoreAndRoute(
  compileResult: CompileResult,
  promptText: string,
  options: ComplexityRouteOptions = {}
): RoutingDecision {
  const fastModel = options.fastModel ?? DEFAULT_FAST_MODEL;
  const frontierModel = options.frontierModel ?? DEFAULT_FRONTIER_MODEL;
  const threshold = options.complexityThreshold ?? DEFAULT_COMPLEXITY_THRESHOLD;
  const estimatedOutputTokens = options.estimatedOutputTokens ?? 600;

  const { metrics } = compileResult;
  const reasons: string[] = [];

  let adjustedScore = metrics.complexityScore;
  reasons.push(
    `Base AST graph complexity score: ${metrics.complexityScore.toFixed(2)} (${metrics.selectedSymbols} selected symbols across ${metrics.totalIndexedFiles} indexed files)`
  );

  // Signal 1: Cross-file hops
  if (metrics.crossFileHops >= 6) {
    adjustedScore += 0.12;
    reasons.push(
      `High cross-file dependency span (${metrics.crossFileHops} cross-file hops -> +0.12 complexity)`
    );
  } else if (metrics.crossFileHops >= 3) {
    adjustedScore += 0.04;
    reasons.push(
      `Moderate cross-file coupling (${metrics.crossFileHops} cross-file hops -> +0.04 complexity)`
    );
  } else {
    reasons.push(
      `Low cross-file coupling (${metrics.crossFileHops} cross-file hops)`
    );
  }

  // Signal 2: Tier 1 full-body surface area
  if (metrics.tier1Count >= 6) {
    adjustedScore += 0.1;
    reasons.push(
      `Broad core edit surface (${metrics.tier1Count} Tier-1 full-body symbols -> +0.10 complexity)`
    );
  } else {
    reasons.push(
      `Focused edit surface (${metrics.tier1Count} Tier-1 full-body, ${metrics.tier2Count} Tier-2 sig, ${metrics.tier3Count} Tier-3 stub)`
    );
  }

  // Signal 3: Prompt architectural / refactor keywords
  const matchedKeywords = HIGH_COMPLEXITY_KEYWORDS.filter((k) =>
    k.pattern.test(promptText)
  ).map((k) => k.label);

  if (matchedKeywords.length > 0) {
    const keywordBoost = matchedKeywords.length >= 2 ? 0.28 : 0.2;
    adjustedScore += keywordBoost;
    reasons.push(
      `Prompt indicates high-complexity scope (${matchedKeywords.join(", ")} -> +${keywordBoost.toFixed(2)} complexity)`
    );
  } else if (LOCALIZED_KEYWORDS.test(promptText) && metrics.crossFileHops <= 3) {
    adjustedScore = Math.max(0, adjustedScore - 0.08);
    reasons.push(
      `Localized task phrasing detected (-0.08 complexity adjustment)`
    );
  }

  // Signal 4: Multi-step or long prompt structure
  if (promptText.length > 600 || /(?:^|\n)\s*(?:1\.|[-*])\s+[\s\S]+\n\s*(?:2\.|[-*])\s+/m.test(promptText)) {
    adjustedScore += 0.08;
    reasons.push(`Multi-step / detailed specification (+0.08 complexity)`);
  }

  const complexityScore = Number(
    Math.min(1, Math.max(0, adjustedScore)).toFixed(2)
  );
  const selectedTier: ModelTier =
    complexityScore >= threshold ? "frontier" : "fast";
  const selectedModel =
    selectedTier === "frontier" ? frontierModel : fastModel;

  if (selectedTier === "frontier") {
    reasons.push(
      `Composite score ${complexityScore.toFixed(2)} >= ${threshold.toFixed(2)} threshold -> routing directly to Frontier (${selectedModel})`
    );
  } else {
    reasons.push(
      `Composite score ${complexityScore.toFixed(2)} < ${threshold.toFixed(2)} threshold -> routing to Fast tier (${selectedModel}) with Tree-sitter syntax gate`
    );
  }

  const stepRoute = routeStep({ task: promptText, complexity: complexityScore });
  const effort = stepRoute.effort ?? "low";
  reasons.push(`${stepRoute.step} step -> ${effort} effort (${stepRoute.reason})`);

  // Cost comparison: raw uncompiled baseline sent to Frontier vs compiled packet sent to routed model
  const estimatedCostRawUsd = estimateTokenCostUsd(
    compileResult.rawBaselineTokens,
    estimatedOutputTokens,
    frontierModel,
    "frontier"
  );
  const estimatedCostCompiledUsd = estimateTokenCostUsd(
    compileResult.usedTokens,
    estimatedOutputTokens,
    selectedModel,
    selectedTier
  );
  const estimatedSavingsPercent =
    estimatedCostRawUsd > 0
      ? Number(
          Math.max(
            0,
            ((estimatedCostRawUsd - estimatedCostCompiledUsd) /
              estimatedCostRawUsd) *
              100
          ).toFixed(1)
        )
      : 0;

  return {
    selectedTier,
    selectedModel,
    step: stepRoute.step,
    effort,
    complexityScore,
    reasons,
    estimatedCostRawUsd,
    estimatedCostCompiledUsd,
    estimatedSavingsPercent,
  };
}
