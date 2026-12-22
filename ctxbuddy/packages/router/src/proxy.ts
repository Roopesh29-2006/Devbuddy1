import crypto from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";
import {
  ContextCompiler,
  countTokens,
  detectLanguage,
  type CompileResult,
  type StepEffort,
  type SupportedLanguage,
} from "@ctx-compile/compiler";
import { estimateTokenCostUsd, scoreAndRoute } from "./complexity.js";
import { SaasStore } from "./db.js";
import { loadGitHubRepo as cloneGitHubRepo } from "./githubRepo.js";
import { RuntimeProviderConfig } from "./provider.js";
import { scoreShadowParity } from "./shadowCalibration.js";
import { SyntaxGate } from "./syntaxGate.js";
import { TelemetryStore } from "./telemetry.js";
import {
  DEFAULT_COMPLEXITY_THRESHOLD,
  DEFAULT_WORKSPACE_ID,
  type ApiKeyRecord,
  type CalibrationEndpointResponse,
  type CalibrationRunResponse,
  type ChatCompletionRequest,
  type ChatCompletionResponse,
  type ChatMessage,
  type CompareEndpointResponse,
  type CompileEndpointResponse,
  type GitHubLoadResult,
  type ModelTier,
  type ProviderConfigUpdate,
  type ProviderTestResult,
  type RouteExecutionResult,
  type RouterConfig,
  type SafeProviderConfig,
  type ShadowCalibrationConfig,
  type ShadowCalibrationRecord,
  type SimulateRouteResponse,
  type TelemetryEndpointResponse,
  type TelemetryRun,
  type VerificationResult,
  type WorkspacePlan,
  type WorkspaceWithStats,
} from "./types.js";

const MAX_RAW_BASELINE_CHARS = 48_000;

export interface CompileParams {
  repoPath?: string;
  task: string;
  tokenBudget?: number;
  focusFiles?: string[];
  focusSymbols?: string[];
}

export interface ExpandParams {
  repoPath?: string;
  symbolId: string;
}

export interface RouteParams {
  repoPath?: string;
  task: string;
  tokenBudget?: number;
  focusFiles?: string[];
  focusSymbols?: string[];
  language?: SupportedLanguage;
  dryRun?: boolean;
  forceSyntaxFailure?: boolean;
  messages?: ChatMessage[];
  temperature?: number;
  maxTokens?: number;
  workspaceId?: string;
  apiKeyId?: string | null;
}

export interface CompareParams {
  repoPath?: string;
  task: string;
  tokenBudget?: number;
  focusFiles?: string[];
  focusSymbols?: string[];
  forceSyntaxFailure?: boolean;
  dryRun?: boolean;
  workspaceId?: string;
  apiKeyId?: string | null;
}

export interface ShadowCalibrationParams {
  repoPath?: string;
  task: string;
  tokenBudget?: number;
  focusFiles?: string[];
  focusSymbols?: string[];
  language?: SupportedLanguage;
  workspaceId?: string;
  dryRun?: boolean;
  forceSyntaxFailure?: boolean;
}

interface ModelCallOutput {
  content: string;
  outputTokens: number;
  mode: "live" | "simulation";
}

export class AdaptiveRouter {
  private readonly defaultRepoPath: string;
  private readonly complexityThreshold: number;
  private readonly defaultTokenBudget: number;
  private readonly estimatedOutputTokens: number;

  private readonly compilers = new Map<string, ContextCompiler>();
  private readonly syntaxGate = new SyntaxGate();
  public readonly providerConfig: RuntimeProviderConfig;
  public readonly db: SaasStore;
  public readonly telemetry: TelemetryStore;
  public readonly requireApiKey: boolean;
  private shadowSampleRate: number;
  private autoPromoteThreshold: number;
  private closed = false;

  constructor(config: RouterConfig = {}) {
    this.defaultRepoPath = path.resolve(
      config.defaultRepoPath ?? process.env.CTX_COMPILE_REPO ?? process.cwd()
    );
    this.providerConfig = new RuntimeProviderConfig(config);
    this.complexityThreshold =
      config.complexityThreshold ?? DEFAULT_COMPLEXITY_THRESHOLD;
    this.defaultTokenBudget = config.defaultTokenBudget ?? 4000;
    this.estimatedOutputTokens = config.estimatedOutputTokens ?? 600;
    this.requireApiKey =
      config.requireApiKey ?? process.env.REQUIRE_API_KEY === "1";
    this.shadowSampleRate = clampNumber(
      config.shadowSampleRate ?? 0.1,
      0,
      1
    );
    this.autoPromoteThreshold = clampNumber(
      config.autoPromoteThreshold ?? 0.9,
      0.5,
      0.99
    );

    const resolvedDbPath =
      config.dbFilePath ??
      process.env.CTX_DB_PATH ??
      (config.telemetryFilePath
        ? ":memory:"
        : path.join(this.defaultRepoPath, ".ctx-compile", "saas.sqlite"));

    this.db = new SaasStore(resolvedDbPath);
    this.telemetry = new TelemetryStore(
      config.telemetryFilePath ?? null,
      this.db
    );
  }

  listWorkspaces(): WorkspaceWithStats[] {
    return this.db.listWorkspaces();
  }

  createWorkspace(input: {
    name: string;
    plan?: WorkspacePlan;
  }): WorkspaceWithStats {
    return this.db.createWorkspace(input);
  }

  listWorkspaceKeys(workspaceId: string): ApiKeyRecord[] | null {
    return this.db.listKeys(workspaceId);
  }

