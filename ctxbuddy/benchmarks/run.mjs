#!/usr/bin/env node
/**
 * Context Compiler — Before vs. After Benchmark Suite
 *
 * Compares:
 *   - Baseline A (Naive Full-File Agent): IDF-weighted grep + whole-file reads (+ 1-hop local imports)
 *   - Baseline B (Full Repo Context Dump): all indexed source files
 *   - Context Compiler (@ctx-compile/compiler): 3-tier AST + PageRank packet at 1500 / 2500 / 4000 tokens
 *   - Combined Compiler + Adaptive Router Cost Projection:
 *       Frontier ($2.50/1M input) for Baseline & high-complexity tasks (>= 0.55)
 *       Fast     ($0.15/1M input) for low-complexity tasks (< 0.55)
 *
 * Usage:
 *   node benchmarks/run.mjs
 */

import fs from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  ContextCompiler,
  countTokens,
  detectLanguage,
  tokenizeQuery,
} from "../packages/compiler/dist/index.js";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, "..");

const BUDGETS = [1500, 2500, 4000];
const PRIMARY_BUDGET = 2500;

const PRICING = {
  frontierPer1M: 2.5,
  fastPer1M: 0.15,
  complexityThreshold: 0.55,
};

const IGNORE_DIRS = new Set([
  "node_modules",
  ".git",
  "dist",
  "build",
  ".next",
  "coverage",
  ".venv",
  "venv",
  "__pycache__",
  ".turbo",
  ".cache",
]);

/**
 * Recursively collects all supported source files in a repo root.
 */
async function collectSourceFiles(rootDir) {
  const files = [];

  async function walk(current) {
    const entries = await fs.readdir(current, { withFileTypes: true });
    for (const entry of entries) {
      if (IGNORE_DIRS.has(entry.name)) continue;
      const fullPath = path.join(current, entry.name);
      if (entry.isDirectory()) {
        await walk(fullPath);
      } else if (entry.isFile() && detectLanguage(entry.name)) {
        const content = await fs.readFile(fullPath, "utf-8");
        const relPath = path.relative(rootDir, fullPath).replace(/\\/g, "/");
        files.push({
          absPath: fullPath,
          relPath,
          content,
          lowerContent: content.toLowerCase(),
          lowerPath: relPath.toLowerCase(),
          tokens: countTokens(content),
          localImports: extractLocalImportPaths(relPath, content),
        });
      }
    }
  }

  await walk(rootDir);
  files.sort((a, b) => a.relPath.localeCompare(b.relPath));
  return files;
}

/**
 * Lightweight regex extraction of relative TS/JS imports to model a naive agent
 * following local imports from its primary grep hit.
 */
function extractLocalImportPaths(fromRelPath, source) {
  const results = [];
  const regex = /(?:from|import)\s+["'](\.[^"']+)["']/g;
  let match;
  const fromDir = path.posix.dirname(fromRelPath);
  while ((match = regex.exec(source)) !== null) {
    const raw = match[1].replace(/\.(js|jsx|mjs|cjs)$/, "");
    const normalized = path.posix.normalize(path.posix.join(fromDir, raw));
    results.push(normalized);
  }
  return results;
}

/**
 * Simulates Baseline A (Naive Full-File Agent):
 *   1. Runs IDF-weighted grep across repo source files for task identifiers/keywords
 *      (filtering out ubiquitous words that match > 60% of files).
 *   2. Opens whole files for focus hints + top grep hits (score >= 40% of top hit,
 *      bounded between 2 and 5 grep files).
 *   3. Opens direct 1-hop local imports of the primary matched files (mirroring how
 *      coding agents read imported models/errors/services in full to verify types).
 */
