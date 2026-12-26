import type {
  ApiKeyRecord,
  CalibrationApiResponse,
  CompareApiResponse,
  CompileApiResponse,
  ExpandApiResponse,
  PresetTask,
  ProviderConfigResponse,
  ShadowCalibrationRecord,
  ShadowCalibrationSummary,
  SimulateRouteApiResponse,
  TelemetryApiResponse,
  TelemetryRun,
  WorkspacePlan,
  WorkspaceWithStats,
} from "./types";

export const PRESET_TASKS: PresetTask[] = [
  {
    id: "pagerank-packing",
    label: "PageRank & 3-Tier Packing",
    shortDesc: "Core graph ranking & budget allocator",
    task: "Optimize the personalized PageRank damping factor and 3-tier token budget packing in ContextCompiler so Tier 1 full bodies prioritize high-centrality callers.",
    tokenBudget: 3000,
    expectedTier: "fast",
  },
  {
    id: "mcp-tools",
    label: "MCP Server Tools",
    shortDesc: "compile_context & expand_symbol handlers",
    task: "Inspect the MCP server tool definitions for compile_context and expand_symbol and ensure structured JSON errors and schema validation.",
    tokenBudget: 1500,
    expectedTier: "fast",
  },
  {
    id: "ast-parser-imports",
    label: "How imports are read",
    shortDesc: "Tree-sitter grammar & cross-file edges",
    task: "Refactor the Tree-sitter AST parser import extraction and cross-file dependency graph builder across TypeScript, TSX, and Python modules to resolve re-exported type aliases.",
    tokenBudget: 6000,
    expectedTier: "frontier",
  },
];

const DEMO_NODES = [
  {
    id: "packages/compiler/src/compiler.ts::ContextCompiler.compile:42",
    name: "ContextCompiler.compile",
    kind: "method" as const,
    filePath: "packages/compiler/src/compiler.ts",
    startLine: 42,
    endLine: 118,
    tokensFull: 412,
    tokensSig: 54,
  },
  {
    id: "packages/compiler/src/ranker.ts::personalizedPageRank:14",
    name: "personalizedPageRank",
    kind: "function" as const,
    filePath: "packages/compiler/src/ranker.ts",
    startLine: 14,
    endLine: 86,
    tokensFull: 348,
    tokensSig: 46,
  },
  {
    id: "packages/compiler/src/packer.ts::packContextBudget:19",
    name: "packContextBudget",
    kind: "function" as const,
    filePath: "packages/compiler/src/packer.ts",
    startLine: 19,
    endLine: 94,
    tokensFull: 315,
    tokensSig: 42,
  },
  {
    id: "packages/compiler/src/graph.ts::DependencyGraph.buildEdges:61",
    name: "DependencyGraph.buildEdges",
    kind: "method" as const,
    filePath: "packages/compiler/src/graph.ts",
    startLine: 61,
    endLine: 132,
    tokensFull: 290,
    tokensSig: 38,
  },
  {
    id: "packages/compiler/src/git.ts::extractGitCochange:11",
    name: "extractGitCochange",
    kind: "function" as const,
    filePath: "packages/compiler/src/git.ts",
    startLine: 11,
    endLine: 68,
    tokensFull: 214,
    tokensSig: 34,
  },
  {
    id: "packages/compiler/src/parser.ts::AstParser.parseFile:28",
    name: "AstParser.parseFile",
    kind: "method" as const,
    filePath: "packages/compiler/src/parser.ts",
    startLine: 28,
    endLine: 112,
    tokensFull: 385,
    tokensSig: 48,
  },
  {
    id: "packages/compiler/src/tokenizer.ts::countTokens:8",
    name: "countTokens",
    kind: "function" as const,
    filePath: "packages/compiler/src/tokenizer.ts",
    startLine: 8,
    endLine: 27,
    tokensFull: 86,
    tokensSig: 24,
  },
  {
    id: "packages/compiler/src/types.ts::CompileResult:96",
    name: "CompileResult",
    kind: "interface" as const,
    filePath: "packages/compiler/src/types.ts",
    startLine: 96,
    endLine: 109,
    tokensFull: 94,
    tokensSig: 44,
  },
  {
    id: "packages/compiler/src/types.ts::CompiledItem:68",
    name: "CompiledItem",
    kind: "interface" as const,
    filePath: "packages/compiler/src/types.ts",
    startLine: 68,
    endLine: 80,
    tokensFull: 78,
    tokensSig: 36,
  },
  {
    id: "packages/compiler/src/types.ts::GraphMetrics:82",
    name: "GraphMetrics",
    kind: "interface" as const,
    filePath: "packages/compiler/src/types.ts",
    startLine: 82,
    endLine: 94,
    tokensFull: 82,
    tokensSig: 38,
  },
  {
    id: "packages/mcp-server/src/index.ts::registerCompileTool:34",
    name: "registerCompileTool",
    kind: "function" as const,
    filePath: "packages/mcp-server/src/index.ts",
    startLine: 34,
    endLine: 89,
    tokensFull: 245,
    tokensSig: 39,
  },
  {
    id: "packages/mcp-server/src/index.ts::registerExpandTool:91",
    name: "registerExpandTool",
    kind: "function" as const,
    filePath: "packages/mcp-server/src/index.ts",
    startLine: 91,
    endLine: 138,
    tokensFull: 196,
    tokensSig: 35,
  },
];

