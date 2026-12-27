import type { CodeGraph } from "./graph.js";
import { blend, pagesIn, type Ranking } from "./rank.js";
import { routeStep } from "./stepRouter.js";
import { countTokens } from "./tokenizer.js";
import type {
  CompiledItem,
  CompileResult,
  GraphEdge,
  GraphMetrics,
  OtherPlace,
  ResolutionTier,
  SymbolNode,
} from "./types.js";

/** Pieces that score below this share of the best one are left out. */
export const DEFAULT_MIN_RELEVANCE_SCORE = 0.3;
export const DEFAULT_MAX_SYMBOLS = 24;
export const DEFAULT_MAX_PER_FILE = 8;

/** Links below this are guesses from a common name (`text`, `json`), not a call that was resolved. */
const CERTAIN_LINK = 0.95;
/** About what the line above a symbol costs. */
const HEADER_TOKENS = 32;
/** Shares of the budget: what the best match calls, one piece nobody named, and the list of other places. */
const CALLEE_SHARE = 0.4;
/** The same when the request names no function: the best match is then a guess, and so is what it calls. */
const GUESSED_CALLEE_SHARE = 0.15;
const PIECE_SHARE = 0.25;
const LIST_SHARE = 0.12;
/** Every piece already sent from a file makes the next one from it this much less likely. */
const SAME_FILE = 0.92;
/** A class up to this size is sent as it is, a longer one as an outline. */
const SMALL_CLASS = 300;
/** A symbol without a word of the request needs a link to the matches at least this strong. */
const MIN_LINK = 0.12;

