import { execFile } from "node:child_process";
import path from "node:path";
import { promisify } from "node:util";
import {
  ContextCompiler,
  detectLanguage,
  type CompiledItem,
  type ResolutionTier,
  type SymbolKind,
} from "@ctx-compile/compiler";
import { scoreAndRoute } from "../../router/dist/complexity.js";

const execFileAsync = promisify(execFile);

export const PR_COMMENT_MARKER = "<!-- ctx-compile-pr-bot -->";

export type RiskLevel = "LOW" | "MEDIUM" | "HIGH";

export interface AnalyzePrOptions {
  repoPath: string;
  baseRef?: string;
  headRef?: string;
  changedFiles?: string[];
  prTitle?: string;
  tokenBudget?: number;
}

export interface PrTopSymbol {
  symbolId: string;
  name: string;
  kind: SymbolKind;
  filePath: string;
  startLine: number;
  endLine: number;
  tier: ResolutionTier;
  score: number;
  tokens: number;
  reason: string;
}

export interface PrBlastRadiusReport {
  repoPath: string;
  changedFiles: string[];
  impactedSymbols: number;
  crossFileHops: number;
  complexityScore: number;
  riskLevel: RiskLevel;
  recommendedModelTier: "fast" | "frontier";
  recommendedModel: string;
  usedTokens: number;
  rawBaselineTokens: number;
  tokensSaved: number;
  savingsPercent: number;
  estimatedCostSavingsPercent: number;
  routingReasons: string[];
  topSymbols: PrTopSymbol[];
  formattedMarkdown: string;
}

export interface GitHubCommentOptions {
  token: string;
  repository: string;
  prNumber: number;
  apiBaseUrl?: string;
  /** What the comment starts with, to find it again. */
  marker?: string;
  /** Changes an older comment, but writes no new one. */
  onlyUpdate?: boolean;
}

export interface GitHubCommentResult {
  action: "created" | "updated";
  commentId: number;
  url: string;
}

const IGNORED_PATH_SEGMENTS = new Set([
  "node_modules",
  ".git",
  "dist",
  "build",
  ".next",
  "coverage",
  ".venv",
  "venv",
  "__pycache__",
]);

function isSupportedSourcePath(filePath: string): boolean {
  const normalized = filePath.trim().replace(/\\/g, "/");
  if (!normalized) return false;
  const parts = normalized.split("/");
  if (parts.some((segment) => IGNORED_PATH_SEGMENTS.has(segment))) {
    return false;
  }
  return detectLanguage(normalized) !== null;
}

/**
 * Detects changed supported source files between git refs (with HEAD~1..HEAD fallback).
 */
export async function detectChangedFiles(
  repoRoot: string,
  baseRef?: string,
  headRef = "HEAD"
): Promise<string[]> {
  const absRoot = path.resolve(repoRoot);
  const attempts: string[][] = [];

  if (baseRef && baseRef.trim().length > 0) {
    attempts.push(["diff", "--name-only", `${baseRef.trim()}...${headRef}`]);
    attempts.push(["diff", "--name-only", `${baseRef.trim()}..${headRef}`]);
  }
  attempts.push(["diff", "--name-only", "HEAD~1..HEAD"]);
  attempts.push(["diff", "--name-only", "HEAD"]);

  for (const args of attempts) {
    try {
      const { stdout } = await execFileAsync("git", args, {
        cwd: absRoot,
        maxBuffer: 5 * 1024 * 1024,
      });
      const files = stdout
        .split(/\r?\n/)
        .map((line) => line.trim().replace(/\\/g, "/"))
        .filter((line) => isSupportedSourcePath(line));
      if (files.length > 0) {
        return Array.from(new Set(files));
      }
    } catch {
      // Try next fallback diff strategy
    }
  }

  return [];
}

/**
 * Classifies PR blast-radius risk from composite AST complexity and cross-file hops.
 */
export function classifyRiskLevel(
  complexityScore: number,
  crossFileHops: number
): RiskLevel {
  if (complexityScore >= 0.7 || crossFileHops >= 10) {
    return "HIGH";
  }
  if (complexityScore >= 0.45 || crossFileHops >= 4) {
    return "MEDIUM";
  }
  return "LOW";
}

function tierLabel(tier: ResolutionTier): string {
  if (tier === 1) return "T1 Full";
  if (tier === 2) return "T2 Sig";
  return "T3 Stub";
}