function runBaselineANaiveAgent(taskDef, repoFiles) {
  const queryTokens = tokenizeQuery(taskDef.task);
  const fileMap = new Map(repoFiles.map((f) => [f.relPath, f]));
  const totalFiles = Math.max(1, repoFiles.length);

  // Document frequency per query token (IDF weighting simulates targeted code grep)
  const docFreq = new Map();
  for (const qt of queryTokens) {
    let df = 0;
    for (const file of repoFiles) {
      if (file.lowerContent.includes(qt) || file.lowerPath.includes(qt)) {
        df++;
      }
    }
    docFreq.set(qt, df);
  }

  const focusSet = new Set(
    (taskDef.focusFiles ?? []).map((f) => f.replace(/\\/g, "/").toLowerCase())
  );

  const scored = repoFiles.map((file) => {
    let idfScore = 0;
    for (const qt of queryTokens) {
      const df = docFreq.get(qt) ?? 0;
      if (df === 0) continue;
      // Ignore noisy generic terms appearing in > 60% of files
      if (df / totalFiles > 0.6 && !file.lowerPath.includes(qt)) continue;

      const idf = Math.log((totalFiles + 1) / (df + 0.5));
      if (file.lowerPath.includes(qt)) {
        idfScore += idf * 2.5;
      }
      if (file.lowerContent.includes(qt)) {
        idfScore += idf;
      }
    }

    if (focusSet.has(file.lowerPath)) {
      idfScore += 4.0;
    }

    return { file, idfScore };
  });

  scored.sort((a, b) => b.idfScore - a.idfScore);

  const selectedPaths = new Set();

  // Always include explicit focusFiles if they exist
  for (const ff of taskDef.focusFiles ?? []) {
    const norm = ff.replace(/\\/g, "/");
    if (fileMap.has(norm)) selectedPaths.add(norm);
  }

  // Open top grep matches above 40% of top score (min 2 files, max 5 grep files)
  const maxScore = scored[0]?.idfScore ?? 0;
  for (const entry of scored.slice(0, 5)) {
    if (entry.idfScore <= 0) break;
    if (selectedPaths.size < 2 || entry.idfScore >= maxScore * 0.4) {
      selectedPaths.add(entry.file.relPath);
    }
  }

  // Follow direct 1-hop local imports of the primary opened files (realistic whole-file agent behavior)
  const seedOpened = Array.from(selectedPaths);
  for (const rel of seedOpened) {
    const file = fileMap.get(rel);
    if (!file) continue;
    for (const impBase of file.localImports) {
      for (const ext of [".ts", ".tsx", ".js", ".py", "/index.ts"]) {
        const candidate = impBase.endsWith(ext) ? impBase : `${impBase}${ext}`;
        if (fileMap.has(candidate)) {
          selectedPaths.add(candidate);
        }
      }
    }
  }

  const selectedFiles = Array.from(selectedPaths)
    .map((p) => fileMap.get(p))
    .filter(Boolean);

  const totalTokens = selectedFiles.reduce((sum, f) => sum + f.tokens, 0);

  // Measure symbol recall for Baseline A
  const matchedSymbols = taskDef.expectedSymbols.filter((sym) => {
    const shortName = sym.includes(".") ? sym.split(".").pop() : sym;
    return selectedFiles.some((f) => f.content.includes(shortName));
  });

  return {
    filesRead: selectedFiles.map((f) => f.relPath).sort(),
    fileCount: selectedFiles.length,
    tokens: totalTokens,
    matchedSymbols,
    symbolRecallPct: pct(matchedSymbols.length, taskDef.expectedSymbols.length),
  };
}

/**
 * Checks whether an expected ground-truth symbol was included in the compiled packet:
 *   1. Direct item match (qualified or unqualified symbol name), OR
 *   2. Enclosing parent class included at Tier 1 (Full Body) whose body contains the method.
 */
function matchExpectedSymbol(expected, items) {
  const expLower = expected.toLowerCase();
  const hasOwner = expected.includes(".");
  const [ownerName, methodName] = hasOwner ? expected.split(".") : [null, expected];
  const methodLower = methodName.toLowerCase();

  // Pass 1: direct symbol item match
  for (const item of items) {
    const nameLower = item.name.toLowerCase();
    const shortName = (
      item.name.includes(".") ? item.name.split(".").pop() : item.name
    ).toLowerCase();
    if (
      nameLower === expLower ||
      nameLower.endsWith(`.${expLower}`) ||
      expLower.endsWith(`.${nameLower}`) ||
      shortName === methodLower
    ) {
      return {
        matchedName: item.name,
        tier: item.tier,
        score: item.score,
        matchKind: "direct",
      };
    }
  }

  // Pass 2: parent class included in full Tier-1 body containing the target method source
  if (ownerName) {
    const ownerLower = ownerName.toLowerCase();
    for (const item of items) {
      if (
        item.tier === 1 &&
        item.name.toLowerCase() === ownerLower &&
        item.content.includes(methodName)
      ) {
        return {
          matchedName: `${item.name} [Tier-1 full class body]`,
          tier: 1,
          score: item.score,
          matchKind: "enclosing-tier1-class",
        };
      }
    }
  }

  return null;
}

/**
 * Computes Tier-1 Edit-Surface Adaptive Complexity Score (0..1) for model routing.
 *
 * Evaluates cross-file coupling and edit-surface breadth on the core Tier-1 symbols
 * (rather than low-rank Tier-3 budget-padding stubs), combined with architectural
 * prompt signals — preventing localized single-file fixes from falsely escalating to
 * Frontier when generous token budgets pack distant Tier-3 type stubs.
 */
function computeAdaptiveRouting(compiled, taskText) {
  const t1Items = compiled.items.filter((i) => i.tier === 1);
  const t1Ids = new Set(t1Items.map((i) => i.symbolId));
  const t1Files = new Set(t1Items.map((i) => i.filePath));
  const fileById = new Map(compiled.items.map((i) => [i.symbolId, i.filePath]));

  const t1Edges = compiled.activeEdges.filter(
    (e) => t1Ids.has(e.from) && t1Ids.has(e.to)
  );
  const t1CrossFileHops = t1Edges.filter(
    (e) => fileById.get(e.from) !== fileById.get(e.to)
  ).length;

  const t1Tokens = t1Items.reduce((sum, i) => sum + i.tokens, 0);

  const hopFactor = Math.min(1, t1CrossFileHops / 10);
  const fileFactor = Math.min(1, t1Files.size / 5);
  const edgeFactor = Math.min(1, t1Edges.length / 12);
  const surfaceFactor = Math.min(1, t1Tokens / 1800);

  let score =
    0.42 * hopFactor +
    0.25 * fileFactor +
    0.18 * edgeFactor +
    0.15 * surfaceFactor;

  if (/\b(refactor|migrate|audit|architect|redesign|cascade)\b/i.test(taskText)) {
    score += 0.15;
  } else if (
    /\b(fix|fallback|rounding|threshold|typo|minor|jitter)\b/i.test(taskText) &&
    t1CrossFileHops <= 2
  ) {
    score -= 0.08;
  }

  score = Number(Math.min(1, Math.max(0, score)).toFixed(2));
  const recommendedModelTier =
    score >= PRICING.complexityThreshold ? "frontier" : "fast";

  return {
    adaptiveComplexityScore: score,
    recommendedModelTier,
    t1Files: t1Files.size,
    t1CrossFileHops,
    t1ActiveEdges: t1Edges.length,
  };
}

