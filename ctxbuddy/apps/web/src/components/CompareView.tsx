import {
  AlertTriangle,
  ArrowRight,
  Clock,
  Coins,
  FileText,
  Gauge,
  GitCompareArrows,
  KeyRound,
  Layers,
  Loader2,
  Play,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Zap,
} from "lucide-react";
import type {
  CompareApiResponse,
  GitHubLoadResponse,
  ProviderConfigResponse,
} from "../types";
import { RepoSourcePicker, type RepoSourceMode } from "./RepoSourcePicker";

interface CompareViewProps {
  sourceMode: RepoSourceMode;
  onSourceModeChange: (mode: RepoSourceMode) => void;
  repoPath: string;
  onRepoPathChange: (value: string) => void;
  loadedGitHubRepo: GitHubLoadResponse | null;
  onClearGitHubRepo: () => void;
  onLoadGitHubRepo: (repoUrl: string) => Promise<void>;
  isLoadingGitHub: boolean;
  githubError: string | null;
  task: string;
  onTaskChange: (value: string) => void;
  tokenBudget: number;
  onTokenBudgetChange: (value: number) => void;
  forceSyntaxFailure: boolean;
  onForceSyntaxFailureChange: (value: boolean) => void;
  compareResult: CompareApiResponse | null;
  isComparing: boolean;
  compareError: string | null;
  onRunCompare: (overrideTask?: string, overrideBudget?: number) => void;
  providerConfig: ProviderConfigResponse;
  backendOnline: boolean;
  onOpenProviderSettings: () => void;
}

const COMPARE_CHIPS = [
  {
    label: "Optimize PageRank & Packing",
    task: "Optimize the personalized PageRank damping factor and 3-tier token budget packing in ContextCompiler.",
  },
  {
    label: "Explain Main Entry Points",
    task: "Explain the main entry points and how requests flow through the codebase.",
  },
  {
    label: "Cross-File Refactor",
    task: "Refactor the cross-file dependency graph and import resolution across modules without breaking types.",
  },
];

const BUDGET_PILLS = [
  { label: "Quick", sub: "1,500 tok", value: 1500 },
  { label: "Balanced", sub: "3,000 tok", value: 3000 },
  { label: "Deep", sub: "6,000 tok", value: 6000 },
];

function formatUsd(val: number): string {
  if (!Number.isFinite(val)) return "$0.0000";
  if (val >= 1) return `$${val.toFixed(2)}`;
  if (val >= 0.01) return `$${val.toFixed(4)}`;
  return `$${val.toFixed(5)}`;
}

