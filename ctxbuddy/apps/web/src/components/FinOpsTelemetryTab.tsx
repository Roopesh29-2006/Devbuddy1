import { useEffect, useRef, useState } from "react";
import {
  ArrowRight,
  BarChart3,
  CheckCircle2,
  Coins,
  FlaskConical,
  Gauge,
  Loader2,
  RefreshCw,
  ShieldAlert,
  ShieldCheck,
  SlidersHorizontal,
  TrendingDown,
} from "lucide-react";
import type {
  CalibrationApiResponse,
  ShadowCalibrationConfig,
  TelemetryApiResponse,
  TelemetryRun,
} from "../types";

interface FinOpsTelemetryTabProps {
  telemetry: TelemetryApiResponse;
  calibration: CalibrationApiResponse;
  isRunningCalibration: boolean;
  calibrationError: string | null;
  onRunCalibration: () => void;
  onUpdateCalibrationConfig: (patch: Partial<ShadowCalibrationConfig>) => void;
  onRefresh: () => void;
  isRefreshing: boolean;
}

function getRunRawTokens(r: TelemetryRun): number {
  return r.rawTokens ?? r.rawBaselineTokens ?? 0;
}

function getRunCompiledTokens(r: TelemetryRun): number {
  return r.compiledTokens ?? r.usedTokens ?? 0;
}

function getRunSavingsPct(r: TelemetryRun): number {
  if (typeof r.savingsPercent === "number") return r.savingsPercent;
  const raw = getRunRawTokens(r);
  const comp = getRunCompiledTokens(r);
  if (raw <= 0) return 0;
  return Number((((raw - comp) / raw) * 100).toFixed(1));
}

function formatUsd(val: number): string {
  if (!Number.isFinite(val)) return "$0.000";
  if (val >= 1) return `$${val.toFixed(2)}`;
  return `$${val.toFixed(4)}`;
}

