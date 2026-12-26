import type {
  CalibrationApiResponse,
  CompareApiResponse,
  CompileApiResponse,
  ConfigTestResponse,
  CreateApiKeyResponse,
  CreateWorkspaceResponse,
  ExpandApiResponse,
  GitHubLoadResponse,
  HealthResponse,
  ProviderConfigResponse,
  RevokeApiKeyResponse,
  RunCalibrationResponse,
  SimulateRouteApiResponse,
  TelemetryApiResponse,
  UpdateCalibrationConfigResponse,
  UpdateConfigPayload,
  WorkspaceKeysResponse,
  WorkspacePlan,
  WorkspacesListResponse,
} from "./types";

const DEFAULT_API_URL = "http://localhost:4100";

export const API_BASE_URL: string = (
  // Set by the local server when it serves this page itself (`ctx-compile dashboard`).
  (window as { __CTX_API__?: string }).__CTX_API__ || (import.meta.env.VITE_API_URL as string | undefined)
)?.replace(/\/+$/, "") || DEFAULT_API_URL;

const TOKEN_KEY = "ctx-admin-token";

/**
 * A hosted server asks other computers for its admin token. Opening the dashboard once with
 * `#token=<token>` keeps it for this browser tab. The part after # is never sent over the network,
 * and it is removed from the address right away.
 */
const adminToken: string | null = (() => {
  try {
    const given = /^#token=(.+)$/.exec(window.location.hash);
    if (given) {
      window.sessionStorage.setItem(TOKEN_KEY, decodeURIComponent(given[1]));
      window.history.replaceState(null, "", window.location.pathname + window.location.search);
    }
    return window.sessionStorage.getItem(TOKEN_KEY);
  } catch {
    return null; // storage is blocked in this browser
  }
})();

async function fetchJson<T>(
  path: string,
  options?: RequestInit,
  timeoutMs = 15000
): Promise<T> {
  const controller = new AbortController();
  const timer = window.setTimeout(() => controller.abort(), timeoutMs);

  try {
    const res = await fetch(`${API_BASE_URL}${path}`, {
      ...options,
      signal: controller.signal,
      headers: {
        "Content-Type": "application/json",
        ...(adminToken ? { "X-Ctx-Admin-Token": adminToken } : {}),
        ...(options?.headers ?? {}),
      },
    });

    if (!res.ok) {
      const errText = await res.text().catch(() => res.statusText);
      let message = errText || res.statusText;
      try {
        const parsed = JSON.parse(errText) as { error?: unknown };
        if (typeof parsed?.error === "string" && parsed.error.trim()) {
          message = parsed.error;
        }
      } catch {
        // Keep raw errText when response is not JSON
      }
      throw new Error(message || `HTTP ${res.status}`);
    }

    return (await res.json()) as T;
  } finally {
    window.clearTimeout(timer);
  }
}

export async function checkHealth(): Promise<HealthResponse> {
  return fetchJson<HealthResponse>("/health", { method: "GET" }, 3000);
}

export async function compileContext(params: {
  repoPath?: string;
  task: string;
  tokenBudget?: number;
  focusFiles?: string[];
  focusSymbols?: string[];
  workspaceId?: string;
}): Promise<CompileApiResponse> {
  return fetchJson<CompileApiResponse>("/api/compile", {
    method: "POST",
    body: JSON.stringify(params),
  });
}

export async function expandSymbol(params: {
  repoPath?: string;
  symbolId: string;
}): Promise<ExpandApiResponse> {
  return fetchJson<ExpandApiResponse>("/api/expand", {
    method: "POST",
    body: JSON.stringify(params),
  });
}

export async function simulateRoute(params: {
  repoPath?: string;
  task: string;
  tokenBudget?: number;
  forceSyntaxFailure?: boolean;
  workspaceId?: string;
}): Promise<SimulateRouteApiResponse> {
  return fetchJson<SimulateRouteApiResponse>("/api/simulate-route", {
    method: "POST",
    body: JSON.stringify(params),
  });
}

export async function fetchTelemetry(
  workspaceId?: string
): Promise<TelemetryApiResponse> {
  const qs = workspaceId
    ? `?workspaceId=${encodeURIComponent(workspaceId)}`
    : "";
  return fetchJson<TelemetryApiResponse>(
    `/api/telemetry${qs}`,
    { method: "GET" },
    4000
  );
}

