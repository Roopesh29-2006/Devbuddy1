import {
  Building2,
  GitCompareArrows,
  KeyRound,
  Plug,
  Radio,
  RefreshCw,
  Sliders,
  Sparkles,
  Terminal,
} from "lucide-react";
import type {
  HealthResponse,
  ProviderConfigResponse,
  ProviderId,
  WorkspaceWithStats,
} from "../types";

export type AppMode = "simple" | "compare" | "pro" | "workspaces" | "connect";
export type ConnectionState = "connecting" | "online" | "offline";

interface TopNavProps {
  mode: AppMode;
  onModeChange: (mode: AppMode) => void;
  connectionState: ConnectionState;
  health: HealthResponse | null;
  apiBaseUrl: string;
  onRetryConnection: () => void;
  providerConfig: ProviderConfigResponse;
  onOpenProviderSettings: () => void;
  workspaces: WorkspaceWithStats[];
  activeWorkspaceId: string;
  onActiveWorkspaceChange: (workspaceId: string) => void;
}

const MODE_ITEMS: Array<{
  id: AppMode;
  label: string;
  icon: typeof Sparkles;
}> = [
  { id: "simple", label: "Simple Mode", icon: Sparkles },
  { id: "compare", label: "Compare", icon: GitCompareArrows },
  { id: "pro", label: "Pro View", icon: Sliders },
  { id: "workspaces", label: "Workspaces", icon: Building2 },
  { id: "connect", label: "Connect Agent", icon: Plug },
];

const PROVIDER_SHORT_LABELS: Record<ProviderId, string> = {
  gemini: "Gemini",
  openai: "OpenAI",
  groq: "Groq",
  ollama: "Ollama",
  custom: "Custom",
};

