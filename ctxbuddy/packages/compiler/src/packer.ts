import type { CodeGraph } from "./graph.js";
import { routeStep } from "./stepRouter.js";
import { countTokens } from "./tokenizer.js";
import type {
  CompiledItem,
  CompileResult,
  GraphEdge,
  GraphMetrics,
  ResolutionTier,
  SymbolNode,
} from "./types.js";

export const DEFAULT_MIN_RELEVANCE_SCORE = 0.12;
export const DEFAULT_MAX_SYMBOLS = 24;
export const DEFAULT_MAX_PER_FILE = 4;

/** Links below this are guesses from a common name (`text`, `json`), not a call that was resolved. */
const CERTAIN_LINK = 0.95;
/** About what the line above a symbol costs. */
const HEADER_TOKENS = 25;
/** Share of the budget that the functions called by the best match may take in full. */
const CALLEE_SHARE = 0.5;

export interface PackOptions {
  task: string;
  tokenBudget: number;
  seeds: Map<string, number>;
  ranks: Map<string, number>;
  compileTimeMs: number;
  minRelevanceScore?: number;
  maxSymbols?: number;
  maxPerFile?: number;
  focusFiles?: string[];
  focusSymbols?: string[];
  excludeSymbols?: string[];
}

/** Most symbols that count as named by the request: a common method name can match many. */
const MAX_NAMED = 8;

/**
 * The symbols the request names: focus symbols, `camelCase`, `snake_case` or `Class.method` words in
 * the task, and pages like `GET /api/orders`. A plain word (`read`, `orders`) is not a name.
 */