  createWorkspaceKey(
    workspaceId: string,
    input: { name: string; scopes?: string[] }
  ): { key: ApiKeyRecord; secret: string } | null {
    return this.db.createKey(workspaceId, input);
  }

  revokeWorkspaceKey(workspaceId: string, keyId: string): boolean {
    return this.db.revokeKey(workspaceId, keyId);
  }

  verifyApiKey(secret: string): ApiKeyRecord | null {
    return this.db.verifyApiKey(secret);
  }

  getCalibrationConfig(): ShadowCalibrationConfig {
    return {
      shadowSampleRate: this.shadowSampleRate,
      autoPromoteThreshold: this.autoPromoteThreshold,
    };
  }

  updateCalibrationConfig(
    patch: Partial<ShadowCalibrationConfig>
  ): ShadowCalibrationConfig {
    if (typeof patch.shadowSampleRate === "number") {
      this.shadowSampleRate = clampNumber(patch.shadowSampleRate, 0, 1);
    }
    if (typeof patch.autoPromoteThreshold === "number") {
      this.autoPromoteThreshold = clampNumber(
        patch.autoPromoteThreshold,
        0.5,
        0.99
      );
    }
    return this.getCalibrationConfig();
  }

  getCalibration(
    workspaceId = DEFAULT_WORKSPACE_ID,
    limit = 30
  ): CalibrationEndpointResponse {
    const effectiveWs = workspaceId || DEFAULT_WORKSPACE_ID;
    const config = this.getCalibrationConfig();
    const summary = this.db.getShadowCalibrationSummary(
      effectiveWs,
      config.autoPromoteThreshold
    );
    const recentCalibrations = this.db.getShadowCalibrations(
      effectiveWs,
      limit
    );
    return {
      workspaceId: effectiveWs,
      config,
      summary,
      recentCalibrations,
    };
  }

  async runShadowCalibration(
    params: ShadowCalibrationParams
  ): Promise<CalibrationRunResponse> {
    const absRepo = this.resolveRepoPath(params.repoPath);
    const workspaceId = params.workspaceId || DEFAULT_WORKSPACE_ID;
    const fastModel = this.providerConfig.getFastModel();
    const frontierModel = this.providerConfig.getFrontierModel();

    const { compile } = await this.compile({
      repoPath: absRepo,
      task: params.task,
      tokenBudget: params.tokenBudget,
      focusFiles: params.focusFiles,
      focusSymbols: params.focusSymbols,
    });
    const language = params.language ?? inferPrimaryLanguage(compile);

    const [fastCall, frontierCall] = await Promise.all([
      this.executeTier({
        tier: "fast",
        model: fastModel,
        task: params.task,
        compile,
        language,
        dryRun: params.dryRun,
        forceSyntaxFailure: Boolean(params.forceSyntaxFailure),
      }),
      this.executeTier({
        tier: "frontier",
        model: frontierModel,
        task: params.task,
        compile,
        language,
        dryRun: params.dryRun,
        forceSyntaxFailure: false,
      }),
    ]);

    const calibration = await this.scoreAndPersistShadowCalibration({
      workspaceId,
      runId: null,
      task: params.task,
      language,
      fastModel,
      frontierModel,
      compiledTokens: compile.usedTokens,
      fastOutput: fastCall.content,
      fastOutputTokens: fastCall.outputTokens,
      frontierOutput: frontierCall.content,
      frontierOutputTokens: frontierCall.outputTokens,
    });

    const summary = this.db.getShadowCalibrationSummary(
      workspaceId,
      this.autoPromoteThreshold
    );
    return { calibration, summary };
  }

  private async scoreAndPersistShadowCalibration(opts: {
    workspaceId: string;
    runId: string | null;
    task: string;
    language: SupportedLanguage;
    fastModel: string;
    frontierModel: string;
    compiledTokens: number;
    fastOutput: string;
    fastOutputTokens: number;
    frontierOutput: string;
    frontierOutputTokens: number;
  }): Promise<ShadowCalibrationRecord> {
    const parity = await scoreShadowParity(
      opts.fastOutput,
      opts.frontierOutput,
      opts.language,
      this.syntaxGate,
      this.autoPromoteThreshold
    );

    const fastCostUsd = estimateTokenCostUsd(
      opts.compiledTokens,
      opts.fastOutputTokens,
      opts.fastModel,
      "fast"
    );
    const frontierCostUsd = estimateTokenCostUsd(
      opts.compiledTokens,
      opts.frontierOutputTokens,
      opts.frontierModel,
      "frontier"
    );
    const costSavingsPercent =
      frontierCostUsd > 0
        ? Number(
            Math.max(
              0,
              ((frontierCostUsd - fastCostUsd) / frontierCostUsd) * 100
            ).toFixed(1)
          )
        : 0;

    const record: ShadowCalibrationRecord = {
      id: `cal_${crypto.randomUUID().slice(0, 12)}`,
      workspaceId: opts.workspaceId,
      runId: opts.runId,
      timestamp: new Date().toISOString(),
      task: opts.task,
      language: opts.language,
      fastModel: opts.fastModel,
      frontierModel: opts.frontierModel,
      compiledTokens: opts.compiledTokens,
      astParity: parity.astParity,
      structuralParity: parity.structuralParity,
      overallParity: parity.overallParity,
      passedThreshold: parity.passedThreshold,
      fastCostUsd,
      frontierCostUsd,
      costSavingsPercent,
      notes: parity.notes,
    };

    if (!this.closed) {
      this.db.insertShadowCalibration(record);
    }
    return record;
  }