const DEMO_EDGES = [
  {
    from: "packages/compiler/src/compiler.ts::ContextCompiler.compile:42",
    to: "packages/compiler/src/ranker.ts::personalizedPageRank:14",
    kind: "calls" as const,
    weight: 0.94,
  },
  {
    from: "packages/compiler/src/compiler.ts::ContextCompiler.compile:42",
    to: "packages/compiler/src/packer.ts::packContextBudget:19",
    kind: "calls" as const,
    weight: 0.92,
  },
  {
    from: "packages/compiler/src/compiler.ts::ContextCompiler.compile:42",
    to: "packages/compiler/src/graph.ts::DependencyGraph.buildEdges:61",
    kind: "calls" as const,
    weight: 0.85,
  },
  {
    from: "packages/compiler/src/graph.ts::DependencyGraph.buildEdges:61",
    to: "packages/compiler/src/parser.ts::AstParser.parseFile:28",
    kind: "calls" as const,
    weight: 0.88,
  },
  {
    from: "packages/compiler/src/graph.ts::DependencyGraph.buildEdges:61",
    to: "packages/compiler/src/git.ts::extractGitCochange:11",
    kind: "git_cochange" as const,
    weight: 0.72,
  },
  {
    from: "packages/compiler/src/packer.ts::packContextBudget:19",
    to: "packages/compiler/src/tokenizer.ts::countTokens:8",
    kind: "calls" as const,
    weight: 0.81,
  },
  {
    from: "packages/compiler/src/compiler.ts::ContextCompiler.compile:42",
    to: "packages/compiler/src/types.ts::CompileResult:96",
    kind: "references_type" as const,
    weight: 0.78,
  },
  {
    from: "packages/compiler/src/packer.ts::packContextBudget:19",
    to: "packages/compiler/src/types.ts::CompiledItem:68",
    kind: "references_type" as const,
    weight: 0.76,
  },
  {
    from: "packages/compiler/src/ranker.ts::personalizedPageRank:14",
    to: "packages/compiler/src/types.ts::GraphMetrics:82",
    kind: "references_type" as const,
    weight: 0.69,
  },
  {
    from: "packages/compiler/src/ranker.ts::personalizedPageRank:14",
    to: "packages/compiler/src/packer.ts::packContextBudget:19",
    kind: "git_cochange" as const,
    weight: 0.66,
  },
  {
    from: "packages/mcp-server/src/index.ts::registerCompileTool:34",
    to: "packages/compiler/src/compiler.ts::ContextCompiler.compile:42",
    kind: "imports" as const,
    weight: 0.74,
  },
  {
    from: "packages/mcp-server/src/index.ts::registerExpandTool:91",
    to: "packages/compiler/src/compiler.ts::ContextCompiler.compile:42",
    kind: "imports" as const,
    weight: 0.58,
  },
];

