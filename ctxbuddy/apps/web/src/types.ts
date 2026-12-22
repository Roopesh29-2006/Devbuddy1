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
  | "git_cochange";

export type ResolutionTier = 1 | 2 | 3;

export type ModelTier = "fast" | "frontier";

export interface GraphEdge {
  from: string;
  to: string;
  kind: EdgeKind;
  weight: number;
}

export interface CompiledItem {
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
}

export interface GraphMetrics {
  complexityScore: number;
  totalIndexedFiles: number;
  totalIndexedSymbols: number;
  totalEdges: number;
  selectedSymbols: number;
  crossFileHops: number;
  tier1Count: number;
  tier2Count: number;
  tier3Count: number;
  recommendedModelTier: ModelTier;
}

export interface CompileResult {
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
}

export interface GraphSnapshotNode {
  id: string;
  name: string;
  kind: SymbolKind;
  filePath: string;
  startLine: number;
  endLine: number;
  tokensFull: number;
  tokensSig: number;
}

export interface GraphSnapshot {
  nodes: GraphSnapshotNode[];
  edges: GraphEdge[];
}

export interface RoutingDecision {
  selectedTier: ModelTier;
  selectedModel: string;
  complexityScore: number;
  reasons: string[];
  estimatedCostRawUsd: number;
  estimatedCostCompiledUsd: number;
  estimatedSavingsPercent: number;
}

export interface WatcherStatus {
  watching: boolean;
  repoPath: string;
  lastChangedFile: string | null;
  lastIndexedAt: string | null;
  reindexCount: number;
  lastReindexMs: number;
}

export interface HealthResponse {
  status: string;
  version: string;
  uptimeMs: number;
  watcher?: WatcherStatus;
}

export interface CompileApiResponse {
  compile: CompileResult;
  graph: GraphSnapshot;
  routingDecision: RoutingDecision;
}

export interface ExpandedSymbol {
  id: string;
  name?: string;
  qualifiedName: string;
  kind?: SymbolKind;
  filePath: string;
  startLine: number;
  endLine: number;
  body: string;
  tokensFull: number;
  tokensSig?: number;
  signature?: string;
  docComment?: string;
}

export interface ExpandApiResponse {
  symbol: ExpandedSymbol;
}

export interface SyntaxGateResult {
  passed: boolean;
  errors: string[];
  checkedBlocks: number;
  confidence: number;
}

export interface TelemetryRun {
  id?: string;
  timestamp?: string;
  task: string;
  rawTokens?: number;
  rawBaselineTokens?: number;
  compiledTokens?: number;
  usedTokens?: number;
  tokensSaved?: number;
  savingsPercent?: number;
  initialTier?: ModelTier;
  finalTier?: ModelTier;
  initialModel?: string;
  finalModel?: string;
  escalated?: boolean;
  escalationReason?: string | null;
  complexityScore?: number;
  compileTimeMs?: number;
  latencyMs?: number;
  estimatedRawCostUsd?: number;
  estimatedActualCostUsd?: number;
  syntaxGatePassed?: boolean;
}

export interface ExecutionResult {
  initialTier: ModelTier;
  finalTier: ModelTier;
  initialModel: string;
  finalModel: string;
  escalated: boolean;
  escalationReason?: string | null;
  syntaxGate: SyntaxGateResult;
  fastOutputPreview?: string | null;
  finalOutput: string;
  latencyMs: number;
  run?: TelemetryRun;
}

export interface SimulateRouteApiResponse {
  compile: CompileResult;
  graph: GraphSnapshot;
  routingDecision: RoutingDecision;
  execution: ExecutionResult;
}

export interface TelemetrySummary {
  totalRequests: number;
  totalRawTokens: number;
  totalCompiledTokens: number;
  totalTokensSaved: number;
  avgTokenSavingsPercent: number;
  fastRoutedCount: number;
  frontierRoutedCount: number;
  escalationCount: number;
  escalationRatePercent: number;
  estimatedRawCostUsd: number;
  estimatedActualCostUsd: number;
  estimatedMoneySavedUsd: number;
  avgCompileTimeMs: number;
}

export interface TelemetryApiResponse {
  summary: TelemetrySummary;
  recentRuns: TelemetryRun[];
}

export interface PresetTask {
  id: string;
  label: string;
  shortDesc: string;
  task: string;
  tokenBudget: number;
  expectedTier: ModelTier;
}

export type ProviderId = "gemini" | "openai" | "groq" | "ollama" | "custom";

