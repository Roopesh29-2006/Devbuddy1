import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { X } from "lucide-react";
import {
  API_BASE_URL,
  checkHealth,
  compareRoutes,
  compileContext,
  createWorkspace,
  createWorkspaceKey,
  expandSymbol,
  fetchCalibration,
  fetchConfig,
  fetchTelemetry,
  fetchWorkspaceKeys,
  fetchWorkspaces,
  loadGitHubRepo,
  revokeWorkspaceKey,
  runCalibration,
  simulateRoute,
  testConfig,
  updateCalibrationConfig,
  updateConfig,
} from "./api";
import { AstGraphView } from "./components/AstGraphView";
import { CommandBar } from "./components/CommandBar";
import { CompareView } from "./components/CompareView";
import { DevBuddyView } from "./components/DevBuddyView";
import { HomeView } from "./components/HomeView";
import { ProjectView } from "./components/ProjectView";
import { SecurityView } from "./components/SecurityView";
import { ProductBar, SiteBar, productFromHash, productHash, type Product } from "./components/ProductBar";
import { ConnectAgentView } from "./components/ConnectAgentView";
import { FinOpsTelemetryTab } from "./components/FinOpsTelemetryTab";
import { InspectorTab } from "./components/InspectorTab";
import { KpiStrip } from "./components/KpiStrip";
import { PipelineTraceTab } from "./components/PipelineTraceTab";
import { ProviderSettingsModal } from "./components/ProviderSettingsModal";
import type { RepoSourceMode } from "./components/RepoSourcePicker";
import { SimpleWorkspace } from "./components/SimpleWorkspace";
import { TopNav, type AppMode, type ConnectionState } from "./components/TopNav";
import { WorkspacesView } from "./components/WorkspacesView";
import {
  createDemoCompareResponse,
  createDemoCompileResponse,
  createDemoExpandResponse,
  createDemoShadowCalibration,
  createDemoSimulateResponse,
  INITIAL_DEMO_CALIBRATION,
  INITIAL_DEMO_CONFIG,
  INITIAL_DEMO_KEYS,
  INITIAL_DEMO_TELEMETRY,
  INITIAL_DEMO_WORKSPACES,
  PLAN_TOKEN_LIMITS,
  PRESET_TASKS,
  summarizeDemoCalibrations,
} from "./demoData";
import type {
  ApiKeyRecord,
  CalibrationApiResponse,
  CompareApiResponse,
  CompileApiResponse,
  ConfigTestResponse,
  ExecutionResult,
  ExpandedSymbol,
  GitHubLoadResponse,
  HealthResponse,
  PresetTask,
  ProviderConfigResponse,
  ShadowCalibrationConfig,
  TelemetryApiResponse,
  UpdateConfigPayload,
  WorkspacePlan,
  WorkspaceWithStats,
} from "./types";

type RightTab = "inspector" | "trace" | "telemetry";

const PAGE_TITLES: Record<Product, string> = {
  home: "CTXbuddy: your AI reads only the code it needs",
  ctx: "CTXbuddy",
  devbuddy: "CTX//COMPILE — Live AST Context Compiler & Adaptive Router",
  safebuddy: "SafeBuddy, CTXbuddy",
  project: "My project, CTXbuddy",
};