const DEMO_FULL_BODIES: Record<string, string> = {
  "packages/compiler/src/compiler.ts::ContextCompiler.compile:42": `export class ContextCompiler {
  async compile(req: CompileRequest): Promise<CompileResult> {
    const start = performance.now();
    await this.ensureIndexed();
    const seeds = this.extractTaskSeeds(req.task, req.focusFiles, req.focusSymbols);
    const scores = personalizedPageRank(this.graph, seeds, { damping: 0.85, iterations: 24 });
    const budget = req.tokenBudget ?? 2500;
    const packed = packContextBudget(this.graph, scores, budget);
    const metrics = this.computeGraphMetrics(packed.items, scores);
    return {
      task: req.task,
      tokenBudget: budget,
      usedTokens: packed.usedTokens,
      rawBaselineTokens: packed.rawBaselineTokens,
      tokensSaved: packed.rawBaselineTokens - packed.usedTokens,
      savingsPercent: Number((((packed.rawBaselineTokens - packed.usedTokens) / packed.rawBaselineTokens) * 100).toFixed(1)),
      compileTimeMs: Math.round(performance.now() - start),
      items: packed.items,
      formattedPacket: packed.formattedPacket,
      metrics,
      activeEdges: packed.activeEdges,
    };
  }
}`,
  "packages/compiler/src/ranker.ts::personalizedPageRank:14": `export function personalizedPageRank(
  graph: DependencyGraph,
  seedWeights: Map<string, number>,
  options: { damping?: number; iterations?: number } = {}
): Map<string, number> {
  const damping = options.damping ?? 0.85;
  const iterations = options.iterations ?? 24;
  const scores = new Map<string, number>(seedWeights);

  for (let step = 0; step < iterations; step++) {
    const next = new Map<string, number>();
    for (const [nodeId, seed] of seedWeights) {
      next.set(nodeId, (1 - damping) * seed);
    }
    for (const edge of graph.edges) {
      const srcScore = scores.get(edge.from) ?? 0;
      const contrib = damping * srcScore * edge.weight;
      next.set(edge.to, (next.get(edge.to) ?? 0) + contrib);
    }
    scores.clear();
    next.forEach((v, k) => scores.set(k, v));
  }
  return normalizeScores(scores);
}`,
  "packages/compiler/src/packer.ts::packContextBudget:19": `export function packContextBudget(
  graph: DependencyGraph,
  scores: Map<string, number>,
  tokenBudget: number
): PackedContext {
  const ranked = [...graph.nodes.values()].sort(
    (a, b) => (scores.get(b.id) ?? 0) - (scores.get(a.id) ?? 0)
  );
  const items: CompiledItem[] = [];
  let usedTokens = 0;

  for (const sym of ranked) {
    const score = scores.get(sym.id) ?? 0;
    if (score >= 0.62 && usedTokens + sym.tokensFull <= tokenBudget * 0.72) {
      items.push(toCompiledItem(sym, 1, score, sym.tokensFull, sym.body, "High PageRank seed / direct caller"));
      usedTokens += sym.tokensFull;
    } else if (score >= 0.30 && usedTokens + sym.tokensSig <= tokenBudget * 0.92) {
      items.push(toCompiledItem(sym, 2, score, sym.tokensSig, sym.signature, "1-hop dependency signature"));
      usedTokens += sym.tokensSig;
    } else if (usedTokens + sym.tokensStub <= tokenBudget) {
      items.push(toCompiledItem(sym, 3, score, sym.tokensStub, sym.typeStub, "Type contract & boundary stub"));
      usedTokens += sym.tokensStub;
    }
  }
  return finalizePacket(items, usedTokens, graph);
}`,
  "packages/compiler/src/graph.ts::DependencyGraph.buildEdges:61": `buildEdges(files: FileInfo[], cochange: CochangeEdge[]): GraphEdge[] {
  const edges: GraphEdge[] = [];
  for (const sym of this.symbols.values()) {
    for (const ref of sym.referencedNames) {
      const targets = this.nameIndex.get(ref) ?? [];
      for (const target of targets) {
        if (target.id === sym.id) continue;
        edges.push({
          from: sym.id,
          to: target.id,
          kind: target.kind === "interface" || target.kind === "type" ? "references_type" : "calls",
          weight: target.filePath === sym.filePath ? 0.9 : 0.78,
        });
      }
    }
  }
  return mergeCochangeWeights(edges, cochange);
}`,
  "packages/compiler/src/git.ts::extractGitCochange:11": `export function extractGitCochange(repoRoot: string, maxCommits = 120): CochangeEdge[] {
  const log = execFileSync("git", ["log", \`-n\${maxCommits}\`, "--name-only", "--pretty=format:---"], {
    cwd: repoRoot,
    encoding: "utf8",
  });
  return computePairwiseLift(parseCommitFileSets(log));
}`,
  "packages/compiler/src/parser.ts::AstParser.parseFile:28": `async parseFile(filePath: string, source: string): Promise<SymbolNode[]> {
  const lang = detectLanguage(filePath);
  const parser = await this.getParser(lang);
  const tree = parser.parse(source);
  return this.extractSymbols(tree.rootNode, filePath, source, lang);
}`,
  "packages/compiler/src/tokenizer.ts::countTokens:8": `export function countTokens(text: string): number {
  return encoder.encode(text).length;
}`,
  "packages/compiler/src/types.ts::CompileResult:96": `export interface CompileResult {
  task: string;
  tokenBudget: number;
  usedTokens: number;
  rawBaselineTokens: number;
  tokensSaved: number;
  savingsPercent: number;
  compileTimeMs: number;
  items: CompiledItem[];
  formattedPacket: string;
  metrics: GraphMetrics;
  activeEdges: GraphEdge[];
}`,
  "packages/compiler/src/types.ts::CompiledItem:68": `export interface CompiledItem {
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
  content: string;
}`,
  "packages/compiler/src/types.ts::GraphMetrics:82": `export interface GraphMetrics {
  complexityScore: number;
  totalIndexedFiles: number;
  totalIndexedSymbols: number;
  totalEdges: number;
  selectedSymbols: number;
  crossFileHops: number;
  tier1Count: number;
  tier2Count: number;
  tier3Count: number;
  recommendedModelTier: "fast" | "frontier";
}`,
};

