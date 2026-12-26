import { Loader2 } from "lucide-react";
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
    label: "Tune ranking and packing",
    task: "Optimize the personalized PageRank damping factor and 3-tier token budget packing in ContextCompiler.",
  },
  {
    label: "Explain the entry points",
    task: "Explain the main entry points and how requests flow through the codebase.",
  },
  {
    label: "Refactor across files",
    task: "Refactor the cross-file dependency graph and import resolution across modules without breaking types.",
  },
];

const BUDGET_PILLS = [
  { label: "Quick", value: 1500 },
  { label: "Balanced", value: 3000 },
  { label: "Deep", value: 6000 },
];

function formatUsd(val: number): string {
  if (!Number.isFinite(val)) return "$0.0000";
  if (val >= 1) return `$${val.toFixed(2)}`;
  if (val >= 0.01) return `$${val.toFixed(4)}`;
  return `$${val.toFixed(5)}`;
}

function change(before: number, after: number): string {
  if (!before) return "";
  const percent = Math.round(((after - before) / before) * 100);
  return percent === 0 ? "same" : `${Math.abs(percent)}% ${percent < 0 ? "less" : "more"}`;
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

  const before = compareResult?.baseline;
  const after = compareResult?.compiled;
  const rows: [string, string, string, string][] =
    compareResult && before && after
      ? [
          ["Tokens sent", before.inputTokens.toLocaleString(), after.inputTokens.toLocaleString(), change(before.inputTokens, after.inputTokens)],
          ["Cost of one request", formatUsd(before.estimatedCostUsd), formatUsd(after.estimatedCostUsd), change(before.estimatedCostUsd, after.estimatedCostUsd)],
          ["Time to answer", `${before.latencyMs.toLocaleString()} ms`, `${after.latencyMs.toLocaleString()} ms`, change(before.latencyMs, after.latencyMs)],
          ["Code read", `${before.filesRead} files`, `${after.symbolsSelected} pieces`, ""],
          ["Tokens in the answer", before.outputTokens.toLocaleString(), after.outputTokens.toLocaleString(), change(before.outputTokens, after.outputTokens)],
          ["Model", before.model, `${after.model} (${after.finalTier})`, ""],
          ["Syntax check", "not checked", after.syntaxGatePassed ? "passed" : "error found", ""],
        ]
      : [];

  return (
    <main className="mx-auto w-full max-w-[1440px] flex-1 space-y-10 px-3 py-8 sm:px-[clamp(20px,4vw,56px)] lg:py-12">
      <form
        className="grid items-start gap-x-12 gap-y-6 lg:grid-cols-2"
        onSubmit={(e) => {
          e.preventDefault();
          if (!isComparing && task.trim()) onRunCompare();
        }}
      >
        <div className="lg:col-span-2">
          <h1 className="ctx-title">The same task, with and without CTXbuddy</h1>
          <p className="mt-2 text-ink-2">Without it, the AI reads the matching files whole. With it, the AI reads the packet.</p>
        </div>

        <div className="space-y-3">
          <label htmlFor="compare-task" className="block text-[0.9375rem] font-semibold">
            Task
          </label>
          <textarea
            id="compare-task"
            rows={3}
            value={task}
            onChange={(e) => onTaskChange(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && !e.shiftKey && !isComparing && task.trim()) {
                e.preventDefault();
                onRunCompare();
              }
            }}
            className="ctx-field resize-y py-3 leading-relaxed"
          />
          <div className="flex flex-wrap gap-x-4 gap-y-1 text-[0.9375rem]">
            <span className="text-ink-2">Examples:</span>
            {COMPARE_CHIPS.map((chip) => (
              <button
                key={chip.label}
                type="button"
                disabled={isComparing}
                onClick={() => {
                  onTaskChange(chip.task);
                  onRunCompare(chip.task, tokenBudget);
                }}
                className="cursor-pointer text-left underline decoration-line decoration-2 underline-offset-4 hover:decoration-ink disabled:opacity-50"
              >
                {chip.label}
              </button>
            ))}
          </div>
        </div>

        <div className="space-y-6">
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
              {BUDGET_PILLS.map((pill) => (
                <label key={pill.label} data-on={closestBudget === pill.value}>
                  <input
                    type="radio"
                    name="compare-size"
                    className="sr-only"
                    checked={closestBudget === pill.value}
                    onChange={() => onTokenBudgetChange(pill.value)}
                  />
                  <span className="block font-semibold">{pill.label}</span>
                  <span className="block text-sm text-ink-2">{pill.value.toLocaleString()} tokens</span>
                </label>
              ))}
            </div>
          </fieldset>
        </div>

        <div className="flex flex-wrap items-center gap-x-6 gap-y-3 lg:col-span-2">
          <button type="submit" disabled={isComparing || !task.trim()} className="ctx-button">
            {isComparing && <Loader2 className="h-4 w-4 animate-spin" aria-hidden />}
            Compare
          </button>
          <label className="flex min-h-11 cursor-pointer items-center gap-2.5 text-[0.9375rem]">
            <input
              type="checkbox"
              checked={forceSyntaxFailure}
              onChange={(e) => onForceSyntaxFailureChange(e.target.checked)}
              className="h-4 w-4 accent-ink"
            />
            Make the fast model write broken code, to see the check catch it
          </label>
        </div>

        {compareError && (
          <p role="alert" className="text-rose-300 lg:col-span-2">
            The comparison failed: {compareError}
          </p>
        )}
      </form>

      {compareResult && before && after ? (
        <section aria-label="Result" aria-busy={isComparing} className={`transition-opacity ${isComparing ? "opacity-50" : ""}`}>
          <h2 className="ctx-title">
            {Math.round(compareResult.delta.tokenSavingsPercent)}% fewer tokens for this task
          </h2>
          <p className="mt-2 text-ink-2">
            {!backendOnline ? (
              "Example data: the CTXbuddy server is not running, so nothing was measured."
            ) : isLiveMode ? (
              "Both answers come from the AI provider you chose."
            ) : (
              <>
                The answers and the times are simulated.{" "}
                <button
                  type="button"
                  onClick={onOpenProviderSettings}
                  className="cursor-pointer font-semibold text-ink underline decoration-2 underline-offset-4"
                >
                  Add an AI key
                </button>{" "}
                to run the task for real.
              </>
            )}
          </p>

          <div className="mt-6 overflow-x-auto rounded-md bg-sheet px-4 sm:px-6">
            <table className="w-full text-left tabular-nums">
              <thead>
                <tr className="text-sm text-ink-2">
                  <td className="py-3" />
                  <th scope="col" className="py-3 pl-4 text-right font-normal">Without</th>
                  <th scope="col" className="py-3 pl-4 text-right font-normal">With CTXbuddy</th>
                  <th scope="col" className="py-3 pl-4 text-right font-normal">Change</th>
                </tr>
              </thead>
              <tbody>
                {rows.map(([name, without, withCtx, diff]) => (
                  <tr key={name} className="border-t border-line">
                    <th scope="row" className="py-3 font-medium">{name}</th>
                    <td className="py-3 pl-4 text-right">{without}</td>
                    <td className="py-3 pl-4 text-right font-semibold">{withCtx}</td>
                    <td className="py-3 pl-4 text-right text-ink-2">{diff}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          {after.escalated && after.escalationReason && (
            <p className="mt-4 text-amber-300">
              The fast model&apos;s code did not pass the check, so the stronger model answered: {after.escalationReason}
            </p>
          )}

          <div className="mt-8 grid gap-6 lg:grid-cols-2">
            {[
              { title: "Answer without CTXbuddy", text: before.output },
              { title: "Answer with CTXbuddy", text: after.output },
            ].map((side) => (
              <div key={side.title} className="min-w-0">
                <h3 className="font-semibold">{side.title}</h3>
                <pre className="mt-2 h-80 overflow-auto rounded-md bg-sheet p-4 text-[13px] leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]">
                  {side.text}
                </pre>
              </div>
            ))}
          </div>
        </section>
      ) : (
        <p className="rounded-md bg-sheet px-5 py-16 text-center text-ink-2">
          Nothing compared yet. Write a task and choose Compare.
        </p>
      )}
    </main>
  );
}