function estimateCostUsd(tokens, tier) {
  const rate = tier === "fast" ? PRICING.fastPer1M : PRICING.frontierPer1M;
  return (tokens * rate) / 1_000_000;
}

function pct(numerator, denominator) {
  if (!denominator || denominator <= 0) return 0;
  return Number(((numerator / denominator) * 100).toFixed(1));
}

function reductionPct(baseline, candidate) {
  if (!baseline || baseline <= 0) return 0;
  return Number((((baseline - candidate) / baseline) * 100).toFixed(1));
}

function mean(values) {
  if (values.length === 0) return 0;
  return values.reduce((a, b) => a + b, 0) / values.length;
}

function round(val, digits = 2) {
  return Number(val.toFixed(digits));
}

function formatUsd(val, digits = 2) {
  return `$${val.toFixed(digits)}`;
}

function formatPct(val) {
  return `${Number(val).toFixed(1)}%`;
}

/**
 * Renders an aligned ASCII console table.
 */
function renderConsoleTable(headers, rows, alignments = []) {
  const widths = headers.map((h, i) =>
    Math.max(h.length, ...rows.map((r) => String(r[i] ?? "").length))
  );

  const padCell = (text, width, align) => {
    const str = String(text ?? "");
    if (align === "right") return str.padStart(width);
    return str.padEnd(width);
  };

  const sep = `+-${widths.map((w) => "-".repeat(w)).join("-+-")}-+`;
  const headRow = `| ${headers.map((h, i) => padCell(h, widths[i], alignments[i])).join(" | ")} |`;
  const bodyRows = rows.map(
    (r) =>
      `| ${r.map((cell, i) => padCell(cell, widths[i], alignments[i])).join(" | ")} |`
  );

  return [sep, headRow, sep, ...bodyRows, sep].join("\n");
}

/**
 * Computes aggregate metrics for a set of task results at a specific budget.
 */
