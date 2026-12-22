import {
  AlertTriangle,
  Cpu,
  FolderOpen,
  Play,
  RefreshCw,
  SlidersHorizontal,
  Sparkles,
  Zap,
} from "lucide-react";
import { PRESET_TASKS } from "../demoData";
import type { PresetTask } from "../types";

interface CommandBarProps {
  repoPath: string;
  onRepoPathChange: (value: string) => void;
  task: string;
  onTaskChange: (value: string) => void;
  tokenBudget: number;
  onTokenBudgetChange: (value: number) => void;
  forceSyntaxFailure: boolean;
  onForceSyntaxFailureChange: (value: boolean) => void;
  onCompile: () => void;
  onSimulateRoute: () => void;
  onSelectPreset: (preset: PresetTask) => void;
  isCompiling: boolean;
  isRouting: boolean;
}

export function CommandBar({
  repoPath,
  onRepoPathChange,
  task,
  onTaskChange,
  tokenBudget,
  onTokenBudgetChange,
  forceSyntaxFailure,
  onForceSyntaxFailureChange,
  onCompile,
  onSimulateRoute,
  onSelectPreset,
  isCompiling,
  isRouting,
}: CommandBarProps) {
  const busy = isCompiling || isRouting;

  return (
    <div className="border-b border-white/10 bg-[#0d0d12]/95">
      {/* Row 1: Presets + Project Folder Path */}
      <div className="flex flex-wrap items-center justify-between gap-2.5 px-4 py-2 border-b border-white/[0.06]">
        <div className="flex flex-wrap items-center gap-1.5">
          <span className="text-[10px] font-mono uppercase tracking-wider text-zinc-500 mr-1">
            Presets
          </span>
          {PRESET_TASKS.map((preset) => {
            const active = task.trim() === preset.task.trim();
            return (
              <button
                key={preset.id}
                type="button"
                onClick={() => onSelectPreset(preset)}
                disabled={busy}
                className={`flex items-center gap-1.5 rounded-md border px-2.5 py-1 text-xs font-medium transition cursor-pointer disabled:opacity-50 ${
                  active
                    ? "border-emerald-500/45 bg-emerald-500/12 text-emerald-200"
                    : "border-white/10 bg-white/[0.03] text-zinc-300 hover:bg-white/[0.07] hover:border-white/20 hover:text-white"
                }`}
                title={preset.shortDesc}
              >
                <Sparkles className="w-3 h-3 text-emerald-400/80" />
                <span>{preset.label}</span>
              </button>
            );
          })}
        </div>

        {/* Project Folder (repoPath) */}
        <div className="flex items-center gap-2 rounded-lg border border-white/10 bg-[#111116] px-2.5 py-1 min-w-[240px] max-w-[380px] flex-1 sm:flex-initial">
          <FolderOpen className="w-3.5 h-3.5 text-zinc-500 shrink-0" />
          <input
            type="text"
            value={repoPath}
            onChange={(e) => onRepoPathChange(e.target.value)}
            placeholder="Project folder (blank = current workspace)"
            className="w-full bg-transparent font-mono text-[11px] text-zinc-200 placeholder:text-zinc-500 focus:outline-none"
          />
        </div>
      </div>

      {/* Row 2: Task Input + Budget Slider + Syntax Failure Toggle + Action Buttons */}
      <div className="flex flex-col lg:flex-row items-stretch lg:items-center gap-2.5 px-4 py-2.5">
        {/* Task Prompt Input */}
        <div className="relative flex-1 min-w-[260px]">
          <input
            type="text"
            value={task}
            onChange={(e) => onTaskChange(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && !e.shiftKey && !busy) {
                e.preventDefault();
                onCompile();
              }
            }}
            placeholder="Describe a coding task or refactor to compile AST context..."
            className="w-full rounded-lg border border-white/12 bg-[#111116] px-3.5 py-2 text-xs sm:text-sm text-zinc-100 placeholder:text-zinc-500 focus:border-emerald-500/60 focus:outline-none focus:ring-2 focus:ring-emerald-500/15 transition"
          />
        </div>

        {/* Token Budget Slider */}
        <div className="flex items-center gap-2.5 rounded-lg border border-white/10 bg-[#111116] px-3 py-1.5 shrink-0">
          <SlidersHorizontal className="w-3.5 h-3.5 text-zinc-400 shrink-0" />
          <div className="flex flex-col">
            <div className="flex items-center justify-between gap-3">
              <span className="text-[10px] font-mono uppercase tracking-wider text-zinc-400">
                Budget
              </span>
              <span className="font-mono text-xs font-semibold text-emerald-300 tabular-nums">
                {tokenBudget.toLocaleString()} tok
              </span>
            </div>
            <input
              type="range"
              min={1000}
              max={8000}
              step={250}
              value={tokenBudget}
              onChange={(e) => onTokenBudgetChange(Number(e.target.value))}
              className="w-28 sm:w-32 h-1.5 accent-emerald-400 cursor-pointer mt-0.5"
            />
          </div>
        </div>

        {/* Inject Fast-Model Syntax Error Toggle */}
        <label
          className={`flex items-center gap-2 rounded-lg border px-3 py-2 text-xs font-medium select-none cursor-pointer transition shrink-0 ${
            forceSyntaxFailure
              ? "border-rose-500/50 bg-rose-500/12 text-rose-200 shadow-[0_0_20px_-6px_rgba(244,63,94,0.45)]"
              : "border-white/10 bg-[#111116] text-zinc-300 hover:border-white/20"
          }`}
          title="Forces the Fast model to emit broken TypeScript so Tree-sitter catches the syntax error and auto-escalates to Frontier"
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
          <span className="whitespace-nowrap">Inject Fast-Model Syntax Error</span>
        </label>

        {/* Action Buttons */}
        <div className="flex items-center gap-2 shrink-0">
          <button
            type="button"
            onClick={onCompile}
            disabled={busy || !task.trim()}
            className="flex items-center justify-center gap-1.5 rounded-lg border border-white/15 bg-zinc-900 px-3.5 py-2 text-xs font-semibold text-zinc-100 hover:bg-zinc-800 hover:border-white/25 transition cursor-pointer disabled:opacity-50"
          >
            {isCompiling ? (
              <RefreshCw className="w-3.5 h-3.5 animate-spin text-emerald-400" />
            ) : (
              <Cpu className="w-3.5 h-3.5 text-emerald-400" />
            )}
            <span>Compile Graph</span>
          </button>

          <button
            type="button"
            onClick={onSimulateRoute}
            disabled={busy || !task.trim()}
            className="flex items-center justify-center gap-1.5 rounded-lg border border-emerald-400/40 bg-gradient-to-r from-emerald-500 to-cyan-500 px-4 py-2 text-xs font-semibold text-zinc-950 shadow-[0_0_24px_-6px_rgba(16,185,129,0.65)] hover:brightness-110 transition cursor-pointer disabled:opacity-50"
          >
            {isRouting ? (
              <RefreshCw className="w-3.5 h-3.5 animate-spin" />
            ) : forceSyntaxFailure ? (
              <Zap className="w-3.5 h-3.5" />
            ) : (
              <Play className="w-3.5 h-3.5 fill-current" />
            )}
            <span>Run Adaptive Router</span>
          </button>
        </div>
      </div>
    </div>
  );
}