  close(): void {
    this.closed = true;
    this.db.close();
  }

  getConfig(): SafeProviderConfig {
    return this.providerConfig.getSafeConfig();
  }

  getDefaultRepoPath(): string {
    return this.defaultRepoPath;
  }

  getDefaultCompiler(): ContextCompiler {
    return this.getCompiler(this.defaultRepoPath);
  }

  updateConfig(patch: ProviderConfigUpdate): SafeProviderConfig {
    return this.providerConfig.update(patch);
  }

  async testProviderConnection(): Promise<ProviderTestResult> {
    return this.providerConfig.testConnection();
  }

  async loadGitHubRepo(
    repoUrl: string,
    refresh = false
  ): Promise<GitHubLoadResult> {
    const cloned = await cloneGitHubRepo(repoUrl, refresh);
    const compiler = this.getCompiler(cloned.localPath);
    await compiler.indexRepo(cloned.localPath, refresh);
    const graph = await compiler.getGraphSnapshot(cloned.localPath);
    const probe = await compiler.compile(cloned.localPath, {
      task: "repository overview and entry points",
      tokenBudget: 1000,
    });

    const uniqueFiles = Array.from(
      new Set(graph.nodes.map((n) => n.filePath))
    ).sort();

    return {
      repoUrl: cloned.repoUrl,
      owner: cloned.owner,
      repo: cloned.repo,
      localPath: cloned.localPath,
      cached: cloned.cached,
      cloneTimeMs: cloned.cloneTimeMs,
      indexedFiles: probe.metrics.totalIndexedFiles,
      indexedSymbols: probe.metrics.totalIndexedSymbols,
      totalEdges: probe.metrics.totalEdges,
      sampleFiles: uniqueFiles.slice(0, 12),
    };
  }

  private resolveRepoPath(repoPath?: string): string {
    return path.resolve(repoPath?.trim() || this.defaultRepoPath);
  }

  private getCompiler(absRepoPath: string): ContextCompiler {
    let compiler = this.compilers.get(absRepoPath);
    if (!compiler) {
      compiler = new ContextCompiler();
      this.compilers.set(absRepoPath, compiler);
    }
    return compiler;
  }

  async compile(params: CompileParams): Promise<CompileEndpointResponse> {
    const absRepo = this.resolveRepoPath(params.repoPath);
    const compiler = this.getCompiler(absRepo);

    const compileResult = await compiler.compile(absRepo, {
      task: params.task,
      tokenBudget: params.tokenBudget ?? this.defaultTokenBudget,
      focusFiles: params.focusFiles,
      focusSymbols: params.focusSymbols,
    });
    const graph = await compiler.getGraphSnapshot(absRepo);
    const routingDecision = scoreAndRoute(compileResult, params.task, {
      fastModel: this.providerConfig.getFastModel(),
      frontierModel: this.providerConfig.getFrontierModel(),
      complexityThreshold: this.complexityThreshold,
      estimatedOutputTokens: this.estimatedOutputTokens,
    });

    return {
      compile: compileResult,
      graph,
      routingDecision,
    };
  }

  async expandSymbol(params: ExpandParams) {
    const absRepo = this.resolveRepoPath(params.repoPath);
    const compiler = this.getCompiler(absRepo);
    const symbol = await compiler.expandSymbol(absRepo, params.symbolId);
    return { symbol };
  }

  async getTelemetry(
    limit = 50,
    workspaceId = DEFAULT_WORKSPACE_ID
  ): Promise<TelemetryEndpointResponse> {
    const effectiveWs = workspaceId || DEFAULT_WORKSPACE_ID;
    const [summary, recentRuns] = await Promise.all([
      this.telemetry.getSummary(effectiveWs),
      this.telemetry.getRecentRuns(limit, effectiveWs),
    ]);
    return { summary, recentRuns };
  }