export function CompareView({
  sourceMode,
  onSourceModeChange,
  repoPath,
  onRepoPathChange,
  loadedGitHubRepo,
  onClearGitHubRepo,
  onLoadGitHubRepo,
  isLoadingGitHub,
  githubError,
  task,
  onTaskChange,
  tokenBudget,
  onTokenBudgetChange,
  forceSyntaxFailure,
  onForceSyntaxFailureChange,
  compareResult,
  isComparing,
  compareError,
  onRunCompare,
  providerConfig,
  backendOnline,
  onOpenProviderSettings,
}: CompareViewProps) {
  const isLiveMode =
    compareResult?.mode === "live" || (backendOnline && providerConfig.liveModeReady);

  let closestBudget = BUDGET_PILLS[1].value;
  let bestDiff = Infinity;
  for (const pill of BUDGET_PILLS) {
    const diff = Math.abs(pill.value - tokenBudget);
    if (diff < bestDiff) {
      bestDiff = diff;
      closestBudget = pill.value;
    }
  }

  return (
    <div data-scroll-container="true" className="flex-1 overflow-y-auto bg-[#09090b]">
      <div className="mx-auto max-w-6xl px-4 sm:px-6 py-6 space-y-5">
        {/* Header */}
        <div className="flex flex-wrap items-end justify-between gap-3">
          <div>
            <div className="flex items-center gap-2">
              <GitCompareArrows className="w-5 h-5 text-emerald-400" />
              <h2 className="text-xl font-semibold tracking-tight text-zinc-100">
                Before vs. After Split Comparison
              </h2>
            </div>
            <p className="mt-1 text-sm text-zinc-400">
              Watch the exact same task run against raw whole-file Frontier context vs.{" "}
              <span className="font-mono text-zinc-200">CTX//COMPILE</span> compiled + routed + Tree-sitter verified context.
            </p>
          </div>

          <div className="flex items-center gap-2">
            <span
              className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-1 font-mono text-[11px] font-semibold ${
                isLiveMode
                  ? "border-emerald-500/40 bg-emerald-500/15 text-emerald-300"
                  : "border-amber-500/35 bg-amber-500/12 text-amber-200"
              }`}
            >
              <span
                className={`h-2 w-2 rounded-full ${
                  isLiveMode ? "bg-emerald-400" : "bg-amber-400"
                }`}
              />
              {isLiveMode ? "LIVE AI" : "SIMULATION"}
            </span>

            {!isLiveMode && (
              <button
                type="button"
                onClick={onOpenProviderSettings}
                className="inline-flex items-center gap-1.5 rounded-full border border-white/15 bg-white/[0.04] px-3 py-1 text-xs font-medium text-zinc-200 hover:bg-white/[0.1] transition cursor-pointer"
              >
                <KeyRound className="w-3.5 h-3.5 text-emerald-400" />
                <span>Add AI Key for Live Run</span>
              </button>
            )}
          </div>
        </div>

        {/* Controls Card */}
        <section className="rounded-2xl border border-white/10 bg-[#101015] p-4 sm:p-5 space-y-4">
          {/* Repo Source Picker (Local Folder | GitHub URL) */}
          <RepoSourcePicker
            sourceMode={sourceMode}
            onSourceModeChange={onSourceModeChange}
            repoPath={repoPath}
            onRepoPathChange={onRepoPathChange}
            loadedGitHubRepo={loadedGitHubRepo}
            onClearGitHubRepo={onClearGitHubRepo}
            onLoadGitHubRepo={onLoadGitHubRepo}
            isLoadingGitHub={isLoadingGitHub}
            githubError={githubError}
            compact
          />

          {/* Task Input + Starter Chips */}
          <div className="space-y-2">
            <input
              type="text"
              value={task}
              onChange={(e) => onTaskChange(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter" && !isComparing && task.trim()) {
                  e.preventDefault();
                  onRunCompare();
                }
              }}
              placeholder="Enter a coding task to benchmark side-by-side..."
              className="w-full rounded-xl border border-white/12 bg-[#0b0b0f] px-3.5 py-2.5 text-sm text-zinc-100 placeholder:text-zinc-500 focus:border-emerald-500/60 focus:outline-none focus:ring-2 focus:ring-emerald-500/15"
            />

            <div className="flex flex-wrap items-center gap-1.5">
              <span className="text-[11px] text-zinc-500 mr-1">Quick tasks:</span>
              {COMPARE_CHIPS.map((chip) => (
                <button
                  key={chip.label}
                  type="button"
                  disabled={isComparing}
                  onClick={() => {
                    onTaskChange(chip.task);
                    onRunCompare(chip.task, tokenBudget);
                  }}
                  className="rounded-full border border-white/10 bg-white/[0.03] px-2.5 py-1 text-xs text-zinc-300 hover:border-white/25 hover:bg-white/[0.08] hover:text-white transition cursor-pointer disabled:opacity-50"
                >
                  {chip.label}
                </button>
              ))}
            </div>
          </div>

          {/* Budget Pills + Syntax Fault Toggle + Run CTA */}
          <div className="flex flex-wrap items-center justify-between gap-3 pt-1">
            <div className="flex flex-wrap items-center gap-2.5">
              {/* Budget Pills */}
              <div className="inline-flex flex-wrap items-center rounded-xl border border-white/10 bg-[#0b0b0f] p-1 gap-1">
                {BUDGET_PILLS.map((pill) => {
                  const active = closestBudget === pill.value;
                  return (
                    <button
                      key={pill.label}
                      type="button"
                      onClick={() => onTokenBudgetChange(pill.value)}
                      className={`rounded-lg px-2.5 py-1 text-xs font-medium transition cursor-pointer ${
                        active
                          ? "bg-emerald-500/20 text-emerald-200 border border-emerald-500/40"
                          : "border border-transparent text-zinc-400 hover:text-zinc-200 hover:bg-white/[0.04]"
                      }`}
                    >
                      <span className="font-semibold">{pill.label}</span>{" "}
                      <span className="text-[11px] opacity-75">({pill.sub})</span>
                    </button>
                  );
                })}
              </div>

              {/* Inject Fast Syntax Error Toggle */}
              <label
                className={`flex items-center gap-2 rounded-xl border px-3 py-1.5 text-xs font-medium select-none cursor-pointer transition ${
                  forceSyntaxFailure
                    ? "border-rose-500/50 bg-rose-500/12 text-rose-200"
                    : "border-white/10 bg-[#0b0b0f] text-zinc-300 hover:border-white/20"
                }`}
              >
                <input
                  type="checkbox"
                  checked={forceSyntaxFailure}
                  onChange={(e) => onForceSyntaxFailureChange(e.target.checked)}
                  className="sr-only"
                />
                <span
                  className={`relative inline-flex h-4 w-7 items-center rounded-full transition-colors ${
                    forceSyntaxFailure ? "bg-rose-500" : "bg-zinc-700"
                  }`}
                >
                  <span
                    className={`inline-block h-3 w-3 transform rounded-full bg-white transition-transform ${
                      forceSyntaxFailure ? "translate-x-3.5" : "translate-x-0.5"
                    }`}
                  />
                </span>
                <AlertTriangle
                  className={`w-3.5 h-3.5 ${
                    forceSyntaxFailure ? "text-rose-400" : "text-zinc-500"
                  }`}
                />
                <span>Inject Fast Syntax Error</span>
              </label>
            </div>

            <button
              type="button"
              onClick={() => onRunCompare()}
              disabled={isComparing || !task.trim()}
              className="flex items-center justify-center gap-2 rounded-xl bg-gradient-to-r from-emerald-500 to-cyan-500 px-5 py-2.5 text-sm font-semibold text-zinc-950 shadow-[0_0_24px_-6px_rgba(16,185,129,0.65)] hover:brightness-110 transition cursor-pointer disabled:opacity-50"
            >
              {isComparing ? (
                <>
                  <Loader2 className="w-4 h-4 animate-spin" />
                  <span>Comparing Both Paths...</span>
                </>
              ) : (
                <>
                  <Play className="w-4 h-4 fill-current" />
                  <span>Run Side-by-Side Comparison</span>
                </>
              )}
            </button>
          </div>

          {compareError && (
            <div className="rounded-xl border border-rose-500/35 bg-rose-500/10 px-3.5 py-2 text-xs text-rose-200">
              {compareError}
            </div>
          )}
        </section>

        {/* Results Section */}
        {compareResult ? (
          <>
            {/* Top Delta Summary Banner */}
            <section className="grid grid-cols-1 sm:grid-cols-3 gap-3">
              <div className="rounded-2xl border border-emerald-500/35 bg-gradient-to-br from-emerald-500/12 via-[#101513] to-[#101015] p-4">
                <div className="flex items-center justify-between text-xs text-zinc-400">
                  <span className="flex items-center gap-1.5">
                    <Layers className="w-3.5 h-3.5 text-emerald-400" />
                    Tokens Saved
                  </span>
                  <span className="font-mono text-[11px] text-emerald-300">
                    -{compareResult.delta.tokensSaved.toLocaleString()} tok
                  </span>
                </div>
                <div className="mt-2 font-mono text-3xl font-bold text-emerald-300 tabular-nums">
                  {compareResult.delta.tokenSavingsPercent.toFixed(1)}%
                </div>
                <div className="mt-1 font-mono text-[11px] text-zinc-400">
                  {compareResult.baseline.inputTokens.toLocaleString()} →{" "}
                  <span className="text-zinc-200 font-semibold">
                    {compareResult.compiled.inputTokens.toLocaleString()}
                  </span>{" "}
                  input tokens
                </div>
              </div>

              <div className="rounded-2xl border border-cyan-500/35 bg-gradient-to-br from-cyan-500/12 via-[#0e1417] to-[#101015] p-4">
                <div className="flex items-center justify-between text-xs text-zinc-400">
                  <span className="flex items-center gap-1.5">
                    <Coins className="w-3.5 h-3.5 text-cyan-400" />
                    Cost Saved
                  </span>
                  <span className="font-mono text-[11px] text-cyan-300">
                    {formatUsd(compareResult.delta.costSavedUsd)} saved
                  </span>
                </div>
                <div className="mt-2 font-mono text-3xl font-bold text-cyan-300 tabular-nums">
                  {compareResult.delta.costSavingsPercent.toFixed(1)}%
                </div>
                <div className="mt-1 font-mono text-[11px] text-zinc-400">
                  {formatUsd(compareResult.baseline.estimatedCostUsd)} →{" "}
                  <span className="text-zinc-200 font-semibold">
                    {formatUsd(compareResult.compiled.estimatedCostUsd)}
                  </span>{" "}
                  per request
                </div>
              </div>

              <div className="rounded-2xl border border-violet-500/35 bg-gradient-to-br from-violet-500/12 via-[#13101b] to-[#101015] p-4">
                <div className="flex items-center justify-between text-xs text-zinc-400">
                  <span className="flex items-center gap-1.5">
                    <Gauge className="w-3.5 h-3.5 text-violet-400" />
                    Speedup
                  </span>
                  <span className="font-mono text-[11px] text-violet-300 uppercase">
                    {compareResult.mode}
                  </span>
                </div>
                <div className="mt-2 font-mono text-3xl font-bold text-violet-200 tabular-nums">
                  {compareResult.delta.speedupRatio.toFixed(2)}x
                </div>
                <div className="mt-1 font-mono text-[11px] text-zinc-400">
                  {compareResult.baseline.latencyMs}ms →{" "}
                  <span className="text-zinc-200 font-semibold">
                    {compareResult.compiled.latencyMs}ms
                  </span>{" "}
                  (compile {compareResult.compiled.compileTimeMs}ms)
                </div>
              </div>
            </section>

            {/* Side-by-Side 2-Column Comparison Cards */}
            <section className="grid grid-cols-1 lg:grid-cols-2 gap-4">
              {/* LEFT: Without CTX//COMPILE (Standard Frontier) */}
              <div className="rounded-2xl border border-white/10 bg-[#101015] flex flex-col overflow-hidden">
                <div className="px-4 py-3.5 border-b border-white/10 bg-[#14141b] flex items-center justify-between gap-2">
                  <div>
                    <span className="text-[10px] font-mono uppercase tracking-wider text-zinc-500">
                      Baseline
                    </span>
                    <h3 className="text-sm font-semibold text-zinc-200">
                      Without CTX//COMPILE (Standard Frontier)
                    </h3>
                  </div>
                  <span className="rounded-md border border-zinc-700 bg-zinc-800 px-2 py-0.5 font-mono text-[11px] text-zinc-300">
                    {compareResult.baseline.model}
                  </span>
                </div>

                {/* Metrics Grid */}
                <div className="grid grid-cols-2 sm:grid-cols-4 gap-2 p-4 border-b border-white/[0.06]">
                  <div className="rounded-lg border border-white/[0.07] bg-[#0b0b0f] p-2.5">
                    <div className="text-[10px] font-mono uppercase text-zinc-500">
                      Raw Input
                    </div>
                    <div className="mt-0.5 font-mono text-sm font-bold text-rose-300 tabular-nums">
                      {compareResult.baseline.inputTokens.toLocaleString()}
                    </div>
                  </div>
                  <div className="rounded-lg border border-white/[0.07] bg-[#0b0b0f] p-2.5">
                    <div className="text-[10px] font-mono uppercase text-zinc-500">
                      Est. Cost
                    </div>
                    <div className="mt-0.5 font-mono text-sm font-bold text-zinc-200 tabular-nums">
                      {formatUsd(compareResult.baseline.estimatedCostUsd)}
                    </div>
                  </div>
                  <div className="rounded-lg border border-white/[0.07] bg-[#0b0b0f] p-2.5">
                    <div className="text-[10px] font-mono uppercase text-zinc-500 flex items-center gap-1">
                      <Clock className="w-3 h-3" />
                      Latency
                    </div>
                    <div className="mt-0.5 font-mono text-sm font-bold text-zinc-200 tabular-nums">
                      {compareResult.baseline.latencyMs}ms
                    </div>
                  </div>
                  <div className="rounded-lg border border-white/[0.07] bg-[#0b0b0f] p-2.5">
                    <div className="text-[10px] font-mono uppercase text-zinc-500 flex items-center gap-1">
                      <FileText className="w-3 h-3" />
                      Files Read
                    </div>
                    <div className="mt-0.5 font-mono text-sm font-bold text-zinc-200 tabular-nums">
                      {compareResult.baseline.filesRead}
                    </div>
                  </div>
                </div>

                {/* Output Preview */}
                <div className="p-4 flex-1 flex flex-col">
                  <div className="mb-2 flex items-center justify-between font-mono text-[10.5px] text-zinc-500">
                    <span>BASELINE OUTPUT PREVIEW</span>
                    <span>{compareResult.baseline.outputTokens} out tok</span>
                  </div>
                  <pre className="flex-1 max-h-[340px] overflow-auto rounded-xl border border-white/10 bg-[#07070a] p-3.5 font-mono text-[11.5px] leading-relaxed text-zinc-300 whitespace-pre-wrap break-words">
                    {compareResult.baseline.output}
                  </pre>
                </div>
              </div>

              {/* RIGHT: With CTX//COMPILE */}
              <div className="rounded-2xl border border-emerald-500/35 bg-[#0e1412] flex flex-col overflow-hidden shadow-[0_0_40px_-18px_rgba(16,185,129,0.4)]">
                <div className="px-4 py-3.5 border-b border-emerald-500/20 bg-[#101a16] flex flex-wrap items-center justify-between gap-2">
                  <div>
                    <span className="text-[10px] font-mono uppercase tracking-wider text-emerald-400">
                      Optimized
                    </span>
                    <h3 className="text-sm font-semibold text-white">
                      With CTX//COMPILE (Compiled + Routed + Gate)
                    </h3>
                  </div>

                  <div className="flex items-center gap-1.5 font-mono text-[10.5px]">
                    {compareResult.compiled.escalated ? (
                      <span className="inline-flex items-center gap-1 rounded-md border border-rose-500/45 bg-rose-500/15 px-2 py-0.5 font-semibold text-rose-200">
                        <ShieldAlert className="w-3 h-3" />
                        <span className="uppercase">
                          {compareResult.compiled.initialTier}
                        </span>
                        <ArrowRight className="w-3 h-3" />
                        <span className="uppercase">
                          {compareResult.compiled.finalTier}
                        </span>
                      </span>
                    ) : (
                      <span
                        className={`inline-flex items-center gap-1 rounded-md border px-2 py-0.5 font-semibold uppercase ${
                          compareResult.compiled.finalTier === "fast"
                            ? "border-emerald-500/40 bg-emerald-500/15 text-emerald-300"
                            : "border-violet-500/45 bg-violet-500/15 text-violet-200"
                        }`}
                      >
                        {compareResult.compiled.finalTier === "fast" ? (
                          <Zap className="w-3 h-3" />
                        ) : (
                          <Sparkles className="w-3 h-3" />
                        )}
                        {compareResult.compiled.finalTier}
                      </span>
                    )}
                    <span className="rounded-md border border-white/10 bg-black/30 px-2 py-0.5 text-zinc-200">
                      {compareResult.compiled.model}
                    </span>
                  </div>
                </div>

                {/* Metrics Grid */}
                <div className="grid grid-cols-2 sm:grid-cols-4 gap-2 p-4 border-b border-white/[0.06]">
                  <div className="rounded-lg border border-emerald-500/20 bg-black/30 p-2.5">
                    <div className="text-[10px] font-mono uppercase text-zinc-400">
                      Compiled In
                    </div>
                    <div className="mt-0.5 font-mono text-sm font-bold text-emerald-300 tabular-nums">
                      {compareResult.compiled.inputTokens.toLocaleString()}
                    </div>
                  </div>
                  <div className="rounded-lg border border-emerald-500/20 bg-black/30 p-2.5">
                    <div className="text-[10px] font-mono uppercase text-zinc-400">
                      Est. Cost
                    </div>
                    <div className="mt-0.5 font-mono text-sm font-bold text-cyan-300 tabular-nums">
                      {formatUsd(compareResult.compiled.estimatedCostUsd)}
                    </div>
                  </div>
                  <div className="rounded-lg border border-emerald-500/20 bg-black/30 p-2.5">
                    <div className="text-[10px] font-mono uppercase text-zinc-400">
                      Latency
                    </div>
                    <div className="mt-0.5 font-mono text-sm font-bold text-zinc-100 tabular-nums">
                      {compareResult.compiled.latencyMs}ms
                    </div>
                  </div>
                  <div className="rounded-lg border border-emerald-500/20 bg-black/30 p-2.5">
                    <div className="text-[10px] font-mono uppercase text-zinc-400">
                      Syntax Gate
                    </div>
                    <div className="mt-0.5 font-mono text-xs font-bold flex items-center gap-1">
                      {compareResult.compiled.syntaxGatePassed ? (
                        <span className="text-emerald-300 flex items-center gap-1">
                          <ShieldCheck className="w-3.5 h-3.5" />
                          VERIFIED
                        </span>
                      ) : (
                        <span className="text-rose-300 flex items-center gap-1">
                          <ShieldAlert className="w-3.5 h-3.5" />
                          CAUGHT
                        </span>
                      )}
                    </div>
                  </div>
                </div>

                {/* Escalation Notice (when triggered) */}
                {compareResult.compiled.escalated &&
                  compareResult.compiled.escalationReason && (
                    <div className="mx-4 mt-3 rounded-xl border border-amber-500/35 bg-amber-500/12 px-3 py-2 text-xs text-amber-200 flex items-start gap-2">
                      <ShieldAlert className="w-4 h-4 text-amber-400 shrink-0 mt-0.5" />
                      <span>
                        <strong className="font-semibold">Auto-Escalated:</strong>{" "}
                        {compareResult.compiled.escalationReason}
                      </span>
                    </div>
                  )}

                {/* Output Preview */}
                <div className="p-4 flex-1 flex flex-col">
                  <div className="mb-2 flex items-center justify-between font-mono text-[10.5px] text-zinc-400">
                    <span>
                      COMPILED OUTPUT ({compareResult.compiled.symbolsSelected} symbols packed)
                    </span>
                    <span>{compareResult.compiled.outputTokens} out tok</span>
                  </div>
                  <pre className="flex-1 max-h-[340px] overflow-auto rounded-xl border border-emerald-500/20 bg-[#070a08] p-3.5 font-mono text-[11.5px] leading-relaxed text-zinc-200 whitespace-pre-wrap break-words">
                    {compareResult.compiled.output}
                  </pre>
                </div>
              </div>
            </section>
          </>
        ) : (
          <div className="rounded-2xl border border-dashed border-white/15 bg-[#101015] p-10 text-center space-y-3">
            <GitCompareArrows className="w-8 h-8 text-emerald-400/70 mx-auto" />
            <div className="text-sm font-medium text-zinc-200">
              Ready to compare Standard Frontier vs. CTX//COMPILE
            </div>
            <p className="text-xs text-zinc-400 max-w-md mx-auto">
              Click <strong className="text-zinc-200">Run Side-by-Side Comparison</strong> above to measure real token reduction, cost savings, latency speedup, and Tree-sitter syntax verification.
            </p>
          </div>
        )}
      </div>
    </div>
  );
}
