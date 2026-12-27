export type SupportedLanguage =
  | "typescript"
  | "tsx"
  | "javascript"
  | "python"
  | "java"
  | "go"
  | "rust"
  | "csharp"
  | "php"
  | "ruby"
  | "kotlin"
  | "swift"
  | "c"
  | "cpp";

export type SymbolKind =
  | "function"
  | "method"
  | "class"
  | "interface"
  | "type"
  | "enum"
  | "variable";

export type EdgeKind =
  | "calls"
  | "imports"
  | "references_type"
  | "git_cochange"
  | "calls_endpoint";

export interface SymbolNode {
  /** Stable unique ID: `<relativeFilePath>::<qualifiedName>:<startLine>` */
  id: string;
  name: string;
  qualifiedName: string;
  kind: SymbolKind;
  language: SupportedLanguage;
  filePath: string;
  startLine: number;
  endLine: number;
  exported: boolean;
  /** `export ` or `export default `, which stands before the declaration and is not in `body`. */
  exportText?: string;
  docComment: string;
  /** Tier 1: Full source code of the symbol */
  body: string;
  /** Tier 1.5: Smart structural skeleton for large classes/functions */
  skeleton: string;
  /** Tier 2: Signature + doc comment with body elided */
  signature: string;
  /** Tier 3: Minimal type/interface stub */
  typeStub: string;
  tokensFull: number;
  tokensSkeleton: number;
  tokensSig: number;
  tokensStub: number;
  /** Raw identifier/type references found inside this symbol */
  referencedNames: string[];
  /** Normalized HTTP routes defined by this symbol (e.g. /api/chat) */
  definedRoutes?: string[];
  /** Normalized HTTP routes called by this symbol (e.g. /api/chat) */
  calledRoutes?: string[];
}

export interface RouterMount {
  /** Local identifier or dotted attribute of the mounted router (e.g. "client_router", "client_routes.router") */
  targetName: string;
  /** Normalized mount prefix (e.g. "/api/client") */
  prefix: string;
  /** The module, when it is required in the mount itself: `app.use("/x", require("./x"))`. */
  spec?: string;
}

export interface FileInfo {
  filePath: string;
  language: SupportedLanguage;
  mtimeMs: number;
  rawTokens: number;
  imports: string[];
  /** Local imported identifier -> module specifier (for resolving mounted sub-routers) */
  importBindings?: Record<string, string>;
  /** Cross-file sub-router mounts (FastAPI include_router / Express app.use) */
  routerMounts?: RouterMount[];
  symbolIds: string[];
}

export interface GraphEdge {
  from: string;
  to: string;
  kind: EdgeKind;
  weight: number;
}

export interface CompileRequest {
  task: string;
  tokenBudget?: number;
  focusFiles?: string[];
  focusSymbols?: string[];
  minRelevanceScore?: number;
  maxSymbols?: number;
  maxPerFile?: number;
  /** Symbol ids or names the caller already has in its conversation; they are not sent again. */
  excludeSymbols?: string[];
}

export type ResolutionTier = 1 | 2 | 3;

export interface CompiledItem {
  symbolId: string;
  name: string;
  kind: SymbolKind;
  filePath: string;
  startLine: number;
  endLine: number;
  tier: ResolutionTier;
  isSkeleton?: boolean;
  /** A class with its fields, and of every method only the first line and where it is. */
  isOutline?: boolean;
  score: number;
  tokens: number;
  /** Why it was picked, in plain words. */
  reason: string;
  /** The request's words found in it. */
  matched?: string[];
  /** The request, or `focusSymbols`, names it. */
  named?: boolean;
  content: string;
}

/** A file that may matter but whose code was not sent, with its likely functions. */
export interface OtherPlace {
  filePath: string;
  symbols: Array<{ symbolId: string; name: string; line: number }>;
}

export interface GraphMetrics {
  /** 0..1 complexity score used by the adaptive router */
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
}

export interface CompileResult {
  task: string;
  tokenBudget: number;
  usedTokens: number;
  /** Total tokens if all touched files were read raw */
  rawBaselineTokens: number;
  tokensSaved: number;
  savingsPercent: number;
  compileTimeMs: number;
  items: CompiledItem[];
  otherPlaces: OtherPlace[];
  formattedPacket: string;
  metrics: GraphMetrics;
  activeEdges: GraphEdge[];
}

export interface GraphSnapshot {
  nodes: Array<{
    id: string;
    name: string;
    kind: SymbolKind;
    filePath: string;
    startLine: number;
    endLine: number;
    tokensFull: number;
    tokensSig: number;
  }>;
  edges: GraphEdge[];
}