  async simulateOrRoute(params: RouteParams): Promise<SimulateRouteResponse> {
    const totalStart = performance.now();
    const absRepo = this.resolveRepoPath(params.repoPath);
    const fastModel = this.providerConfig.getFastModel();
    const frontierModel = this.providerConfig.getFrontierModel();

    // Stage 1: AST Context Compilation
    const { compile, graph, routingDecision } = await this.compile({
      repoPath: absRepo,
      task: params.task,
      tokenBudget: params.tokenBudget,
      focusFiles: params.focusFiles,
      focusSymbols: params.focusSymbols,
    });

    // Stage 2: Graph-aware complexity routing
    let initialTier: ModelTier = routingDecision.selectedTier;
    let initialModel = routingDecision.selectedModel;

    // When fault-injection is explicitly enabled for demo/testing, start on Fast
    // so the Tree-sitter syntax gate & auto-escalation path is deterministically exercised.
    if (params.forceSyntaxFailure && initialTier === "frontier") {
      initialTier = "fast";
      initialModel = fastModel;
      routingDecision.reasons.push(
        `Fault injection active: probing Fast tier (${fastModel}) first to demonstrate Tree-sitter syntax gate escalation`
      );
    }

    const language = params.language ?? inferPrimaryLanguage(compile);

    // Stage 3: Execute against configured upstream or Simulation Mode
    const initialCall = await this.executeTier({
      tier: initialTier,
      model: initialModel,
      task: params.task,
      compile,
      language,
      dryRun: params.dryRun,
      forceSyntaxFailure: Boolean(params.forceSyntaxFailure && initialTier === "fast"),
      messages: params.messages,
      temperature: params.temperature,
      maxTokens: params.maxTokens,
      effort: routingDecision.effort,
    });

    // Stage 4: Tree-sitter Syntax Verification Gate & Auto-Escalation
    const syntaxGate: VerificationResult = await this.syntaxGate.verify(
      initialCall.content,
      language
    );

    let finalTier: ModelTier = initialTier;
    let finalModel = initialModel;
    let finalOutput = initialCall.content;
    let finalOutputTokens = initialCall.outputTokens;
    let finalSyntaxGate: VerificationResult = syntaxGate;
    let escalated = false;
    let escalationReason: string | null = null;
    const fastOutputPreview =
      initialTier === "fast" ? initialCall.content.slice(0, 600) : null;
    let mode: "live" | "simulation" = initialCall.mode;

    let actualCostUsd = estimateTokenCostUsd(
      compile.usedTokens,
      initialCall.outputTokens,
      initialModel,
      initialTier
    );

    if (initialTier === "fast" && !syntaxGate.passed) {
      escalated = true;
      escalationReason = `Tree-sitter syntax gate failed on ${initialModel}: ${syntaxGate.errors.join("; ")}`;
      finalTier = "frontier";
      finalModel = frontierModel;

      const escalationCall = await this.executeTier({
        tier: "frontier",
        model: frontierModel,
        task: params.task,
        compile,
        language,
        dryRun: params.dryRun,
        forceSyntaxFailure: false,
        messages: params.messages,
        temperature: params.temperature,
        maxTokens: params.maxTokens,
        effort: "high",
        priorFailureErrors: syntaxGate.errors,
      });

      finalOutput = escalationCall.content;
      finalOutputTokens = escalationCall.outputTokens;
      mode = escalationCall.mode;
      finalSyntaxGate = await this.syntaxGate.verify(finalOutput, language);

      const frontierCost = estimateTokenCostUsd(
        compile.usedTokens,
        escalationCall.outputTokens,
        frontierModel,
        "frontier"
      );
      actualCostUsd = Number((actualCostUsd + frontierCost).toFixed(6));
    }

    const latencyMs = Math.max(1, Math.round(performance.now() - totalStart));
    const estimatedRawCostUsd = estimateTokenCostUsd(
      compile.rawBaselineTokens,
      finalOutputTokens,
      frontierModel,
      "frontier"
    );
    const estimatedMoneySavedUsd = Number(
      Math.max(0, estimatedRawCostUsd - actualCostUsd).toFixed(6)
    );

    const workspaceId = params.workspaceId || DEFAULT_WORKSPACE_ID;
    const apiKeyId = params.apiKeyId ?? null;

    const run: TelemetryRun = {
      id: `run_${crypto.randomUUID().slice(0, 12)}`,
      timestamp: new Date().toISOString(),
      workspaceId,
      apiKeyId,
      task: params.task,
      repoPath: absRepo,
      rawTokens: compile.rawBaselineTokens,
      compiledTokens: compile.usedTokens,
      tokensSaved: compile.tokensSaved,
      savingsPercent: compile.savingsPercent,
      outputTokens: finalOutputTokens,
      complexityScore: routingDecision.complexityScore,
      initialTier,
      finalTier,
      initialModel,
      finalModel,
      escalated,
      escalationReason,
      syntaxGatePassed: finalSyntaxGate.passed,
      compileTimeMs: compile.compileTimeMs,
      latencyMs,
      estimatedRawCostUsd,
      estimatedActualCostUsd: actualCostUsd,
      estimatedMoneySavedUsd,
      mode,
    };

    await this.telemetry.record(run, workspaceId, apiKeyId);

    // Passive Shadow Parity Sampling on non-escalated Fast-tier runs
    if (
      initialTier === "fast" &&
      !escalated &&
      syntaxGate.passed &&
      this.shadowSampleRate > 0 &&
      Math.random() < this.shadowSampleRate
    ) {
      const runPassiveShadow = async () => {
        if (this.closed) return;
        const frontierCall = await this.executeTier({
          tier: "frontier",
          model: frontierModel,
          task: params.task,
          compile,
          language,
          dryRun: params.dryRun,
          forceSyntaxFailure: false,
          messages: params.messages,
          temperature: params.temperature,
          maxTokens: params.maxTokens,
        });
        if (this.closed) return;
        await this.scoreAndPersistShadowCalibration({
          workspaceId,
          runId: run.id,
          task: params.task,
          language,
          fastModel: initialModel,
          frontierModel,
          compiledTokens: compile.usedTokens,
          fastOutput: initialCall.content,
          fastOutputTokens: initialCall.outputTokens,
          frontierOutput: frontierCall.content,
          frontierOutputTokens: frontierCall.outputTokens,
        });
      };

      if (mode === "simulation") {
        await runPassiveShadow().catch(() => undefined);
      } else {
        void runPassiveShadow().catch(() => undefined);
      }
    }

    const execution: RouteExecutionResult = {
      initialTier,
      finalTier,
      initialModel,
      finalModel,
      escalated,
      escalationReason,
      syntaxGate,
      finalSyntaxGate,
      fastOutputPreview,
      finalOutput,
      latencyMs,
      run,
    };

    return {
      compile,
      graph,
      routingDecision,
      execution,
    };
  }