export function createDemoCompileResponse(
  task: string,
  tokenBudget = 2500
): CompileApiResponse {
  const lower = task.toLowerCase();
  const isComplex =
    lower.includes("refactor") ||
    lower.includes("cross-file") ||
    lower.includes("architecture") ||
    tokenBudget >= 3800;

  const complexityScore = isComplex ? 0.74 : 0.34;
  const selectedTier = isComplex ? "frontier" : "fast";
  const selectedModel = isComplex ? "gemini-2.5-pro" : "gemini-2.5-flash";

  const items = [
    {
      symbolId: DEMO_NODES[0].id,
      name: DEMO_NODES[0].name,
      kind: DEMO_NODES[0].kind,
      filePath: DEMO_NODES[0].filePath,
      startLine: DEMO_NODES[0].startLine,
      endLine: DEMO_NODES[0].endLine,
      tier: 1 as const,
      score: 0.96,
      tokens: 412,
      reason: "Primary task match + highest Personalized PageRank authority",
      content: DEMO_FULL_BODIES[DEMO_NODES[0].id],
    },
    {
      symbolId: DEMO_NODES[1].id,
      name: DEMO_NODES[1].name,
      kind: DEMO_NODES[1].kind,
      filePath: DEMO_NODES[1].filePath,
      startLine: DEMO_NODES[1].startLine,
      endLine: DEMO_NODES[1].endLine,
      tier: 1 as const,
      score: 0.89,
      tokens: 348,
      reason: "Direct call edge from ContextCompiler.compile + keyword match",
      content: DEMO_FULL_BODIES[DEMO_NODES[1].id],
    },
    {
      symbolId: DEMO_NODES[2].id,
      name: DEMO_NODES[2].name,
      kind: DEMO_NODES[2].kind,
      filePath: DEMO_NODES[2].filePath,
      startLine: DEMO_NODES[2].startLine,
      endLine: DEMO_NODES[2].endLine,
      tier: 1 as const,
      score: 0.84,
      tokens: 315,
      reason: "Core 3-tier token budget allocator (git co-change cluster)",
      content: DEMO_FULL_BODIES[DEMO_NODES[2].id],
    },
    {
      symbolId: DEMO_NODES[3].id,
      name: DEMO_NODES[3].name,
      kind: DEMO_NODES[3].kind,
      filePath: DEMO_NODES[3].filePath,
      startLine: DEMO_NODES[3].startLine,
      endLine: DEMO_NODES[3].endLine,
      tier: 2 as const,
      score: 0.58,
      tokens: 38,
      reason: "1-hop callee — packed as signature to preserve token budget",
      content: `buildEdges(files: FileInfo[], cochange: CochangeEdge[]): GraphEdge[]; // body elided`,
    },
    {
      symbolId: DEMO_NODES[4].id,
      name: DEMO_NODES[4].name,
      kind: DEMO_NODES[4].kind,
      filePath: DEMO_NODES[4].filePath,
      startLine: DEMO_NODES[4].startLine,
      endLine: DEMO_NODES[4].endLine,
      tier: 2 as const,
      score: 0.49,
      tokens: 34,
      reason: "Git co-change signal provider — signature only",
      content: `export function extractGitCochange(repoRoot: string, maxCommits?: number): CochangeEdge[];`,
    },
    {
      symbolId: DEMO_NODES[5].id,
      name: DEMO_NODES[5].name,
      kind: DEMO_NODES[5].kind,
      filePath: DEMO_NODES[5].filePath,
      startLine: DEMO_NODES[5].startLine,
      endLine: DEMO_NODES[5].endLine,
      tier: 2 as const,
      score: 0.44,
      tokens: 48,
      reason: "AST extractor upstream of DependencyGraph — signature only",
      content: `async parseFile(filePath: string, source: string): Promise<SymbolNode[]>;`,
    },
    {
      symbolId: DEMO_NODES[6].id,
      name: DEMO_NODES[6].name,
      kind: DEMO_NODES[6].kind,
      filePath: DEMO_NODES[6].filePath,
      startLine: DEMO_NODES[6].startLine,
      endLine: DEMO_NODES[6].endLine,
      tier: 2 as const,
      score: 0.41,
      tokens: 24,
      reason: "Tokenizer utility called by packContextBudget",
      content: `export function countTokens(text: string): number;`,
    },
    {
      symbolId: DEMO_NODES[7].id,
      name: DEMO_NODES[7].name,
      kind: DEMO_NODES[7].kind,
      filePath: DEMO_NODES[7].filePath,
      startLine: DEMO_NODES[7].startLine,
      endLine: DEMO_NODES[7].endLine,
      tier: 3 as const,
      score: 0.28,
      tokens: 34,
      reason: "Referenced output contract — minimal Type Stub",
      content: `interface CompileResult { usedTokens: number; rawBaselineTokens: number; items: CompiledItem[]; metrics: GraphMetrics; }`,
    },
    {
      symbolId: DEMO_NODES[8].id,
      name: DEMO_NODES[8].name,
      kind: DEMO_NODES[8].kind,
      filePath: DEMO_NODES[8].filePath,
      startLine: DEMO_NODES[8].startLine,
      endLine: DEMO_NODES[8].endLine,
      tier: 3 as const,
      score: 0.24,
      tokens: 26,
      reason: "Item contract referenced by packer — minimal Type Stub",
      content: `interface CompiledItem { symbolId: string; tier: 1 | 2 | 3; score: number; tokens: number; content: string; }`,
    },
    {
      symbolId: DEMO_NODES[9].id,
      name: DEMO_NODES[9].name,
      kind: DEMO_NODES[9].kind,
      filePath: DEMO_NODES[9].filePath,
      startLine: DEMO_NODES[9].startLine,
      endLine: DEMO_NODES[9].endLine,
      tier: 3 as const,
      score: 0.21,
      tokens: 28,
      reason: "Complexity telemetry contract — minimal Type Stub",
      content: `interface GraphMetrics { complexityScore: number; crossFileHops: number; recommendedModelTier: "fast" | "frontier"; }`,
    },
  ];

  const usedTokens = items.reduce((acc, i) => acc + i.tokens, 0);
  const rawBaselineTokens = 7420;
  const tokensSaved = rawBaselineTokens - usedTokens;
  const savingsPercent = Number(((tokensSaved / rawBaselineTokens) * 100).toFixed(1));

  const formattedPacket = [
    `# CTX//COMPILE PACKET | Budget: ${tokenBudget} | Used: ${usedTokens} tok (${savingsPercent}% saved vs ${rawBaselineTokens} raw)`,
    `# Task: ${task}`,
    "",
    ...items.map(
      (it) =>
        `## [T${it.tier}] ${it.filePath}:${it.startLine}-${it.endLine} (${it.name} | score=${it.score.toFixed(2)} | ${it.tokens} tok)\n\`\`\`ts\n${it.content}\n\`\`\``
    ),
  ].join("\n\n");

  const estimatedCostRawUsd = (rawBaselineTokens / 1_000_000) * 2.5 + (600 / 1_000_000) * 10.0;
  const estimatedCostCompiledUsd = isComplex
    ? (usedTokens / 1_000_000) * 2.5 + (600 / 1_000_000) * 10.0
    : (usedTokens / 1_000_000) * 0.15 + (600 / 1_000_000) * 0.6;

  return {
    compile: {
      task,
      tokenBudget,
      usedTokens,
      rawBaselineTokens,
      tokensSaved,
      savingsPercent,
      compileTimeMs: 38,
      items,
      formattedPacket,
      metrics: {
        complexityScore,
        totalIndexedFiles: 14,
        totalIndexedSymbols: 68,
        totalEdges: 142,
        selectedSymbols: items.length,
        crossFileHops: isComplex ? 5 : 2,
        tier1Count: 3,
        tier2Count: 4,
        tier3Count: 3,
        recommendedModelTier: selectedTier,
      },
      activeEdges: DEMO_EDGES.slice(0, 10),
    },
    graph: {
      nodes: DEMO_NODES,
      edges: DEMO_EDGES,
    },
    routingDecision: {
      selectedTier,
      selectedModel,
      complexityScore,
      reasons: isComplex
        ? [
            "Graph complexityScore (0.74) exceeds fast-tier threshold (0.55)",
            "Cross-file refactor spans 5 dependency hops across AST + Graph modules",
            "High architectural impact detected in task prompt",
          ]
        : [
            "Graph complexityScore (0.34) sits safely below frontier threshold (0.55)",
            "Compact 3-symbol Tier 1 focal cluster with 2 cross-file hops",
            "Tree-sitter syntax gate enabled as automatic escalation safety net",
          ],
      estimatedCostRawUsd,
      estimatedCostCompiledUsd,
      estimatedSavingsPercent: Number(
        (((estimatedCostRawUsd - estimatedCostCompiledUsd) / estimatedCostRawUsd) * 100).toFixed(1)
      ),
    },
  };
}