export function TopNav({
  mode,
  onModeChange,
  connectionState,
  health,
  apiBaseUrl,
  onRetryConnection,
  providerConfig,
  onOpenProviderSettings,
  workspaces,
  activeWorkspaceId,
  onActiveWorkspaceChange,
}: TopNavProps) {
  const providerLabel =
    PROVIDER_SHORT_LABELS[providerConfig.provider] ?? providerConfig.provider;
  const backendOnline = connectionState === "online";
  const isLiveAi = backendOnline && providerConfig.liveModeReady;

  return (
    <header className="sticky top-0 z-30 border-b border-white/10 bg-[#0b0b0f]/95 backdrop-blur-xl">
      <div className="flex flex-wrap items-center justify-between gap-2.5 px-4 py-2.5">
        {/* Brand */}
        <div className="flex items-center gap-3">
          <div className="flex h-8 w-8 items-center justify-center rounded-lg border border-emerald-500/35 bg-gradient-to-br from-emerald-500/20 via-emerald-500/5 to-cyan-500/20 shadow-[0_0_20px_-4px_rgba(16,185,129,0.45)]">
            <Terminal className="w-4 h-4 text-emerald-400" />
          </div>
          <div>
            <div className="flex items-center gap-2">
              <h1 className="font-mono text-sm font-bold tracking-tight text-zinc-100">
                CTX<span className="text-emerald-400">//</span>COMPILE
              </h1>
              <span className="rounded border border-white/10 bg-white/[0.04] px-1.5 py-0.5 font-mono text-[10px] text-zinc-400">
                v{health?.version ?? "0.1.0"}
              </span>
            </div>
            <p className="text-[11px] text-zinc-400 leading-none mt-0.5 hidden 2xl:block">
              Smart Context Compiler for AI Coding Agents
            </p>
          </div>
        </div>

        {/* Segmented Mode Switcher */}
        <nav
          aria-label="Workspace mode"
          className="flex items-center rounded-xl border border-white/10 bg-[#121218] p-1 gap-0.5 shadow-inner overflow-x-auto"
        >
          {MODE_ITEMS.map((item) => {
            const Icon = item.icon;
            const active = mode === item.id;
            return (
              <button
                key={item.id}
                type="button"
                onClick={() => onModeChange(item.id)}
                className={`flex items-center gap-1.5 rounded-lg px-2.5 py-1.5 text-xs font-semibold transition cursor-pointer whitespace-nowrap ${
                  active
                    ? "bg-zinc-100 text-zinc-950 shadow-sm"
                    : "text-zinc-400 hover:text-zinc-100 hover:bg-white/[0.05]"
                }`}
              >
                <Icon
                  className={`w-3.5 h-3.5 ${
                    active ? "text-emerald-600" : "text-zinc-400"
                  }`}
                />
                <span>{item.label}</span>
              </button>
            );
          })}
        </nav>

        {/* Right Controls: Workspace Selector + AI Keys + Backend Status */}
        <div className="flex flex-wrap items-center gap-2">
          {/* Compact Active Workspace Switcher */}
          <label
            className="flex items-center gap-1.5 rounded-full border border-white/12 bg-[#121218] pl-2.5 pr-2 py-1 text-[11px] font-mono text-zinc-200 hover:border-white/25 transition"
            title="Active SaaS Workspace (scopes telemetry & runs)"
          >
            <Building2 className="w-3 h-3 text-cyan-400 shrink-0" />
            <select
              aria-label="Active workspace"
              value={activeWorkspaceId}
              onChange={(e) => onActiveWorkspaceChange(e.target.value)}
              className="bg-transparent text-[11px] font-mono text-zinc-200 focus:outline-none cursor-pointer max-w-[140px] truncate"
            >
              {workspaces.map((ws) => (
                <option
                  key={ws.id}
                  value={ws.id}
                  className="bg-[#111116] text-zinc-100"
                >
                  {ws.name}
                </option>
              ))}
            </select>
          </label>

          {/* AI Keys Pill */}
          <button
            type="button"
            onClick={onOpenProviderSettings}
            className={`flex items-center gap-2 rounded-full border px-3 py-1 text-[11px] font-mono transition cursor-pointer ${
              isLiveAi
                ? "border-emerald-500/40 bg-emerald-500/12 text-emerald-200 hover:bg-emerald-500/20"
                : "border-white/15 bg-white/[0.04] text-zinc-300 hover:border-white/25 hover:bg-white/[0.08]"
            }`}
            title="Configure live AI provider & API keys (held in memory only)"
          >
            <KeyRound
              className={`w-3 h-3 ${
                isLiveAi ? "text-emerald-400" : "text-amber-400"
              }`}
            />
            <span
              className={`h-1.5 w-1.5 rounded-full ${
                isLiveAi ? "bg-emerald-400" : "bg-amber-400"
              }`}
            />
            <span>{isLiveAi ? `Live: ${providerLabel}` : "Simulation"}</span>
            <span className="text-zinc-500 hidden xl:inline">• AI Keys</span>
          </button>

          {connectionState === "connecting" ? (
            <div
              className="flex items-center gap-2 rounded-full border border-white/15 bg-zinc-900/90 px-3 py-1 text-[11px] font-mono text-zinc-300"
              title={`Connecting to ${apiBaseUrl}...`}
            >
              <span className="h-2 w-2 rounded-full bg-zinc-400 animate-pulse" />
              <span>Connecting...</span>
            </div>
          ) : connectionState === "online" ? (
            <div className="flex items-center gap-1.5">
              {health?.watcher?.watching && (
                <div
                  className="flex items-center gap-1.5 rounded-full border border-emerald-500/25 bg-emerald-500/10 px-2.5 py-1 text-[11px] font-mono text-emerald-300"
                  title={
                    `Watching ${health.watcher.repoPath} · ${health.watcher.reindexCount} updates` +
                    (health.watcher.lastChangedFile
                      ? ` · Last: ${health.watcher.lastChangedFile}`
                      : "")
                  }
                >
                  <Radio className="w-3 h-3 text-emerald-400" />
                  <span>Auto-Sync</span>
                </div>
              )}
              <div
                className="flex items-center gap-2 rounded-full border border-emerald-500/30 bg-emerald-500/10 px-3 py-1 text-[11px] font-mono text-emerald-300"
                title={`Connected to ${apiBaseUrl} (uptime ${Math.round((health?.uptimeMs ?? 0) / 1000)}s)`}
              >
                <span className="h-2 w-2 rounded-full bg-emerald-400 live-dot" />
                <span>LIVE API</span>
                <span className="text-emerald-400/60 hidden 2xl:inline">
                  {apiBaseUrl.replace(/^https?:\/\//, "")}
                </span>
              </div>
            </div>
          ) : (
            <button
              type="button"
              onClick={onRetryConnection}
              className="flex items-center gap-2 rounded-full border border-amber-500/35 bg-amber-500/10 px-3 py-1 text-[11px] font-mono text-amber-300 hover:bg-amber-500/15 transition cursor-pointer"
              title={`Backend unreachable at ${apiBaseUrl}. Running with demo dataset. Click to retry.`}
            >
              <span className="h-2 w-2 rounded-full bg-amber-400" />
              <span>DEMO / OFFLINE</span>
              <RefreshCw className="w-3 h-3 opacity-80" />
            </button>
          )}
        </div>
      </div>
    </header>
  );
}