export async function fetchConfig(): Promise<ProviderConfigResponse> {
  return fetchJson<ProviderConfigResponse>("/api/config", { method: "GET" }, 4000);
}

export async function updateConfig(
  payload: UpdateConfigPayload
): Promise<ProviderConfigResponse> {
  return fetchJson<ProviderConfigResponse>(
    "/api/config",
    {
      method: "POST",
      body: JSON.stringify(payload),
    },
    8000
  );
}

export async function testConfig(): Promise<ConfigTestResponse> {
  return fetchJson<ConfigTestResponse>(
    "/api/config/test",
    {
      method: "POST",
      body: JSON.stringify({}),
    },
    12000
  );
}

export async function loadGitHubRepo(params: {
  repoUrl: string;
  refresh?: boolean;
}): Promise<GitHubLoadResponse> {
  return fetchJson<GitHubLoadResponse>(
    "/api/github/load",
    {
      method: "POST",
      body: JSON.stringify(params),
    },
    65000
  );
}

export async function compareRoutes(params: {
  repoPath?: string;
  task: string;
  tokenBudget?: number;
  forceSyntaxFailure?: boolean;
  dryRun?: boolean;
  workspaceId?: string;
}): Promise<CompareApiResponse> {
  return fetchJson<CompareApiResponse>(
    "/api/compare",
    {
      method: "POST",
      body: JSON.stringify(params),
    },
    60000
  );
}

export async function fetchWorkspaces(): Promise<WorkspacesListResponse> {
  return fetchJson<WorkspacesListResponse>("/api/workspaces", { method: "GET" }, 4000);
}

export async function createWorkspace(params: {
  name: string;
  plan?: WorkspacePlan;
}): Promise<CreateWorkspaceResponse> {
  return fetchJson<CreateWorkspaceResponse>(
    "/api/workspaces",
    {
      method: "POST",
      body: JSON.stringify(params),
    },
    6000
  );
}

export async function fetchWorkspaceKeys(
  workspaceId: string
): Promise<WorkspaceKeysResponse> {
  return fetchJson<WorkspaceKeysResponse>(
    `/api/workspaces/${encodeURIComponent(workspaceId)}/keys`,
    { method: "GET" },
    4000
  );
}

export async function createWorkspaceKey(
  workspaceId: string,
  params: { name: string; scopes?: string[] }
): Promise<CreateApiKeyResponse> {
  return fetchJson<CreateApiKeyResponse>(
    `/api/workspaces/${encodeURIComponent(workspaceId)}/keys`,
    {
      method: "POST",
      body: JSON.stringify(params),
    },
    6000
  );
}

export async function revokeWorkspaceKey(
  workspaceId: string,
  keyId: string
): Promise<RevokeApiKeyResponse> {
  return fetchJson<RevokeApiKeyResponse>(
    `/api/workspaces/${encodeURIComponent(workspaceId)}/keys/${encodeURIComponent(keyId)}`,
    { method: "DELETE" },
    6000
  );
}

export async function fetchCalibration(
  workspaceId?: string,
  limit = 30
): Promise<CalibrationApiResponse> {
  const params = new URLSearchParams();
  if (workspaceId) params.set("workspaceId", workspaceId);
  params.set("limit", String(limit));
  return fetchJson<CalibrationApiResponse>(
    `/api/calibration?${params.toString()}`,
    { method: "GET" },
    5000
  );
}

export async function updateCalibrationConfig(params: {
  shadowSampleRate?: number;
  autoPromoteThreshold?: number;
}): Promise<UpdateCalibrationConfigResponse> {
  return fetchJson<UpdateCalibrationConfigResponse>(
    "/api/calibration/config",
    {
      method: "POST",
      body: JSON.stringify(params),
    },
    6000
  );
}

export async function runCalibration(params: {
  repoPath?: string;
  task: string;
  tokenBudget?: number;
  workspaceId?: string;
  dryRun?: boolean;
}): Promise<RunCalibrationResponse> {
  return fetchJson<RunCalibrationResponse>(
    "/api/calibration/run",
    {
      method: "POST",
      body: JSON.stringify(params),
    },
    60000
  );
}