export function createDemoSimulateResponse(
  task: string,
  tokenBudget = 2500,
  forceSyntaxFailure = false
): SimulateRouteApiResponse {
  const base = createDemoCompileResponse(task, tokenBudget);
  const initialTier = base.routingDecision.selectedTier;
  const escalated = forceSyntaxFailure && initialTier === "fast";
  const finalTier = escalated ? "frontier" : initialTier;
  const initialModel = base.routingDecision.selectedModel;
  const finalModel = finalTier === "frontier" ? "gemini-2.5-pro" : "gemini-2.5-flash";

  const brokenPreview = `\`\`\`ts
export function packContextBudget(graph: DependencyGraph, scores: Map<string, number>, budget: number {
  const items = [...graph.nodes.values()].filter((n) => scores.get(n.id) > 0.5;
  return { items, usedTokens: items.reduce((a, b) => a + b.tokensFull, 0 };
}
\`\`\``;

  const cleanOutput = `### Compiled Patch Plan (${finalModel})
Based on the 3-tier AST packet (\`${base.compile.usedTokens}\` tokens vs \`${base.compile.rawBaselineTokens}\` raw baseline), here is the verified TypeScript implementation:

\`\`\`ts
export function packContextBudget(
  graph: DependencyGraph,
  scores: Map<string, number>,
  tokenBudget: number
): PackedContext {
  const ranked = [...graph.nodes.values()].sort(
    (a, b) => (scores.get(b.id) ?? 0) - (scores.get(a.id) ?? 0)
  );
  const items: CompiledItem[] = [];
  let usedTokens = 0;

  for (const sym of ranked) {
    const score = scores.get(sym.id) ?? 0;
    if (score >= 0.6 && usedTokens + sym.tokensFull <= tokenBudget * 0.75) {
      items.push(toCompiledItem(sym, 1, score, sym.tokensFull, sym.body, "Core PageRank focus"));
      usedTokens += sym.tokensFull;
    } else if (usedTokens + sym.tokensSig <= tokenBudget) {
      items.push(toCompiledItem(sym, 2, score, sym.tokensSig, sym.signature, "1-hop signature"));
      usedTokens += sym.tokensSig;
    }
  }
  return finalizePacket(items, usedTokens, graph);
}
\`\`\``;

  const run: TelemetryRun = {
    id: `demo-${Date.now()}`,
    timestamp: new Date().toISOString(),
    task,
    rawTokens: base.compile.rawBaselineTokens,
    compiledTokens: base.compile.usedTokens,
    tokensSaved: base.compile.tokensSaved,
    savingsPercent: base.compile.savingsPercent,
    initialTier,
    finalTier,
    initialModel,
    finalModel,
    escalated,
    escalationReason: escalated
      ? "Tree-sitter syntax gate detected unclosed parameter list & missing ')' in TypeScript block #1"
      : null,
    complexityScore: base.compile.metrics.complexityScore,
    compileTimeMs: base.compile.compileTimeMs,
    latencyMs: escalated ? 642 : 218,
    estimatedRawCostUsd: base.routingDecision.estimatedCostRawUsd,
    estimatedActualCostUsd: escalated
      ? base.routingDecision.estimatedCostCompiledUsd * 4.2
      : base.routingDecision.estimatedCostCompiledUsd,
    syntaxGatePassed: !escalated,
  };

  return {
    ...base,
    execution: {
      initialTier,
      finalTier,
      initialModel,
      finalModel,
      escalated,
      escalationReason: run.escalationReason,
      syntaxGate: escalated
        ? {
            passed: false,
            errors: [
              "Block #1 (ts): Syntax error at line 1 — missing closing ')' before '{'",
              "Block #1 (ts): Unexpected ';' at line 2 inside filter callback",
              "Block #1 (ts): Unclosed reduce() call expression at line 3",
            ],
            checkedBlocks: 1,
            confidence: 0.14,
          }
        : {
            passed: true,
            errors: [],
            checkedBlocks: 1,
            confidence: 0.99,
          },
      fastOutputPreview: escalated ? brokenPreview : null,
      finalOutput: cleanOutput,
      latencyMs: run.latencyMs ?? 218,
      run,
    },
  };
}

export function createDemoExpandResponse(symbolId: string): ExpandApiResponse {
  const node = DEMO_NODES.find((n) => n.id === symbolId) ?? DEMO_NODES[0];
  return {
    symbol: {
      id: node.id,
      name: node.name,
      qualifiedName: node.name,
      kind: node.kind,
      filePath: node.filePath,
      startLine: node.startLine,
      endLine: node.endLine,
      body:
        DEMO_FULL_BODIES[node.id] ??
        `// Full source expanded for ${node.name}\nexport function ${node.name}() {\n  // ...\n}`,
      tokensFull: node.tokensFull,
    },
  };
}