export interface ProviderPreset {
  label?: string;
  baseUrl: string;
  fastModel: string;
  frontierModel: string;
  requiresApiKey: boolean;
}

export interface ProviderConfigResponse {
  provider: ProviderId;
  baseUrl: string;
  fastModel: string;
  frontierModel: string;
  hasApiKey: boolean;
  maskedApiKey: string | null;
  liveModeReady: boolean;
  presets: Record<string, ProviderPreset>;
}

export interface UpdateConfigPayload {
  provider?: ProviderId;
  baseUrl?: string;
  apiKey?: string;
  clearApiKey?: boolean;
  fastModel?: string;
  frontierModel?: string;
}

export interface ConfigTestResponse {
  ok: boolean;
  message: string;
  latencyMs: number;
  statusCode?: number;
}

export interface GitHubLoadResponse {
  repoUrl: string;
  owner: string;
  repo: string;
  localPath: string;
  cached: boolean;
  cloneTimeMs: number;
  indexedFiles: number;
  indexedSymbols: number;
  totalEdges: number;
  sampleFiles: string[];
}

export interface CompareBaselineResult {
  model: string;
  tier: "frontier";
  inputTokens: number;
  outputTokens: number;
  latencyMs: number;
  estimatedCostUsd: number;
  filesRead: number;
  output: string;
}

export interface CompareCompiledResult {
  model: string;
  initialTier: ModelTier;
  finalTier: ModelTier;
  escalated: boolean;
  escalationReason: string | null;
  inputTokens: number;
  outputTokens: number;
  compileTimeMs: number;
  latencyMs: number;
  estimatedCostUsd: number;
  syntaxGatePassed: boolean;
  symbolsSelected: number;
  output: string;
}

export interface CompareDelta {
  tokensSaved: number;
  tokenSavingsPercent: number;
  costSavedUsd: number;
  costSavingsPercent: number;
  speedupRatio: number;
}

export interface CompareApiResponse {
  task: string;
  repoPath: string;
  mode: "live" | "simulation";
  baseline: CompareBaselineResult;
  compiled: CompareCompiledResult;
  delta: CompareDelta;
  compile: CompileResult;
  routingDecision: RoutingDecision;
}

export type WorkspacePlan = "free" | "pro" | "team";

export interface WorkspaceWithStats {
  id: string;
  name: string;
  slug: string;
  plan: WorkspacePlan;
  monthlyTokenLimit: number;
  createdAt: string;
  totalRequests: number;
  totalCompiledTokens: number;
  totalTokensSaved: number;
  estimatedMoneySavedUsd: number;
  activeKeyCount: number;
}

export interface ApiKeyRecord {
  id: string;
  workspaceId: string;
  name: string;
  keyPrefix: string;
  scopes: string[];
  createdAt: string;
  lastUsedAt: string | null;
  revokedAt: string | null;
}

export interface WorkspacesListResponse {
  workspaces: WorkspaceWithStats[];
}

export interface CreateWorkspaceResponse {
  workspace: WorkspaceWithStats;
}

export interface WorkspaceKeysResponse {
  keys: ApiKeyRecord[];
}

export interface CreateApiKeyResponse {
  key: ApiKeyRecord;
  secret: string;
}

export interface RevokeApiKeyResponse {
  ok: boolean;
  keyId: string;
}

export interface ShadowCalibrationConfig {
  shadowSampleRate: number;
  autoPromoteThreshold: number;
}

export interface ShadowCalibrationRecord {
  id: string;
  workspaceId: string;
  runId: string | null;
  timestamp: string;
  task: string;
  language: string;
  fastModel: string;
  frontierModel: string;
  compiledTokens: number;
  astParity: number;
  structuralParity: number;
  overallParity: number;
  passedThreshold: boolean;
  fastCostUsd: number;
  frontierCostUsd: number;
  costSavingsPercent: number;
  notes: string | null;
}

export interface ShadowCalibrationSummary {
  totalCalibrations: number;
  avgParityPercent: number;
  passedThresholdCount: number;
  passRatePercent: number;
  avgCostSavingsPercent: number;
  autoPromoteReady: boolean;
  verifiedBadgeText: string;
}

export interface CalibrationApiResponse {
  workspaceId: string;
  config: ShadowCalibrationConfig;
  summary: ShadowCalibrationSummary;
  recentCalibrations: ShadowCalibrationRecord[];
}

export interface UpdateCalibrationConfigResponse {
  config: ShadowCalibrationConfig;
}

export interface RunCalibrationResponse {
  calibration: ShadowCalibrationRecord;
  summary: ShadowCalibrationSummary;
}