function summarizeBudget(taskResults, budget) {
  const runs = taskResults.map((t) => ({
    task: t,
    run: t.compilerRuns[budget],
  }));

  const totalBaselineATokens = taskResults.reduce(
    (s, t) => s + t.baselineA.tokens,
    0
  );
  const totalBaselineBTokens = taskResults.reduce(
    (s, t) => s + t.baselineB.tokens,
    0
  );
  const totalCompiledTokens = runs.reduce((s, r) => s + r.run.usedTokens, 0);

  const avgTokenReductionVsAPct = round(
    mean(runs.map((r) => r.run.tokenReductionVsBaselineAPct)),
    1
  );
  const avgTokenReductionVsBPct = round(
    mean(runs.map((r) => r.run.tokenReductionVsBaselineBPct)),
    1
  );
  const weightedTokenReductionVsAPct = reductionPct(
    totalBaselineATokens,
    totalCompiledTokens
  );
  const weightedTokenReductionVsBPct = reductionPct(
    totalBaselineBTokens,
    totalCompiledTokens
  );

  const totalExpectedSymbols = taskResults.reduce(
    (s, t) => s + t.expectedSymbols.length,
    0
  );
  const totalRecalledSymbols = runs.reduce(
    (s, r) => s + r.run.recalledSymbols.length,
    0
  );
  const totalTier1Recalled = runs.reduce(
    (s, r) => s + r.run.tier1RecalledCount,
    0
  );

  const avgSymbolRecallPct = round(
    mean(runs.map((r) => r.run.symbolRecallPct)),
    1
  );
  const microSymbolRecallPct = pct(totalRecalledSymbols, totalExpectedSymbols);
  const tier1RecallPct = pct(totalTier1Recalled, totalExpectedSymbols);

  const avgLatencyMs = round(mean(runs.map((r) => r.run.latencyMs)), 2);

  const fastCount = runs.filter(
    (r) => r.run.recommendedModelTier === "fast"
  ).length;
  const frontierCount = runs.length - fastCount;
  const routingAccuracyPct = pct(
    runs.filter((r) => r.run.recommendedModelTier === r.task.expectedTier).length,
    runs.length
  );

  const totalBaselineACostUsd = taskResults.reduce(
    (s, t) => s + t.baselineA.costUsd,
    0
  );
  const totalBaselineBCostUsd = taskResults.reduce(
    (s, t) => s + t.baselineB.costUsd,
    0
  );
  const totalCompilerFrontierCostUsd = runs.reduce(
    (s, r) => s + r.run.frontierOnlyCostUsd,
    0
  );
  const totalCompilerAdaptiveCostUsd = runs.reduce(
    (s, r) => s + r.run.adaptiveCostUsd,
    0
  );

  const avgCostReductionVsAPct = round(
    mean(runs.map((r) => r.run.costReductionVsBaselineAPct)),
    1
  );
  const avgCostReductionVsBPct = round(
    mean(runs.map((r) => r.run.costReductionVsBaselineBPct)),
    1
  );
  const weightedCostReductionVsAPct = reductionPct(
    totalBaselineACostUsd,
    totalCompilerAdaptiveCostUsd
  );
  const weightedCostReductionVsBPct = reductionPct(
    totalBaselineBCostUsd,
    totalCompilerAdaptiveCostUsd
  );
  const compilerOnlyCostReductionVsAPct = reductionPct(
    totalBaselineACostUsd,
    totalCompilerFrontierCostUsd
  );

  const avgBaselineATokens = Math.round(
    totalBaselineATokens / taskResults.length
  );
  const avgBaselineBTokens = Math.round(
    totalBaselineBTokens / taskResults.length
  );
  const avgCompiledTokens = Math.round(
    totalCompiledTokens / taskResults.length
  );

  // Per 1,000 agent turns cost projection
  const turnsScale = 1000 / taskResults.length;
  const baselineACostPer1kTurns = round(
    totalBaselineACostUsd * turnsScale,
    2
  );
  const baselineBCostPer1kTurns = round(
    totalBaselineBCostUsd * turnsScale,
    2
  );
  const compilerFrontierCostPer1kTurns = round(
    totalCompilerFrontierCostUsd * turnsScale,
    2
  );
  const compilerAdaptiveCostPer1kTurns = round(
    totalCompilerAdaptiveCostUsd * turnsScale,
    2
  );

  return {
    budget,
    taskCount: taskResults.length,
    avgBaselineATokens,
    avgBaselineBTokens,
    avgCompiledTokens,
    totalBaselineATokens,
    totalBaselineBTokens,
    totalCompiledTokens,
    avgTokenReductionVsAPct,
    avgTokenReductionVsBPct,
    weightedTokenReductionVsAPct,
    weightedTokenReductionVsBPct,
    avgSymbolRecallPct,
    microSymbolRecallPct,
    tier1RecallPct,
    recalledSymbols: totalRecalledSymbols,
    totalExpectedSymbols,
    avgLatencyMs,
    fastRoutedCount: fastCount,
    frontierRoutedCount: frontierCount,
    fastRoutedPct: pct(fastCount, runs.length),
    routingAccuracyPct,
    avgCostReductionVsAPct,
    avgCostReductionVsBPct,
    weightedCostReductionVsAPct,
    weightedCostReductionVsBPct,
    compilerOnlyCostReductionVsAPct,
    baselineACostPer1kTurns,
    baselineBCostPer1kTurns,
    compilerFrontierCostPer1kTurns,
    compilerAdaptiveCostPer1kTurns,
  };
}

/**
 * Generates hackathon-ready Markdown benchmark report.
 */