export default function App() {
  const defaultPreset = PRESET_TASKS[0];

  const [mode, setMode] = useState<AppMode>("simple");
  const [product, setProductState] = useState<Product>(() => productFromHash(window.location.hash));
  const setProduct = (p: Product) => {
    setProductState(p);
    const h = productHash(p);
    history.replaceState(null, "", h || window.location.pathname + window.location.search);
    window.scrollTo(0, 0);
  };
  useEffect(() => {
    const onHash = () => setProductState(productFromHash(window.location.hash));
    window.addEventListener("hashchange", onHash);
    return () => window.removeEventListener("hashchange", onHash);
  }, []);
  // DevBuddy keeps its own dark look; everything else is light, also behind the page.
  const isDevBuddy = product === "devbuddy";
  useEffect(() => {
    document.documentElement.toggleAttribute("data-light", !isDevBuddy);
    document.title = PAGE_TITLES[product];
    window.scrollTo(0, 0);
  }, [isDevBuddy, product]);
  const [repoSourceMode, setRepoSourceMode] = useState<RepoSourceMode>("local");
  const [repoPath, setRepoPath] = useState<string>("");
  const [loadedGitHubRepo, setLoadedGitHubRepo] = useState<GitHubLoadResponse | null>(
    null
  );
  const [isLoadingGitHub, setIsLoadingGitHub] = useState<boolean>(false);
  const [githubError, setGithubError] = useState<string | null>(null);

  const [task, setTask] = useState<string>(defaultPreset.task);
  const [tokenBudget, setTokenBudget] = useState<number>(3000);
  const [forceSyntaxFailure, setForceSyntaxFailure] = useState<boolean>(false);

  const [connectionState, setConnectionState] =
    useState<ConnectionState>("connecting");
  const backendOnline = connectionState === "online";
  const [health, setHealth] = useState<HealthResponse | null>(null);

  const [providerConfig, setProviderConfig] =
    useState<ProviderConfigResponse>(INITIAL_DEMO_CONFIG);
  const [providerModalOpen, setProviderModalOpen] = useState<boolean>(false);

  // SaaS Workspaces & Scoped API Keys
  const [workspaces, setWorkspaces] =
    useState<WorkspaceWithStats[]>(INITIAL_DEMO_WORKSPACES);
  const [activeWorkspaceId, setActiveWorkspaceId] = useState<string>("ws_default");
  const [keysByWorkspace, setKeysByWorkspace] =
    useState<Record<string, ApiKeyRecord[]>>(INITIAL_DEMO_KEYS);
  const [isLoadingWorkspaces, setIsLoadingWorkspaces] = useState<boolean>(false);
  const [isLoadingKeys, setIsLoadingKeys] = useState<boolean>(false);

  const [compileData, setCompileData] = useState<CompileApiResponse>(() =>
    createDemoCompileResponse(defaultPreset.task, 3000)
  );
  const [execution, setExecution] = useState<ExecutionResult | null>(null);
  const [telemetry, setTelemetry] = useState<TelemetryApiResponse>(INITIAL_DEMO_TELEMETRY);
  const [calibration, setCalibration] = useState<CalibrationApiResponse>(
    INITIAL_DEMO_CALIBRATION
  );
  const [isRunningCalibration, setIsRunningCalibration] = useState<boolean>(false);
  const [calibrationError, setCalibrationError] = useState<string | null>(null);

  const [compareResult, setCompareResult] = useState<CompareApiResponse | null>(null);
  const [isComparing, setIsComparing] = useState<boolean>(false);
  const [compareError, setCompareError] = useState<string | null>(null);

  const [selectedSymbolId, setSelectedSymbolId] = useState<string | null>(
    () => compileData.compile.items[0]?.symbolId ?? null
  );
  const [expandedSymbols, setExpandedSymbols] = useState<Record<string, ExpandedSymbol>>(
    {}
  );
  const [expandingSymbolId, setExpandingSymbolId] = useState<string | null>(null);
  const [expandError, setExpandError] = useState<string | null>(null);

  const [activeTab, setActiveTab] = useState<RightTab>("inspector");
  const [isCompiling, setIsCompiling] = useState<boolean>(false);
  const [isRouting, setIsRouting] = useState<boolean>(false);
  const [isRefreshingTelemetry, setIsRefreshingTelemetry] = useState<boolean>(false);
  const [statusBanner, setStatusBanner] = useState<string | null>(null);

  const hasSyncedLiveOnce = useRef(false);
  const lastCompiledKeyRef = useRef<string>(`::${defaultPreset.task}`);

  // Reset scroll to top whenever switching top-level workspace tabs
  useEffect(() => {
    window.scrollTo({ top: 0, behavior: "instant" as ScrollBehavior });
    document.querySelectorAll<HTMLElement>('[data-scroll-container="true"]').forEach((el) => {
      el.scrollTop = 0;
    });
  }, [mode]);

  const syncTelemetry = useCallback(
    async (forceLive = false, overrideWorkspaceId?: string) => {
      if (!backendOnline && !forceLive) return;
      const wsId = overrideWorkspaceId ?? activeWorkspaceId;
      setIsRefreshingTelemetry(true);
      try {
        const data = await fetchTelemetry(wsId);
        setTelemetry(data);
      } catch {
        // Retain last known telemetry gracefully
      } finally {
        setIsRefreshingTelemetry(false);
      }
    },
    [activeWorkspaceId, backendOnline]
  );

  const syncCalibration = useCallback(
    async (forceLive = false, overrideWorkspaceId?: string) => {
      if (!backendOnline && !forceLive) return;
      const wsId = overrideWorkspaceId ?? activeWorkspaceId;
      try {
        const data = await fetchCalibration(wsId, 30);
        setCalibration(data);
      } catch {
        // Retain last known calibration gracefully
      }
    },
    [activeWorkspaceId, backendOnline]
  );

  const handleUpdateCalibrationConfig = useCallback(
    async (patch: Partial<ShadowCalibrationConfig>) => {
      setCalibrationError(null);
      if (backendOnline) {
        try {
          const res = await updateCalibrationConfig(patch);
          setCalibration((prev) => ({
            ...prev,
            config: res.config,
          }));
          await syncCalibration(true, activeWorkspaceId);
        } catch (err) {
          setCalibrationError(
            err instanceof Error ? err.message : "Failed to update calibration settings"
          );
        }
      } else {
        setCalibration((prev) => {
          const nextConfig: ShadowCalibrationConfig = {
            shadowSampleRate:
              patch.shadowSampleRate ?? prev.config.shadowSampleRate,
            autoPromoteThreshold:
              patch.autoPromoteThreshold ?? prev.config.autoPromoteThreshold,
          };
          const updatedRecords = prev.recentCalibrations.map((r) => ({
            ...r,
            passedThreshold: r.overallParity >= nextConfig.autoPromoteThreshold,
          }));
          return {
            ...prev,
            config: nextConfig,
            recentCalibrations: updatedRecords,
            summary: summarizeDemoCalibrations(
              updatedRecords,
              nextConfig.autoPromoteThreshold
            ),
          };
        });
      }
    },
    [activeWorkspaceId, backendOnline, syncCalibration]
  );

  const handleRunCalibration = useCallback(async () => {
    const activeTask = task.trim();
    const activeRepoPath = repoPath.trim();
    if (!activeTask) return;

    setIsRunningCalibration(true);
    setCalibrationError(null);

    try {
      if (backendOnline) {
        const res = await runCalibration({
          repoPath: activeRepoPath || undefined,
          task: activeTask,
          tokenBudget,
          workspaceId: activeWorkspaceId,
        });
        setCalibration((prev) => ({
          ...prev,
          workspaceId: activeWorkspaceId,
          summary: res.summary,
          recentCalibrations: [res.calibration, ...prev.recentCalibrations].slice(0, 30),
        }));
      } else {
        const record = createDemoShadowCalibration(
          activeTask,
          compileData.compile.usedTokens,
          activeWorkspaceId,
          calibration.config.autoPromoteThreshold
        );
        setCalibration((prev) => {
          const nextRecords = [record, ...prev.recentCalibrations].slice(0, 30);
          return {
            ...prev,
            workspaceId: activeWorkspaceId,
            recentCalibrations: nextRecords,
            summary: summarizeDemoCalibrations(
              nextRecords,
              prev.config.autoPromoteThreshold
            ),
          };
        });
      }
    } catch (err) {
      setCalibrationError(
        err instanceof Error ? err.message : "Shadow calibration failed"
      );
    } finally {
      setIsRunningCalibration(false);
    }
  }, [
    activeWorkspaceId,
    backendOnline,
    calibration.config.autoPromoteThreshold,
    compileData.compile.usedTokens,
    repoPath,
    task,
    tokenBudget,
  ]);

  const syncConfig = useCallback(
    async (forceLive = false) => {
      if (!backendOnline && !forceLive) return;
      try {
        const cfg = await fetchConfig();
        setProviderConfig(cfg);
      } catch {
        // Keep last known config
      }
    },
    [backendOnline]
  );

  const syncWorkspaces = useCallback(
    async (forceLive = false) => {
      if (!backendOnline && !forceLive) return;
      setIsLoadingWorkspaces(true);
      try {
        const res = await fetchWorkspaces();
        if (res.workspaces.length > 0) {
          setWorkspaces(res.workspaces);
        }
      } catch {
        // Keep current workspace list gracefully
      } finally {
        setIsLoadingWorkspaces(false);
      }
    },
    [backendOnline]
  );

  const syncWorkspaceKeys = useCallback(
    async (workspaceId: string, forceLive = false) => {
      if (!backendOnline && !forceLive) return;
      setIsLoadingKeys(true);
      try {
        const res = await fetchWorkspaceKeys(workspaceId);
        setKeysByWorkspace((prev) => ({
          ...prev,
          [workspaceId]: res.keys,
        }));
      } catch {
        // Keep cached keys gracefully
      } finally {
        setIsLoadingKeys(false);
      }
    },
    [backendOnline]
  );

  const handleActiveWorkspaceChange = useCallback(
    (nextWorkspaceId: string) => {
      setActiveWorkspaceId(nextWorkspaceId);
      if (backendOnline) {
        void Promise.all([
          syncTelemetry(true, nextWorkspaceId),
          syncCalibration(true, nextWorkspaceId),
          syncWorkspaceKeys(nextWorkspaceId, true),
        ]);
      }
    },
    [backendOnline, syncCalibration, syncTelemetry, syncWorkspaceKeys]
  );

  const handleCreateWorkspace = useCallback(
    async (name: string, plan: WorkspacePlan) => {
      if (backendOnline) {
        const res = await createWorkspace({ name, plan });
        await syncWorkspaces(true);
        setActiveWorkspaceId(res.workspace.id);
        await Promise.all([
          syncTelemetry(true, res.workspace.id),
          syncCalibration(true, res.workspace.id),
          syncWorkspaceKeys(res.workspace.id, true),
        ]);
      } else {
        const slug =
          name
            .toLowerCase()
            .replace(/[^a-z0-9]+/g, "-")
            .replace(/^-+|-+$/g, "") || "workspace";
        const newWs: WorkspaceWithStats = {
          id: `ws_${Date.now().toString(36)}`,
          name,
          slug,
          plan,
          monthlyTokenLimit: PLAN_TOKEN_LIMITS[plan],
          createdAt: new Date().toISOString(),
          totalRequests: 0,
          totalCompiledTokens: 0,
          totalTokensSaved: 0,
          estimatedMoneySavedUsd: 0,
          activeKeyCount: 0,
        };
        setWorkspaces((prev) => [...prev, newWs]);
        setKeysByWorkspace((prev) => ({ ...prev, [newWs.id]: [] }));
        setActiveWorkspaceId(newWs.id);
      }
    },
    [backendOnline, syncCalibration, syncTelemetry, syncWorkspaceKeys, syncWorkspaces]
  );

  const handleCreateWorkspaceKey = useCallback(
    async (
      workspaceId: string,
      name: string,
      scopes: string[]
    ): Promise<{ key: ApiKeyRecord; secret: string }> => {
      if (backendOnline) {
        const res = await createWorkspaceKey(workspaceId, { name, scopes });
        await Promise.all([
          syncWorkspaceKeys(workspaceId, true),
          syncWorkspaces(true),
        ]);
        return res;
      }

      const randHex = Array.from({ length: 24 }, () =>
        Math.floor(Math.random() * 16).toString(16)
      ).join("");
      const secret = `ctx_live_${randHex}`;
      const newKey: ApiKeyRecord = {
        id: `key_${Date.now().toString(36)}`,
        workspaceId,
        name,
        keyPrefix: secret.slice(0, 13),
        scopes,
        createdAt: new Date().toISOString(),
        lastUsedAt: null,
        revokedAt: null,
      };
      setKeysByWorkspace((prev) => ({
        ...prev,
        [workspaceId]: [newKey, ...(prev[workspaceId] ?? [])],
      }));
      setWorkspaces((prev) =>
        prev.map((ws) =>
          ws.id === workspaceId
            ? { ...ws, activeKeyCount: ws.activeKeyCount + 1 }
            : ws
        )
      );
      return { key: newKey, secret };
    },
    [backendOnline, syncWorkspaceKeys, syncWorkspaces]
  );

  const handleRevokeWorkspaceKey = useCallback(
    async (workspaceId: string, keyId: string) => {
      if (backendOnline) {
        await revokeWorkspaceKey(workspaceId, keyId);
        await Promise.all([
          syncWorkspaceKeys(workspaceId, true),
          syncWorkspaces(true),
        ]);
        return;
      }

      const now = new Date().toISOString();
      setKeysByWorkspace((prev) => ({
        ...prev,
        [workspaceId]: (prev[workspaceId] ?? []).map((k) =>
          k.id === keyId ? { ...k, revokedAt: now } : k
        ),
      }));
      setWorkspaces((prev) =>
        prev.map((ws) =>
          ws.id === workspaceId
            ? { ...ws, activeKeyCount: Math.max(0, ws.activeKeyCount - 1) }
            : ws
        )
      );
    },
    [backendOnline, syncWorkspaceKeys, syncWorkspaces]
  );

  const runCompile = useCallback(
    async (
      overrideTask?: string,
      overrideBudget?: number,
      forceLive?: boolean,
      overrideRepoPath?: string
    ) => {
      const activeTask = (overrideTask ?? task).trim();
      const activeBudget = overrideBudget ?? tokenBudget;
      const activeRepoPath = (overrideRepoPath ?? repoPath).trim();
      if (!activeTask) return;

      const compileKey = `${activeRepoPath}::${activeTask}`;
      const contextChanged = compileKey !== lastCompiledKeyRef.current;

      setIsCompiling(true);
      setStatusBanner(null);
      if (contextChanged) {
        setExpandedSymbols({});
        lastCompiledKeyRef.current = compileKey;
      }
      setExpandError(null);

      try {
        if (backendOnline || forceLive) {
          const res = await compileContext({
            repoPath: activeRepoPath || undefined,
            task: activeTask,
            tokenBudget: activeBudget,
            workspaceId: activeWorkspaceId,
          });
          setCompileData(res);
          setExecution(null);
          setSelectedSymbolId(
            res.compile.items[0]?.symbolId ?? res.graph.nodes[0]?.id ?? null
          );
          setConnectionState("online");
        } else {
          const demo = createDemoCompileResponse(activeTask, activeBudget);
          setCompileData(demo);
          setExecution(null);
          setSelectedSymbolId(demo.compile.items[0]?.symbolId ?? null);
        }
      } catch (err) {
        const msg = err instanceof Error ? err.message : "Failed to reach compiler API";
        setStatusBanner(
          activeRepoPath
            ? `Could not compile "${activeRepoPath}" (${msg}). Check that the folder exists and the local server is running.`
            : `Live compile failed (${msg}) — showing offline demo results.`
        );
        if (!activeRepoPath) {
          setConnectionState("offline");
          const demo = createDemoCompileResponse(activeTask, activeBudget);
          setCompileData(demo);
          setExecution(null);
          setSelectedSymbolId(demo.compile.items[0]?.symbolId ?? null);
        }
      } finally {
        setIsCompiling(false);
      }
    },
    [activeWorkspaceId, backendOnline, repoPath, task, tokenBudget]
  );

  const checkAndConnect = useCallback(async () => {
    try {
      const h = await checkHealth();
      setHealth(h);
      setConnectionState("online");
      if (!hasSyncedLiveOnce.current) {
        hasSyncedLiveOnce.current = true;
        await Promise.all([
          runCompile(defaultPreset.task, 3000, true, ""),
          syncTelemetry(true, activeWorkspaceId),
          syncCalibration(true, activeWorkspaceId),
          syncConfig(true),
          syncWorkspaces(true),
          syncWorkspaceKeys(activeWorkspaceId, true),
        ]);
      } else {
        await Promise.all([
          syncTelemetry(true, activeWorkspaceId),
          syncCalibration(true, activeWorkspaceId),
          syncConfig(true),
          syncWorkspaces(true),
          syncWorkspaceKeys(activeWorkspaceId, true),
        ]);
      }
    } catch {
      setConnectionState("offline");
      setHealth(null);
    }
  }, [
    activeWorkspaceId,
    defaultPreset.task,
    runCompile,
    syncCalibration,
    syncConfig,
    syncTelemetry,
    syncWorkspaceKeys,
    syncWorkspaces,
  ]);

  useEffect(() => {
    void checkAndConnect();
    const interval = window.setInterval(() => {
      void checkHealth()
        .then((h) => {
          setHealth(h);
          setConnectionState((prev) => {
            if (prev !== "online" && !hasSyncedLiveOnce.current) {
              hasSyncedLiveOnce.current = true;
              void runCompile(undefined, undefined, true);
              void syncTelemetry(true);
              void syncCalibration(true);
              void syncConfig(true);
              void syncWorkspaces(true);
              void syncWorkspaceKeys(activeWorkspaceId, true);
            }
            return "online";
          });
        })
        .catch(() => {
          setConnectionState("offline");
        });
    }, 10000);

    return () => window.clearInterval(interval);
  }, [
    activeWorkspaceId,
    checkAndConnect,
    runCompile,
    syncCalibration,
    syncConfig,
    syncTelemetry,
    syncWorkspaceKeys,
    syncWorkspaces,
  ]);

  // Refresh workspaces & keys when user opens the Workspaces tab
  useEffect(() => {
    if (mode === "workspaces" && backendOnline) {
      void Promise.all([
        syncWorkspaces(true),
        syncWorkspaceKeys(activeWorkspaceId, true),
      ]);
    }
  }, [activeWorkspaceId, backendOnline, mode, syncWorkspaceKeys, syncWorkspaces]);

  const handleSaveProviderConfig = useCallback(
    async (payload: UpdateConfigPayload): Promise<ProviderConfigResponse> => {
      const updated = await updateConfig(payload);
      setProviderConfig(updated);
      return updated;
    },
    []
  );

  const handleTestProviderConfig = useCallback(async (): Promise<ConfigTestResponse> => {
    return testConfig();
  }, []);

  const handleLoadGitHubRepo = useCallback(
    async (repoUrl: string) => {
      setIsLoadingGitHub(true);
      setGithubError(null);
      setStatusBanner(null);

      if (!backendOnline) {
        setGithubError(
          "Local router server (http://localhost:4100) must be running to clone and index GitHub repositories."
        );
        setIsLoadingGitHub(false);
        return;
      }

      try {
        const res = await loadGitHubRepo({ repoUrl });
        setLoadedGitHubRepo(res);
        setRepoPath(res.localPath);
        await runCompile(undefined, undefined, true, res.localPath);
      } catch (err) {
        setGithubError(
          err instanceof Error ? err.message : "Failed to load GitHub repository"
        );
      } finally {
        setIsLoadingGitHub(false);
      }
    },
    [backendOnline, runCompile]
  );

  const handleClearGitHubRepo = useCallback(() => {
    setLoadedGitHubRepo(null);
    setGithubError(null);
  }, []);

  const handleRunCompare = useCallback(
    async (overrideTask?: string, overrideBudget?: number) => {
      const activeTask = (overrideTask ?? task).trim();
      const activeBudget = overrideBudget ?? tokenBudget;
      const activeRepoPath = repoPath.trim();
      if (!activeTask) return;

      setIsComparing(true);
      setCompareError(null);
      setStatusBanner(null);

      try {
        if (backendOnline) {
          const res = await compareRoutes({
            repoPath: activeRepoPath || undefined,
            task: activeTask,
            tokenBudget: activeBudget,
            forceSyntaxFailure,
            workspaceId: activeWorkspaceId,
          });
          setCompareResult(res);
          setCompileData((prev) => ({
            compile: res.compile,
            graph: prev.graph,
            routingDecision: res.routingDecision,
          }));
          await Promise.all([
            syncTelemetry(true, activeWorkspaceId),
            syncWorkspaces(true),
          ]);
        } else {
          const demo = createDemoCompareResponse(
            activeTask,
            activeBudget,
            forceSyntaxFailure,
            activeRepoPath
          );
          setCompareResult(demo);
        }
      } catch (err) {
        const msg = err instanceof Error ? err.message : "Comparison failed";
        setCompareError(msg);
        if (!activeRepoPath) {
          const demo = createDemoCompareResponse(
            activeTask,
            activeBudget,
            forceSyntaxFailure,
            ""
          );
          setCompareResult(demo);
        }
      } finally {
        setIsComparing(false);
      }
    },
    [
      activeWorkspaceId,
      backendOnline,
      forceSyntaxFailure,
      repoPath,
      syncTelemetry,
      syncWorkspaces,
      task,
      tokenBudget,
    ]
  );

  const handleSimulateRoute = useCallback(async () => {
    const activeTask = task.trim();
    const activeRepoPath = repoPath.trim();
    if (!activeTask) return;

    const compileKey = `${activeRepoPath}::${activeTask}`;
    if (compileKey !== lastCompiledKeyRef.current) {
      setExpandedSymbols({});
      lastCompiledKeyRef.current = compileKey;
    }

    setIsRouting(true);
    setStatusBanner(null);
    setExpandError(null);

    try {
      if (backendOnline) {
        const res = await simulateRoute({
          repoPath: activeRepoPath || undefined,
          task: activeTask,
          tokenBudget,
          forceSyntaxFailure,
          workspaceId: activeWorkspaceId,
        });
        setCompileData({
          compile: res.compile,
          graph: res.graph,
          routingDecision: res.routingDecision,
        });
        setExecution(res.execution);
        setSelectedSymbolId(
          res.compile.items[0]?.symbolId ?? res.graph.nodes[0]?.id ?? null
        );
        if (mode === "pro") {
          setActiveTab("trace");
        }
        await Promise.all([
          syncTelemetry(true, activeWorkspaceId),
          syncCalibration(true, activeWorkspaceId),
          syncWorkspaces(true),
        ]);
      } else {
        const demo = createDemoSimulateResponse(
          activeTask,
          tokenBudget,
          forceSyntaxFailure
        );
        setCompileData({
          compile: demo.compile,
          graph: demo.graph,
          routingDecision: demo.routingDecision,
        });
        setExecution(demo.execution);
        setSelectedSymbolId(demo.compile.items[0]?.symbolId ?? null);
        if (mode === "pro") {
          setActiveTab("trace");
        }

        // Update local demo telemetry (counting fastRoutedCount & frontierRoutedCount by finalTier)
        if (demo.execution.run) {
          const run = demo.execution.run;
          setTelemetry((prev) => {
            const nextRuns = [run, ...prev.recentRuns].slice(0, 20);
            const totalRequests = prev.summary.totalRequests + 1;
            const totalRawTokens = prev.summary.totalRawTokens + (run.rawTokens ?? 0);
            const totalCompiledTokens =
              prev.summary.totalCompiledTokens + (run.compiledTokens ?? 0);
            const totalTokensSaved = totalRawTokens - totalCompiledTokens;
            const escalationCount =
              prev.summary.escalationCount + (run.escalated ? 1 : 0);
            const fastRoutedCount =
              prev.summary.fastRoutedCount + (run.finalTier === "fast" ? 1 : 0);
            const frontierRoutedCount =
              prev.summary.frontierRoutedCount + (run.finalTier === "frontier" ? 1 : 0);
            const estimatedRawCostUsd =
              prev.summary.estimatedRawCostUsd + (run.estimatedRawCostUsd ?? 0);
            const estimatedActualCostUsd =
              prev.summary.estimatedActualCostUsd + (run.estimatedActualCostUsd ?? 0);

            return {
              summary: {
                totalRequests,
                totalRawTokens,
                totalCompiledTokens,
                totalTokensSaved,
                avgTokenSavingsPercent:
                  totalRawTokens > 0
                    ? Number(((totalTokensSaved / totalRawTokens) * 100).toFixed(1))
                    : prev.summary.avgTokenSavingsPercent,
                fastRoutedCount,
                frontierRoutedCount,
                escalationCount,
                escalationRatePercent: Number(
                  ((escalationCount / totalRequests) * 100).toFixed(1)
                ),
                estimatedRawCostUsd,
                estimatedActualCostUsd,
                estimatedMoneySavedUsd: Math.max(
                  0,
                  estimatedRawCostUsd - estimatedActualCostUsd
                ),
                avgCompileTimeMs: Math.round(
                  (prev.summary.avgCompileTimeMs * prev.summary.totalRequests +
                    (run.compileTimeMs ?? 38)) /
                    totalRequests
                ),
              },
              recentRuns: nextRuns,
            };
          });
        }
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : "Router execution failed";
      setStatusBanner(`Live router error (${msg}) — showing simulated trace instead.`);
      if (!activeRepoPath) {
        setConnectionState("offline");
        const demo = createDemoSimulateResponse(
          activeTask,
          tokenBudget,
          forceSyntaxFailure
        );
        setCompileData({
          compile: demo.compile,
          graph: demo.graph,
          routingDecision: demo.routingDecision,
        });
        setExecution(demo.execution);
        if (mode === "pro") {
          setActiveTab("trace");
        }
      }
    } finally {
      setIsRouting(false);
    }
  }, [
    activeWorkspaceId,
    backendOnline,
    forceSyntaxFailure,
    mode,
    repoPath,
    syncCalibration,
    syncTelemetry,
    syncWorkspaces,
    task,
    tokenBudget,
  ]);

  const handleSelectPreset = useCallback(
    (preset: PresetTask) => {
      setTask(preset.task);
      setTokenBudget(preset.tokenBudget);
      void runCompile(preset.task, preset.tokenBudget);
    },
    [runCompile]
  );

  const handleSelectSymbol = useCallback((symbolId: string) => {
    setSelectedSymbolId(symbolId);
    setExpandError(null);
    setActiveTab("inspector");
  }, []);

  const handleExpandSymbol = useCallback(
    async (symbolId: string) => {
      const activeRepoPath = repoPath.trim();
      setExpandingSymbolId(symbolId);
      setExpandError(null);
      try {
        if (backendOnline) {
          const res = await expandSymbol({
            repoPath: activeRepoPath || undefined,
            symbolId,
          });
          setExpandedSymbols((prev) => ({
            ...prev,
            [symbolId]: res.symbol,
          }));
        } else {
          const demo = createDemoExpandResponse(symbolId);
          setExpandedSymbols((prev) => ({
            ...prev,
            [symbolId]: demo.symbol,
          }));
        }
      } catch (err) {
        const msg = err instanceof Error ? err.message : "Could not expand symbol";
        setExpandError(msg);
      } finally {
        setExpandingSymbolId(null);
      }
    },
    [backendOnline, repoPath]
  );

  const selectedItem = useMemo(
    () =>
      compileData.compile.items.find((it) => it.symbolId === selectedSymbolId) ?? null,
    [compileData.compile.items, selectedSymbolId]
  );

  const selectedGraphNode = useMemo(
    () => compileData.graph.nodes.find((n) => n.id === selectedSymbolId) ?? null,
    [compileData.graph.nodes, selectedSymbolId]
  );

  const selectedExpandedSymbol =
    selectedSymbolId !== null ? expandedSymbols[selectedSymbolId] ?? null : null;

  const activeWorkspaceKeys = keysByWorkspace[activeWorkspaceId] ?? [];

  return (
    <div
      className={`min-h-screen flex flex-col ${isDevBuddy ? "bg-[#09090b] text-zinc-100" : "ctx"} ${
        product === "ctx" && mode === "pro" ? "lg:h-screen lg:overflow-hidden" : ""
      }`}
    >
      {isDevBuddy ? <ProductBar product={product} onChange={setProduct} /> : <SiteBar product={product} onChange={setProduct} />}
      {product === "home" && <HomeView onOpen={setProduct} />}
      {product === "safebuddy" && <SecurityView repoPath={repoPath} />}
      {product === "project" && <ProjectView repoPath={repoPath} backendOnline={backendOnline} />}
      {product === "devbuddy" && <DevBuddyView repoPath={repoPath} backendOnline={backendOnline} />}

      {/* Persistent Top Navigation with Brand, 5-Way Mode Switcher, Workspace Selector, AI Keys & Live Status */}
      {product === "ctx" && <TopNav
        mode={mode}
        onModeChange={setMode}
        connectionState={connectionState}
        health={health}
        apiBaseUrl={API_BASE_URL}
        onRetryConnection={() => {
          setConnectionState("connecting");
          void checkAndConnect();
        }}
        providerConfig={providerConfig}
        onOpenProviderSettings={() => setProviderModalOpen(true)}
        workspaces={workspaces}
        activeWorkspaceId={activeWorkspaceId}
        onActiveWorkspaceChange={handleActiveWorkspaceChange}
      />}

      {/* Optional Non-blocking Notice Banner */}
      {product === "ctx" && statusBanner && (
        <div className="flex items-center justify-between gap-2 bg-amber-500/12 border-b border-amber-500/30 px-4 py-1.5 text-xs text-amber-200">
          <span className="font-mono text-xs">{statusBanner}</span>
          <button
            type="button"
            onClick={() => setStatusBanner(null)}
            className="text-amber-300/80 hover:text-amber-100 cursor-pointer"
            aria-label="Dismiss notice"
          >
            <X className="w-3.5 h-3.5" />
          </button>
        </div>
      )}

      {/* MODE 1: SIMPLE MODE (Default) */}
      {product === "ctx" && mode === "simple" && (
        <SimpleWorkspace
          sourceMode={repoSourceMode}
          onSourceModeChange={setRepoSourceMode}
          repoPath={repoPath}
          onRepoPathChange={setRepoPath}
          loadedGitHubRepo={loadedGitHubRepo}
          onClearGitHubRepo={handleClearGitHubRepo}
          onLoadGitHubRepo={handleLoadGitHubRepo}
          isLoadingGitHub={isLoadingGitHub}
          githubError={githubError}
          task={task}
          onTaskChange={setTask}
          tokenBudget={tokenBudget}
          onTokenBudgetChange={setTokenBudget}
          compile={compileData.compile}
          routingDecision={compileData.routingDecision}
          execution={execution}
          expandedSymbols={expandedSymbols}
          expandingSymbolId={expandingSymbolId}
          expandError={expandError}
          isCompiling={isCompiling}
          isRouting={isRouting}
          onCompile={(overrideTask, overrideBudget) =>
            void runCompile(overrideTask, overrideBudget)
          }
          onSimulateRoute={() => void handleSimulateRoute()}
          onExpandSymbol={(id) => void handleExpandSymbol(id)}
        />
      )}

      {/* MODE 2: COMPARE (Before vs. After Split Comparison) */}
      {product === "ctx" && mode === "compare" && (
        <CompareView
          sourceMode={repoSourceMode}
          onSourceModeChange={setRepoSourceMode}
          repoPath={repoPath}
          onRepoPathChange={setRepoPath}
          loadedGitHubRepo={loadedGitHubRepo}
          onClearGitHubRepo={handleClearGitHubRepo}
          onLoadGitHubRepo={handleLoadGitHubRepo}
          isLoadingGitHub={isLoadingGitHub}
          githubError={githubError}
          task={task}
          onTaskChange={setTask}
          tokenBudget={tokenBudget}
          onTokenBudgetChange={setTokenBudget}
          forceSyntaxFailure={forceSyntaxFailure}
          onForceSyntaxFailureChange={setForceSyntaxFailure}
          compareResult={compareResult}
          isComparing={isComparing}
          compareError={compareError}
          onRunCompare={(overrideTask, overrideBudget) =>
            void handleRunCompare(overrideTask, overrideBudget)
          }
          providerConfig={providerConfig}
          backendOnline={backendOnline}
          onOpenProviderSettings={() => setProviderModalOpen(true)}
        />
      )}

      {/* MODE 3: PRO VIEW (Full Engineering Console) */}
      {product === "ctx" && mode === "pro" && (
        <>
          <CommandBar
            repoPath={repoPath}
            onRepoPathChange={setRepoPath}
            task={task}
            onTaskChange={setTask}
            tokenBudget={tokenBudget}
            onTokenBudgetChange={setTokenBudget}
            forceSyntaxFailure={forceSyntaxFailure}
            onForceSyntaxFailureChange={setForceSyntaxFailure}
            onCompile={() => void runCompile()}
            onSimulateRoute={() => void handleSimulateRoute()}
            onSelectPreset={handleSelectPreset}
            isCompiling={isCompiling}
            isRouting={isRouting}
          />

          <KpiStrip
            compile={compileData.compile}
            routingDecision={compileData.routingDecision}
            execution={execution}
            telemetrySummary={telemetry.summary}
            calibrationSummary={calibration.summary}
          />

          <main className="flex-1 min-h-0 flex flex-col lg:flex-row overflow-hidden">
            {/* Left: Interactive AST Dependency Graph */}
            <section className="flex-1 min-h-[440px] lg:min-h-0 relative border-b lg:border-b-0 lg:border-r border-white/10">
              <AstGraphView
                compile={compileData.compile}
                graph={compileData.graph}
                selectedSymbolId={selectedSymbolId}
                onSelectSymbol={handleSelectSymbol}
              />
            </section>

            {/* Right: Tabbed Inspector / Pipeline Trace / FinOps Telemetry */}
            <aside className="w-full lg:w-[460px] xl:w-[520px] shrink-0 flex flex-col bg-ground min-h-[480px] lg:min-h-0 overflow-hidden">
              <div className="flex items-center border-b border-white/10 bg-well px-2 pt-2 gap-1 shrink-0">
                <button
                  type="button"
                  onClick={() => setActiveTab("inspector")}
                  className={`flex items-center gap-1.5 px-3 py-2 text-xs font-medium rounded-t-lg border-b-2 transition cursor-pointer ${
                    activeTab === "inspector"
                      ? "border-ink text-ink"
                      : "border-transparent text-zinc-400 hover:text-zinc-200 hover:bg-white/[0.02]"
                  }`}
                >
                  <span>Code</span>
                </button>

                <button
                  type="button"
                  onClick={() => setActiveTab("trace")}
                  className={`flex items-center gap-1.5 px-3 py-2 text-xs font-medium rounded-t-lg border-b-2 transition cursor-pointer ${
                    activeTab === "trace"
                      ? "border-ink text-ink"
                      : "border-transparent text-zinc-400 hover:text-zinc-200 hover:bg-white/[0.02]"
                  }`}
                >
                  <span>Steps</span>
                  {execution && (
                    <span
                      className={`ml-0.5 h-2 w-2 rounded-full ${
                        execution.escalated ? "bg-rose-400" : "bg-emerald-400"
                      }`}
                    />
                  )}
                </button>

                <button
                  type="button"
                  onClick={() => {
                    setActiveTab("telemetry");
                    void Promise.all([
                      syncTelemetry(),
                      syncCalibration(),
                    ]);
                  }}
                  className={`flex items-center gap-1.5 px-3 py-2 text-xs font-medium rounded-t-lg border-b-2 transition cursor-pointer ${
                    activeTab === "telemetry"
                      ? "border-ink text-ink"
                      : "border-transparent text-zinc-400 hover:text-zinc-200 hover:bg-white/[0.02]"
                  }`}
                >
                  <span>Savings</span>
                  <span className="ml-0.5 rounded bg-white/10 px-1.5 py-0.2 font-mono text-xs text-zinc-300 tabular-nums">
                    {telemetry.summary.totalRequests}
                  </span>
                </button>
              </div>

              <div className="flex-1 min-h-0 overflow-hidden">
                {activeTab === "inspector" && (
                  <InspectorTab
                    compile={compileData.compile}
                    selectedItem={selectedItem}
                    selectedGraphNode={selectedGraphNode}
                    expandedSymbol={selectedExpandedSymbol}
                    isExpanding={
                      selectedSymbolId !== null && expandingSymbolId === selectedSymbolId
                    }
                    expandError={expandError}
                    onExpandSymbol={(id) => void handleExpandSymbol(id)}
                    onSelectSymbol={handleSelectSymbol}
                  />
                )}

                {activeTab === "trace" && (
                  <PipelineTraceTab
                    compile={compileData.compile}
                    routingDecision={compileData.routingDecision}
                    execution={execution}
                    forceSyntaxFailure={forceSyntaxFailure}
                    isRouting={isRouting}
                    onRunRouter={() => void handleSimulateRoute()}
                  />
                )}

                {activeTab === "telemetry" && (
                  <FinOpsTelemetryTab
                    telemetry={telemetry}
                    calibration={calibration}
                    isRunningCalibration={isRunningCalibration}
                    calibrationError={calibrationError}
                    onRunCalibration={() => void handleRunCalibration()}
                    onUpdateCalibrationConfig={(patch) =>
                      void handleUpdateCalibrationConfig(patch)
                    }
                    onRefresh={() => {
                      void syncTelemetry(true);
                      void syncCalibration(true);
                    }}
                    isRefreshing={isRefreshingTelemetry}
                  />
                )}
              </div>
            </aside>
          </main>
        </>
      )}

      {/* MODE 4: SAAS WORKSPACES & SCOPED PROXY API KEYS */}
      {product === "ctx" && mode === "workspaces" && (
        <WorkspacesView
          apiBaseUrl={API_BASE_URL}
          workspaces={workspaces}
          activeWorkspaceId={activeWorkspaceId}
          onSelectWorkspace={handleActiveWorkspaceChange}
          keys={activeWorkspaceKeys}
          isLoadingWorkspaces={isLoadingWorkspaces}
          isLoadingKeys={isLoadingKeys}
          onRefresh={() => {
            void syncWorkspaces(true);
            void syncWorkspaceKeys(activeWorkspaceId, true);
          }}
          onCreateWorkspace={handleCreateWorkspace}
          onCreateKey={handleCreateWorkspaceKey}
          onRevokeKey={handleRevokeWorkspaceKey}
        />
      )}


      {/* MODE 5: CONNECT AGENT */}
      {product === "ctx" && mode === "connect" && (
        <ConnectAgentView
          apiBaseUrl={API_BASE_URL}
          onGoToSimpleMode={() => setMode("simple")}
        />
      )}

      {/* AI Provider & Live Keys Settings Modal */}
      <ProviderSettingsModal
        open={providerModalOpen}
        onClose={() => setProviderModalOpen(false)}
        config={providerConfig}
        backendOnline={backendOnline}
        onSaveConfig={handleSaveProviderConfig}
        onTestConnection={handleTestProviderConfig}
      />
    </div>
  );
}