export const INITIAL_DEMO_CONFIG: ProviderConfigResponse = {
  provider: "gemini",
  baseUrl: "https://generativelanguage.googleapis.com/v1beta/openai",
  fastModel: "gemini-2.5-flash",
  frontierModel: "gemini-2.5-pro",
  hasApiKey: false,
  maskedApiKey: null,
  liveModeReady: false,
  presets: {
    gemini: {
      label: "Google Gemini",
      baseUrl: "https://generativelanguage.googleapis.com/v1beta/openai",
      fastModel: "gemini-2.5-flash",
      frontierModel: "gemini-2.5-pro",
      requiresApiKey: true,
    },
    openai: {
      label: "OpenAI",
      baseUrl: "https://api.openai.com/v1",
      fastModel: "gpt-4o-mini",
      frontierModel: "gpt-4o",
      requiresApiKey: true,
    },
    groq: {
      label: "Groq",
      baseUrl: "https://api.groq.com/openai/v1",
      fastModel: "llama-3.1-8b-instant",
      frontierModel: "llama-3.3-70b-versatile",
      requiresApiKey: true,
    },
    ollama: {
      label: "Local Ollama",
      baseUrl: "http://localhost:11434/v1",
      fastModel: "qwen2.5-coder:7b",
      frontierModel: "qwen2.5-coder:14b",
      requiresApiKey: false,
    },
    custom: {
      label: "Custom OpenAI-Compatible",
      baseUrl: "http://localhost:8000/v1",
      fastModel: "default-fast",
      frontierModel: "default-frontier",
      requiresApiKey: false,
    },
  },
};

export function createDemoCompareResponse(
  task: string,
  tokenBudget = 2500,
  forceSyntaxFailure = false,
  repoPath = ""
): CompareApiResponse {
  const sim = createDemoSimulateResponse(task, tokenBudget, forceSyntaxFailure);
  const { compile, routingDecision, execution } = sim;

  const uniqueFiles = new Set(compile.items.map((i) => i.filePath)).size;
  const baselineInputTokens = compile.rawBaselineTokens;
  const baselineOutputTokens = 440;
  const baselineLatencyMs = 1480;
  const baselineCostUsd =
    (baselineInputTokens / 1_000_000) * 2.5 + (baselineOutputTokens / 1_000_000) * 10.0;

  const compiledInputTokens = compile.usedTokens;
  const compiledOutputTokens = 390;
  const compiledLatencyMs = execution.escalated ? 680 : 285;
  const compiledCostUsd = execution.escalated
    ? (compiledInputTokens / 1_000_000) * 0.15 +
      (160 / 1_000_000) * 0.6 +
      (compiledInputTokens / 1_000_000) * 2.5 +
      (compiledOutputTokens / 1_000_000) * 10.0
    : execution.finalTier === "frontier"
    ? (compiledInputTokens / 1_000_000) * 2.5 + (compiledOutputTokens / 1_000_000) * 10.0
    : (compiledInputTokens / 1_000_000) * 0.15 + (compiledOutputTokens / 1_000_000) * 0.6;

  const tokensSaved = Math.max(0, baselineInputTokens - compiledInputTokens);
  const tokenSavingsPercent =
    baselineInputTokens > 0
      ? Number(((tokensSaved / baselineInputTokens) * 100).toFixed(1))
      : 0;
  const costSavedUsd = Math.max(0, baselineCostUsd - compiledCostUsd);
  const costSavingsPercent =
    baselineCostUsd > 0
      ? Number(((costSavedUsd / baselineCostUsd) * 100).toFixed(1))
      : 0;
  const speedupRatio = Number(
    (baselineLatencyMs / Math.max(1, compiledLatencyMs)).toFixed(2)
  );

  return {
    task,
    repoPath: repoPath || "demo-workspace",
    mode: "simulation",
    baseline: {
      model: "gemini-2.5-pro",
      tier: "frontier",
      inputTokens: baselineInputTokens,
      outputTokens: baselineOutputTokens,
      latencyMs: baselineLatencyMs,
      estimatedCostUsd: baselineCostUsd,
      filesRead: Math.max(3, uniqueFiles + 2),
      output: `### Standard Frontier Response (Full-File Dump)\nRead ${Math.max(
        3,
        uniqueFiles + 2
      )} entire source files (${baselineInputTokens.toLocaleString()} raw input tokens) on \`gemini-2.5-pro\`.\n\n\`\`\`ts\n// Suggested patch after scanning full raw files\nexport function applyTaskUpdate(input: CompileRequest) {\n  return ContextCompiler.runWithFullContext(input);\n}\n\`\`\``,
    },
    compiled: {
      model: execution.finalModel,
      initialTier: execution.initialTier,
      finalTier: execution.finalTier,
      escalated: execution.escalated,
      escalationReason: execution.escalationReason ?? null,
      inputTokens: compiledInputTokens,
      outputTokens: compiledOutputTokens,
      compileTimeMs: compile.compileTimeMs,
      latencyMs: compiledLatencyMs,
      estimatedCostUsd: compiledCostUsd,
      syntaxGatePassed: execution.escalated ? true : execution.syntaxGate.passed,
      symbolsSelected: compile.items.length,
      output: execution.finalOutput,
    },
    delta: {
      tokensSaved,
      tokenSavingsPercent,
      costSavedUsd,
      costSavingsPercent,
      speedupRatio,
    },
    compile,
    routingDecision,
  };
}