function toTopSymbol(item: CompiledItem): PrTopSymbol {
  return {
    symbolId: item.symbolId,
    name: item.name,
    kind: item.kind,
    filePath: item.filePath,
    startLine: item.startLine,
    endLine: item.endLine,
    tier: item.tier,
    score: item.score,
    tokens: item.tokens,
    reason: item.reason,
  };
}

/**
 * Formats an idempotent GitHub Pull Request Markdown comment starting with
 * `<!-- ctx-compile-pr-bot -->`.
 */
export function formatBlastRadiusMarkdown(
  report: Omit<PrBlastRadiusReport, "formattedMarkdown">
): string {
  const riskBadge =
    report.riskLevel === "HIGH"
      ? "🔴 **HIGH**"
      : report.riskLevel === "MEDIUM"
        ? "🟡 **MEDIUM**"
        : "🟢 **LOW**";

  const tierDisplay =
    report.recommendedModelTier === "frontier"
      ? `Frontier (\`${report.recommendedModel}\`)`
      : `Fast (\`${report.recommendedModel}\`)`;

  const changedList =
    report.changedFiles.length > 0
      ? report.changedFiles.map((f) => `\`${f}\``).join(", ")
      : "_Auto-detected from repository graph_";

  const lines: string[] = [
    PR_COMMENT_MARKER,
    "## CTX//COMPILE — PR Blast-Radius & AI Review Report",
    "",
    "| Metric | Value |",
    "| --- | --- |",
    `| **Risk Level** | ${riskBadge} |`,
    `| **AST Complexity Score** | \`${report.complexityScore.toFixed(2)}\` / \`1.00\` |`,
    `| **Impacted Symbols** | **${report.impactedSymbols}** |`,
    `| **Cross-File Hops** | **${report.crossFileHops}** |`,
    `| **Token Savings** | **${report.savingsPercent.toFixed(1)}%** (\`${report.usedTokens.toLocaleString()}\` vs \`${report.rawBaselineTokens.toLocaleString()}\` raw tokens, saved \`${report.tokensSaved.toLocaleString()}\`) |`,
    `| **Estimated AI Cost Savings** | **${report.estimatedCostSavingsPercent.toFixed(1)}%** |`,
    `| **Recommended AI Review Model** | ${tierDisplay} |`,
    "",
    `**Changed Source Files (${report.changedFiles.length}):** ${changedList}`,
    "",
  ];

  if (report.topSymbols.length > 0) {
    lines.push(
      `<details>`,
      `<summary>Top Impacted Symbols (${report.topSymbols.length} across Tier 1 / Tier 2 / Tier 3)</summary>`,
      "",
      "| Symbol | Kind | Location | Tier | Score | Tokens | Reason |",
      "| --- | --- | --- | :---: | ---: | ---: | --- |"
    );
    for (const sym of report.topSymbols) {
      lines.push(
        `| \`${sym.name}\` | ${sym.kind} | \`${sym.filePath}:${sym.startLine}-${sym.endLine}\` | ${tierLabel(sym.tier)} | ${sym.score.toFixed(3)} | ${sym.tokens} | ${sym.reason} |`
      );
    }
    lines.push("", "</details>", "");
  }

  if (report.routingReasons.length > 0) {
    lines.push(
      "<details>",
      "<summary>Adaptive Routing Rationale</summary>",
      "",
      ...report.routingReasons.map((r) => `- ${r}`),
      "",
      "</details>",
      ""
    );
  }

  lines.push(
    "_Generated by [`@ctx-compile/pr-bot`](https://github.com) using Tree-sitter AST + Personalized PageRank._"
  );

  return lines.join("\n");
}

/**
 * Compiles the PR's changed-file dependency neighborhood and produces a
 * blast-radius risk, token-savings, and model-routing report.
 */
