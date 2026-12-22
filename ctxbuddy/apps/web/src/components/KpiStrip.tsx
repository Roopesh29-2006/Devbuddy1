import {
  Activity,
  ArrowUpRight,
  Clock,
  Coins,
  Layers,
  ShieldAlert,
  ShieldCheck,
  Zap,
} from "lucide-react";
import type {
  CompileResult,
  ExecutionResult,
  RoutingDecision,
  ShadowCalibrationSummary,
  TelemetrySummary,
} from "../types";

interface KpiStripProps {
  compile: CompileResult;
  routingDecision: RoutingDecision;
  execution: ExecutionResult | null;
  telemetrySummary: TelemetrySummary;
  calibrationSummary?: ShadowCalibrationSummary | null;
}

function formatUsd(val: number): string {
  if (!Number.isFinite(val)) return "$0.0000";
  if (val >= 1) return `$${val.toFixed(2)}`;
  if (val >= 0.01) return `$${val.toFixed(4)}`;
  return `$${val.toFixed(5)}`;
}

export function KpiStrip({
  compile,
  routingDecision,
  execution,
  telemetrySummary,
  calibrationSummary,
}: KpiStripProps) {
  const usedRatio =
    compile.rawBaselineTokens > 0
      ? Math.min(100, Math.max(4, (compile.usedTokens / compile.rawBaselineTokens) * 100))
      : 100;

  const activeTier = execution?.finalTier ?? routingDecision.selectedTier;
  const activeModel = execution?.finalModel ?? routingDecision.selectedModel;
  const escalated = execution?.escalated ?? false;
  const compositeComplexity = routingDecision.complexityScore;
  const complexityPct = Math.round(
    Math.min(1, Math.max(0, compositeComplexity)) * 100
  );

  return (
    <section className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-3 px-4 py-3 border-b border-white/10 bg-[#09090c]">
      {/* Card 1: Token Reduction */}
      <div className="rounded-xl border border-white/10 bg-[#101015] px-3.5 py-3 flex flex-col justify-between">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-1.5 text-[11px] font-medium text-zinc-400">
            <Layers className="w-3.5 h-3.5 text-emerald-400" />
            <span>Token Reduction</span>
          </div>
          <span className="rounded-md border border-emerald-500/35 bg-emerald-500/15 px-2 py-0.5 font-mono text-[11px] font-bold text-emerald-300 tabular-nums">
            -{compile.savingsPercent.toFixed(1)}% SAVED
          </span>
        </div>

        <div className="mt-2 flex items-baseline gap-2">
          <span className="font-mono text-xl font-bold text-zinc-100 tabular-nums">
            {compile.usedTokens.toLocaleString()}
          </span>
          <span className="font-mono text-xs text-zinc-500 tabular-nums">
            / {compile.rawBaselineTokens.toLocaleString()} raw tok
          </span>
        </div>

        <div className="mt-2.5">
          <div className="h-1.5 w-full rounded-full bg-zinc-800/90 overflow-hidden flex">
            <div
              className="h-full bg-gradient-to-r from-emerald-500 to-cyan-400 rounded-full transition-all duration-300"
              style={{ width: `${usedRatio}%` }}
            />
          </div>
          <div className="mt-1 flex items-center justify-between text-[10px] font-mono text-zinc-500">
            <span>{compile.tokensSaved.toLocaleString()} tokens pruned</span>
            <span>budget {compile.tokenBudget.toLocaleString()}</span>
          </div>
        </div>
      </div>

      {/* Card 2: Cost Efficiency */}
      <div className="rounded-xl border border-white/10 bg-[#101015] px-3.5 py-3 flex flex-col justify-between">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-1.5 text-[11px] font-medium text-zinc-400">
            <Coins className="w-3.5 h-3.5 text-cyan-400" />
            <span>Cost Efficiency</span>
          </div>
          <span className="rounded-md border border-cyan-500/30 bg-cyan-500/12 px-2 py-0.5 font-mono text-[11px] font-bold text-cyan-300 tabular-nums">
            {routingDecision.estimatedSavingsPercent.toFixed(1)}% CHEAPER
          </span>
        </div>

        <div className="mt-2 flex items-baseline gap-2">
          <span className="font-mono text-xl font-bold text-zinc-100 tabular-nums">
            {formatUsd(routingDecision.estimatedCostCompiledUsd)}
          </span>
          <span className="font-mono text-xs text-zinc-500 line-through tabular-nums">
            {formatUsd(routingDecision.estimatedCostRawUsd)}
          </span>
        </div>

        <div className="mt-2.5 flex flex-wrap items-center justify-between gap-1.5 text-[10.5px] font-mono">
          {calibrationSummary && calibrationSummary.totalCalibrations > 0 ? (
            <span
              className={`inline-flex items-center gap-1 rounded border px-1.5 py-0.5 text-[10px] font-semibold ${
                calibrationSummary.autoPromoteReady
                  ? "border-emerald-500/35 bg-emerald-500/12 text-emerald-300"
                  : "border-amber-500/35 bg-amber-500/12 text-amber-200"
              }`}
              title={calibrationSummary.verifiedBadgeText}
            >
              <ShieldCheck className="w-3 h-3 shrink-0" />
              <span>{calibrationSummary.avgParityPercent.toFixed(1)}% Shadow Parity</span>
            </span>
          ) : (
            <span className="text-zinc-500">Cumulative Saved</span>
          )}
          <span className="text-emerald-300 font-semibold tabular-nums">
            {formatUsd(telemetrySummary.estimatedMoneySavedUsd)} ({telemetrySummary.totalRequests} runs)
          </span>
        </div>
      </div>

      {/* Card 3: Graph Complexity & Route */}
      <div className="rounded-xl border border-white/10 bg-[#101015] px-3.5 py-3 flex flex-col justify-between">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-1.5 text-[11px] font-medium text-zinc-400">
            <Activity className="w-3.5 h-3.5 text-violet-400" />
            <span>Complexity &amp; Route</span>
          </div>
          <div className="flex items-center gap-1.5">
            {escalated && (
              <span className="flex items-center gap-1 rounded-md border border-rose-500/40 bg-rose-500/15 px-1.5 py-0.5 font-mono text-[10px] font-bold text-rose-300">
                <ShieldAlert className="w-3 h-3" />
                ESCALATED
              </span>
            )}
            <span
              className={`flex items-center gap-1 rounded-md border px-2 py-0.5 font-mono text-[11px] font-bold uppercase ${
                activeTier === "fast"
                  ? "border-emerald-500/40 bg-emerald-500/15 text-emerald-300"
                  : "border-violet-500/45 bg-violet-500/15 text-violet-300"
              }`}
            >
              {activeTier === "fast" ? (
                <Zap className="w-3 h-3" />
              ) : (
                <ArrowUpRight className="w-3 h-3" />
              )}
              {activeTier}
            </span>
          </div>
        </div>

        <div className="mt-2 flex items-baseline justify-between gap-2">
          <span className="font-mono text-xl font-bold text-zinc-100 tabular-nums">
            {compositeComplexity.toFixed(2)}
            <span className="text-xs font-normal text-zinc-500"> / 1.00</span>
          </span>
          <span className="font-mono text-[11px] text-zinc-400 truncate max-w-[140px]">
            {activeModel}
          </span>
        </div>

        {/* Complexity gauge with 0.55 threshold notch */}
        <div className="mt-2.5">
          <div className="relative h-1.5 w-full rounded-full bg-zinc-800/90 overflow-visible">
            <div
              className={`h-full rounded-full transition-all duration-300 ${
                compositeComplexity >= 0.55
                  ? "bg-gradient-to-r from-amber-400 to-violet-500"
                  : "bg-gradient-to-r from-emerald-400 to-cyan-400"
              }`}
              style={{ width: `${Math.max(4, complexityPct)}%` }}
            />
            <div
              className="absolute -top-0.5 h-2.5 w-0.5 bg-white/70 rounded-full"
              style={{ left: "55%" }}
              title="Frontier threshold (0.55)"
            />
          </div>
          <div className="mt-1 flex items-center justify-between text-[10px] font-mono text-zinc-500">
            <span>fast &lt; 0.55</span>
            <span>{compile.metrics.crossFileHops} cross-file hops</span>
          </div>
        </div>
      </div>

      {/* Card 4: Compile Latency & Index Footprint */}
      <div className="rounded-xl border border-white/10 bg-[#101015] px-3.5 py-3 flex flex-col justify-between">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-1.5 text-[11px] font-medium text-zinc-400">
            <Clock className="w-3.5 h-3.5 text-amber-400" />
            <span>Compile Latency</span>
          </div>
          <span className="rounded-md border border-white/10 bg-white/[0.04] px-2 py-0.5 font-mono text-[10.5px] text-zinc-300 tabular-nums">
            {compile.metrics.selectedSymbols} selected
          </span>
        </div>

        <div className="mt-2 flex items-baseline gap-2">
          <span className="font-mono text-xl font-bold text-zinc-100 tabular-nums">
            {compile.compileTimeMs}
            <span className="text-xs font-normal text-zinc-400 ml-0.5">ms</span>
          </span>
          {execution && (
            <span className="font-mono text-[11px] text-zinc-500 tabular-nums">
              • e2e {execution.latencyMs}ms
            </span>
          )}
        </div>

        <div className="mt-2.5 flex items-center justify-between text-[10.5px] font-mono text-zinc-400">
          <span>{compile.metrics.totalIndexedFiles} files</span>
          <span className="text-zinc-600">•</span>
          <span>{compile.metrics.totalIndexedSymbols} symbols</span>
          <span className="text-zinc-600">•</span>
          <span>{compile.metrics.totalEdges} edges</span>
        </div>
      </div>
    </section>
  );
}