export const PLAN_TOKEN_LIMITS: Record<WorkspacePlan, number> = {
  free: 500_000,
  pro: 5_000_000,
  team: 25_000_000,
};

export const INITIAL_DEMO_WORKSPACES: WorkspaceWithStats[] = [
  {
    id: "ws_default",
    name: "Personal Workspace",
    slug: "personal",
    plan: "pro",
    monthlyTokenLimit: 5_000_000,
    createdAt: new Date(Date.now() - 1000 * 60 * 60 * 24 * 14).toISOString(),
    totalRequests: 6,
    totalCompiledTokens: 9640,
    totalTokensSaved: 37200,
    estimatedMoneySavedUsd: 0.1285,
    activeKeyCount: 1,
  },
];

export const INITIAL_DEMO_KEYS: Record<string, ApiKeyRecord[]> = {
  ws_default: [
    {
      id: "key_demo_1",
      workspaceId: "ws_default",
      name: "Local Cursor Proxy",
      keyPrefix: "ctx_live_7f4a",
      scopes: ["compile", "route"],
      createdAt: new Date(Date.now() - 1000 * 60 * 60 * 24 * 3).toISOString(),
      lastUsedAt: new Date(Date.now() - 1000 * 60 * 12).toISOString(),
      revokedAt: null,
    },
  ],
};

export function summarizeDemoCalibrations(
  records: ShadowCalibrationRecord[],
  autoPromoteThreshold = 0.9
): ShadowCalibrationSummary {
  const totalCalibrations = records.length;
  if (totalCalibrations === 0) {
    return {
      totalCalibrations: 0,
      avgParityPercent: 0,
      passedThresholdCount: 0,
      passRatePercent: 0,
      avgCostSavingsPercent: 0,
      autoPromoteReady: false,
      verifiedBadgeText:
        "No calibrations yet — run a shadow calibration to verify Fast-tier parity",
    };
  }

  const avgParityPercent = Number(
    (
      (records.reduce((acc, r) => acc + r.overallParity, 0) / totalCalibrations) *
      100
    ).toFixed(1)
  );
  const passedThresholdCount = records.filter(
    (r) => r.overallParity >= autoPromoteThreshold
  ).length;
  const passRatePercent = Number(
    ((passedThresholdCount / totalCalibrations) * 100).toFixed(1)
  );
  const avgCostSavingsPercent = Number(
    (
      records.reduce((acc, r) => acc + r.costSavingsPercent, 0) / totalCalibrations
    ).toFixed(1)
  );
  const autoPromoteReady =
    totalCalibrations >= 3 && avgParityPercent >= autoPromoteThreshold * 100;

  return {
    totalCalibrations,
    avgParityPercent,
    passedThresholdCount,
    passRatePercent,
    avgCostSavingsPercent,
    autoPromoteReady,
    verifiedBadgeText: `${avgParityPercent.toFixed(1)}% Parity at ${avgCostSavingsPercent.toFixed(
      1
    )}% Lower Cost (${totalCalibrations} ${
      totalCalibrations === 1 ? "sample" : "samples"
    })`,
  };
}

const DEMO_CALIBRATION_RECORDS: ShadowCalibrationRecord[] = [
  {
    id: "cal_demo_3",
    workspaceId: "ws_default",
    runId: "run-106",
    timestamp: new Date(Date.now() - 1000 * 60 * 4).toISOString(),
    task: "Optimize PageRank damping factor and 3-tier token packing",
    language: "typescript",
    fastModel: "gemini-2.5-flash",
    frontierModel: "gemini-2.5-pro",
    compiledTokens: 1307,
    astParity: 1.0,
    structuralParity: 0.91,
    overallParity: 0.96,
    passedThreshold: true,
    fastCostUsd: 0.00056,
    frontierCostUsd: 0.00827,
    costSavingsPercent: 93.2,
    notes: "AST clean on both models; high symbol/API overlap",
  },
  {
    id: "cal_demo_2",
    workspaceId: "ws_default",
    runId: "run-103",
    timestamp: new Date(Date.now() - 1000 * 60 * 21).toISOString(),
    task: "Add structured Zod validation to MCP expand_symbol tool",
    language: "typescript",
    fastModel: "gemini-2.5-flash",
    frontierModel: "gemini-2.5-pro",
    compiledTokens: 1280,
    astParity: 1.0,
    structuralParity: 0.87,
    overallParity: 0.942,
    passedThreshold: true,
    fastCostUsd: 0.00054,
    frontierCostUsd: 0.0081,
    costSavingsPercent: 93.3,
    notes: "Matched exported schema & error paths cleanly",
  },
  {
    id: "cal_demo_1",
    workspaceId: "ws_default",
    runId: "run-102",
    timestamp: new Date(Date.now() - 1000 * 60 * 39).toISOString(),
    task: "Fix git co-change pairwise lift normalization",
    language: "typescript",
    fastModel: "gemini-2.5-flash",
    frontierModel: "gemini-2.5-pro",
    compiledTokens: 1410,
    astParity: 1.0,
    structuralParity: 0.85,
    overallParity: 0.933,
    passedThreshold: true,
    fastCostUsd: 0.0006,
    frontierCostUsd: 0.0086,
    costSavingsPercent: 93.0,
    notes: "Zero Tree-sitter errors; equivalent edge weighting logic",
  },
];

export const INITIAL_DEMO_CALIBRATION: CalibrationApiResponse = {
  workspaceId: "ws_default",
  config: {
    shadowSampleRate: 0.1,
    autoPromoteThreshold: 0.9,
  },
  summary: summarizeDemoCalibrations(DEMO_CALIBRATION_RECORDS, 0.9),
  recentCalibrations: DEMO_CALIBRATION_RECORDS,
};

