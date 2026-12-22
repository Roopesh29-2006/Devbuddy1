import type {
  CompileResult,
  GraphSnapshot,
  StepEffort,
  StepKind,
  SupportedLanguage,
  SymbolNode,
} from "@ctx-compile/compiler";

export type ModelTier = "fast" | "frontier";

export interface ModelPricing {
  inputPer1M: number;
  outputPer1M: number;
  label: string;
}

export const DEFAULT_FAST_MODEL = "gemini-2.5-flash";
export const DEFAULT_FRONTIER_MODEL = "gemini-2.5-pro";
export const DEFAULT_COMPLEXITY_THRESHOLD = 0.55;
export const DEFAULT_WORKSPACE_ID = "ws_default";

export type WorkspacePlan = "free" | "pro" | "team";

export const PLAN_TOKEN_LIMITS: Record<WorkspacePlan, number> = {
  free: 500_000,
  pro: 5_000_000,
  team: 25_000_000,
};

export interface WorkspaceRecord {
  id: string;
  name: string;
  slug: string;
  plan: WorkspacePlan;
  monthlyTokenLimit: number;
  createdAt: string;
}

export interface WorkspaceWithStats extends WorkspaceRecord {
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

export const MODEL_PRICING: Record<string, ModelPricing> = {
  "gemini-2.5-flash": {
    inputPer1M: 0.15,
    outputPer1M: 0.6,
    label: "Gemini 2.5 Flash (Fast)",
  },
  "gemini-2.5-pro": {
    inputPer1M: 2.5,
    outputPer1M: 10.0,
    label: "Gemini 2.5 Pro (Frontier)",
  },
  "gpt-4o-mini": {
    inputPer1M: 0.15,
    outputPer1M: 0.6,
    label: "GPT-4o Mini (Fast)",
  },
  "gpt-4o": {
    inputPer1M: 2.5,
    outputPer1M: 10.0,
    label: "GPT-4o (Frontier)",
  },
  "claude-3-5-haiku": {
    inputPer1M: 0.8,
    outputPer1M: 4.0,
    label: "Claude 3.5 Haiku (Fast)",
  },
  "claude-3-7-sonnet": {
    inputPer1M: 3.0,
    outputPer1M: 15.0,
    label: "Claude 3.7 Sonnet (Frontier)",
  },
  "llama-3.1-8b-instant": {
    inputPer1M: 0.05,
    outputPer1M: 0.08,
    label: "Llama 3.1 8B Instant (Fast)",
  },
  "llama-3.3-70b-versatile": {
    inputPer1M: 0.59,
    outputPer1M: 0.79,
    label: "Llama 3.3 70B Versatile (Frontier)",
  },
  "qwen2.5-coder:7b": {
    inputPer1M: 0,
    outputPer1M: 0,
    label: "Qwen 2.5 Coder 7B (Local Ollama)",
  },
  "qwen2.5-coder:14b": {
    inputPer1M: 0,
    outputPer1M: 0,
    label: "Qwen 2.5 Coder 14B (Local Ollama)",
  },
};

export function getModelPricing(model: string, tier: ModelTier): ModelPricing {
  if (MODEL_PRICING[model]) {
    return MODEL_PRICING[model];
  }
  const lower = model.toLowerCase();
  for (const [key, pricing] of Object.entries(MODEL_PRICING)) {
    if (lower.includes(key)) {
      return pricing;
    }
  }
  return tier === "frontier"
    ? MODEL_PRICING[DEFAULT_FRONTIER_MODEL]
    : MODEL_PRICING[DEFAULT_FAST_MODEL];
}

export interface RouterConfig {
  defaultRepoPath?: string;
  fastModel?: string;
  frontierModel?: string;
  upstreamFastUrl?: string;
  upstreamFrontierUrl?: string;
  apiKey?: string;
  complexityThreshold?: number;
  telemetryFilePath?: string;
  dbFilePath?: string;
  requireApiKey?: boolean;
  defaultTokenBudget?: number;
  estimatedOutputTokens?: number;
  shadowSampleRate?: number;
  autoPromoteThreshold?: number;
}

export interface RoutingDecision {
  selectedTier: ModelTier;
  selectedModel: string;
  step: StepKind;
  /** Reasoning effort for this step; sent only to models that accept it. */
  effort: StepEffort;
  complexityScore: number;
  reasons: string[];
  estimatedCostRawUsd: number;
  estimatedCostCompiledUsd: number;
  estimatedSavingsPercent: number;
}

export interface SyntaxErrorDetail {
  blockIndex: number;
  language: string;
  line: number;
  column: number;
  message: string;
  snippet: string;
}

export interface VerificationResult {
  passed: boolean;
  errors: string[];
  checkedBlocks: number;
  confidence: number;
  details?: SyntaxErrorDetail[];
}

export interface TelemetryRun {
  id: string;
  timestamp: string;
  workspaceId?: string;
  apiKeyId?: string | null;
  task: string;
  repoPath: string;
  rawTokens: number;
  compiledTokens: number;
  tokensSaved: number;
  savingsPercent: number;
  outputTokens: number;
  complexityScore: number;
  initialTier: ModelTier;
  finalTier: ModelTier;
  initialModel: string;
  finalModel: string;
  escalated: boolean;
  escalationReason: string | null;
  syntaxGatePassed: boolean;
  compileTimeMs: number;
  latencyMs: number;
  estimatedRawCostUsd: number;
  estimatedActualCostUsd: number;
  estimatedMoneySavedUsd: number;
  mode: "live" | "simulation";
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

export interface RouteExecutionResult {
  initialTier: ModelTier;
  finalTier: ModelTier;
  initialModel: string;
  finalModel: string;
  escalated: boolean;
  escalationReason: string | null;
  syntaxGate: VerificationResult;
  finalSyntaxGate?: VerificationResult;
  fastOutputPreview: string | null;
  finalOutput: string;
  latencyMs: number;
  run: TelemetryRun;
}

export interface CompileEndpointResponse {
  compile: CompileResult;
  graph: GraphSnapshot;
  routingDecision: RoutingDecision;
}

export interface ExpandEndpointResponse {
  symbol: SymbolNode;
}

export interface SimulateRouteResponse {
  compile: CompileResult;
  graph: GraphSnapshot;
  routingDecision: RoutingDecision;
  execution: RouteExecutionResult;
}

export interface TelemetryEndpointResponse {
  summary: TelemetrySummary;
  recentRuns: TelemetryRun[];
}

export interface ChatMessage {
  role: "system" | "user" | "assistant" | "tool";
  content: string;
}

export interface CtxCompileExtension {
  repoPath?: string;
  task?: string;
  tokenBudget?: number;
  focusFiles?: string[];
  focusSymbols?: string[];
  language?: SupportedLanguage;
  dryRun?: boolean;
  forceSyntaxFailure?: boolean;
  workspaceId?: string;
}

export interface ChatCompletionRequest {
  model?: string;
  messages: ChatMessage[];
  temperature?: number;
  max_tokens?: number;
  ctx_compile?: CtxCompileExtension;
}

export interface ChatCompletionResponse {
  id: string;
  object: "chat.completion";
  created: number;
  model: string;
  choices: Array<{
    index: number;
    message: {
      role: "assistant";
      content: string;
    };
    finish_reason: "stop";
  }>;
  usage: {
    prompt_tokens: number;
    completion_tokens: number;
    total_tokens: number;
  };
  x_ctx_compile: {
    compile: CompileResult;
    routingDecision: RoutingDecision;
    execution: Omit<RouteExecutionResult, "finalOutput" | "run">;
    run: TelemetryRun;
  };
}

export type ProviderId = "gemini" | "openai" | "groq" | "ollama" | "custom";

export interface ProviderPreset {
  label: string;
  baseUrl: string;
  fastModel: string;
  frontierModel: string;
  requiresApiKey: boolean;
}

export interface SafeProviderConfig {
  provider: ProviderId;
  baseUrl: string;
  fastModel: string;
  frontierModel: string;
  hasApiKey: boolean;
  maskedApiKey: string | null;
  liveModeReady: boolean;
  presets: Record<ProviderId, ProviderPreset>;
}

export interface ProviderConfigUpdate {
  provider?: ProviderId;
  baseUrl?: string;
  apiKey?: string;
  clearApiKey?: boolean;
  fastModel?: string;
  frontierModel?: string;
}

export interface ProviderTestResult {
  ok: boolean;
  message: string;
  latencyMs: number;
  statusCode?: number;
}

export interface GitHubLoadResult {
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

export interface CompareEndpointResponse {
  task: string;
  repoPath: string;
  mode: "live" | "simulation";
  baseline: {
    model: string;
    tier: "frontier";
    inputTokens: number;
    outputTokens: number;
    latencyMs: number;
    estimatedCostUsd: number;
    filesRead: number;
    output: string;
  };
  compiled: {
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
  };
  delta: {
    tokensSaved: number;
    tokenSavingsPercent: number;
    costSavedUsd: number;
    costSavingsPercent: number;
    speedupRatio: number;
  };
  compile: CompileResult;
  routingDecision: RoutingDecision;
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
  language: SupportedLanguage;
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
  notes: string;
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

export interface CalibrationEndpointResponse {
  workspaceId: string;
  config: ShadowCalibrationConfig;
  summary: ShadowCalibrationSummary;
  recentCalibrations: ShadowCalibrationRecord[];
}

export interface CalibrationRunResponse {
  calibration: ShadowCalibrationRecord;
  summary: ShadowCalibrationSummary;
}