  async compare(params: CompareParams): Promise<CompareEndpointResponse> {
    const absRepo = this.resolveRepoPath(params.repoPath);
    const frontierModel = this.providerConfig.getFrontierModel();

    // 1. Run Compiled (With CTX//COMPILE)
    const compiledRes = await this.simulateOrRoute({
      repoPath: absRepo,
      task: params.task,
      tokenBudget: params.tokenBudget,
      focusFiles: params.focusFiles,
      focusSymbols: params.focusSymbols,
      forceSyntaxFailure: params.forceSyntaxFailure,
      dryRun: params.dryRun,
      workspaceId: params.workspaceId,
      apiKeyId: params.apiKeyId,
    });

    // 2. Read raw touched source files for Baseline (Without CTX//COMPILE)
    const touchedFiles = Array.from(
      new Set(compiledRes.compile.items.map((item) => item.filePath))
    );
    if (touchedFiles.length === 0) {
      for (const node of compiledRes.graph.nodes) {
        if (!touchedFiles.includes(node.filePath)) {
          touchedFiles.push(node.filePath);
        }
        if (touchedFiles.length >= 5) break;
      }
    }

    const rawSections: string[] = [];
    let totalRawChars = 0;
    let filesRead = 0;
    for (const relPath of touchedFiles) {
      const fullPath = path.resolve(absRepo, relPath);
      if (!fullPath.startsWith(absRepo)) continue;
      try {
        const text = await fs.readFile(fullPath, "utf-8");
        filesRead++;
        if (totalRawChars < MAX_RAW_BASELINE_CHARS) {
          const remaining = MAX_RAW_BASELINE_CHARS - totalRawChars;
          const clipped = text.slice(0, remaining);
          rawSections.push(`// FILE: ${relPath}\n${clipped}`);
          totalRawChars += clipped.length;
        }
      } catch {
        // Ignore unreadable file
      }
    }

    const rawContextBundle = rawSections.join("\n\n");
    const baselineInputTokens =
      compiledRes.compile.rawBaselineTokens > 0
        ? compiledRes.compile.rawBaselineTokens
        : Math.max(compiledRes.compile.usedTokens, countTokens(rawContextBundle));

    const canCallLiveBaseline =
      !params.dryRun && this.providerConfig.isLiveModeReady();

    let baselineOutput: string;
    let baselineOutputTokens: number;
    let baselineLatencyMs: number;
    let baselineMode: "live" | "simulation";

    if (canCallLiveBaseline) {
      const baseStart = performance.now();
      const upstreamUrl = this.providerConfig.getBaseUrlForTier("frontier");
      const liveCall = await this.callUpstreamRaw({
        upstreamUrl,
        model: frontierModel,
        systemPrompt: [
          "You are an expert software engineer. Use the full raw repository files below to solve the user's task.",
          "",
          rawContextBundle || "(No source files read)",
        ].join("\n"),
        userPrompt: params.task,
      });
      baselineLatencyMs = Math.max(1, Math.round(performance.now() - baseStart));
      baselineOutput = liveCall.content;
      baselineOutputTokens = liveCall.outputTokens;
      baselineMode = "live";
    } else {
      const language = inferPrimaryLanguage(compiledRes.compile);
      baselineOutput = generateSimulatedBaselineOutput({
        model: frontierModel,
        task: params.task,
        touchedFiles,
        rawTokens: baselineInputTokens,
        language,
      });
      baselineOutputTokens = countTokens(baselineOutput);
      // Realistic modeled Frontier latency in simulation mode (no artificial sleep)
      baselineLatencyMs = Math.max(
        50,
        Math.round(baselineInputTokens * 0.14 + baselineOutputTokens * 2.2)
      );
      baselineMode = "simulation";
    }

    const mode: "live" | "simulation" =
      baselineMode === "live" && compiledRes.execution.run.mode === "live"
        ? "live"
        : "simulation";

    const compiledInputTokens = compiledRes.compile.usedTokens;
    const compiledOutputTokens = compiledRes.execution.run.outputTokens;

    const compiledLatencyMs =
      mode === "live"
        ? compiledRes.execution.latencyMs
        : Math.max(
            20,
            compiledRes.compile.compileTimeMs +
              Math.round(
                compiledInputTokens *
                  (compiledRes.execution.finalTier === "fast" ? 0.04 : 0.12) +
                  compiledOutputTokens *
                    (compiledRes.execution.finalTier === "fast" ? 0.8 : 2.0) +
                  (compiledRes.execution.escalated ? 120 : 0)
              )
          );

    const baselineCostUsd = estimateTokenCostUsd(
      baselineInputTokens,
      baselineOutputTokens,
      frontierModel,
      "frontier"
    );
    const compiledCostUsd = compiledRes.execution.run.estimatedActualCostUsd;

    const tokensSaved = Math.max(0, baselineInputTokens - compiledInputTokens);
    const tokenSavingsPercent =
      baselineInputTokens > 0
        ? Number(((tokensSaved / baselineInputTokens) * 100).toFixed(1))
        : 0;
    const costSavedUsd = Number(
      Math.max(0, baselineCostUsd - compiledCostUsd).toFixed(6)
    );
    const costSavingsPercent =
      baselineCostUsd > 0
        ? Number(
            Math.max(
              0,
              ((baselineCostUsd - compiledCostUsd) / baselineCostUsd) * 100
            ).toFixed(1)
          )
        : 0;
    const speedupRatio =
      compiledLatencyMs > 0
        ? Number((baselineLatencyMs / compiledLatencyMs).toFixed(2))
        : 1;

    return {
      task: params.task,
      repoPath: absRepo,
      mode,
      baseline: {
        model: frontierModel,
        tier: "frontier",
        inputTokens: baselineInputTokens,
        outputTokens: baselineOutputTokens,
        latencyMs: baselineLatencyMs,
        estimatedCostUsd: baselineCostUsd,
        filesRead,
        output: baselineOutput,
      },
      compiled: {
        model: compiledRes.execution.finalModel,
        initialTier: compiledRes.execution.initialTier,
        finalTier: compiledRes.execution.finalTier,
        escalated: compiledRes.execution.escalated,
        escalationReason: compiledRes.execution.escalationReason,
        inputTokens: compiledInputTokens,
        outputTokens: compiledOutputTokens,
        compileTimeMs: compiledRes.compile.compileTimeMs,
        latencyMs: compiledLatencyMs,
        estimatedCostUsd: compiledCostUsd,
        syntaxGatePassed:
          compiledRes.execution.finalSyntaxGate?.passed ??
          compiledRes.execution.syntaxGate.passed,
        symbolsSelected: compiledRes.compile.items.length,
        output: compiledRes.execution.finalOutput,
      },
      delta: {
        tokensSaved,
        tokenSavingsPercent,
        costSavedUsd,
        costSavingsPercent,
        speedupRatio,
      },
      compile: compiledRes.compile,
      routingDecision: compiledRes.routingDecision,
    };
  }