export function FinOpsTelemetryTab({
  telemetry,
  calibration,
  isRunningCalibration,
  calibrationError,
  onRunCalibration,
  onUpdateCalibrationConfig,
  onRefresh,
  isRefreshing,
}: FinOpsTelemetryTabProps) {
  const { summary, recentRuns } = telemetry;
  const calSummary = calibration.summary;
  const recentCalibrations = calibration.recentCalibrations;

  // Local slider values synced with backend config for smooth scrubbing
  const [sampleRatePct, setSampleRatePct] = useState<number>(
    Math.round(calibration.config.shadowSampleRate * 100)
  );
  const [thresholdPct, setThresholdPct] = useState<number>(
    Math.round(calibration.config.autoPromoteThreshold * 100)
  );
  const saveTimerRef = useRef<number | null>(null);

  useEffect(() => {
    setSampleRatePct(Math.round(calibration.config.shadowSampleRate * 100));
    setThresholdPct(Math.round(calibration.config.autoPromoteThreshold * 100));
  }, [calibration.config.shadowSampleRate, calibration.config.autoPromoteThreshold]);

  useEffect(() => {
    return () => {
      if (saveTimerRef.current !== null) {
        window.clearTimeout(saveTimerRef.current);
      }
    };
  }, []);

  const scheduleConfigSave = (nextSamplePct: number, nextThresholdPct: number) => {
    if (saveTimerRef.current !== null) {
      window.clearTimeout(saveTimerRef.current);
    }
    saveTimerRef.current = window.setTimeout(() => {
      onUpdateCalibrationConfig({
        shadowSampleRate: Number((nextSamplePct / 100).toFixed(2)),
        autoPromoteThreshold: Number((nextThresholdPct / 100).toFixed(2)),
      });
    }, 120);
  };

  const chartRuns = recentRuns.slice(0, 8).reverse();
  const maxRaw = Math.max(
    1000,
    ...chartRuns.map((r) => Math.max(getRunRawTokens(r), getRunCompiledTokens(r)))
  );

  const totalRouted = Math.max(
    1,
    summary.fastRoutedCount + summary.frontierRoutedCount
  );
  const directFast = summary.fastRoutedCount;
  const escalatedCount = summary.escalationCount;
  const directFrontier = Math.max(
    0,
    summary.frontierRoutedCount - summary.escalationCount
  );

  const pctFast = Math.round((directFast / Math.max(1, summary.totalRequests)) * 100);
  const pctEscalated = Math.round(
    (escalatedCount / Math.max(1, summary.totalRequests)) * 100
  );
  const pctFrontier = Math.max(0, 100 - pctFast - pctEscalated);

  return (
    <div className="h-full overflow-y-auto p-4 space-y-4">
      {/* Header + Refresh */}
      <div className="flex items-center justify-between gap-2">
        <div className="flex items-center gap-2">
          <BarChart3 className="w-4 h-4 text-emerald-400" />
          <h3 className="text-xs font-semibold uppercase tracking-wider text-zinc-200">
            Live FinOps &amp; Shadow Parity
          </h3>
        </div>
        <button
          type="button"
          onClick={onRefresh}
          disabled={isRefreshing}
          className="flex items-center gap-1.5 rounded-md border border-white/10 bg-white/[0.04] px-2.5 py-1 text-[11px] font-mono text-zinc-300 hover:bg-white/[0.08] transition cursor-pointer disabled:opacity-50"
        >
          <RefreshCw className={`w-3 h-3 ${isRefreshing ? "animate-spin" : ""}`} />
          <span>Sync</span>
        </button>
      </div>

      {/* SHADOW PARITY CALIBRATION SECTION */}
      <section className="rounded-xl border border-emerald-500/30 bg-gradient-to-b from-[#0e1613] to-[#111116] p-3.5 space-y-3">
        {/* Verified Parity Hero Banner */}
        <div className="flex flex-wrap items-start justify-between gap-2">
          <div className="space-y-1 min-w-0">
            <div className="flex items-center gap-1.5">
              <FlaskConical className="w-3.5 h-3.5 text-emerald-400 shrink-0" />
              <span className="font-mono text-[10.5px] uppercase tracking-wider font-semibold text-emerald-300">
                Shadow Parity Calibration
              </span>
            </div>
            <p className="text-xs font-semibold text-zinc-100 leading-snug">
              {calSummary.verifiedBadgeText}
            </p>
          </div>

          <span
            className={`whitespace-nowrap shrink-0 inline-flex items-center gap-1 rounded-md border px-2 py-0.5 font-mono text-[10px] font-bold uppercase ${
              calSummary.autoPromoteReady
                ? "border-emerald-500/45 bg-emerald-500/15 text-emerald-300"
                : "border-amber-500/40 bg-amber-500/12 text-amber-200"
            }`}
          >
            {calSummary.autoPromoteReady ? (
              <ShieldCheck className="w-3 h-3" />
            ) : (
              <SlidersHorizontal className="w-3 h-3" />
            )}
            {calSummary.autoPromoteReady ? "AUTO-PROMOTE READY" : "CALIBRATING"}
          </span>
        </div>

        {/* Interactive Sliders: Sample Rate + Auto-Promote Threshold */}
        <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
          <div className="rounded-lg border border-white/[0.08] bg-black/30 px-2.5 py-2 space-y-1">
            <div className="flex items-center justify-between font-mono text-[10.5px]">
              <label htmlFor="shadow-sample-rate" className="text-zinc-400">
                Shadow Sample Rate
              </label>
              <span className="text-emerald-300 font-semibold tabular-nums">
                {sampleRatePct}%
              </span>
            </div>
            <input
              id="shadow-sample-rate"
              type="range"
              min={0}
              max={50}
              step={5}
              value={sampleRatePct}
              onChange={(e) => {
                const next = Number(e.target.value);
                setSampleRatePct(next);
                scheduleConfigSave(next, thresholdPct);
              }}
              className="w-full h-1.5 accent-emerald-400 cursor-pointer"
            />
          </div>

          <div className="rounded-lg border border-white/[0.08] bg-black/30 px-2.5 py-2 space-y-1">
            <div className="flex items-center justify-between font-mono text-[10.5px]">
              <label htmlFor="auto-promote-threshold" className="text-zinc-400">
                Auto-Promote Threshold
              </label>
              <span className="text-cyan-300 font-semibold tabular-nums">
                {thresholdPct}%
              </span>
            </div>
            <input
              id="auto-promote-threshold"
              type="range"
              min={75}
              max={99}
              step={1}
              value={thresholdPct}
              onChange={(e) => {
                const next = Number(e.target.value);
                setThresholdPct(next);
                scheduleConfigSave(sampleRatePct, next);
              }}
              className="w-full h-1.5 accent-cyan-400 cursor-pointer"
            />
          </div>
        </div>

        {/* Run Shadow Calibration Now CTA */}
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="font-mono text-[10.5px] text-zinc-400">
            {calSummary.totalCalibrations > 0 ? (
              <span>
                Pass rate:{" "}
                <strong className="text-zinc-200">
                  {calSummary.passRatePercent.toFixed(1)}%
                </strong>{" "}
                ({calSummary.passedThresholdCount}/{calSummary.totalCalibrations})
              </span>
            ) : (
              <span>Compares Fast vs Frontier AST &amp; structural parity</span>
            )}
          </div>

          <button
            type="button"
            onClick={onRunCalibration}
            disabled={isRunningCalibration}
            className="inline-flex items-center gap-1.5 rounded-lg bg-gradient-to-r from-emerald-500 to-cyan-500 px-3 py-1.5 text-xs font-semibold text-zinc-950 shadow-[0_0_18px_-6px_rgba(16,185,129,0.65)] hover:brightness-110 transition cursor-pointer disabled:opacity-50"
          >
            {isRunningCalibration ? (
              <>
                <Loader2 className="w-3.5 h-3.5 animate-spin" />
                <span>Calibrating...</span>
              </>
            ) : (
              <>
                <FlaskConical className="w-3.5 h-3.5" />
                <span>Run Shadow Calibration Now</span>
              </>
            )}
          </button>
        </div>

        {calibrationError && (
          <div className="rounded-lg border border-rose-500/35 bg-rose-500/10 px-2.5 py-1.5 text-[11px] font-mono text-rose-200">
            {calibrationError}
          </div>
        )}

        {/* Calibration History Table */}
        {recentCalibrations.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-white/[0.07] bg-black/30">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-white/[0.06] font-mono text-[9.5px] uppercase text-zinc-500 bg-black/30">
                  <th className="px-2.5 py-1.5 font-medium">Task / Models</th>
                  <th className="px-2 py-1.5 font-medium text-right">AST</th>
                  <th className="px-2 py-1.5 font-medium text-right">Struct</th>
                  <th className="px-2 py-1.5 font-medium text-right">Overall</th>
                  <th className="px-2 py-1.5 font-medium text-right">Saved</th>
                  <th className="px-2.5 py-1.5 font-medium text-right">Status</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-white/[0.05] text-[10.5px]">
                {recentCalibrations.slice(0, 8).map((cal) => (
                  <tr key={cal.id} className="hover:bg-white/[0.02]">
                    <td className="px-2.5 py-2 max-w-[150px]">
                      <div
                        className="truncate text-zinc-200 font-medium"
                        title={cal.task}
                      >
                        {cal.task}
                      </div>
                      <div className="font-mono text-[9.5px] text-zinc-500 truncate">
                        {cal.fastModel} → {cal.frontierModel}
                      </div>
                    </td>
                    <td className="px-2 py-2 text-right font-mono text-zinc-300 tabular-nums">
                      {Math.round(cal.astParity * 100)}%
                    </td>
                    <td className="px-2 py-2 text-right font-mono text-zinc-300 tabular-nums">
                      {Math.round(cal.structuralParity * 100)}%
                    </td>
                    <td className="px-2 py-2 text-right font-mono font-semibold text-emerald-300 tabular-nums">
                      {(cal.overallParity * 100).toFixed(1)}%
                    </td>
                    <td className="px-2 py-2 text-right font-mono text-cyan-300 tabular-nums">
                      -{cal.costSavingsPercent.toFixed(1)}%
                    </td>
                    <td className="px-2.5 py-2 text-right whitespace-nowrap">
                      {cal.passedThreshold ? (
                        <span className="inline-flex items-center gap-0.5 rounded border border-emerald-500/35 bg-emerald-500/15 px-1.5 py-0.5 font-mono text-[9.5px] font-semibold text-emerald-300">
                          <CheckCircle2 className="w-2.5 h-2.5" />
                          PASS
                        </span>
                      ) : (
                        <span className="rounded border border-amber-500/40 bg-amber-500/15 px-1.5 py-0.5 font-mono text-[9.5px] font-semibold text-amber-200">
                          BELOW THRESHOLD
                        </span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>

      {/* Aggregate FinOps Summary Grid */}
      <div className="grid grid-cols-2 gap-2.5">
        <div className="rounded-xl border border-white/10 bg-[#111116] p-3">
          <div className="flex items-center gap-1.5 text-[10.5px] text-zinc-400">
            <TrendingDown className="w-3.5 h-3.5 text-emerald-400" />
            <span>Avg Token Savings</span>
          </div>
          <div className="mt-1.5 font-mono text-lg font-bold text-emerald-300 tabular-nums">
            {summary.avgTokenSavingsPercent.toFixed(1)}%
          </div>
          <div className="mt-0.5 font-mono text-[10.5px] text-zinc-500 tabular-nums">
            {summary.totalTokensSaved.toLocaleString()} tok saved total
          </div>
        </div>

        <div className="rounded-xl border border-white/10 bg-[#111116] p-3">
          <div className="flex items-center gap-1.5 text-[10.5px] text-zinc-400">
            <Coins className="w-3.5 h-3.5 text-cyan-400" />
            <span>Total Cost Saved</span>
          </div>
          <div className="mt-1.5 font-mono text-lg font-bold text-cyan-300 tabular-nums">
            {formatUsd(summary.estimatedMoneySavedUsd)}
          </div>
          <div className="mt-0.5 font-mono text-[10.5px] text-zinc-500 tabular-nums">
            {formatUsd(summary.estimatedActualCostUsd)} vs{" "}
            {formatUsd(summary.estimatedRawCostUsd)} raw
          </div>
        </div>

        <div className="rounded-xl border border-white/10 bg-[#111116] p-3">
          <div className="flex items-center gap-1.5 text-[10.5px] text-zinc-400">
            <ShieldAlert className="w-3.5 h-3.5 text-amber-400" />
            <span>Escalation Rate</span>
          </div>
          <div className="mt-1.5 font-mono text-lg font-bold text-zinc-100 tabular-nums">
            {summary.escalationRatePercent.toFixed(1)}%
          </div>
          <div className="mt-0.5 font-mono text-[10.5px] text-zinc-500 tabular-nums">
            {summary.escalationCount} / {summary.totalRequests} runs caught
          </div>
        </div>

        <div className="rounded-xl border border-white/10 bg-[#111116] p-3">
          <div className="flex items-center gap-1.5 text-[10.5px] text-zinc-400">
            <Gauge className="w-3.5 h-3.5 text-violet-400" />
            <span>Avg Compile Time</span>
          </div>
          <div className="mt-1.5 font-mono text-lg font-bold text-zinc-100 tabular-nums">
            {Math.round(summary.avgCompileTimeMs)}ms
          </div>
          <div className="mt-0.5 font-mono text-[10.5px] text-zinc-500 tabular-nums">
            {summary.totalRequests} total routed runs
          </div>
        </div>
      </div>

      {/* Routing Split Bar: Fast vs Escalated vs Frontier */}
      <div className="rounded-xl border border-white/10 bg-[#111116] p-3.5 space-y-2.5">
        <div className="flex items-center justify-between text-xs">
          <span className="font-medium text-zinc-200">Adaptive Model Tier Split</span>
          <span className="font-mono text-[11px] text-zinc-500">
            {totalRouted} decisions
          </span>
        </div>

        <div className="h-2.5 w-full rounded-full bg-zinc-800 overflow-hidden flex">
          {pctFast > 0 && (
            <div
              className="h-full bg-emerald-500 transition-all duration-300"
              style={{ width: `${pctFast}%` }}
              title={`Fast Tier (${directFast})`}
            />
          )}
          {pctEscalated > 0 && (
            <div
              className="h-full bg-rose-500 transition-all duration-300"
              style={{ width: `${pctEscalated}%` }}
              title={`Escalated via Syntax Gate (${escalatedCount})`}
            />
          )}
          {pctFrontier > 0 && (
            <div
              className="h-full bg-violet-500 transition-all duration-300"
              style={{ width: `${pctFrontier}%` }}
              title={`Frontier Direct (${directFrontier})`}
            />
          )}
        </div>

        <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] font-mono">
          <div className="flex items-center gap-1.5">
            <span className="h-2 w-2 rounded-full bg-emerald-500" />
            <span className="text-zinc-300">Fast: {directFast}</span>
          </div>
          <div className="flex items-center gap-1.5">
            <span className="h-2 w-2 rounded-full bg-rose-500" />
            <span className="text-zinc-300">Escalated: {escalatedCount}</span>
          </div>
          <div className="flex items-center gap-1.5">
            <span className="h-2 w-2 rounded-full bg-violet-500" />
            <span className="text-zinc-300">Frontier: {directFrontier}</span>
          </div>
        </div>
      </div>

      {/* Pure CSS/SVG Grouped Bar Chart: Raw vs Compiled Tokens per Run */}
      <div className="rounded-xl border border-white/10 bg-[#111116] p-3.5">
        <div className="flex items-center justify-between mb-3">
          <span className="text-xs font-medium text-zinc-200">
            Raw vs Compiled Tokens (Recent Runs)
          </span>
          <div className="flex items-center gap-3 text-[10.5px] font-mono">
            <span className="flex items-center gap-1 text-zinc-400">
              <span className="h-2 w-2 rounded-sm bg-zinc-600" />
              Raw
            </span>
            <span className="flex items-center gap-1 text-emerald-300">
              <span className="h-2 w-2 rounded-sm bg-emerald-400" />
              Compiled
            </span>
          </div>
        </div>

        {chartRuns.length === 0 ? (
          <div className="py-6 text-center text-xs text-zinc-500">
            No telemetry runs recorded yet. Click &quot;Run Adaptive Router&quot; to populate live FinOps metrics.
          </div>
        ) : (
          <div className="flex items-end gap-2 h-36 pt-4 px-1">
            {chartRuns.map((run, idx) => {
              const raw = getRunRawTokens(run);
              const comp = getRunCompiledTokens(run);
              const rawH = Math.max(8, Math.round((raw / maxRaw) * 100));
              const compH = Math.max(6, Math.round((comp / maxRaw) * 100));
              const savedPct = getRunSavingsPct(run);

              return (
                <div
                  key={run.id ?? idx}
                  className="flex-1 flex flex-col items-center gap-1 min-w-0 group"
                  title={`${run.task}\nRaw: ${raw} tok | Compiled: ${comp} tok (-${savedPct}%)`}
                >
                  <span className="font-mono text-[9.5px] text-emerald-300 opacity-85 group-hover:opacity-100 tabular-nums">
                    -{Math.round(savedPct)}%
                  </span>
                  <div className="w-full h-24 flex items-end justify-center gap-1">
                    <div
                      className="w-3 sm:w-3.5 rounded-t bg-zinc-700/80 group-hover:bg-zinc-500 transition-all"
                      style={{ height: `${rawH}%` }}
                    />
                    <div
                      className={`w-3 sm:w-3.5 rounded-t transition-all ${
                        run.escalated
                          ? "bg-gradient-to-t from-rose-500 to-violet-400"
                          : "bg-gradient-to-t from-emerald-500 to-cyan-400"
                      }`}
                      style={{ height: `${compH}%` }}
                    />
                  </div>
                  <span className="font-mono text-[9.5px] text-zinc-500">
                    #{idx + 1}
                  </span>
                </div>
              );
            })}
          </div>
        )}
      </div>

      {/* Recent Runs Table */}
      <div className="rounded-xl border border-white/10 bg-[#111116] overflow-hidden">
        <div className="px-3.5 py-2 border-b border-white/[0.07] flex items-center justify-between">
          <span className="text-xs font-medium text-zinc-200">Recent Runs</span>
          <span className="font-mono text-[10.5px] text-zinc-500">
            Latest {Math.min(10, recentRuns.length)}
          </span>
        </div>

        <div className="overflow-x-auto">
          <table className="w-full text-left border-collapse">
            <thead>
              <tr className="border-b border-white/[0.06] font-mono text-[10px] uppercase text-zinc-500 bg-black/25">
                <th className="px-3 py-2 font-medium">Task</th>
                <th className="px-2 py-2 font-medium">Route</th>
                <th className="px-2 py-2 font-medium text-right">Tokens</th>
                <th className="px-3 py-2 font-medium text-right">Saved</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-white/[0.05] text-[11px]">
              {recentRuns.slice(0, 10).map((run, idx) => {
                const raw = getRunRawTokens(run);
                const comp = getRunCompiledTokens(run);
                const saved = getRunSavingsPct(run);
                const finalTier = run.finalTier ?? run.initialTier ?? "fast";

                return (
                  <tr key={run.id ?? idx} className="hover:bg-white/[0.02]">
                    <td className="px-3 py-2 max-w-[165px]">
                      <div
                        className="truncate text-zinc-200 font-medium"
                        title={run.task}
                      >
                        {run.task}
                      </div>
                    </td>
                    <td className="px-2 py-2 whitespace-nowrap font-mono text-[10px]">
                      {run.escalated ? (
                        <span className="inline-flex items-center gap-0.5 rounded border border-rose-500/40 bg-rose-500/15 px-1.5 py-0.5 text-rose-200">
                          F<ArrowRight className="w-2.5 h-2.5" />P
                        </span>
                      ) : finalTier === "frontier" ? (
                        <span className="rounded border border-violet-500/40 bg-violet-500/15 px-1.5 py-0.5 text-violet-300">
                          FRONTIER
                        </span>
                      ) : (
                        <span className="rounded border border-emerald-500/40 bg-emerald-500/15 px-1.5 py-0.5 text-emerald-300">
                          FAST
                        </span>
                      )}
                    </td>
                    <td className="px-2 py-2 text-right font-mono text-zinc-400 whitespace-nowrap tabular-nums">
                      <span className="text-zinc-200">{comp.toLocaleString()}</span>
                      <span className="text-zinc-600">/{raw.toLocaleString()}</span>
                    </td>
                    <td className="px-3 py-2 text-right font-mono font-semibold text-emerald-300 whitespace-nowrap tabular-nums">
                      -{saved.toFixed(1)}%
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      </div>
    </div>
  );
}