function namedSymbols(sorted: SymbolNode[], task: string, focusSymbols: string[] = []): Set<string> {
  const focus = new Set(focusSymbols.map((s) => s.toLowerCase()));
  const words = new Set(
    (task.match(/[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*/g) ?? []).filter((w) => /[a-z\d][A-Z]|_|\./.test(w))
  );
  const pages = new Set((task.match(/\b(?:GET|POST|PUT|PATCH|DELETE)\s+\/[^\s,;)"'`]*/g) ?? []).map((p) => p.replace(/[.:?!]+$/, "")));
  const named = sorted.filter(
    (s) =>
      focus.has(s.name.toLowerCase()) ||
      focus.has(s.qualifiedName.toLowerCase()) ||
      words.has(s.name) ||
      words.has(s.qualifiedName) ||
      pages.has(s.name)
  );
  return new Set(named.slice(0, MAX_NAMED).map((s) => s.id));
}

function calledBy(graph: CodeGraph, sym: SymbolNode): Set<string> {
  const calls = (graph.outgoing.get(sym.id) ?? []).filter(
    (e) => (e.kind === "calls" || e.kind === "calls_endpoint") && e.weight >= CERTAIN_LINK
  );
  return new Set(calls.map((e) => e.to));
}

/**
 * The best match, then what the task names, then what the best match calls, then the rest, each in
 * ranking order. What it calls is on the path the task asks about, so the budget may not go to a
 * shared helper or to code that only looks similar first.
 */
function packingOrder(sorted: SymbolNode[], named: Set<string>, callees: Set<string>): SymbolNode[] {
  const place = (s: SymbolNode) => (s === sorted[0] ? 0 : named.has(s.id) ? 1 : callees.has(s.id) ? 2 : 3);
  return [...sorted].sort((a, b) => place(a) - place(b));
}

export function packContext(
  graph: CodeGraph,
  options: PackOptions
): CompileResult {
  const { task, tokenBudget, seeds, ranks, compileTimeMs } = options;
  const minRelevanceScore =
    options.minRelevanceScore ?? DEFAULT_MIN_RELEVANCE_SCORE;
  const maxSymbols = options.maxSymbols ?? DEFAULT_MAX_SYMBOLS;
  const maxPerFile = options.maxPerFile ?? DEFAULT_MAX_PER_FILE;
  const focusFileSet = new Set(
    (options.focusFiles ?? []).map((f) => f.replace(/\\/g, "/").toLowerCase())
  );
  const neighborFloor = Math.min(minRelevanceScore, 0.08);

  // Normalize raw PageRank and direct seed scores, then blend so direct
  // task/focus matches are prioritized over high-degree utility hubs.
  let maxRawRank = 0;
  let maxRawSeed = 0;
  for (const sym of graph.nodes.values()) {
    const r = ranks.get(sym.id) ?? 0;
    const s = seeds.get(sym.id) ?? 0;
    if (r > maxRawRank) maxRawRank = r;
    if (s > maxRawSeed) maxRawSeed = s;
  }

  const blendedScores = new Map<string, number>();
  let maxBlended = 0;
  for (const sym of graph.nodes.values()) {
    const normR = maxRawRank > 0 ? (ranks.get(sym.id) ?? 0) / maxRawRank : 0;
    const normS = maxRawSeed > 0 ? (seeds.get(sym.id) ?? 0) / maxRawSeed : 0;
    const combined = maxRawSeed > 0 ? 0.45 * normR + 0.55 * normS : normR;
    blendedScores.set(sym.id, combined);
    if (combined > maxBlended) maxBlended = combined;
  }

  // Sort all symbols by blended relevance score descending
  const sorted = Array.from(graph.nodes.values()).sort((a, b) => {
    const ra = blendedScores.get(a.id) ?? 0;
    const rb = blendedScores.get(b.id) ?? 0;
    return rb - ra;
  });

  // Identify 1-hop neighbors and cross-stack HTTP endpoint links of top seeds
  const topSeedIds = new Set(
    Array.from(seeds.entries())
      .sort((a, b) => b[1] - a[1])
      .slice(0, 6)
      .map(([id]) => id)
  );

  const oneHopFromSeed = new Set<string>();
  const endpointLinkedFromSeed = new Set<string>();
  for (const seedId of topSeedIds) {
    for (const e of graph.outgoing.get(seedId) ?? []) {
      oneHopFromSeed.add(e.to);
      if (e.kind === "calls_endpoint") endpointLinkedFromSeed.add(e.to);
    }
    for (const e of graph.incoming.get(seedId) ?? []) {
      oneHopFromSeed.add(e.from);
      if (e.kind === "calls_endpoint") endpointLinkedFromSeed.add(e.from);
    }
  }

  const hasMatch = sorted.length > 0 && (blendedScores.get(sorted[0].id) ?? 0) > 0;
  const bestCallees = hasMatch ? calledBy(graph, sorted[0]) : new Set<string>();
  const named = namedSymbols(sorted, task, options.focusSymbols);
  const ordered = packingOrder(sorted, named, bestCallees);
  let calleeBudget = tokenBudget * CALLEE_SHARE;
  // Room for the signature of each named symbol still to come: one long function may not push the
  // others the task names out of the packet.
  const waiting = new Map(ordered.filter((s) => named.has(s.id)).map((s) => [s.id, s.tokensSig + HEADER_TOKENS]));

  const items: CompiledItem[] = [];
  const selectedIds = new Set<string>();
  const touchedFiles = new Set<string>();
  const fileCounts = new Map<string, number>();
  const excluded = new Set(options.excludeSymbols ?? []);
  // Headers are sent to the model too, so they count against the budget.
  let usedTokens = PACKET_HEADER_TOKENS + countTokens(task);
  let tier1Count = 0;
  let tier2Count = 0;
  let tier3Count = 0;

  for (let i = 0; i < ordered.length; i++) {
    if (items.length >= maxSymbols) break;

    const sym = ordered[i];
    const isCallee = bestCallees.has(sym.id);
    // Asked for by name, or called by the best match: only the budget may leave it out.
    const isWanted = isCallee || named.has(sym.id);
    waiting.delete(sym.id);
    if (
      excluded.has(sym.id) ||
      excluded.has(sym.qualifiedName) ||
      excluded.has(sym.name)
    ) {
      continue;
    }
    // A method inside a class that is already included in full would be sent twice.
    if (items.some((it) => it.tier === 1 && !it.isSkeleton && contains(it, sym))) {
      continue;
    }
    const rawScore = blendedScores.get(sym.id) ?? 0;
    if (rawScore <= 0 && items.length >= 3 && !isWanted) break;

    const normScore =
      maxBlended > 0 ? Number((rawScore / maxBlended).toFixed(3)) : 0;
    const reason = buildReason(
      sym,
      topSeedIds,
      oneHopFromSeed,
      endpointLinkedFromSeed
    );

    const isFocusedFile = Array.from(focusFileSet).some(
      (ff) =>
        sym.filePath.toLowerCase() === ff ||
        sym.filePath.toLowerCase().endsWith(`/${ff}`)
    );

    // Per-file diversity cap so one service file cannot flood 19/24 slots
    const currentFileCount = fileCounts.get(sym.filePath) ?? 0;
    if (
      !isFocusedFile &&
      !isWanted &&
      items.length >= 3 &&
      currentFileCount >= maxPerFile
    ) {
      continue;
    }

    if (items.length >= 3 && !isWanted) {
      if (normScore < neighborFloor) break;
      const isDirectOrLinked =
        reason === "direct-seed-match" ||
        reason === "1-hop-dependency" ||
        reason === "cross-stack-endpoint";
      if (!isDirectOrLinked && normScore < minRelevanceScore) {
        continue;
      }
    }

    const memberAlreadySent = items.some((it) => contains(sym, it));
    const isTypeOnly =
      sym.kind === "interface" || sym.kind === "type" || sym.kind === "enum";
    const desiredTier = memberAlreadySent
      ? 2
      : isCallee && !isTypeOnly
        ? sym.tokensFull <= calleeBudget
          ? 1
          : 2
        : chooseDesiredTier(sym, i, topSeedIds, normScore);
    const headerTokens = countTokens(
      `${itemHeader({ ...sym, name: sym.qualifiedName, tier: desiredTier })}\n\n`
    );
    const kept = [...waiting.values()].reduce((sum, tokens) => sum + tokens, 0);
    const left = tokenBudget - usedTokens - headerTokens;
    const chosen = fitWithinBudget(sym, desiredTier, left - kept) ?? fitWithinBudget(sym, desiredTier, left);

    if (!chosen) continue;

    items.push({
      symbolId: sym.id,
      name: sym.qualifiedName,
      kind: sym.kind,
      filePath: sym.filePath,
      startLine: sym.startLine,
      endLine: sym.endLine,
      tier: chosen.tier,
      ...(chosen.isSkeleton ? { isSkeleton: true } : {}),
      score: normScore,
      tokens: chosen.tokens,
      reason,
      content: chosen.content,
    });

    selectedIds.add(sym.id);
    touchedFiles.add(sym.filePath);
    if (isCallee) calleeBudget -= chosen.tokens;
    else fileCounts.set(sym.filePath, currentFileCount + 1);
    usedTokens += chosen.tokens + headerTokens;

    if (chosen.tier === 1) tier1Count++;
    else if (chosen.tier === 2) tier2Count++;
    else tier3Count++;

    if (usedTokens >= tokenBudget * 0.98) break;
  }

  // Baseline: raw token cost if an agent read all touched files completely
  let rawBaselineTokens = 0;
  for (const filePath of touchedFiles) {
    rawBaselineTokens += graph.files.get(filePath)?.rawTokens ?? 0;
  }
  if (rawBaselineTokens < usedTokens) {
    rawBaselineTokens = usedTokens;
  }

  const tokensSaved = Math.max(0, rawBaselineTokens - usedTokens);
  const savingsPercent =
    rawBaselineTokens > 0
      ? Number(((tokensSaved / rawBaselineTokens) * 100).toFixed(1))
      : 0;

  // Active edges among selected symbols
  const activeEdges: GraphEdge[] = graph.edges.filter(
    (e) => selectedIds.has(e.from) && selectedIds.has(e.to)
  );

  const crossFileHops = activeEdges.filter((e) => {
    const fromFile = graph.nodes.get(e.from)?.filePath;
    const toFile = graph.nodes.get(e.to)?.filePath;
    return fromFile && toFile && fromFile !== toFile;
  }).length;

  const complexityScore = computeComplexityScore(
    items.length,
    touchedFiles.size,
    crossFileHops,
    activeEdges.length
  );

  const metrics: GraphMetrics = {
    complexityScore,
    totalIndexedFiles: graph.files.size,
    totalIndexedSymbols: graph.nodes.size,
    totalEdges: graph.edges.length,
    selectedSymbols: items.length,
    crossFileHops,
    tier1Count,
    tier2Count,
    tier3Count,
    recommendedModelTier: complexityScore >= 0.55 ? "frontier" : "fast",
  };

  const formattedPacket = formatCompiledPacket(
    task,
    items,
    usedTokens,
    tokenBudget,
    rawBaselineTokens,
    savingsPercent,
    metrics
  );

  return {
    task,
    tokenBudget,
    usedTokens,
    rawBaselineTokens,
    tokensSaved,
    savingsPercent,
    compileTimeMs,
    items,
    formattedPacket,
    metrics,
    activeEdges,
  };
}

/** Tokens of the fixed lines at the top of a packet, without the task text. */
const PACKET_HEADER_TOKENS = 50;

const TIER_LABELS: Record<ResolutionTier, string> = {
  1: "full",
  2: "signature",
  3: "stub",
};

type Located = { filePath: string; startLine: number; endLine: number };

function contains(outer: Located, inner: Located): boolean {
  return (
    outer.filePath === inner.filePath &&
    outer.startLine <= inner.startLine &&
    outer.endLine >= inner.endLine
  );
}

/** One-line header above a symbol in a packet. Kept short: a packet holds up to 24 of them. */
export function itemHeader(
  item: Located & { name: string; tier: ResolutionTier; isSkeleton?: boolean }
): string {
  const label = item.isSkeleton ? "skeleton" : TIER_LABELS[item.tier];
  return `// [${label}] ${item.filePath}:${item.startLine}-${item.endLine} ${item.name}`;
}

function chooseDesiredTier(
  sym: SymbolNode,
  rankIndex: number,
  topSeedIds: Set<string>,
  normScore: number
): ResolutionTier {
  if (
    sym.kind === "interface" ||
    sym.kind === "type" ||
    sym.kind === "enum"
  ) {
    return rankIndex < 4 && normScore >= 0.65 ? 1 : 3;
  }
  if (topSeedIds.has(sym.id) || (rankIndex < 4 && normScore >= 0.45)) {
    return 1;
  }
  if (normScore >= 0.15 || rankIndex < 12) {
    return 2;
  }
  return 3;
}

function fitWithinBudget(
  sym: SymbolNode,
  desiredTier: ResolutionTier,
  remainingBudget: number
): { tier: ResolutionTier; isSkeleton?: boolean; tokens: number; content: string } | null {
  if (desiredTier === 1) {
    if (sym.tokensFull <= remainingBudget) {
      return { tier: 1, tokens: sym.tokensFull, content: sym.body };
    }
    if (
      sym.tokensSkeleton > 0 &&
      sym.tokensSkeleton <= remainingBudget &&
      sym.tokensSkeleton < sym.tokensFull
    ) {
      return {
        tier: 1,
        isSkeleton: true,
        tokens: sym.tokensSkeleton,
        content: sym.skeleton,
      };
    }
    if (sym.tokensSig <= remainingBudget) {
      return { tier: 2, tokens: sym.tokensSig, content: sym.signature };
    }
    if (sym.tokensStub <= remainingBudget) {
      return { tier: 3, tokens: sym.tokensStub, content: sym.typeStub };
    }
    return null;
  }

  if (desiredTier === 2) {
    if (sym.tokensSig <= remainingBudget) {
      return { tier: 2, tokens: sym.tokensSig, content: sym.signature };
    }
    if (sym.tokensStub <= remainingBudget) {
      return { tier: 3, tokens: sym.tokensStub, content: sym.typeStub };
    }
    return null;
  }

  if (sym.tokensStub <= remainingBudget) {
    return { tier: 3, tokens: sym.tokensStub, content: sym.typeStub };
  }
  return null;
}

function buildReason(
  sym: SymbolNode,
  topSeedIds: Set<string>,
  oneHopFromSeed: Set<string>,
  endpointLinkedFromSeed: Set<string>
): string {
  if (topSeedIds.has(sym.id)) return "direct-seed-match";
  if (endpointLinkedFromSeed.has(sym.id)) return "cross-stack-endpoint";
  if (oneHopFromSeed.has(sym.id)) return "1-hop-dependency";
  if (sym.kind === "interface" || sym.kind === "type" || sym.kind === "enum") {
    return "referenced-type";
  }
  return "pagerank-neighbor";
}

function computeComplexityScore(
  selectedSymbols: number,
  touchedFiles: number,
  crossFileHops: number,
  activeEdges: number
): number {
  const fileFactor = Math.min(1, touchedFiles / 8);
  const hopFactor = Math.min(1, crossFileHops / 10);
  const symbolFactor = Math.min(1, selectedSymbols / 16);
  const edgeFactor = Math.min(1, activeEdges / 15);

  const raw =
    0.35 * hopFactor +
    0.3 * fileFactor +
    0.2 * symbolFactor +
    0.15 * edgeFactor;
  return Number(Math.min(1, raw).toFixed(2));
}

function routeLine(task: string, complexity: number, codeTokens: number): string {
  const { step, tier, effort, agent } = routeStep({ task, complexity, codeTokens });
  if (tier === "none") return `${step} step, no model needed`;
  if (!agent) return `${step} step, small job, stay in the current chat`;
  return `${step} step, ${tier} model, ${effort} effort, subagent ${agent}`;
}

function formatCompiledPacket(
  task: string,
  items: CompiledItem[],
  usedTokens: number,
  tokenBudget: number,
  rawBaselineTokens: number,
  savingsPercent: number,
  metrics: GraphMetrics
): string {
  const header = [
    `# Compiled Context Packet`,
    `- Task: ${task}`,
    `- Budget: ${usedTokens}/${tokenBudget} tokens (whole files: ${rawBaselineTokens}, saved ${savingsPercent}%)`,
    `- Route: ${routeLine(task, metrics.complexityScore, rawBaselineTokens)}`,
    "",
    "",
  ].join("\n");

  return `${header}${items.map((i) => `${itemHeader(i)}\n${i.content}`).join("\n\n")}`;
}
