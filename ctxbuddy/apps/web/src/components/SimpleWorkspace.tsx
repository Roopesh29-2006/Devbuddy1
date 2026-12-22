import { useMemo, useState } from "react";
import {
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Copy,
  Expand,
  FileCode2,
  Loader2,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Wand2,
  Zap,
} from "lucide-react";
import type {
  CompileResult,
  ExecutionResult,
  ExpandedSymbol,
  GitHubLoadResponse,
  RoutingDecision,
} from "../types";
import { RepoSourcePicker, type RepoSourceMode } from "./RepoSourcePicker";

interface SimpleWorkspaceProps {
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
  compile: CompileResult;
  routingDecision: RoutingDecision;
  execution: ExecutionResult | null;
  expandedSymbols: Record<string, ExpandedSymbol>;
  expandingSymbolId: string | null;
  expandError: string | null;
  isCompiling: boolean;
  isRouting: boolean;
  onCompile: (overrideTask?: string, overrideBudget?: number) => void;
  onSimulateRoute: () => void;
  onExpandSymbol: (symbolId: string) => void;
}

const BEGINNER_CHIPS = [
  "Find how login or auth works",
  "Explain the main files & entry point",
  "Fix a bug without breaking types",
];

const CONTEXT_SIZES = [
  { label: "Quick", sub: "1,500 tok", budget: 1500 },
  { label: "Balanced", sub: "3,000 tok", budget: 3000 },
  { label: "Deep", sub: "6,000 tok", budget: 6000 },
];

function getPlainTierMeta(tier: 1 | 2 | 3) {
  if (tier === 1) {
    return {
      label: "Full Code",
      badge: "border-emerald-500/35 bg-emerald-500/12 text-emerald-300",
    };
  }
  if (tier === 2) {
    return {
      label: "Summary Only",
      badge: "border-amber-500/35 bg-amber-500/12 text-amber-300",
    };
  }
  return {
    label: "Data Type",
    badge: "border-sky-500/35 bg-sky-500/12 text-sky-300",
  };
}

function getPlainModelReason(
  tier: "fast" | "frontier",
  fileCount: number,
  escalated: boolean
): string {
  if (escalated) {
    return "Started with the fast model, caught a syntax mistake automatically, and upgraded to the Smart Pro model.";
  }
  if (tier === "fast") {
    return fileCount <= 2
      ? "Focused task in a small area of your codebase — a fast model can solve this accurately at a fraction of the cost."
      : "Straightforward change with clear context — a fast, affordable model is plenty for this task.";
  }
  return `Touches ${Math.max(2, fileCount)} connected files or deeper logic — worth using a stronger reasoning model for accuracy.`;
}