export async function analyzePullRequest(
  options: AnalyzePrOptions
): Promise<PrBlastRadiusReport> {
  const absRepo = path.resolve(options.repoPath);
  const changedFiles =
    options.changedFiles !== undefined
      ? options.changedFiles
          .map((f) => f.trim().replace(/\\/g, "/"))
          .filter(Boolean)
      : await detectChangedFiles(absRepo, options.baseRef, options.headRef);

  const task =
    options.prTitle && options.prTitle.trim().length > 0
      ? options.prTitle.trim()
      : "Review changed files and cross-file dependencies";

  const tokenBudget = options.tokenBudget ?? 3000;

  const compiler = new ContextCompiler();
  const compileResult = await compiler.compile(absRepo, {
    task,
    tokenBudget,
    focusFiles: changedFiles.length > 0 ? changedFiles : undefined,
  });

  const routing = scoreAndRoute(compileResult, task);
  const crossFileHops = compileResult.metrics.crossFileHops;
  const riskLevel = classifyRiskLevel(routing.complexityScore, crossFileHops);

  const baseReport: Omit<PrBlastRadiusReport, "formattedMarkdown"> = {
    repoPath: absRepo,
    changedFiles,
    impactedSymbols: compileResult.metrics.selectedSymbols,
    crossFileHops,
    complexityScore: routing.complexityScore,
    riskLevel,
    recommendedModelTier: routing.selectedTier,
    recommendedModel: routing.selectedModel,
    usedTokens: compileResult.usedTokens,
    rawBaselineTokens: compileResult.rawBaselineTokens,
    tokensSaved: compileResult.tokensSaved,
    savingsPercent: compileResult.savingsPercent,
    estimatedCostSavingsPercent: routing.estimatedSavingsPercent,
    routingReasons: routing.reasons,
    topSymbols: compileResult.items.slice(0, 15).map(toTopSymbol),
  };

  return {
    ...baseReport,
    formattedMarkdown: formatBlastRadiusMarkdown(baseReport),
  };
}

/**
 * Posts a new GitHub PR comment or updates an existing CTX//COMPILE comment
 * matched by `<!-- ctx-compile-pr-bot -->`.
 */
export async function postOrUpdateGitHubComment(
  markdown: string,
  opts: GitHubCommentOptions & { onlyUpdate?: false }
): Promise<GitHubCommentResult>;
export async function postOrUpdateGitHubComment(
  markdown: string,
  opts: GitHubCommentOptions
): Promise<GitHubCommentResult | null>;
export async function postOrUpdateGitHubComment(
  markdown: string,
  opts: GitHubCommentOptions
): Promise<GitHubCommentResult | null> {
  const apiBase = (opts.apiBaseUrl ?? "https://api.github.com").replace(
    /\/+$/,
    ""
  );
  const headers: Record<string, string> = {
    Authorization: `Bearer ${opts.token}`,
    Accept: "application/vnd.github+json",
    "Content-Type": "application/json",
    "X-GitHub-Api-Version": "2022-11-28",
    "User-Agent": "ctx-compile-pr-bot/0.1.0",
  };

  const listUrl = `${apiBase}/repos/${opts.repository}/issues/${opts.prNumber}/comments?per_page=100`;
  const listRes = await fetch(listUrl, { method: "GET", headers });
  if (!listRes.ok) {
    throw new Error(
      `GitHub API list comments failed (${listRes.status}): ${await listRes.text()}`
    );
  }

  const existingComments = (await listRes.json()) as Array<{
    id: number;
    body?: string;
    html_url?: string;
    user?: { type?: string };
  }>;

  // On GitHub, the comment is a bot's. Somebody else's with the same marker could be changed back by its writer.
  const onGitHub = process.env.GITHUB_ACTIONS === "true";
  const existing = existingComments.find(
    (c) =>
      c.body?.startsWith(opts.marker ?? PR_COMMENT_MARKER) &&
      !(onGitHub && c.user?.type === "User")
  );

  if (existing) {
    const patchUrl = `${apiBase}/repos/${opts.repository}/issues/comments/${existing.id}`;
    const patchRes = await fetch(patchUrl, {
      method: "PATCH",
      headers,
      body: JSON.stringify({ body: markdown }),
    });
    if (!patchRes.ok) {
      throw new Error(
        `GitHub API update comment failed (${patchRes.status}): ${await patchRes.text()}`
      );
    }
    const updated = (await patchRes.json()) as {
      id: number;
      html_url?: string;
    };
    return {
      action: "updated",
      commentId: updated.id,
      url: updated.html_url ?? patchUrl,
    };
  }

  if (opts.onlyUpdate) return null;
  const postUrl = `${apiBase}/repos/${opts.repository}/issues/${opts.prNumber}/comments`;
  const postRes = await fetch(postUrl, {
    method: "POST",
    headers,
    body: JSON.stringify({ body: markdown }),
  });
  if (!postRes.ok) {
    throw new Error(
      `GitHub API create comment failed (${postRes.status}): ${await postRes.text()}`
    );
  }
  const created = (await postRes.json()) as { id: number; html_url?: string };
  return {
    action: "created",
    commentId: created.id,
    url: created.html_url ?? postUrl,
  };
}