export interface PackOptions {
  task: string;
  tokenBudget: number;
  ranking: Ranking;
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
  const pages = new Set(pagesIn(task));
  const named = sorted.filter(
    (s) =>
      focus.has(s.id.toLowerCase()) ||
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

/** The symbols inside `sym`, without those inside one of them. */
function membersOf(graph: CodeGraph, sym: SymbolNode): SymbolNode[] {
  if (sym.kind === "function" || sym.kind === "method") return [];
  const inside = (graph.files.get(sym.filePath)?.symbolIds ?? [])
    .map((id) => graph.nodes.get(id))
    .filter((s): s is SymbolNode => s !== undefined && s !== sym && contains(sym, s) && !contains(s, sym))
    .sort((a, b) => a.startLine - b.startLine || b.endLine - a.endLine);
  return inside.filter((s) => !inside.some((o) => o !== s && contains(o, s)));
}

/** Code as the file has it, so Claude sees that other files can use it. */
export function withExport(sym: SymbolNode, code: string): string {
  if (!sym.exportText) return code;
  const at = sym.docComment && code.startsWith(`${sym.docComment}\n`) ? sym.docComment.length + 1 : 0;
  // A shortened comment first: no safe place for the word.
  return /^\s*[/*]/.test(code.slice(at)) ? code : code.slice(0, at) + sym.exportText + code.slice(at);
}

const docLines = (s: SymbolNode): number => (s.docComment ? s.docComment.split("\n").length : 0);

/** A class with its fields, and of every method only the first line and where it is. */
function outline(sym: SymbolNode, members: SymbolNode[]): string {
  const lines = (sym.docComment ? sym.body.slice(sym.docComment.length + 1) : sym.body).split("\n");
  const out: string[] = [];
  let next = sym.startLine;
  for (const m of members) {
    if (m.startLine < next) continue; // on the same line as the one before
    out.push(...lines.slice(next - sym.startLine, Math.max(next, m.startLine - docLines(m)) - sym.startLine));
    const first = lines[m.startLine - sym.startLine] ?? "";
    if (m.endLine - m.startLine < 2) {
      out.push(...lines.slice(m.startLine - sym.startLine, m.endLine + 1 - sym.startLine));
    } else {
      const header = m.signature.split("\n").slice(docLines(m)).join(" ").replace(/\s+/g, " ").replace(/\s*\{ \/\* \.\.\. \*\/ \}$|:? \.\.\.$/, "");
      out.push(`${/^\s*/.exec(first)?.[0] ?? ""}${header.trim()} ... // ${m.startLine}-${m.endLine}`);
    }
    next = m.endLine + 1;
  }
  out.push(...lines.slice(next - sym.startLine));
  return out.filter((l, i) => l.trim() !== "" || (out[i - 1] ?? "").trim() !== "").join("\n");
}

export function packContext(
  graph: CodeGraph,
  options: PackOptions
): CompileResult {
  const { task, tokenBudget, ranking, compileTimeMs } = options;
  const minScore = options.minRelevanceScore ?? DEFAULT_MIN_RELEVANCE_SCORE;
  const maxSymbols = options.maxSymbols ?? DEFAULT_MAX_SYMBOLS;
  const maxPerFile = options.maxPerFile ?? DEFAULT_MAX_PER_FILE;
  const focusFiles = [...(options.focusFiles ?? []), ...(task.match(/[\w./\\-]+\.(?:[cm]?[jt]sx?|py|java|go|rs|cs|php|rb|kt|swift|c|h|cpp|hpp)\b/g) ?? [])].map((f) =>
    f.replace(/\\/g, "/").replace(/^\.\//, "").toLowerCase()
  );
  const isFocused = (file: string) => focusFiles.some((f) => file.toLowerCase() === f || file.toLowerCase().endsWith(`/${f}`));

  const scores = new Map<string, number>();
  let best = 0;
  for (const sym of graph.nodes.values()) {
    const s = blend(ranking.signals.get(sym.id)!) + (isFocused(sym.filePath) ? 0.5 : 0);
    scores.set(sym.id, s);
    if (s > best) best = s;
  }
  const scoreOf = (s: SymbolNode) => (best > 0 ? scores.get(s.id)! / best : 0);
  const sorted = Array.from(graph.nodes.values()).sort((a, b) => scores.get(b.id)! - scores.get(a.id)!);

  const excluded = new Set(options.excludeSymbols ?? []);
  const isExcluded = (s: SymbolNode) => excluded.has(s.id) || excluded.has(s.qualifiedName) || excluded.has(s.name);
  const named = namedSymbols(sorted, task, options.focusSymbols);
  // The function to start from: one the request names, or else the best match.
  const main = sorted.find((s) => named.has(s.id)) ?? (best > 0 ? sorted[0] : undefined);
  const callees = main ? calledBy(graph, main) : new Set<string>();
  const sure = main !== undefined && named.has(main.id);
  let calleeBudget = tokenBudget * (sure ? CALLEE_SHARE : GUESSED_CALLEE_SHARE);

  const items: CompiledItem[] = [];
  const selectedIds = new Set<string>();
  const touchedFiles = new Set<string>();
  const fileCounts = new Map<string, number>();
  // Headers are sent to the model too, so they count against the budget.
  let usedTokens = PACKET_HEADER_TOKENS + countTokens(task);
  const tierCounts = [0, 0, 0];
  // Room for the signature of each named symbol still to come: one long function may not push the
  // others the task names out of the packet.
  const waiting = new Map(sorted.filter((s) => named.has(s.id)).map((s) => [s.id, s.tokensSig + HEADER_TOKENS]));

  const send = (sym: SymbolNode, limit: number): boolean => {
    waiting.delete(sym.id);
    if (selectedIds.has(sym.id) || isExcluded(sym) || items.length >= maxSymbols) return false;
    // A method inside a class that is already included in full would be sent twice.
    if (items.some((it) => it.tier === 1 && !it.isSkeleton && contains(it, sym))) return false;
    const members = membersOf(graph, sym);
    const memberSent = items.some((it) => contains(sym, it));
    const kept = Array.from(waiting.values()).reduce((sum, tokens) => sum + tokens, 0);
    const left = tokenBudget - usedTokens - HEADER_TOKENS;
    const chosen =
      fitPiece(sym, members, memberSent, Math.min(limit, left - kept)) ?? (named.has(sym.id) || sym === main ? fitPiece(sym, members, memberSent, left) : null);
    if (!chosen) return false;
    const item: CompiledItem = {
      symbolId: sym.id,
      name: sym.qualifiedName,
      kind: sym.kind,
      filePath: sym.filePath,
      startLine: sym.startLine,
      endLine: sym.endLine,
      tier: chosen.tier,
      ...(chosen.isSkeleton ? { isSkeleton: true } : {}),
      ...(chosen.isOutline ? { isOutline: true } : {}),
      score: Number(scoreOf(sym).toFixed(3)),
      tokens: chosen.tokens + (sym.exportText ? 2 : 0),
      reason: whyChosen(graph, ranking, sym, { main, named, callees, items, focused: isFocused(sym.filePath) }),
      matched: ranking.matched.get(sym.id) ?? [],
      ...(named.has(sym.id) ? { named: true } : {}),
      content: withExport(sym, chosen.content),
    };
    items.push(item);
    selectedIds.add(sym.id);
    touchedFiles.add(sym.filePath);
    fileCounts.set(sym.filePath, (fileCounts.get(sym.filePath) ?? 0) + 1);
    usedTokens += item.tokens + countTokens(`${itemHeader(item)}\n\n`);
    tierCounts[chosen.tier - 1]++;
    return true;
  };

  // 1. Where to start, 2. everything else the request names, 3. what the first one calls.
  if (main) send(main, tokenBudget);
  for (const sym of sorted) if (named.has(sym.id)) send(sym, tokenBudget);
  for (const sym of sorted) {
    if (!callees.has(sym.id) || (!sure && scoreOf(sym) < minScore)) continue;
    const before = usedTokens;
    send(sym, Math.max(calleeBudget, sym.tokensSig));
    calleeBudget -= usedTokens - before;
  }

  // 4. The best of the rest, as long as it matches well enough.
  const list = tokenBudget * LIST_SHARE;
  const fits = (sym: SymbolNode) => {
    const s = ranking.signals.get(sym.id)!;
    return scoreOf(sym) >= minScore && (s.words > 0 || s.links >= MIN_LINK || isFocused(sym.filePath));
  };
  const rest = sorted.slice(0, 400).filter((s) => !selectedIds.has(s.id) && fits(s));
  while (rest.length > 0 && items.length < maxSymbols && usedTokens < tokenBudget - list) {
    let at = 0;
    let top = -1;
    rest.forEach((s, i) => {
      const value = scoreOf(s) * SAME_FILE ** (fileCounts.get(s.filePath) ?? 0);
      if (value > top) [at, top] = [i, value];
    });
    const [sym] = rest.splice(at, 1);
    if ((fileCounts.get(sym.filePath) ?? 0) >= maxPerFile && !isFocused(sym.filePath)) continue;
    send(sym, Math.min(tokenBudget * PIECE_SHARE, tokenBudget - list - usedTokens));
  }

  // 5. Where else to look: one short line per file instead of code that may not matter.
  const otherPlaces = listOtherPlaces(
    sorted.filter((s) => !selectedIds.has(s.id) && !isExcluded(s) && !items.some((it) => it.tier === 1 && contains(it, s))),
    ranking,
    scoreOf,
    tokenBudget - usedTokens
  );
  usedTokens += countTokens(formatOtherPlaces(otherPlaces));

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
    tier1Count: tierCounts[0],
    tier2Count: tierCounts[1],
    tier3Count: tierCounts[2],
    recommendedModelTier: complexityScore >= 0.55 ? "frontier" : "fast",
  };

  const formattedPacket = formatCompiledPacket(
    task,
    items,
    usedTokens,
    tokenBudget,
    rawBaselineTokens,
    savingsPercent,
    metrics,
    otherPlaces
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
    otherPlaces,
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
  item: Located & { name: string; tier: ResolutionTier; isSkeleton?: boolean; isOutline?: boolean; reason?: string }
): string {
  const label = item.isSkeleton ? "skeleton" : item.isOutline ? "outline" : TIER_LABELS[item.tier];
  return `// [${label}] ${item.filePath}:${item.startLine}-${item.endLine} ${item.name}${item.reason ? ` - ${item.reason}` : ""}`;
}

/** The most useful form of a symbol that fits: all of it, its outline or skeleton, or its first line. */
function fitPiece(
  sym: SymbolNode,
  members: SymbolNode[],
  memberSent: boolean,
  limit: number
): { tier: ResolutionTier; isSkeleton?: boolean; isOutline?: boolean; tokens: number; content: string } | null {
  if (members.length > 0 && (memberSent || sym.tokensFull > SMALL_CLASS)) {
    const content = outline(sym, members);
    const tokens = countTokens(content);
    if (tokens <= limit) return { tier: 2, isOutline: true, tokens, content };
  } else if (sym.tokensFull <= limit) {
    return { tier: 1, tokens: sym.tokensFull, content: sym.body };
  } else if (sym.tokensSkeleton > 0 && sym.tokensSkeleton <= limit && sym.tokensSkeleton < sym.tokensFull) {
    return { tier: 1, isSkeleton: true, tokens: sym.tokensSkeleton, content: sym.skeleton };
  }
  if (sym.tokensSig <= limit) return { tier: 2, tokens: sym.tokensSig, content: sym.signature };
  if (sym.tokensStub <= limit) return { tier: 3, tokens: sym.tokensStub, content: sym.typeStub };
  return null;
}

/** Says in a few words why a piece was picked. */
function whyChosen(
  graph: CodeGraph,
  ranking: Ranking,
  sym: SymbolNode,
  c: { main?: SymbolNode; named: Set<string>; callees: Set<string>; items: CompiledItem[]; focused: boolean }
): string {
  const words = ranking.matched.get(sym.id) ?? [];
  const matches = words.length > 0 ? `matches ${words.slice(0, 5).join(", ")}` : "";
  if (c.named.has(sym.id)) return "named in the request";
  if (sym === c.main) return `best match${matches ? `: ${matches.slice(8)}` : ""}`;
  if (c.callees.has(sym.id)) return `called by ${c.main!.qualifiedName}`;
  const s = ranking.signals.get(sym.id)!;
  if (words.length < 2 && s.links >= MIN_LINK) {
    const sent = new Map(c.items.map((i) => [i.symbolId, i.name]));
    const to = (graph.outgoing.get(sym.id) ?? []).find((e) => e.kind !== "git_cochange" && sent.has(e.to));
    const from = (graph.incoming.get(sym.id) ?? []).find((e) => e.kind !== "git_cochange" && sent.has(e.from));
    if (from) return `${from.kind === "references_type" ? "type used by" : "called by"} ${sent.get(from.from)}`;
    if (to) return `${to.kind === "references_type" ? "uses" : "calls"} ${sent.get(to.to)}`;
  }
  if (matches) return matches;
  if (c.focused) return "in a file the request names";
  return s.history > s.file ? "changed before by similar work" : "linked to the matches";
}

const MAX_PLACES = 10;
const NAMES_PER_PLACE = 5;

/** The best files that are not in the packet yet, or have more to look at, each with its likely functions. */
function listOtherPlaces(
  left: SymbolNode[],
  ranking: Ranking,
  scoreOf: (s: SymbolNode) => number,
  room: number
): OtherPlace[] {
  const byFile = new Map<string, SymbolNode[]>();
  for (const s of left) {
    const g = ranking.signals.get(s.id)!;
    if (scoreOf(s) < 0.2 || (g.words === 0 && g.links < MIN_LINK && g.history < 0.5)) continue;
    const own = byFile.get(s.filePath);
    if (own) {
      if (own.length < NAMES_PER_PLACE) own.push(s);
    } else if (byFile.size < MAX_PLACES) byFile.set(s.filePath, [s]);
  }
  const out: OtherPlace[] = [];
  for (const [filePath, symbols] of byFile) {
    const place = { filePath, symbols: symbols.map((s) => ({ symbolId: s.id, name: s.qualifiedName, line: s.startLine })) };
    if (countTokens(formatOtherPlaces([...out, place])) > room) break;
    out.push(place);
  }
  return out;
}

export function formatOtherPlaces(places: OtherPlace[]): string {
  if (places.length === 0) return "";
  return [
    "\n\n// Not sent, but may matter too (expand_symbols gets their code):",
    ...places.map((p) => `// ${p.filePath}: ${p.symbols.map((s) => `${s.name}:${s.line}`).join(", ")}`),
  ].join("\n");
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
  metrics: GraphMetrics,
  otherPlaces: OtherPlace[]
): string {
  const header = [
    `# Compiled Context Packet`,
    `- Task: ${task}`,
    `- Budget: ${usedTokens}/${tokenBudget} tokens (whole files: ${rawBaselineTokens}, saved ${savingsPercent}%)`,
    `- Route: ${routeLine(task, metrics.complexityScore, rawBaselineTokens)}`,
    "",
    "",
  ].join("\n");

  return `${header}${items.map((i) => `${itemHeader(i)}\n${i.content}`).join("\n\n")}${formatOtherPlaces(otherPlaces)}`;
}