function generateMarkdownReport(reportData) {
  const { generatedAt, nodeVersion, repos, summaryByBudget, suites, tasks } =
    reportData;
  const primary = summaryByBudget[PRIMARY_BUDGET];

  const lines = [
    "# Context Compiler — Before vs. After Benchmark Report",
    "",
    `> Generated automatically by \`node benchmarks/run.mjs\` on ${generatedAt} (Node ${nodeVersion}).`,
    "",
    "## Executive Summary",
    "",
    `Evaluated **${tasks.length} realistic coding tasks** across two codebases — a deterministic 12-file polyglot TypeScript/Python microservice fixture (\`benchmarks/fixtures\`) and the live \`COMPILER_FOR_AI\` monorepo (\`packages/\`) — comparing naive full-file agent reads (**Baseline A**) and full-repo context dumps (**Baseline B**) against **\`@ctx-compile/compiler\`** (Tree-sitter AST + Personalized PageRank 3-tier context packets) paired with **Complexity-Aware Adaptive Routing**.`,
    "",
    `### Headline Results @ ${PRIMARY_BUDGET.toLocaleString()}-Token Budget`,
    "",
    `- **Token Reduction vs. Naive Full-File Agent (Baseline A):** **${formatPct(primary.weightedTokenReductionVsAPct)}** weighted (\`${primary.avgBaselineATokens.toLocaleString()}\` → \`${primary.avgCompiledTokens.toLocaleString()}\` avg tokens/task)`,
    `- **Token Reduction vs. Full Repo Dump (Baseline B):** **${formatPct(primary.weightedTokenReductionVsBPct)}** weighted (\`${primary.avgBaselineBTokens.toLocaleString()}\` → \`${primary.avgCompiledTokens.toLocaleString()}\` avg tokens/task)`,
    `- **Core Symbol Recall @ ${PRIMARY_BUDGET}:** **${formatPct(primary.microSymbolRecallPct)}** (${primary.recalledSymbols}/${primary.totalExpectedSymbols} ground-truth target symbols captured; **${formatPct(primary.tier1RecallPct)}** in Tier-1 Full Body; **${formatPct(summaryByBudget[4000].microSymbolRecallPct)}** @ 4,000 tokens)`,
    `- **Average Warm Compile Latency:** **${primary.avgLatencyMs.toFixed(2)} ms**`,
    `- **Adaptive Routing Split:** **${primary.fastRoutedCount}/${primary.taskCount} (${formatPct(primary.fastRoutedPct)})** routed to Fast ($0.15/1M) · **${primary.frontierRoutedCount}/${primary.taskCount}** routed to Frontier ($2.50/1M) · **${formatPct(primary.routingAccuracyPct)}** alignment with expected task difficulty`,
    `- **Projected Dollar Cost Reduction (Compiler + Adaptive Router):**`,
    `  - vs. Baseline A (Naive Full-File Agent @ Frontier): **${formatPct(primary.weightedCostReductionVsAPct)}** (\`${formatUsd(primary.baselineACostPer1kTurns)}\` → \`${formatUsd(primary.compilerAdaptiveCostPer1kTurns)}\` per 1,000 agent turns; compiler token compression alone saves **${formatPct(primary.compilerOnlyCostReductionVsAPct)}**)`,
    `  - vs. Baseline B (Full Repo Dump @ Frontier): **${formatPct(primary.weightedCostReductionVsBPct)}** (\`${formatUsd(primary.baselineBCostPer1kTurns)}\` → \`${formatUsd(primary.compilerAdaptiveCostPer1kTurns)}\` per 1,000 agent turns)`,
    "",
    "## Indexed Codebases",
    "",
    "| Suite | Target Path | Files | AST Symbols | Graph Edges | Full Repo Tokens | Cold Index Time |",
    "| --- | --- | ---: | ---: | ---: | ---: | ---: |",
  ];

  for (const repo of repos) {
    lines.push(
      `| ${repo.suite} | \`${repo.relRepoPath}\` | ${repo.fileCount} | ${repo.symbolCount} | ${repo.edgeCount} | ${repo.fullRepoTokens.toLocaleString()} | ${repo.coldIndexMs} ms |`
    );
  }

  lines.push(
    "",
    "## Budget Sweep Comparison (All 10 Tasks)",
    "",
    "Pricing model: Frontier = **$2.50 / 1M input tokens** (used for Baselines A & B, and for compiled tasks with `complexity >= 0.55`); Fast = **$0.15 / 1M input tokens** (for compiled tasks with `complexity < 0.55`).",
    "",
    "| Strategy / Budget | Avg Tokens | Token Red. vs Naive (A) | Token Red. vs Full (B) | Core Symbol Recall | Avg Latency | Fast / Frontier | $/1K Turns (Compiler Only) | $/1K Turns (+ Router) | Cost Red. vs A | Cost Red. vs B |",
    "| --- | ---: | ---: | ---: | ---: | ---: | :---: | ---: | ---: | ---: | ---: |"
  );

  const baselineARecall = pct(
    tasks.reduce((s, t) => s + t.baselineA.matchedSymbols.length, 0),
    tasks.reduce((s, t) => s + t.expectedSymbols.length, 0)
  );
  lines.push(
    `| Baseline B — Full Repo Dump | ${primary.avgBaselineBTokens.toLocaleString()} | — | 0.0% | 100.0% | — | 0 / ${tasks.length} | ${formatUsd(primary.baselineBCostPer1kTurns)} | ${formatUsd(primary.baselineBCostPer1kTurns)} | — | 0.0% |`
  );
  lines.push(
    `| Baseline A — Naive Full-File Agent | ${primary.avgBaselineATokens.toLocaleString()} | 0.0% | ${formatPct(reductionPct(primary.totalBaselineBTokens, primary.totalBaselineATokens))} | ${formatPct(baselineARecall)} | — | 0 / ${tasks.length} | ${formatUsd(primary.baselineACostPer1kTurns)} | ${formatUsd(primary.baselineACostPer1kTurns)} | 0.0% | ${formatPct(reductionPct(primary.baselineBCostPer1kTurns, primary.baselineACostPer1kTurns))} |`
  );

  for (const budget of BUDGETS) {
    const s = summaryByBudget[budget];
    lines.push(
      `| **Compiler @ ${budget} tok + Router** | **${s.avgCompiledTokens.toLocaleString()}** | **${formatPct(s.weightedTokenReductionVsAPct)}** | **${formatPct(s.weightedTokenReductionVsBPct)}** | **${formatPct(s.microSymbolRecallPct)}** (${s.recalledSymbols}/${s.totalExpectedSymbols}) | ${s.avgLatencyMs.toFixed(2)} ms | ${s.fastRoutedCount} / ${s.frontierRoutedCount} | ${formatUsd(s.compilerFrontierCostPer1kTurns)} | **${formatUsd(s.compilerAdaptiveCostPer1kTurns)}** | **${formatPct(s.weightedCostReductionVsAPct)}** | **${formatPct(s.weightedCostReductionVsBPct)}** |`
    );
  }

  lines.push(
    "",
    `## Suite Breakdown (@ ${PRIMARY_BUDGET.toLocaleString()}-Token Budget)`,
    "",
    "| Suite | Tasks | Avg Naive (A) Tok | Avg Full (B) Tok | Avg Compiled Tok | Tok Red. vs A | Tok Red. vs B | Symbol Recall | Fast/Frnt | Cost Red. vs A | Cost Red. vs B |",
    "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :---: | ---: | ---: |"
  );

  for (const [suiteName, suiteSummary] of Object.entries(suites)) {
    const s = suiteSummary[PRIMARY_BUDGET];
    lines.push(
      `| ${suiteName} | ${s.taskCount} | ${s.avgBaselineATokens.toLocaleString()} | ${s.avgBaselineBTokens.toLocaleString()} | ${s.avgCompiledTokens.toLocaleString()} | ${formatPct(s.weightedTokenReductionVsAPct)} | ${formatPct(s.weightedTokenReductionVsBPct)} | ${formatPct(s.microSymbolRecallPct)} | ${s.fastRoutedCount}/${s.frontierRoutedCount} | ${formatPct(s.weightedCostReductionVsAPct)} | ${formatPct(s.weightedCostReductionVsBPct)} |`
    );
  }

  lines.push(
    "",
    `## Per-Task Breakdown (Budget = ${PRIMARY_BUDGET.toLocaleString()} Tokens)`,
    "",
    "| Task ID | Suite | Diff | Baseline A (Naive) | Baseline B (Full) | Compiled Tok | Red. vs A | Recall | Tiers (T1/T2/T3) | Edit Cmplx | Route | Latency | Cost Red. vs A |",
    "| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | :---: | ---: | :---: | ---: | ---: |"
  );

  for (const t of tasks) {
    const r = t.compilerRuns[PRIMARY_BUDGET];
    const tiers = `${r.tierCounts.t1}/${r.tierCounts.t2}/${r.tierCounts.t3}`;
    lines.push(
      `| \`${t.id}\` | ${t.suite === "synthetic-microservice" ? "synthetic" : "real-repo"} | ${t.difficulty} | ${t.baselineA.tokens.toLocaleString()} (${t.baselineA.fileCount}f) | ${t.baselineB.tokens.toLocaleString()} | ${r.usedTokens.toLocaleString()} | ${formatPct(r.tokenReductionVsBaselineAPct)} | ${formatPct(r.symbolRecallPct)} (${r.recalledSymbols.length}/${t.expectedSymbols.length}) | ${tiers} | ${r.adaptiveComplexityScore.toFixed(2)} | ${r.recommendedModelTier} | ${r.latencyMs.toFixed(2)} ms | ${formatPct(r.costReductionVsBaselineAPct)} |`
    );
  }

  lines.push(
    "",
    "## Methodology & Key Engineering Observations",
    "",
    "1. **Exact Tokenization:** All token counts use `cl100k_base` via `js-tiktoken` (`countTokens` exported by `@ctx-compile/compiler`).",
    "2. **Baseline A (Naive Full-File Agent):** Simulates a realistic coding agent running IDF-weighted grep over source files, opening matching whole files (2–5 files), plus direct 1-hop local imports of those files to inspect types/errors.",
    "3. **Baseline B (Full Repo Dump):** Concatenates all indexed TypeScript and Python source files in the target workspace.",
    "4. **Context Compiler (`@ctx-compile/compiler`):** Parses ASTs via `web-tree-sitter` (TypeScript + Python), builds call/type/import/git-cochange edges, ranks symbols with Personalized PageRank, and packs 3-tier packets (Tier 1 Full Body -> Tier 2 Signature -> Tier 3 Type Stub) at budgets of 1,500 / 2,500 / 4,000 tokens.",
    "5. **Tier-1 Edit-Surface Complexity Routing:** Computes complexity (`0..1`, threshold `0.55`) over the Tier-1 full-body edit surface (`t1Files`, `t1CrossFileHops`, `t1Edges`, `t1Tokens`) plus architectural prompt signals. Measuring complexity on the Tier-1 edit surface (rather than counting low-score Tier-3 budget-padding stubs) prevents isolated single-file bugfixes from falsely escalating to Frontier at generous token budgets.",
    "6. **Core Symbol Recall:** Counts an expected symbol as recalled when present directly in the compiled packet OR when its enclosing class is included in full Tier-1 source code containing that method.",
    "",
    "### Reproduce Locally",
    "",
    "```bash",
    "node benchmarks/run.mjs",
    "```",
    ""
  );

  return lines.join("\n");
}