  async handleChatCompletions(
    request: ChatCompletionRequest,
    authContext?: { workspaceId?: string; apiKeyId?: string | null }
  ): Promise<ChatCompletionResponse> {
    const ext = request.ctx_compile ?? {};
    const inferredTask =
      ext.task?.trim() ||
      [...request.messages]
        .reverse()
        .find((m) => m.role === "user")
        ?.content?.trim() ||
      request.messages[request.messages.length - 1]?.content?.trim() ||
      "Analyze repository context";

    const result = await this.simulateOrRoute({
      repoPath: ext.repoPath,
      task: inferredTask,
      tokenBudget: ext.tokenBudget,
      focusFiles: ext.focusFiles,
      focusSymbols: ext.focusSymbols,
      language: ext.language,
      dryRun: ext.dryRun,
      forceSyntaxFailure: ext.forceSyntaxFailure,
      messages: request.messages,
      temperature: request.temperature,
      maxTokens: request.max_tokens,
      workspaceId: authContext?.workspaceId ?? ext.workspaceId,
      apiKeyId: authContext?.apiKeyId ?? null,
    });

    const promptTokens = result.compile.usedTokens;
    const completionTokens = result.execution.run.outputTokens;
    const { finalOutput, run, ...executionMeta } = result.execution;

    return {
      id: `chatcmpl-${result.execution.run.id}`,
      object: "chat.completion",
      created: Math.floor(Date.now() / 1000),
      model: result.execution.finalModel,
      choices: [
        {
          index: 0,
          message: {
            role: "assistant",
            content: finalOutput,
          },
          finish_reason: "stop",
        },
      ],
      usage: {
        prompt_tokens: promptTokens,
        completion_tokens: completionTokens,
        total_tokens: promptTokens + completionTokens,
      },
      x_ctx_compile: {
        compile: result.compile,
        routingDecision: result.routingDecision,
        execution: executionMeta,
        run,
      },
    };
  }

  private async executeTier(opts: {
    tier: ModelTier;
    model: string;
    task: string;
    compile: CompileResult;
    language: SupportedLanguage;
    dryRun?: boolean;
    forceSyntaxFailure: boolean;
    messages?: ChatMessage[];
    temperature?: number;
    maxTokens?: number;
    effort?: StepEffort;
    priorFailureErrors?: string[];
  }): Promise<ModelCallOutput> {
    const upstreamUrl = this.providerConfig.getBaseUrlForTier(opts.tier);
    const canCallLive =
      !opts.dryRun &&
      !opts.forceSyntaxFailure &&
      this.providerConfig.isLiveModeReady() &&
      Boolean(upstreamUrl);

    if (canCallLive && upstreamUrl) {
      return this.callUpstream({
        upstreamUrl,
        model: opts.model,
        task: opts.task,
        compile: opts.compile,
        messages: opts.messages,
        temperature: opts.temperature,
        maxTokens: opts.maxTokens,
        effort: opts.effort,
        priorFailureErrors: opts.priorFailureErrors,
      });
    }

    const content = generateSimulatedOutput({
      tier: opts.tier,
      model: opts.model,
      task: opts.task,
      compile: opts.compile,
      language: opts.language,
      forceSyntaxFailure: opts.forceSyntaxFailure,
      priorFailureErrors: opts.priorFailureErrors,
    });

    return {
      content,
      outputTokens: countTokens(content),
      mode: "simulation",
    };
  }

  private async callUpstream(opts: {
    upstreamUrl: string;
    model: string;
    task: string;
    compile: CompileResult;
    messages?: ChatMessage[];
    temperature?: number;
    maxTokens?: number;
    effort?: StepEffort;
    priorFailureErrors?: string[];
  }): Promise<ModelCallOutput> {
    const contextSystemMessage = [
      "You are an expert software engineer. Use the compiled AST context packet below to produce syntactically valid, production-ready code.",
      "",
      opts.compile.formattedPacket,
      ...(opts.priorFailureErrors?.length
        ? [
            "",
            "Previous fast-tier attempt failed Tree-sitter syntax verification with:",
            ...opts.priorFailureErrors.map((e) => `- ${e}`),
            "Return strictly valid, complete code without syntax errors.",
          ]
        : []),
    ].join("\n");

    const outgoingMessages: ChatMessage[] = opts.messages?.length
      ? [{ role: "system", content: contextSystemMessage }, ...opts.messages]
      : [
          { role: "system", content: contextSystemMessage },
          { role: "user", content: opts.task },
        ];

    return this.callUpstreamMessages({
      upstreamUrl: opts.upstreamUrl,
      model: opts.model,
      messages: outgoingMessages,
      temperature: opts.temperature,
      maxTokens: opts.maxTokens,
      effort: opts.effort,
    });
  }