export function SimpleWorkspace({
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
  compile,
  routingDecision,
  execution,
  expandedSymbols,
  expandingSymbolId,
  expandError,
  isCompiling,
  isRouting,
  onCompile,
  onSimulateRoute,
  onExpandSymbol,
}: SimpleWorkspaceProps) {
  const [copiedPrompt, setCopiedPrompt] = useState(false);
  const [openItems, setOpenItems] = useState<Record<string, boolean>>({});
  const [showAnswerPreview, setShowAnswerPreview] = useState(false);

  const busy = isCompiling || isRouting;

  const uniqueFileCount = useMemo(
    () => new Set(compile.items.map((item) => item.filePath)).size,
    [compile.items]
  );

  const activeTier = execution?.finalTier ?? routingDecision.selectedTier;
  const escalated = execution?.escalated ?? false;
  const trimmedPercent = Math.max(0, Math.round(compile.savingsPercent));

  const closestBudget = useMemo(() => {
    let best = CONTEXT_SIZES[1].budget;
    let bestDiff = Infinity;
    for (const opt of CONTEXT_SIZES) {
      const diff = Math.abs(opt.budget - tokenBudget);
      if (diff < bestDiff) {
        bestDiff = diff;
        best = opt.budget;
      }
    }
    return best;
  }, [tokenBudget]);

  const handleCopyPrompt = async () => {
    const promptText = `Task: ${compile.task}\n\nRelevant Code Context:\n${compile.formattedPacket}`;
    try {
      await navigator.clipboard.writeText(promptText);
      setCopiedPrompt(true);
      window.setTimeout(() => setCopiedPrompt(false), 2800);
    } catch {
      // Fallback for non-HTTPS local contexts
      const el = document.createElement("textarea");
      el.value = promptText;
      document.body.appendChild(el);
      el.select();
      document.execCommand("copy");
      document.body.removeChild(el);
      setCopiedPrompt(true);
      window.setTimeout(() => setCopiedPrompt(false), 2800);
    }
  };

  const toggleItemOpen = (symbolId: string, defaultOpen: boolean) => {
    setOpenItems((prev) => ({
      ...prev,
      [symbolId]: !(prev[symbolId] ?? defaultOpen),
    }));
  };

  return (
    <div data-scroll-container="true" className="flex-1 overflow-y-auto bg-[#09090b]">
      <div className="mx-auto max-w-4xl px-4 sm:px-6 py-8 space-y-6">
        {/* Friendly Intro */}
        <div className="space-y-1.5">
          <h2 className="text-xl sm:text-2xl font-semibold tracking-tight text-zinc-100">
            Give your AI only the exact code it needs
          </h2>
          <p className="text-sm text-zinc-400">
            Pick a folder, describe what you want to build or fix, and copy a clean, focused prompt ready for any AI assistant.
          </p>
        </div>

        {/* STEP 1 — Pick Your Project & Task */}
        <section className="rounded-2xl border border-white/10 bg-[#101015] p-5 sm:p-6 space-y-5 shadow-[0_8px_40px_-16px_rgba(0,0,0,0.7)]">
          <div className="flex items-center gap-2.5">
            <span className="flex h-6 w-6 items-center justify-center rounded-full bg-emerald-500/20 text-emerald-300 font-mono text-xs font-bold">
              1
            </span>
            <h3 className="text-sm font-semibold text-zinc-100">
              Pick Your Project &amp; Task
            </h3>
          </div>

          {/* Project Source: Local Folder | GitHub URL */}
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
          />

          {/* Task Input + Example Chips */}
          <div className="space-y-2.5">
            <label
              htmlFor="simple-task-input"
              className="block text-xs font-medium text-zinc-300"
            >
              What do you want your AI to do?
            </label>
            <textarea
              id="simple-task-input"
              rows={3}
              value={task}
              onChange={(e) => onTaskChange(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter" && (e.metaKey || e.ctrlKey) && !busy) {
                  e.preventDefault();
                  onCompile();
                }
              }}
              placeholder="Example: Help me fix how user sessions expire without breaking login..."
              className="w-full rounded-xl border border-white/12 bg-[#0b0b0f] px-3.5 py-3 text-sm text-zinc-100 placeholder:text-zinc-500 focus:border-emerald-500/60 focus:outline-none focus:ring-2 focus:ring-emerald-500/15 transition resize-none leading-relaxed"
            />

            <div className="flex flex-wrap items-center gap-2">
              <span className="text-xs text-zinc-500">Try an example:</span>
              {BEGINNER_CHIPS.map((chip) => {
                const active = task.trim() === chip;
                return (
                  <button
                    key={chip}
                    type="button"
                    disabled={busy}
                    onClick={() => {
                      onTaskChange(chip);
                      onCompile(chip, tokenBudget);
                    }}
                    className={`rounded-full border px-3 py-1 text-xs font-medium transition cursor-pointer disabled:opacity-50 ${
                      active
                        ? "border-emerald-500/45 bg-emerald-500/15 text-emerald-200"
                        : "border-white/10 bg-white/[0.03] text-zinc-300 hover:border-white/25 hover:bg-white/[0.07] hover:text-white"
                    }`}
                  >
                    {chip}
                  </button>
                );
              })}
            </div>
          </div>

          {/* Context Size Pills + Action Buttons */}
          <div className="flex flex-col md:flex-row md:items-end justify-between gap-4 pt-1">
            <div className="space-y-2">
              <span className="block text-xs font-medium text-zinc-300">
                Context Size
              </span>
              <div className="inline-flex flex-wrap items-center gap-1.5 rounded-xl border border-white/10 bg-[#0b0b0f] p-1">
                {CONTEXT_SIZES.map((opt) => {
                  const selected = closestBudget === opt.budget;
                  return (
                    <button
                      key={opt.label}
                      type="button"
                      onClick={() => onTokenBudgetChange(opt.budget)}
                      className={`rounded-lg px-3 py-1.5 text-xs font-medium transition cursor-pointer ${
                        selected
                          ? "bg-emerald-500/20 text-emerald-200 border border-emerald-500/40"
                          : "border border-transparent text-zinc-400 hover:text-zinc-200 hover:bg-white/[0.04]"
                      }`}
                    >
                      <span className="font-semibold">{opt.label}</span>{" "}
                      <span className="text-[11px] opacity-75">({opt.sub})</span>
                    </button>
                  );
                })}
              </div>
            </div>

            <div className="flex flex-wrap items-center gap-2.5">
              <button
                type="button"
                onClick={() => onCompile()}
                disabled={busy || !task.trim()}
                className="flex items-center justify-center gap-2 rounded-xl bg-gradient-to-r from-emerald-500 to-cyan-500 px-5 py-2.5 text-sm font-semibold text-zinc-950 shadow-[0_0_24px_-6px_rgba(16,185,129,0.65)] hover:brightness-110 transition cursor-pointer disabled:opacity-50"
              >
                {isCompiling ? (
                  <Loader2 className="w-4 h-4 animate-spin" />
                ) : (
                  <Wand2 className="w-4 h-4" />
                )}
                <span>Prepare Smart Context</span>
              </button>

              <button
                type="button"
                onClick={onSimulateRoute}
                disabled={busy || !task.trim()}
                className="flex items-center justify-center gap-2 rounded-xl border border-white/15 bg-zinc-900 px-4 py-2.5 text-sm font-semibold text-zinc-100 hover:bg-zinc-800 hover:border-white/25 transition cursor-pointer disabled:opacity-50"
              >
                {isRouting ? (
                  <Loader2 className="w-4 h-4 animate-spin text-cyan-400" />
                ) : (
                  <Sparkles className="w-4 h-4 text-cyan-400" />
                )}
                <span>Check Best AI Model</span>
              </button>
            </div>
          </div>
        </section>

        {/* STEP 2 — Plain-English Result Card & 1-Click Copy */}
        <section className="rounded-2xl border border-emerald-500/25 bg-gradient-to-b from-[#0e1513] to-[#101015] p-5 sm:p-6 space-y-5">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="flex items-center gap-2.5">
              <span className="flex h-6 w-6 items-center justify-center rounded-full bg-emerald-500/20 text-emerald-300 font-mono text-xs font-bold">
                2
              </span>
              <h3 className="text-sm font-semibold text-zinc-100">
                Your Smart Context is Ready
              </h3>
            </div>

            <span className="rounded-full border border-emerald-500/30 bg-emerald-500/12 px-3 py-1 text-xs font-semibold text-emerald-300">
              {trimmedPercent}% smaller than pasting full files
            </span>
          </div>

          {/* Friendly Summary Banner */}
          <p className="text-base text-zinc-200 leading-relaxed">
            Found{" "}
            <strong className="font-semibold text-white">
              {compile.items.length}
            </strong>{" "}
            relevant code pieces across{" "}
            <strong className="font-semibold text-white">
              {uniqueFileCount}
            </strong>{" "}
            {uniqueFileCount === 1 ? "file" : "files"} — trimmed{" "}
            <strong className="font-semibold text-emerald-300">
              {trimmedPercent}%
            </strong>{" "}
            of extra code so your AI stays focused.
          </p>

          {/* Best AI Model Recommendation */}
          <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 rounded-xl border border-white/10 bg-[#0b0b0f]/90 px-4 py-3.5">
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <span className="text-xs font-medium text-zinc-400">
                  Best AI Model:
                </span>
                {activeTier === "fast" ? (
                  <span className="inline-flex items-center gap-1.5 rounded-full border border-emerald-500/40 bg-emerald-500/15 px-2.5 py-0.5 text-xs font-semibold text-emerald-300">
                    <Zap className="w-3.5 h-3.5" />
                    Fast &amp; Cheap
                  </span>
                ) : (
                  <span className="inline-flex items-center gap-1.5 rounded-full border border-violet-500/45 bg-violet-500/15 px-2.5 py-0.5 text-xs font-semibold text-violet-200">
                    <Sparkles className="w-3.5 h-3.5" />
                    Smart Pro Model
                  </span>
                )}
              </div>
              <p className="text-xs text-zinc-400">
                {getPlainModelReason(activeTier, uniqueFileCount, escalated)}
              </p>
            </div>
          </div>

          {/* Big 1-Click Copy Ready-to-Paste Prompt CTA */}
          <div className="space-y-2">
            <button
              type="button"
              onClick={() => void handleCopyPrompt()}
              className={`w-full flex items-center justify-center gap-2.5 rounded-xl px-5 py-3.5 text-sm font-semibold transition cursor-pointer ${
                copiedPrompt
                  ? "border border-emerald-400/50 bg-emerald-500/20 text-emerald-200"
                  : "bg-zinc-100 text-zinc-950 hover:bg-white shadow-lg"
              }`}
            >
              {copiedPrompt ? (
                <>
                  <Check className="w-4 h-4 text-emerald-300" />
                  <span>
                    Copied! Paste into Claude, ChatGPT, Cursor, or Antigravity
                  </span>
                </>
              ) : (
                <>
                  <Copy className="w-4 h-4" />
                  <span>Copy Ready-to-Paste Prompt</span>
                </>
              )}
            </button>
          </div>
        </section>

        {/* OPTIONAL SAFETY CHECK CARD (after Check Best AI Model) */}
        {execution && (
          <section
            className={`rounded-2xl border p-5 space-y-3 ${
              execution.escalated
                ? "border-amber-500/40 bg-[#17120c]"
                : "border-emerald-500/35 bg-[#0d1512]"
            }`}
          >
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="flex items-center gap-2.5">
                {execution.escalated ? (
                  <ShieldAlert className="w-5 h-5 text-amber-400 shrink-0" />
                ) : (
                  <ShieldCheck className="w-5 h-5 text-emerald-400 shrink-0" />
                )}
                <div>
                  <div className="text-xs font-medium uppercase tracking-wider text-zinc-400">
                    AI Safety Check
                  </div>
                  <p className="text-sm font-semibold text-zinc-100 mt-0.5">
                    {execution.escalated
                      ? "Safety Net Triggered — Fast AI had a syntax error, automatically upgraded to Smart Pro Model"
                      : execution.finalTier === "fast"
                      ? "Syntax Check Passed — Fast AI code is valid"
                      : "Smart Pro Model Selected — Code syntax verified"}
                  </p>
                </div>
              </div>

              <button
                type="button"
                onClick={() => setShowAnswerPreview((v) => !v)}
                className="flex items-center gap-1 rounded-lg border border-white/10 bg-white/[0.04] px-3 py-1.5 text-xs font-medium text-zinc-300 hover:bg-white/[0.08] transition cursor-pointer"
              >
                {showAnswerPreview ? (
                  <ChevronDown className="w-3.5 h-3.5" />
                ) : (
                  <ChevronRight className="w-3.5 h-3.5" />
                )}
                <span>{showAnswerPreview ? "Hide AI Preview" : "View AI Preview"}</span>
              </button>
            </div>

            {showAnswerPreview && (
              <pre className="max-h-64 overflow-auto rounded-xl border border-white/10 bg-[#08080b] p-3.5 font-mono text-xs leading-relaxed text-zinc-200 whitespace-pre-wrap break-words">
                {execution.finalOutput}
              </pre>
            )}
          </section>
        )}

        {/* STEP 3 — Included Code Pieces (Clean Expandable List) */}
        <section className="rounded-2xl border border-white/10 bg-[#101015] p-5 sm:p-6 space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-2.5">
              <span className="flex h-6 w-6 items-center justify-center rounded-full bg-emerald-500/20 text-emerald-300 font-mono text-xs font-bold">
                3
              </span>
              <div>
                <h3 className="text-sm font-semibold text-zinc-100">
                  Included Code Pieces ({compile.items.length})
                </h3>
                <p className="text-xs text-zinc-400">
                  Key functions include their full code; helper pieces stay short to save space.
                </p>
              </div>
            </div>
          </div>

          {expandError && (
            <div className="rounded-xl border border-rose-500/35 bg-rose-500/10 px-3.5 py-2 text-xs text-rose-200">
              Could not load full code: {expandError}
            </div>
          )}

          {compile.items.length === 0 ? (
            <div className="rounded-xl border border-dashed border-white/15 bg-[#0b0b0f] p-8 text-center text-sm text-zinc-400">
              No matching code pieces yet. Describe your task above and click{" "}
              <strong className="text-zinc-200">Prepare Smart Context</strong>.
            </div>
          ) : (
            <div className="space-y-2.5">
              {compile.items.map((item, idx) => {
                const tierMeta = getPlainTierMeta(item.tier);
                const expanded = expandedSymbols[item.symbolId];
                const isThisExpanding = expandingSymbolId === item.symbolId;
                const defaultOpen = idx < 2 || Boolean(expanded);
                const isOpen = openItems[item.symbolId] ?? defaultOpen;
                const codeToShow = expanded ? expanded.body : item.content;

                return (
                  <div
                    key={item.symbolId}
                    className="rounded-xl border border-white/10 bg-[#0b0b0f] overflow-hidden"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-3">
                      <button
                        type="button"
                        onClick={() => toggleItemOpen(item.symbolId, defaultOpen)}
                        className="flex items-center gap-2.5 min-w-0 flex-1 text-left cursor-pointer"
                      >
                        {isOpen ? (
                          <ChevronDown className="w-4 h-4 text-zinc-500 shrink-0" />
                        ) : (
                          <ChevronRight className="w-4 h-4 text-zinc-500 shrink-0" />
                        )}
                        <div className="min-w-0">
                          <div className="flex flex-wrap items-center gap-2">
                            <span className="font-mono text-xs sm:text-sm font-semibold text-zinc-100 truncate">
                              {item.name}
                            </span>
                            <span
                              className={`rounded-md border px-2 py-0.5 text-[11px] font-medium ${tierMeta.badge}`}
                            >
                              {expanded ? "Full Code" : tierMeta.label}
                            </span>
                          </div>
                          <div className="mt-0.5 flex items-center gap-1.5 font-mono text-[11px] text-zinc-500">
                            <FileCode2 className="w-3 h-3 shrink-0" />
                            <span className="truncate">
                              {item.filePath} (lines {item.startLine}–{item.endLine})
                            </span>
                          </div>
                        </div>
                      </button>

                      {/* Show Full Code button for Tier 2 & Tier 3 items */}
                      {item.tier !== 1 && !expanded && (
                        <button
                          type="button"
                          onClick={() => {
                            setOpenItems((prev) => ({
                              ...prev,
                              [item.symbolId]: true,
                            }));
                            onExpandSymbol(item.symbolId);
                          }}
                          disabled={isThisExpanding}
                          className="flex items-center gap-1.5 rounded-lg border border-emerald-500/35 bg-emerald-500/10 px-2.5 py-1.5 text-xs font-medium text-emerald-300 hover:bg-emerald-500/20 transition cursor-pointer disabled:opacity-50 shrink-0"
                        >
                          {isThisExpanding ? (
                            <Loader2 className="w-3.5 h-3.5 animate-spin" />
                          ) : (
                            <Expand className="w-3.5 h-3.5" />
                          )}
                          <span>Show Full Code</span>
                        </button>
                      )}

                      {expanded && (
                        <span className="inline-flex items-center gap-1 rounded-lg border border-cyan-500/30 bg-cyan-500/10 px-2.5 py-1 text-[11px] font-medium text-cyan-300 shrink-0">
                          <CheckCircle2 className="w-3 h-3" />
                          Expanded
                        </span>
                      )}
                    </div>

                    {isOpen && (
                      <div className="border-t border-white/[0.06] bg-[#07070a]">
                        <pre className="max-h-60 overflow-auto p-3.5 font-mono text-[11.5px] leading-relaxed text-zinc-300">
                          <code>{codeToShow}</code>
                        </pre>
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          )}
        </section>
      </div>
    </div>
  );
}
