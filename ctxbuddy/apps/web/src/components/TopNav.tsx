import { RefreshCw } from "lucide-react";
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

const MODE_ITEMS: Array<{ id: AppMode; label: string }> = [
  { id: "simple", label: "Simple" },
  { id: "compare", label: "Compare" },
  { id: "pro", label: "Pro view" },
  { id: "workspaces", label: "Workspaces" },
  { id: "connect", label: "Connect" },
];

const PROVIDER_SHORT_LABELS: Record<ProviderId, string> = {
  gemini: "Gemini",
  openai: "OpenAI",
  groq: "Groq",
  ollama: "Ollama",
  custom: "Custom",
};

const CONTROL =
  "flex min-h-9 items-center gap-2 rounded-md border border-line px-3 text-sm text-ink transition-colors hover:border-ink-2";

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
  const providerLabel = PROVIDER_SHORT_LABELS[providerConfig.provider] ?? providerConfig.provider;
  const isLiveAi = connectionState === "online" && providerConfig.liveModeReady;
  const watcher = health?.watcher?.watching ? health.watcher : null;

  return (
    <header className="shrink-0 border-b border-line px-3 sm:px-[clamp(20px,4vw,56px)]">
      <div className="flex flex-wrap items-center justify-between gap-x-6">
        <nav aria-label="CTXbuddy pages" className="-ml-2 flex max-w-full overflow-x-auto [scrollbar-width:none]">
          {MODE_ITEMS.map((item) => (
            <button
              key={item.id}
              type="button"
              aria-current={mode === item.id ? "page" : undefined}
              onClick={() => onModeChange(item.id)}
              className={`h-12 cursor-pointer whitespace-nowrap border-y-3 border-transparent px-2 text-sm -outline-offset-3 sm:px-2.5 sm:text-[0.9375rem] ${
                mode === item.id ? "border-b-ink font-semibold text-ink" : "font-medium text-ink-2 hover:text-ink"
              }`}
            >
              {item.label}
            </button>
          ))}
        </nav>

        <div className="flex flex-wrap items-center gap-2 py-1.5">
          <select
            aria-label="Workspace"
            title="Runs and savings are counted for this workspace"
            value={activeWorkspaceId}
            onChange={(e) => onActiveWorkspaceChange(e.target.value)}
            className={`${CONTROL} max-w-36 cursor-pointer sm:max-w-44 truncate bg-ground pr-1`}
          >
            {workspaces.map((ws) => (
              <option key={ws.id} value={ws.id}>
                {ws.name}
              </option>
            ))}
          </select>

          <button
            type="button"
            onClick={onOpenProviderSettings}
            className={`${CONTROL} cursor-pointer`}
            title="Choose an AI provider and enter its key. Keys are kept in memory only."
          >
            {isLiveAi ? `AI: ${providerLabel}` : "AI: simulated"}
          </button>

          {connectionState === "offline" ? (
            <button
              type="button"
              onClick={onRetryConnection}
              className="flex min-h-9 cursor-pointer items-center gap-2 rounded-md border border-amber-500/60 bg-amber-500/10 px-3 text-sm text-amber-200"
              title={`No answer from ${apiBaseUrl}. Example data is shown.`}
            >
              Offline, example data
              <RefreshCw className="h-3.5 w-3.5" aria-hidden />
              <span className="sr-only">Try again</span>
            </button>
          ) : (
            <span
              role="status"
              className="px-1 text-sm text-ink-2"
              title={
                connectionState === "connecting"
                  ? `Connecting to ${apiBaseUrl}`
                  : `Version ${health?.version ?? "0.1.0"} at ${apiBaseUrl}, running for ${Math.round((health?.uptimeMs ?? 0) / 1000)} s.` +
                    (watcher
                      ? ` Watching ${watcher.repoPath}: ${watcher.reindexCount} updates` +
                        (watcher.lastChangedFile ? `, last ${watcher.lastChangedFile}.` : ".")
                      : "")
              }
            >
              {connectionState === "connecting" ? "Connecting..." : "Connected"}
              {watcher && <span className="max-sm:hidden">, files watched</span>}
            </span>
          )}
        </div>
      </div>
    </header>
  );
}