export function createDemoShadowCalibration(
  task: string,
  compiledTokens: number,
  workspaceId: string,
  autoPromoteThreshold = 0.9
): ShadowCalibrationRecord {
  const astParity = 1.0;
  const structuralParity = Number((0.86 + (task.length % 9) * 0.012).toFixed(3));
  const overallParity = Number((0.55 * astParity + 0.45 * structuralParity).toFixed(3));
  const fastCostUsd = (compiledTokens / 1_000_000) * 0.15 + (420 / 1_000_000) * 0.6;
  const frontierCostUsd = (compiledTokens / 1_000_000) * 2.5 + (420 / 1_000_000) * 10.0;
  const costSavingsPercent =
    frontierCostUsd > 0
      ? Number((((frontierCostUsd - fastCostUsd) / frontierCostUsd) * 100).toFixed(1))
      : 0;

  return {
    id: `cal_demo_${Date.now()}`,
    workspaceId,
    runId: null,
    timestamp: new Date().toISOString(),
    task,
    language: "typescript",
    fastModel: "gemini-2.5-flash",
    frontierModel: "gemini-2.5-pro",
    compiledTokens,
    astParity,
    structuralParity,
    overallParity,
    passedThreshold: overallParity >= autoPromoteThreshold,
    fastCostUsd,
    frontierCostUsd,
    costSavingsPercent,
    notes: "Simulated Fast vs Frontier shadow calibration",
  };
}

export const INITIAL_DEMO_TELEMETRY: TelemetryApiResponse = {
  summary: {
    totalRequests: 6,
    totalRawTokens: 46840,
    totalCompiledTokens: 9640,
    totalTokensSaved: 37200,
    avgTokenSavingsPercent: 79.4,
    fastRoutedCount: 4,
    frontierRoutedCount: 2,
    escalationCount: 1,
    escalationRatePercent: 16.7,
    estimatedRawCostUsd: 0.1531,
    estimatedActualCostUsd: 0.0246,
    estimatedMoneySavedUsd: 0.1285,
    avgCompileTimeMs: 36,
  },
  recentRuns: [
    {
      id: "run-106",
      timestamp: new Date(Date.now() - 1000 * 60 * 2).toISOString(),
      task: "Optimize PageRank damping factor and 3-tier token packing",
      rawTokens: 7420,
      compiledTokens: 1307,
      savingsPercent: 82.4,
      initialTier: "fast",
      finalTier: "fast",
      escalated: false,
      complexityScore: 0.34,
      compileTimeMs: 34,
      latencyMs: 204,
      estimatedRawCostUsd: 0.0245,
      estimatedActualCostUsd: 0.0006,
    },
    {
      id: "run-105",
      timestamp: new Date(Date.now() - 1000 * 60 * 7).toISOString(),
      task: "Inject syntax error test: refactor edge builder",
      rawTokens: 8150,
      compiledTokens: 1690,
      savingsPercent: 79.3,
      initialTier: "fast",
      finalTier: "frontier",
      escalated: true,
      complexityScore: 0.42,
      compileTimeMs: 41,
      latencyMs: 618,
      estimatedRawCostUsd: 0.0264,
      estimatedActualCostUsd: 0.0102,
    },
    {
      id: "run-104",
      timestamp: new Date(Date.now() - 1000 * 60 * 14).toISOString(),
      task: "Refactor Tree-sitter parser cross-file import resolver",
      rawTokens: 9240,
      compiledTokens: 2140,
      savingsPercent: 76.8,
      initialTier: "frontier",
      finalTier: "frontier",
      escalated: false,
      complexityScore: 0.78,
      compileTimeMs: 44,
      latencyMs: 530,
      estimatedRawCostUsd: 0.0291,
      estimatedActualCostUsd: 0.0114,
    },
    {
      id: "run-103",
      timestamp: new Date(Date.now() - 1000 * 60 * 23).toISOString(),
      task: "Add structured Zod validation to MCP expand_symbol tool",
      rawTokens: 6910,
      compiledTokens: 1280,
      savingsPercent: 81.5,
      initialTier: "fast",
      finalTier: "fast",
      escalated: false,
      complexityScore: 0.29,
      compileTimeMs: 29,
      latencyMs: 186,
      estimatedRawCostUsd: 0.0233,
      estimatedActualCostUsd: 0.0006,
    },
    {
      id: "run-102",
      timestamp: new Date(Date.now() - 1000 * 60 * 35).toISOString(),
      task: "Fix git co-change pairwise lift normalization",
      rawTokens: 7340,
      compiledTokens: 1410,
      savingsPercent: 80.8,
      initialTier: "fast",
      finalTier: "fast",
      escalated: false,
      complexityScore: 0.37,
      compileTimeMs: 32,
      latencyMs: 195,
      estimatedRawCostUsd: 0.0243,
      estimatedActualCostUsd: 0.0006,
    },
    {
      id: "run-101",
      timestamp: new Date(Date.now() - 1000 * 60 * 48).toISOString(),
      task: "Wire token counting cache into AstParser.parseFile",
      rawTokens: 7780,
      compiledTokens: 1813,
      savingsPercent: 76.7,
      initialTier: "fast",
      finalTier: "fast",
      escalated: false,
      complexityScore: 0.41,
      compileTimeMs: 36,
      latencyMs: 211,
      estimatedRawCostUsd: 0.0255,
      estimatedActualCostUsd: 0.0012,
    },
  ],
};
