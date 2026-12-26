import { useMemo, useState } from "react";
import { ChevronDown, ChevronRight, Loader2 } from "lucide-react";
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
  { label: "Quick", budget: 1500 },
  { label: "Balanced", budget: 3000 },
  { label: "Deep", budget: 6000 },
];

const PIECE_SIZE = { 1: "full code", 2: "shortened", 3: "first line only" } as const;

const n = (v: number) => v.toLocaleString("en-US");

function whyModel(tier: "fast" | "frontier", fileCount: number, escalated: boolean): string {
  if (escalated) return "The fast model's code had a syntax error, so the stronger model wrote it again.";
  if (tier === "fast") {
    return fileCount <= 2
      ? "The task touches a small part of the code, so a fast, cheap model is enough."
      : "The change is simple and the code around it is clear, so a fast, cheap model is enough.";
  }
  return `The task touches ${Math.max(2, fileCount)} connected files or deeper logic, so a stronger model is worth it.`;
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
    <main className="mx-auto grid w-full max-w-[1440px] flex-1 content-start gap-x-12 gap-y-10 px-3 py-8 sm:px-[clamp(20px,4vw,56px)] lg:grid-cols-[minmax(340px,5fr)_minmax(0,8fr)] lg:py-12">
      <form
        className="space-y-7 self-start lg:sticky lg:top-[calc(var(--bar)+2rem)]"
        onSubmit={(e) => {
          e.preventDefault();
          if (!busy && task.trim()) onCompile();
        }}
      >
        <h1 className="ctx-title">What should your AI do?</h1>

        <div className="space-y-3">
          <label htmlFor="simple-task-input" className="sr-only">
            Your task
          </label>
          <textarea
            id="simple-task-input"
            rows={4}
            value={task}
            onChange={(e) => onTaskChange(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && (e.metaKey || e.ctrlKey) && !busy) {
                e.preventDefault();
                onCompile();
              }
            }}
            placeholder="Example: sessions end too early. Fix it without breaking login."
            className="ctx-field resize-y py-3 leading-relaxed"
          />
          <div className="flex flex-wrap gap-x-4 gap-y-1 text-[0.9375rem]">
            <span className="text-ink-2">Examples:</span>
            {BEGINNER_CHIPS.map((chip) => (
              <button
                key={chip}
                type="button"
                disabled={busy}
                onClick={() => {
                  onTaskChange(chip);
                  onCompile(chip, tokenBudget);
                }}
                className="cursor-pointer text-left underline decoration-line decoration-2 underline-offset-4 hover:decoration-ink disabled:opacity-50"
              >
                {chip}
              </button>
            ))}
          </div>
        </div>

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

        <fieldset>
          <legend className="mb-2 text-[0.9375rem] font-semibold">How much code to send</legend>
          <div className="ctx-choice">
            {CONTEXT_SIZES.map((opt) => (
              <label key={opt.label} data-on={closestBudget === opt.budget}>
                <input
                  type="radio"
                  name="context-size"
                  className="sr-only"
                  checked={closestBudget === opt.budget}
                  onChange={() => onTokenBudgetChange(opt.budget)}
                />
                <span className="block font-semibold">{opt.label}</span>
                <span className="block text-sm text-ink-2">{n(opt.budget)} tokens</span>
              </label>
            ))}
          </div>
        </fieldset>

        <div className="flex flex-wrap gap-3">
          <button type="submit" disabled={busy || !task.trim()} className="ctx-button">
            {isCompiling && <Loader2 className="h-4 w-4 animate-spin" aria-hidden />}
            Find the code
          </button>
          <button type="button" onClick={onSimulateRoute} disabled={busy || !task.trim()} className="ctx-button-quiet">
            {isRouting && <Loader2 className="h-4 w-4 animate-spin" aria-hidden />}
            Find it and choose a model
          </button>
        </div>
      </form>

      <section aria-label="Result" aria-busy={busy} className={`min-w-0 transition-opacity ${busy ? "opacity-50" : ""}`}>
        <div className="flex flex-wrap items-end justify-between gap-x-8 gap-y-4">
          <div>
            <h2 className="ctx-title">
              {n(compile.usedTokens)} tokens instead of {n(compile.rawBaselineTokens)}
            </h2>
            <p className="mt-2 text-ink-2">
              {compile.items.length} {compile.items.length === 1 ? "piece" : "pieces"} of code from {uniqueFileCount}{" "}
              {uniqueFileCount === 1 ? "file" : "files"}. The larger number is what the matching files cost when they are
              read whole.
            </p>
          </div>
          <button type="button" onClick={() => void handleCopyPrompt()} disabled={compile.items.length === 0} className="ctx-button">
            <span aria-live="polite">{copiedPrompt ? "Copied, now paste it in your AI" : "Copy the prompt"}</span>
          </button>
        </div>

        <p className="mt-6 border-t border-line pt-4">
          <strong className="font-semibold">{activeTier === "fast" ? "A fast model is enough." : "Use a stronger model."}</strong>{" "}
          <span className="text-ink-2">{whyModel(activeTier, uniqueFileCount, escalated)}</span>
        </p>

        {execution && (
          <div className="mt-4">
            <p className={escalated ? "text-amber-300" : "text-emerald-300"}>
              {escalated
                ? "Syntax check: the first answer failed, the second one passed."
                : "Syntax check passed: the answer can be read as code."}{" "}
              <button
                type="button"
                aria-expanded={showAnswerPreview}
                onClick={() => setShowAnswerPreview((v) => !v)}
                className="cursor-pointer font-semibold text-ink underline decoration-2 underline-offset-4"
              >
                {showAnswerPreview ? "Hide the answer" : "Show the answer"}
              </button>
            </p>
            {showAnswerPreview && (
              <pre className="mt-3 max-h-72 overflow-auto rounded-md bg-sheet p-4 text-[13px] leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]">
                {execution.finalOutput}
              </pre>
            )}
          </div>
        )}

        {expandError && (
          <p role="alert" className="mt-4 text-rose-300">
            The full code could not be loaded: {expandError}
          </p>
        )}

        <div className="mt-6 rounded-md bg-sheet">
          {compile.items.length === 0 ? (
            <p className="px-5 py-16 text-center text-ink-2">
              No code matches this task yet. Name a function, a file or a word from your project, then choose Find the code.
            </p>
          ) : (
            compile.items.map((item, idx) => {
              const expanded = expandedSymbols[item.symbolId];
              const defaultOpen = idx < 4 || Boolean(expanded);
              const isOpen = openItems[item.symbolId] ?? defaultOpen;
              const isFull = item.tier === 1 || Boolean(expanded);
              const Chevron = isOpen ? ChevronDown : ChevronRight;
              return (
                <article key={item.symbolId} className="border-line px-4 py-4 not-first:border-t sm:px-6">
                  <div className="flex flex-wrap items-start justify-between gap-x-6 gap-y-2">
                    <button
                      type="button"
                      aria-expanded={isOpen}
                      onClick={() => toggleItemOpen(item.symbolId, defaultOpen)}
                      className="flex min-w-0 flex-1 cursor-pointer items-start gap-2 text-left"
                    >
                      <Chevron className="mt-1 h-4 w-4 shrink-0 text-ink-2" aria-hidden />
                      <span className="min-w-0">
                        <code className="font-bold [overflow-wrap:anywhere]">{item.name}</code>{" "}
                        <span className="text-[0.9375rem]">{item.reason}</span>
                        <span className="block text-sm text-ink-2 [overflow-wrap:anywhere]">
                          {item.filePath}, lines {item.startLine} to {item.endLine}
                        </span>
                      </span>
                    </button>
                    <span className="text-sm text-ink-2 tabular-nums">
                      {n(item.tokens)} tokens, {PIECE_SIZE[item.tier]}
                      {!isFull && (
                        <button
                          type="button"
                          disabled={expandingSymbolId === item.symbolId}
                          onClick={() => {
                            setOpenItems((prev) => ({ ...prev, [item.symbolId]: true }));
                            onExpandSymbol(item.symbolId);
                          }}
                          className="ml-3 cursor-pointer font-semibold text-ink underline decoration-2 underline-offset-4 disabled:opacity-50"
                        >
                          {expandingSymbolId === item.symbolId ? "Loading..." : "Show all of it"}
                        </button>
                      )}
                    </span>
                  </div>
                  {isOpen && (
                    <pre className="mt-3 max-h-96 overflow-auto pl-6 text-[13px] leading-[1.6] whitespace-pre-wrap [overflow-wrap:anywhere]">
                      {(expanded ? expanded.body : item.content).split("\n").map((line, i) => (
                        <div key={i}>
                          {/^\s*/.exec(line)?.[0]}
                          {/* Yellow is what the AI gets; code opened here only for reading stays white. */}
                          <span className={expanded && item.tier !== 1 ? undefined : isFull ? "bg-marker" : "bg-marker-pale"}>
                            {line.trimStart() || " "}
                          </span>
                        </div>
                      ))}
                    </pre>
                  )}
                </article>
              );
            })
          )}
        </div>
      </section>
    </main>
  );
}