async function main() {
  const tasksRaw = await fs.readFile(path.join(__dirname, "tasks.json"), "utf-8");
  const tasks = JSON.parse(tasksRaw);

  // Pre-index unique target repos
  const repoCache = new Map();
  const repoSummaries = [];

  for (const taskDef of tasks) {
    if (repoCache.has(taskDef.repo)) continue;

    const absRepoPath = path.resolve(REPO_ROOT, taskDef.repo);
    const files = await collectSourceFiles(absRepoPath);
    const fullRepoTokens = files.reduce((sum, f) => sum + f.tokens, 0);

    const compiler = new ContextCompiler();
    const t0 = performance.now();
    await compiler.indexRepo(absRepoPath, true);
    const coldIndexMs = round(performance.now() - t0, 2);
    const snapshot = await compiler.getGraphSnapshot(absRepoPath);

    const entry = {
      suite: taskDef.suite,
      relRepoPath: taskDef.repo,
      absRepoPath,
      files,
      fileCount: files.length,
      fullRepoTokens,
      symbolCount: snapshot.nodes.length,
      edgeCount: snapshot.edges.length,
      coldIndexMs,
      compiler,
    };
    repoCache.set(taskDef.repo, entry);
    repoSummaries.push({
      suite: entry.suite,
      relRepoPath: entry.relRepoPath,
      fileCount: entry.fileCount,
      symbolCount: entry.symbolCount,
      edgeCount: entry.edgeCount,
      fullRepoTokens: entry.fullRepoTokens,
      coldIndexMs: entry.coldIndexMs,
    });
  }

  const taskResults = [];

  for (const taskDef of tasks) {
    const repoInfo = repoCache.get(taskDef.repo);
    const baselineA = runBaselineANaiveAgent(taskDef, repoInfo.files);
    const baselineACostUsd = estimateCostUsd(baselineA.tokens, "frontier");

    const baselineB = {
      fileCount: repoInfo.fileCount,
      tokens: repoInfo.fullRepoTokens,
      costUsd: estimateCostUsd(repoInfo.fullRepoTokens, "frontier"),
    };

    const compilerRuns = {};

    for (const budget of BUDGETS) {
      const tStart = performance.now();
      const compiled = await repoInfo.compiler.compile(repoInfo.absRepoPath, {
        task: taskDef.task,
        tokenBudget: budget,
        focusFiles: taskDef.focusFiles,
        focusSymbols: taskDef.focusSymbols,
      });
      const latencyMs = round(performance.now() - tStart, 2);

      const recalledSymbols = [];
      const missedSymbols = [];
      let tier1RecalledCount = 0;

      for (const expected of taskDef.expectedSymbols) {
        const hit = matchExpectedSymbol(expected, compiled.items);
        if (hit) {
          recalledSymbols.push({
            expected,
            matchedName: hit.matchedName,
            tier: hit.tier,
            score: hit.score,
            matchKind: hit.matchKind,
          });
          if (hit.tier === 1) tier1RecalledCount++;
        } else {
          missedSymbols.push(expected);
        }
      }

      const symbolRecallPct = pct(
        recalledSymbols.length,
        taskDef.expectedSymbols.length
      );
      const routing = computeAdaptiveRouting(compiled, taskDef.task);
      const tier = routing.recommendedModelTier;
      const frontierOnlyCostUsd = estimateCostUsd(
        compiled.usedTokens,
        "frontier"
      );
      const adaptiveCostUsd = estimateCostUsd(compiled.usedTokens, tier);

      compilerRuns[budget] = {
        budget,
        usedTokens: compiled.usedTokens,
        compilerTouchedBaselineTokens: compiled.rawBaselineTokens,
        compilerTouchedSavingsPct: compiled.savingsPercent,
        tokenReductionVsBaselineAPct: reductionPct(
          baselineA.tokens,
          compiled.usedTokens
        ),
        tokenReductionVsBaselineBPct: reductionPct(
          baselineB.tokens,
          compiled.usedTokens
        ),
        symbolRecallPct,
        recalledSymbols,
        missedSymbols,
        tier1RecalledCount,
        selectedSymbols: compiled.metrics.selectedSymbols,
        crossFileHops: compiled.metrics.crossFileHops,
        rawGraphComplexityScore: compiled.metrics.complexityScore,
        adaptiveComplexityScore: routing.adaptiveComplexityScore,
        t1Files: routing.t1Files,
        t1CrossFileHops: routing.t1CrossFileHops,
        recommendedModelTier: tier,
        tierCounts: {
          t1: compiled.metrics.tier1Count,
          t2: compiled.metrics.tier2Count,
          t3: compiled.metrics.tier3Count,
        },
        latencyMs,
        frontierOnlyCostUsd,
        adaptiveCostUsd,
        costReductionVsBaselineAPct: reductionPct(
          baselineACostUsd,
          adaptiveCostUsd
        ),
        costReductionVsBaselineBPct: reductionPct(
          baselineB.costUsd,
          adaptiveCostUsd
        ),
      };
    }

    taskResults.push({
      id: taskDef.id,
      suite: taskDef.suite,
      repo: taskDef.repo,
      category: taskDef.category,
      difficulty: taskDef.difficulty,
      expectedTier: taskDef.expectedTier,
      title: taskDef.title,
      expectedSymbols: taskDef.expectedSymbols,
      baselineA: {
        ...baselineA,
        costUsd: baselineACostUsd,
      },
      baselineB,
      compilerRuns,
    });
  }

  // Overall summaries by budget
  const summaryByBudget = {};
  for (const budget of BUDGETS) {
    summaryByBudget[budget] = summarizeBudget(taskResults, budget);
  }

  // Per-suite summaries by budget
  const suiteNames = Array.from(new Set(taskResults.map((t) => t.suite)));
  const suites = {};
  for (const suiteName of suiteNames) {
    const suiteTasks = taskResults.filter((t) => t.suite === suiteName);
    suites[suiteName] = {};
    for (const budget of BUDGETS) {
      suites[suiteName][budget] = summarizeBudget(suiteTasks, budget);
    }
  }

  const reportData = {
    generatedAt: new Date().toISOString(),
    nodeVersion: process.version,
    pricing: PRICING,
    budgets: BUDGETS,
    primaryBudget: PRIMARY_BUDGET,
    repos: repoSummaries,
    summaryByBudget,
    suites,
    tasks: taskResults,
  };

  // Write artifacts
  const resultsPath = path.join(__dirname, "results.json");
  const reportPath = path.join(__dirname, "REPORT.md");
  await fs.writeFile(
    resultsPath,
    JSON.stringify(reportData, null, 2) + "\n",
    "utf-8"
  );
  await fs.writeFile(reportPath, generateMarkdownReport(reportData), "utf-8");

  // Print crisp formatted terminal output
  console.log("");
  console.log(
    "================================================================================"
  );
  console.log(
    "  CONTEXT COMPILER (@ctx-compile/compiler) — BEFORE vs. AFTER BENCHMARK SUITE"
  );
  console.log(
    "================================================================================"
  );
  console.log("");

  console.log("1. Indexed Codebases");
  console.log(
    renderConsoleTable(
      ["Suite", "Target", "Files", "Symbols", "Edges", "Full Tokens", "Index (ms)"],
      repoSummaries.map((r) => [
        r.suite,
        r.relRepoPath,
        r.fileCount,
        r.symbolCount,
        r.edgeCount,
        r.fullRepoTokens.toLocaleString(),
        `${r.coldIndexMs} ms`,
      ]),
      ["left", "left", "right", "right", "right", "right", "right"]
    )
  );
  console.log("");

  console.log("2. Aggregate Comparison Across Budgets (All 10 Tasks)");
  const primary = summaryByBudget[PRIMARY_BUDGET];
  const baselineARecall = pct(
    taskResults.reduce((s, t) => s + t.baselineA.matchedSymbols.length, 0),
    taskResults.reduce((s, t) => s + t.expectedSymbols.length, 0)
  );

  const aggRows = [
    [
      "Baseline B (Full Repo)",
      primary.avgBaselineBTokens.toLocaleString(),
      "-",
      "0.0%",
      "100.0%",
      "-",
      `0 / ${taskResults.length}`,
      formatUsd(primary.baselineBCostPer1kTurns),
      "-",
      "0.0%",
    ],
    [
      "Baseline A (Naive Agent)",
      primary.avgBaselineATokens.toLocaleString(),
      "0.0%",
      formatPct(reductionPct(primary.totalBaselineBTokens, primary.totalBaselineATokens)),
      formatPct(baselineARecall),
      "-",
      `0 / ${taskResults.length}`,
      formatUsd(primary.baselineACostPer1kTurns),
      "0.0%",
      formatPct(reductionPct(primary.baselineBCostPer1kTurns, primary.baselineACostPer1kTurns)),
    ],
    ...BUDGETS.map((b) => {
      const s = summaryByBudget[b];
      return [
        `Compiler @ ${b} + Router`,
        s.avgCompiledTokens.toLocaleString(),
        formatPct(s.weightedTokenReductionVsAPct),
        formatPct(s.weightedTokenReductionVsBPct),
        formatPct(s.microSymbolRecallPct),
        `${s.avgLatencyMs.toFixed(2)} ms`,
        `${s.fastRoutedCount} / ${s.frontierRoutedCount}`,
        formatUsd(s.compilerAdaptiveCostPer1kTurns),
        formatPct(s.weightedCostReductionVsAPct),
        formatPct(s.weightedCostReductionVsBPct),
      ];
    }),
  ];

  console.log(
    renderConsoleTable(
      [
        "Strategy",
        "Avg Tok",
        "Red vs A",
        "Red vs B",
        "Recall",
        "Latency",
        "Fast/Frnt",
        "$/1K Turns",
        "Cost vs A",
        "Cost vs B",
      ],
      aggRows,
      [
        "left",
        "right",
        "right",
        "right",
        "right",
        "right",
        "right",
        "right",
        "right",
        "right",
      ]
    )
  );
  console.log("");

  console.log(`3. Per-Task Breakdown (Budget = ${PRIMARY_BUDGET} tokens)`);
  const taskRows = taskResults.map((t) => {
    const r = t.compilerRuns[PRIMARY_BUDGET];
    return [
      t.id,
      t.difficulty,
      `${t.baselineA.tokens.toLocaleString()} (${t.baselineA.fileCount}f)`,
      r.usedTokens.toLocaleString(),
      formatPct(r.tokenReductionVsBaselineAPct),
      `${formatPct(r.symbolRecallPct)} (${r.recalledSymbols.length}/${t.expectedSymbols.length})`,
      `${r.adaptiveComplexityScore.toFixed(2)}`,
      r.recommendedModelTier,
      `${r.latencyMs.toFixed(2)}ms`,
      formatPct(r.costReductionVsBaselineAPct),
    ];
  });

  console.log(
    renderConsoleTable(
      [
        "Task ID",
        "Diff",
        "Naive (A)",
        "Compiled",
        "Tok Red",
        "Recall",
        "Cmplx",
        "Route",
        "Time",
        "Cost Red",
      ],
      taskRows,
      [
        "left",
        "left",
        "right",
        "right",
        "right",
        "right",
        "right",
        "left",
        "right",
        "right",
      ]
    )
  );
  console.log("");
  console.log("Artifacts written:");
  console.log(`  - ${path.relative(REPO_ROOT, resultsPath)}`);
  console.log(`  - ${path.relative(REPO_ROOT, reportPath)}`);
  console.log("");
}

main().catch((err) => {
  console.error("Benchmark suite failed:", err);
  process.exit(1);
});
