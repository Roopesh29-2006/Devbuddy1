import {
  AlertOctagon,
  ArrowRight,
  CheckCircle2,
  Cpu,
  GitBranch,
  Play,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Zap,
} from "lucide-react";
import type { CompileResult, ExecutionResult, RoutingDecision } from "../types";

interface PipelineTraceTabProps {
  compile: CompileResult;
  routingDecision: RoutingDecision;
  execution: ExecutionResult | null;
  forceSyntaxFailure: boolean;
  isRouting: boolean;
  onRunRouter: () => void;
}

export function PipelineTraceTab({
  compile,
  routingDecision,
  execution,
  forceSyntaxFailure,
  isRouting,
  onRunRouter,
}: PipelineTraceTabProps) {
  const gate = execution?.syntaxGate ?? null;
  const escalated = execution?.escalated ?? false;

  return (
    <div className="h-full overflow-y-auto p-4 space-y-3.5">
      {/* Stage 1: AST + Git Dependency Graph */}
      <div className="relative rounded-xl border border-emerald-500/30 bg-[#101513] p-3.5">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <div className="flex h-6 w-6 items-center justify-center rounded-md bg-emerald-500/20 text-emerald-300 font-mono text-xs font-bold">
              1
            </div>
            <div>
              <h3 className="text-xs font-semibold text-zinc-100 flex items-center gap-1.5">
                <GitBranch className="w-3.5 h-3.5 text-emerald-400" />
                AST + Git Co-Change Graph Compilation
              </h3>
            </div>
          </div>
          <span className="rounded-md border border-emerald-500/35 bg-emerald-500/15 px-2 py-0.5 font-mono text-[10px] font-semibold text-emerald-300">
            DONE • {compile.compileTimeMs}ms
          </span>
        </div>

        <div className="mt-2.5 grid grid-cols-3 gap-2 font-mono text-[11px]">
          <div className="rounded-lg border border-white/[0.06] bg-black/30 px-2.5 py-1.5">
            <span className="text-zinc-500 block text-[10px]">INDEXED</span>
            <span className="text-zinc-200">
              {compile.metrics.totalIndexedSymbols} sym / {compile.metrics.totalEdges} edges
            </span>
          </div>
          <div className="rounded-lg border border-white/[0.06] bg-black/30 px-2.5 py-1.5">
            <span className="text-zinc-500 block text-[10px]">3-TIER PACK</span>
            <span className="text-zinc-200">
              T1:{compile.metrics.tier1Count} • T2:{compile.metrics.tier2Count} • T3:{compile.metrics.tier3Count}
            </span>
          </div>
          <div className="rounded-lg border border-white/[0.06] bg-black/30 px-2.5 py-1.5">
            <span className="text-zinc-500 block text-[10px]">REDUCTION</span>
            <span className="text-emerald-300 font-semibold">
              -{compile.savingsPercent.toFixed(1)}% ({compile.usedTokens} tok)
            </span>
          </div>
        </div>
      </div>

      {/* Stage 2: Complexity Pre-Route */}
      <div className="relative rounded-xl border border-white/12 bg-[#111117] p-3.5">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <div className="flex h-6 w-6 items-center justify-center rounded-md bg-cyan-500/20 text-cyan-300 font-mono text-xs font-bold">
              2
            </div>
            <h3 className="text-xs font-semibold text-zinc-100 flex items-center gap-1.5">
              <Cpu className="w-3.5 h-3.5 text-cyan-400" />
              Graph Complexity Pre-Route
            </h3>
          </div>
          <span
            className={`rounded-md border px-2 py-0.5 font-mono text-[10px] font-bold uppercase ${
              routingDecision.selectedTier === "fast"
                ? "border-emerald-500/40 bg-emerald-500/15 text-emerald-300"
                : "border-violet-500/40 bg-violet-500/15 text-violet-300"
            }`}
          >
            {routingDecision.selectedTier} • {routingDecision.selectedModel}
          </span>
        </div>

        <div className="mt-2.5 space-y-1.5">
          {routingDecision.reasons.map((reason, idx) => (
            <div
              key={idx}
              className="flex items-start gap-2 text-xs text-zinc-300 rounded-md bg-white/[0.025] px-2.5 py-1.5 border border-white/[0.05]"
            >
              <CheckCircle2 className="w-3.5 h-3.5 text-cyan-400 shrink-0 mt-0.5" />
              <span>{reason}</span>
            </div>
          ))}
        </div>
      </div>

      {/* Stage 3: Tree-sitter Syntax Verification Gate */}
      <div
        className={`relative rounded-xl border p-3.5 ${
          !execution
            ? "border-dashed border-white/15 bg-[#101015]"
            : gate?.passed
            ? "border-emerald-500/35 bg-[#0f1613]"
            : "border-rose-500/50 bg-[#1a0d11] shadow-[0_0_28px_-10px_rgba(244,63,94,0.5)]"
        }`}
      >
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <div
              className={`flex h-6 w-6 items-center justify-center rounded-md font-mono text-xs font-bold ${
                !execution
                  ? "bg-zinc-800 text-zinc-400"
                  : gate?.passed
                  ? "bg-emerald-500/20 text-emerald-300"
                  : "bg-rose-500/25 text-rose-300"
              }`}
            >
              3
            </div>
            <h3 className="text-xs font-semibold text-zinc-100 flex items-center gap-1.5">
              {gate && !gate.passed ? (
                <ShieldAlert className="w-3.5 h-3.5 text-rose-400" />
              ) : (
                <ShieldCheck className="w-3.5 h-3.5 text-emerald-400" />
              )}
              Tree-sitter Syntax Verification Gate
            </h3>
          </div>

          {!execution ? (
            <span className="rounded-md border border-zinc-700 bg-zinc-800/80 px-2 py-0.5 font-mono text-[10px] text-zinc-400">
              PENDING RUN
            </span>
          ) : gate?.passed ? (
            <span className="rounded-md border border-emerald-500/40 bg-emerald-500/15 px-2 py-0.5 font-mono text-[10px] font-bold text-emerald-300">
              PASSED • {Math.round((gate.confidence ?? 1) * 100)}% CONF
            </span>
          ) : (
            <span className="rounded-md border border-rose-500/50 bg-rose-500/20 px-2 py-0.5 font-mono text-[10px] font-bold text-rose-200">
              FAILED • {gate?.errors.length ?? 1} AST ERRORS
            </span>
          )}
        </div>

        {!execution ? (
          <div className="mt-3 flex flex-col sm:flex-row sm:items-center justify-between gap-2.5 rounded-lg border border-white/[0.06] bg-black/30 px-3 py-2.5">
            <p className="text-xs text-zinc-400">
              Execute the adaptive router to parse model output with Tree-sitter
              {forceSyntaxFailure
                ? " (Syntax Error Injection ARMED — will trigger escalation)."
                : "."}
            </p>
            <button
              type="button"
              onClick={onRunRouter}
              disabled={isRouting}
              className="shrink-0 flex items-center gap-1.5 rounded-lg bg-emerald-500 px-3 py-1.5 text-xs font-semibold text-zinc-950 hover:bg-emerald-400 transition cursor-pointer disabled:opacity-50"
            >
              <Play className="w-3 h-3 fill-current" />
              <span>Run Router Now</span>
            </button>
          </div>
        ) : (
          <div className="mt-2.5 space-y-2.5">
            <div className="flex items-center gap-3 font-mono text-[11px] text-zinc-400">
              <span>Blocks parsed: {gate?.checkedBlocks ?? 0}</span>
              <span>•</span>
              <span>Confidence: {Math.round((gate?.confidence ?? 0) * 100)}%</span>
              <span>•</span>
              <span>Initial model: {execution.initialModel}</span>
            </div>

            {gate && gate.errors.length > 0 && (
              <div className="space-y-1.5">
                {gate.errors.map((err, i) => (
                  <div
                    key={i}
                    className="flex items-start gap-2 rounded-lg border border-rose-500/35 bg-rose-950/40 px-2.5 py-2 font-mono text-[11px] text-rose-200"
                  >
                    <AlertOctagon className="w-3.5 h-3.5 text-rose-400 shrink-0 mt-0.5" />
                    <span>{err}</span>
                  </div>
                ))}
              </div>
            )}

            {(execution.escalated || (gate && !gate.passed)) &&
              execution.fastOutputPreview && (
                <div className="rounded-lg border border-rose-500/30 bg-[#0b0709] overflow-hidden">
                  <div className="px-2.5 py-1 border-b border-rose-500/20 bg-rose-950/30 font-mono text-[10px] text-rose-300">
                    Rejected Fast-Model Output ({execution.initialModel})
                  </div>
                  <pre className="max-h-36 overflow-auto p-2.5 font-mono text-[11px] text-rose-200/90 whitespace-pre-wrap">
                    {execution.fastOutputPreview}
                  </pre>
                </div>
              )}
          </div>
        )}
      </div>

      {/* Stage 4: Result / Auto-Escalation */}
      <div
        className={`relative rounded-xl border p-3.5 ${
          !execution
            ? "border-dashed border-white/15 bg-[#101015]"
            : escalated
            ? "border-violet-500/45 bg-[#14101d] shadow-[0_0_28px_-10px_rgba(139,92,246,0.45)]"
            : "border-emerald-500/30 bg-[#101417]"
        }`}
      >
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <div
              className={`flex h-6 w-6 items-center justify-center rounded-md font-mono text-xs font-bold ${
                !execution
                  ? "bg-zinc-800 text-zinc-400"
                  : escalated
                  ? "bg-violet-500/25 text-violet-300"
                  : "bg-emerald-500/20 text-emerald-300"
              }`}
            >
              4
            </div>
            <h3 className="text-xs font-semibold text-zinc-100 flex items-center gap-1.5">
              {escalated ? (
                <Zap className="w-3.5 h-3.5 text-violet-400" />
              ) : (
                <Sparkles className="w-3.5 h-3.5 text-emerald-400" />
              )}
              {escalated ? "Auto-Escalated to Frontier" : "Verified Final Response"}
            </h3>
          </div>

          {execution && (
            <div className="flex items-center gap-1.5 font-mono text-[10.5px]">
              {escalated ? (
                <span className="flex items-center gap-1 rounded-md border border-violet-500/40 bg-violet-500/15 px-2 py-0.5 text-violet-200 font-semibold">
                  <span className="uppercase">{execution.initialTier}</span>
                  <ArrowRight className="w-3 h-3" />
                  <span className="uppercase">{execution.finalTier}</span>
                </span>
              ) : (
                <span className="rounded-md border border-emerald-500/35 bg-emerald-500/15 px-2 py-0.5 text-emerald-300 font-semibold uppercase">
                  {execution.finalTier} • {execution.latencyMs}ms
                </span>
              )}
            </div>
          )}
        </div>

        {execution ? (
          <div className="mt-2.5 space-y-2.5">
            {escalated && execution.escalationReason && (
              <div className="rounded-lg border border-violet-500/35 bg-violet-950/35 px-3 py-2 text-xs text-violet-200">
                <span className="font-mono text-[10px] uppercase tracking-wider text-violet-400 block mb-0.5">
                  Escalation Trigger
                </span>
                {execution.escalationReason}
              </div>
            )}

            <div className="rounded-lg border border-white/10 bg-[#08080b] overflow-hidden">
              <div className="flex items-center justify-between px-3 py-1.5 border-b border-white/[0.07] bg-[#0e0e13] font-mono text-[10.5px] text-zinc-400">
                <span>Final Output ({execution.finalModel})</span>
                <span>{execution.latencyMs}ms total</span>
              </div>
              <pre className="max-h-[260px] overflow-auto p-3 font-mono text-[11.5px] leading-relaxed text-zinc-200 whitespace-pre-wrap break-words">
                {execution.finalOutput}
              </pre>
            </div>
          </div>
        ) : (
          <p className="mt-2 text-xs text-zinc-500">
            Final verified code output and escalation trace will appear here after running the Adaptive Router.
          </p>
        )}
      </div>
    </div>
  );
}