  private async callUpstreamRaw(opts: {
    upstreamUrl: string;
    model: string;
    systemPrompt: string;
    userPrompt: string;
    temperature?: number;
    maxTokens?: number;
  }): Promise<ModelCallOutput> {
    return this.callUpstreamMessages({
      upstreamUrl: opts.upstreamUrl,
      model: opts.model,
      messages: [
        { role: "system", content: opts.systemPrompt },
        { role: "user", content: opts.userPrompt },
      ],
      temperature: opts.temperature,
      maxTokens: opts.maxTokens,
    });
  }

  private async callUpstreamMessages(opts: {
    upstreamUrl: string;
    model: string;
    messages: ChatMessage[];
    temperature?: number;
    maxTokens?: number;
    effort?: StepEffort;
  }): Promise<ModelCallOutput> {
    const effort = acceptsEffort(opts.model) ? opts.effort : undefined;
    const endpoint = opts.upstreamUrl.endsWith("/chat/completions")
      ? opts.upstreamUrl
      : `${opts.upstreamUrl.replace(/\/+$/, "")}/chat/completions`;

    const headers: Record<string, string> = {
      "Content-Type": "application/json",
    };
    const apiKey = this.providerConfig.getApiKey();
    if (apiKey) {
      headers.Authorization = `Bearer ${apiKey}`;
    }

    const response = await fetch(endpoint, {
      method: "POST",
      headers,
      body: JSON.stringify({
        model: opts.model,
        messages: opts.messages,
        temperature: opts.temperature ?? 0.2,
        max_tokens: opts.maxTokens ?? (effort ? EFFORT_MAX_TOKENS[effort] : 1024),
        ...(effort ? { reasoning_effort: effort } : {}),
      }),
      signal: AbortSignal.timeout(45_000),
    });

    if (!response.ok) {
      const errorText = await response.text().catch(() => response.statusText);
      throw new Error(
        `Upstream LLM call failed (${response.status}): ${errorText.slice(0, 300)}`
      );
    }

    const data = (await response.json()) as {
      choices?: Array<{ message?: { content?: string } }>;
      usage?: { completion_tokens?: number };
    };
    const content = data.choices?.[0]?.message?.content ?? "";
    const outputTokens =
      data.usage?.completion_tokens ?? countTokens(content);

    return {
      content,
      outputTokens,
      mode: "live",
    };
  }
}

/** Models whose OpenAI-compatible endpoint takes `reasoning_effort`; others may reject it. */
function acceptsEffort(model: string): boolean {
  return /^(?:models\/)?gemini-(?:2\.5|[3-9])/.test(model);
}

/** Thinking counts towards max_tokens, so the default limit grows with the effort. */
const EFFORT_MAX_TOKENS: Record<StepEffort, number> = {
  low: 4096,
  medium: 12288,
  high: 32768,
};

function inferPrimaryLanguage(compile: CompileResult): SupportedLanguage {
  const counts = new Map<SupportedLanguage, number>();
  for (const item of compile.items) {
    const lang = detectLanguage(item.filePath) ?? "typescript";
    counts.set(lang, (counts.get(lang) ?? 0) + 1);
  }
  let best: SupportedLanguage = "typescript";
  let bestCount = -1;
  for (const [lang, count] of counts.entries()) {
    if (count > bestCount) {
      best = lang;
      bestCount = count;
    }
  }
  return best;
}

function generateSimulatedBaselineOutput(opts: {
  model: string;
  task: string;
  touchedFiles: string[];
  rawTokens: number;
  language: SupportedLanguage;
}): string {
  const fileList =
    opts.touchedFiles.slice(0, 4).map((f) => `\`${f}\``).join(", ") ||
    "`src/index.ts`";

  if (opts.language === "python") {
    return [
      `[Simulated Baseline ${opts.model} — Raw Full-File Frontier Call]`,
      `Read ${opts.touchedFiles.length} full source file(s) (${fileList}, ${opts.rawTokens} raw input tokens) to address "${opts.task}".`,
      "",
      "```python",
      `def baseline_solution(files: list[str]) -> dict[str, object]:`,
      `    """Uncompiled full-file frontier approach."""`,
      `    return {"mode": "baseline-frontier", "files_read": len(files)}`,
      "```",
    ].join("\n");
  }

  return [
    `[Simulated Baseline ${opts.model} — Raw Full-File Frontier Call]`,
    `Read ${opts.touchedFiles.length} full source file(s) (${fileList}, ${opts.rawTokens} raw input tokens) directly into the Frontier model without AST compilation or complexity routing.`,
    "",
    "```typescript",
    `export interface BaselineResult {`,
    `  mode: "baseline-frontier";`,
    `  filesRead: number;`,
    `  rawInputTokens: number;`,
    `}`,
    ``,
    `export function executeBaselineTask(files: string[]): BaselineResult {`,
    `  return {`,
    `    mode: "baseline-frontier",`,
    `    filesRead: files.length,`,
    `    rawInputTokens: ${opts.rawTokens},`,
    `  };`,
    `}`,
    "```",
  ].join("\n");
}

