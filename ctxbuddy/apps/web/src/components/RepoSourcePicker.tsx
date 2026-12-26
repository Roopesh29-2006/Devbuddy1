import { useState } from "react";
import {
  CheckCircle2,
  Download,
  FolderOpen,
  GitBranch,
  Loader2,
  X,
} from "lucide-react";
import type { GitHubLoadResponse } from "../types";

export type RepoSourceMode = "local" | "github";

interface RepoSourcePickerProps {
  sourceMode: RepoSourceMode;
  onSourceModeChange: (mode: RepoSourceMode) => void;
  repoPath: string;
  onRepoPathChange: (path: string) => void;
  loadedGitHubRepo: GitHubLoadResponse | null;
  onClearGitHubRepo: () => void;
  onLoadGitHubRepo: (repoUrl: string) => Promise<void>;
  isLoadingGitHub: boolean;
  githubError: string | null;
  compact?: boolean;
}

export function RepoSourcePicker({
  sourceMode,
  onSourceModeChange,
  repoPath,
  onRepoPathChange,
  loadedGitHubRepo,
  onClearGitHubRepo,
  onLoadGitHubRepo,
  isLoadingGitHub,
  githubError,
  compact = false,
}: RepoSourcePickerProps) {
  const [githubUrlInput, setGithubUrlInput] = useState<string>(
    loadedGitHubRepo ? `${loadedGitHubRepo.owner}/${loadedGitHubRepo.repo}` : ""
  );

  const handleLoadClick = () => {
    const trimmed = githubUrlInput.trim();
    if (!trimmed || isLoadingGitHub) return;
    void onLoadGitHubRepo(trimmed);
  };

  return (
    <div className="space-y-2">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="text-[0.9375rem] font-semibold">
          Project
        </span>

        {/* 2-Pill Source Toggle */}
        <div className="inline-flex items-center rounded-lg border border-line bg-well p-0.5">
          <button
            type="button"
            onClick={() => onSourceModeChange("local")}
            className={`flex items-center gap-1.5 rounded-md px-2.5 py-1 text-xs font-medium transition cursor-pointer ${
              sourceMode === "local"
                ? "bg-zinc-800 text-zinc-100 shadow-sm"
                : "text-zinc-400 hover:text-zinc-200"
            }`}
          >
            <FolderOpen className="w-3.5 h-3.5 text-emerald-400" />
            <span>Folder</span>
          </button>
          <button
            type="button"
            onClick={() => onSourceModeChange("github")}
            className={`flex items-center gap-1.5 rounded-md px-2.5 py-1 text-xs font-medium transition cursor-pointer ${
              sourceMode === "github"
                ? "bg-zinc-800 text-zinc-100 shadow-sm"
                : "text-zinc-400 hover:text-zinc-200"
            }`}
          >
            <GitBranch className="w-3.5 h-3.5 text-cyan-400" />
            <span>GitHub</span>
          </button>
        </div>
      </div>

      {sourceMode === "local" ? (
        <div className="relative flex items-center">
          <FolderOpen className="pointer-events-none absolute left-3.5 w-4 h-4 text-zinc-500" />
          <input
            type="text"
            value={repoPath}
            onChange={(e) => {
              onRepoPathChange(e.target.value);
              if (loadedGitHubRepo && e.target.value !== loadedGitHubRepo.localPath) {
                onClearGitHubRepo();
              }
            }}
            placeholder="Empty means this project, or C:\my-app"
            className={`ctx-field !pl-10 pr-9 ${
              compact ? "py-2 text-xs" : "py-2.5 text-sm"
            }`}
          />
          {repoPath && (
            <button
              type="button"
              onClick={() => {
                onRepoPathChange("");
                onClearGitHubRepo();
              }}
              className="absolute right-2.5 rounded-md p-1 text-zinc-500 hover:text-zinc-200 cursor-pointer"
              aria-label="Clear project folder"
            >
              <X className="w-3.5 h-3.5" />
            </button>
          )}
        </div>
      ) : (
        <div className="space-y-2">
          <div className="flex flex-col sm:flex-row gap-2">
            <div className="relative flex-1 flex items-center">
              <GitBranch className="pointer-events-none absolute left-3.5 w-4 h-4 text-cyan-400/80" />
              <input
                type="text"
                value={githubUrlInput}
                onChange={(e) => setGithubUrlInput(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Enter") {
                    e.preventDefault();
                    handleLoadClick();
                  }
                }}
                placeholder="expressjs/express or a GitHub link"
                className={`ctx-field !pl-10 ${
                  compact ? "py-2 text-xs" : "py-2.5 text-sm"
                }`}
              />
            </div>

            <button
              type="button"
              onClick={handleLoadClick}
              disabled={isLoadingGitHub || !githubUrlInput.trim()}
              className={`flex items-center justify-center gap-1.5 rounded-xl border border-cyan-500/40 bg-cyan-500/15 px-4 font-semibold text-cyan-200 hover:bg-cyan-500/25 transition cursor-pointer disabled:opacity-45 shrink-0 ${
                compact ? "py-2 text-xs" : "py-2.5 text-sm"
              }`}
            >
              {isLoadingGitHub ? (
                <>
                  <Loader2 className="w-4 h-4 animate-spin" />
                  <span>Loading...</span>
                </>
              ) : (
                <>
                  <Download className="w-4 h-4" />
                  <span>Load</span>
                </>
              )}
            </button>
          </div>

          {githubError && (
            <div className="rounded-xl border border-rose-500/35 bg-rose-500/10 px-3 py-2 text-xs text-rose-200">
              {githubError}
            </div>
          )}
        </div>
      )}

      {/* Loaded GitHub Repo Green Status Badge */}
      {loadedGitHubRepo && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-emerald-500/35 bg-emerald-500/10 px-3 py-2 text-xs">
          <div className="flex items-center gap-2 min-w-0">
            <CheckCircle2 className="w-4 h-4 text-emerald-400 shrink-0" />
            <span className="font-mono font-semibold text-emerald-200 truncate">
              {loadedGitHubRepo.owner}/{loadedGitHubRepo.repo}
            </span>
            <span className="text-emerald-300/80 font-mono text-xs">
              {loadedGitHubRepo.indexedFiles} files, {loadedGitHubRepo.indexedSymbols} functions, classes and types
            </span>
            {loadedGitHubRepo.cached && (
              <span className="rounded border border-emerald-500/30 bg-emerald-500/10 px-1.5 py-0.5 font-mono text-xs text-emerald-300">
                cached
              </span>
            )}
          </div>

          <button
            type="button"
            onClick={() => {
              onClearGitHubRepo();
              onRepoPathChange("");
            }}
            className="text-emerald-300/70 hover:text-emerald-100 cursor-pointer text-xs font-mono flex items-center gap-1"
            title="Switch back to current workspace"
          >
            <X className="w-3.5 h-3.5" />
            <span>Reset</span>
          </button>
        </div>
      )}
    </div>
  );
}