function generateSimulatedOutput(opts: {
  tier: ModelTier;
  model: string;
  task: string;
  compile: CompileResult;
  language: SupportedLanguage;
  forceSyntaxFailure: boolean;
  priorFailureErrors?: string[];
}): string {
  const topSymbols = opts.compile.items.slice(0, 3);
  const primary = topSymbols[0];
  const symbolSummary =
    topSymbols.length > 0
      ? topSymbols
          .map((s) => `\`${s.name}\` (${s.filePath}:${s.startLine}, Tier ${s.tier})`)
          .join(", ")
      : "`ContextCompiler`";

  // Fault injection path: deliberately emit syntactically broken TypeScript
  // so web-tree-sitter catches real AST parse errors and triggers escalation.
  if (opts.tier === "fast" && opts.forceSyntaxFailure) {
    const safeName = sanitizeIdent(primary?.name ?? "executeCompiledTask");
    return [
      `[Simulated ${opts.model} — Fast Tier Draft]`,
      `Attempting localized update for "${opts.task}" referencing ${symbolSummary}:`,
      "",
      "```typescript",
      `export function patch_${safeName}(input: { budget: number; items: string[] } {`,
      `  const filtered = input.items.filter((sym) => ;`,
      `  if (filtered.length > 0 {`,
      `    return { ok: true, count: filtered.length, symbols: filtered };`,
      `  return { ok: false, count: 0 };`,
      "```",
    ].join("\n");
  }

  if (opts.language === "python") {
    const safeName = sanitizeIdent(primary?.name ?? "apply_context_patch");
    return [
      `[Simulated ${opts.model} — ${opts.tier === "frontier" ? "Frontier" : "Fast"} Tier]`,
      `Compiled context references ${symbolSummary} (${opts.compile.usedTokens} tokens, ${opts.compile.savingsPercent}% reduction).`,
      ...(opts.priorFailureErrors?.length
        ? [
            `Recovered after Tree-sitter syntax gate escalation (${opts.priorFailureErrors.length} error(s) resolved).`,
          ]
        : []),
      "",
      "```python",
      `def handle_${safeName}(symbols: list[str], token_budget: int = ${opts.compile.tokenBudget}) -> dict[str, object]:`,
      `    """Implements task using compiled AST context."""`,
      `    selected = [s for s in symbols if s]`,
      `    return {`,
      `        "status": "ok",`,
      `        "tier": "${opts.tier}",`,
      `        "token_budget": token_budget,`,
      `        "selected_count": len(selected),`,
      `    }`,
      "```",
    ].join("\n");
  }

  const safeName = sanitizeIdent(primary?.name ?? "applyContextUpdate");
  const isEscalated = Boolean(opts.priorFailureErrors?.length);

  if (opts.tier === "frontier") {
    return [
      `[Simulated ${opts.model} — Frontier Tier${isEscalated ? " (Auto-Escalated Recovery)" : ""}]`,
      `Synthesized full cross-file solution for "${opts.task}" using compiled context (${symbolSummary}; ${opts.compile.usedTokens}/${opts.compile.rawBaselineTokens} tokens, ${opts.compile.savingsPercent}% saved).`,
      ...(isEscalated
        ? [
            `Resolved Tree-sitter syntax verification errors from Fast tier with strictly typed, complete implementation.`,
          ]
        : []),
      "",
      "```typescript",
      `export interface CompiledExecutionInput {`,
      `  task: string;`,
      `  tokenBudget: number;`,
      `  symbols: ReadonlyArray<string>;`,
      `}`,
      ``,
      `export interface CompiledExecutionResult {`,
      `  ok: boolean;`,
      `  tier: "frontier";`,
      `  matchedSymbols: string[];`,
      `  tokenBudget: number;`,
      `}`,
      ``,
      `export function resolve_${safeName}(`,
      `  input: CompiledExecutionInput`,
      `): CompiledExecutionResult {`,
      `  const matchedSymbols = input.symbols.filter((sym) => sym.trim().length > 0);`,
      `  return {`,
      `    ok: matchedSymbols.length > 0,`,
      `    tier: "frontier",`,
      `    matchedSymbols,`,
      `    tokenBudget: Math.max(256, input.tokenBudget),`,
      `  };`,
      `}`,
      "```",
    ].join("\n");
  }

  return [
    `[Simulated ${opts.model} — Fast Tier]`,
    `Completed localized task "${opts.task}" using compiled context (${symbolSummary}; ${opts.compile.usedTokens} tokens, ${opts.compile.savingsPercent}% saved).`,
    "",
    "```typescript",
    `export interface CompiledExecutionInput {`,
    `  task: string;`,
    `  tokenBudget: number;`,
    `  symbols: ReadonlyArray<string>;`,
    `}`,
    ``,
    `export function resolve_${safeName}(input: CompiledExecutionInput): {`,
    `  ok: boolean;`,
    `  tier: "fast";`,
    `  matchedSymbols: string[];`,
    `  tokenBudget: number;`,
    `} {`,
    `  const matchedSymbols = input.symbols.filter((sym) => sym.trim().length > 0);`,
    `  return {`,
    `    ok: matchedSymbols.length > 0,`,
    `    tier: "fast",`,
    `    matchedSymbols,`,
    `    tokenBudget: Math.max(256, input.tokenBudget),`,
    `  };`,
    `}`,
    "```",
  ].join("\n");
}

function clampNumber(value: number, min: number, max: number): number {
  if (!Number.isFinite(value)) return min;
  return Math.min(max, Math.max(min, value));
}

function sanitizeIdent(raw: string): string {
  const cleaned = raw.replace(/[^a-zA-Z0-9_]/g, "_").replace(/^_+/, "");
  if (!cleaned) return "taskHandler";
  return /^[0-9]/.test(cleaned) ? `fn_${cleaned}` : cleaned;
}
