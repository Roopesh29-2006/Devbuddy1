import { useState } from "react";
import {
  Building2,
  Check,
  Coins,
  Copy,
  GitPullRequest,
  KeyRound,
  Layers,
  Loader2,
  Plus,
  RefreshCw,
  ShieldAlert,
  ShieldCheck,
  Terminal,
  Trash2,
  X,
} from "lucide-react";
import type {
  ApiKeyRecord,
  WorkspacePlan,
  WorkspaceWithStats,
} from "../types";

interface WorkspacesViewProps {
  apiBaseUrl: string;
  workspaces: WorkspaceWithStats[];
  activeWorkspaceId: string;
  onSelectWorkspace: (workspaceId: string) => void;
  keys: ApiKeyRecord[];
  isLoadingWorkspaces: boolean;
  isLoadingKeys: boolean;
  onRefresh: () => void;
  onCreateWorkspace: (name: string, plan: WorkspacePlan) => Promise<void>;
  onCreateKey: (
    workspaceId: string,
    name: string,
    scopes: string[]
  ) => Promise<{ key: ApiKeyRecord; secret: string }>;
  onRevokeKey: (workspaceId: string, keyId: string) => Promise<void>;
}

const PLAN_BADGE_STYLES: Record<WorkspacePlan, string> = {
  free: "border-zinc-600/60 bg-zinc-800/90 text-zinc-300",
  pro: "border-emerald-500/40 bg-emerald-500/15 text-emerald-300",
  team: "border-violet-500/45 bg-violet-500/15 text-violet-200",
};

function formatUsd(val: number): string {
  if (!Number.isFinite(val)) return "$0.00";
  if (val >= 1) return `$${val.toFixed(2)}`;
  return `$${val.toFixed(4)}`;
}

function formatDate(iso: string | null): string {
  if (!iso) return "Never";
  try {
    return new Date(iso).toLocaleDateString(undefined, {
      month: "short",
      day: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    });
  } catch {
    return iso;
  }
}

function CopyButton({
  text,
  label = "Copy",
}: {
  text: string;
  label?: string;
}) {
  const [copied, setCopied] = useState(false);

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(text);
    } catch {
      const el = document.createElement("textarea");
      el.value = text;
      document.body.appendChild(el);
      el.select();
      document.execCommand("copy");
      document.body.removeChild(el);
    }
    setCopied(true);
    window.setTimeout(() => setCopied(false), 1800);
  };

  return (
    <button
      type="button"
      onClick={() => void handleCopy()}
      className={`inline-flex items-center gap-1.5 rounded-lg border px-3 py-1.5 text-xs font-semibold transition cursor-pointer shrink-0 ${
        copied
          ? "border-emerald-500/45 bg-emerald-500/15 text-emerald-300"
          : "border-white/15 bg-white/[0.05] text-zinc-200 hover:bg-white/[0.1] hover:text-white"
      }`}
    >
      {copied ? (
        <>
          <Check className="w-3.5 h-3.5 text-emerald-400" />
          <span>Copied</span>
        </>
      ) : (
        <>
          <Copy className="w-3.5 h-3.5" />
          <span>{label}</span>
        </>
      )}
    </button>
  );
}

export function WorkspacesView({
  apiBaseUrl,
  workspaces,
  activeWorkspaceId,
  onSelectWorkspace,
  keys,
  isLoadingWorkspaces,
  isLoadingKeys,
  onRefresh,
  onCreateWorkspace,
  onCreateKey,
  onRevokeKey,
}: WorkspacesViewProps) {
  const [showNewWsForm, setShowNewWsForm] = useState(false);
  const [wsName, setWsName] = useState("");
  const [wsPlan, setWsPlan] = useState<WorkspacePlan>("pro");
  const [isCreatingWs, setIsCreatingWs] = useState(false);
  const [wsError, setWsError] = useState<string | null>(null);

  const [keyName, setKeyName] = useState("");
  const [scopeCompile, setScopeCompile] = useState(true);
  const [scopeRoute, setScopeRoute] = useState(true);
  const [isCreatingKey, setIsCreatingKey] = useState(false);
  const [keyError, setKeyError] = useState<string | null>(null);
  const [revokingKeyId, setRevokingKeyId] = useState<string | null>(null);
  const [newlyCreatedSecret, setNewlyCreatedSecret] = useState<{
    keyName: string;
    secret: string;
  } | null>(null);

  const activeWorkspace =
    workspaces.find((w) => w.id === activeWorkspaceId) ?? workspaces[0] ?? null;

  const handleCreateWorkspaceSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = wsName.trim();
    if (!trimmed) return;
    setIsCreatingWs(true);
    setWsError(null);
    try {
      await onCreateWorkspace(trimmed, wsPlan);
      setWsName("");
      setWsPlan("pro");
      setShowNewWsForm(false);
    } catch (err) {
      setWsError(
        err instanceof Error ? err.message : "Failed to create workspace"
      );
    } finally {
      setIsCreatingWs(false);
    }
  };

  const handleCreateKeySubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!activeWorkspace) return;
    const trimmed = keyName.trim();
    if (!trimmed) return;

    const scopes: string[] = [];
    if (scopeCompile) scopes.push("compile");
    if (scopeRoute) scopes.push("route");
    if (scopes.length === 0) {
      setKeyError("Select at least one scope (compile or route).");
      return;
    }

    setIsCreatingKey(true);
    setKeyError(null);
    try {
      const created = await onCreateKey(activeWorkspace.id, trimmed, scopes);
      setNewlyCreatedSecret({
        keyName: created.key.name,
        secret: created.secret,
      });
      setKeyName("");
    } catch (err) {
      setKeyError(err instanceof Error ? err.message : "Failed to create API key");
    } finally {
      setIsCreatingKey(false);
    }
  };

  const handleRevoke = async (keyId: string) => {
    if (!activeWorkspace) return;
    setRevokingKeyId(keyId);
    setKeyError(null);
    try {
      await onRevokeKey(activeWorkspace.id, keyId);
    } catch (err) {
      setKeyError(err instanceof Error ? err.message : "Failed to revoke API key");
    } finally {
      setRevokingKeyId(null);
    }
  };

  const curlSnippet = `curl -X POST ${apiBaseUrl}/v1/chat/completions \\
  -H "Content-Type: application/json" \\
  -H "Authorization: Bearer ${newlyCreatedSecret?.secret ?? "<YOUR_CTX_LIVE_KEY>"}" \\
  -d '{
    "model": "ctx-compile-auto",
    "messages": [{"role": "user", "content": "Explain the main entry point"}],
    "ctx_compile": { "tokenBudget": 3000 }
  }'`;

  const prBotCommand =
    "npm run pr-bot -- --repo . --changed packages/compiler/src/packer.ts,packages/compiler/src/graph.ts";

  return (
    <div
      data-scroll-container="true"
      className="flex-1 overflow-y-auto bg-[#09090b]"
    >
      <div className="mx-auto max-w-6xl px-4 sm:px-6 py-6 space-y-6">
        {/* Page Header */}
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <div className="flex items-center gap-2">
              <Building2 className="w-5 h-5 text-emerald-400" />
              <h2 className="text-xl font-semibold tracking-tight text-zinc-100">
                SaaS Workspaces &amp; Scoped Proxy Keys
              </h2>
            </div>
            <p className="mt-1 text-sm text-zinc-400">
              Isolate FinOps telemetry per team or repo, track monthly token quotas, and issue revocable{" "}
              <code className="font-mono text-xs text-emerald-300">ctx_live_</code>{" "}
              API keys for the OpenAI-compatible proxy.
            </p>
          </div>

          <div className="flex items-center gap-2">
            <button
              type="button"
              onClick={onRefresh}
              disabled={isLoadingWorkspaces || isLoadingKeys}
              className="flex items-center gap-1.5 rounded-lg border border-white/12 bg-white/[0.04] px-3 py-2 text-xs font-medium text-zinc-300 hover:bg-white/[0.08] hover:text-white transition cursor-pointer disabled:opacity-50"
            >
              <RefreshCw
                className={`w-3.5 h-3.5 ${
                  isLoadingWorkspaces || isLoadingKeys ? "animate-spin" : ""
                }`}
              />
              <span>Refresh</span>
            </button>

            <button
              type="button"
              onClick={() => setShowNewWsForm((v) => !v)}
              className="flex items-center gap-1.5 rounded-lg bg-gradient-to-r from-emerald-500 to-cyan-500 px-3.5 py-2 text-xs font-semibold text-zinc-950 shadow-[0_0_20px_-6px_rgba(16,185,129,0.65)] hover:brightness-110 transition cursor-pointer"
            >
              <Plus className="w-3.5 h-3.5" />
              <span>New Workspace</span>
            </button>
          </div>
        </div>

        {/* Inline + New Workspace Form */}
        {showNewWsForm && (
          <form
            onSubmit={(e) => void handleCreateWorkspaceSubmit(e)}
            className="rounded-2xl border border-emerald-500/35 bg-[#101614] p-4 sm:p-5 space-y-3"
          >
            <div className="flex items-center justify-between gap-2">
              <h3 className="text-sm font-semibold text-zinc-100">
                Create New Workspace
              </h3>
              <button
                type="button"
                onClick={() => setShowNewWsForm(false)}
                className="text-zinc-400 hover:text-zinc-200 cursor-pointer"
                aria-label="Close new workspace form"
              >
                <X className="w-4 h-4" />
              </button>
            </div>

            <div className="flex flex-col sm:flex-row items-stretch sm:items-end gap-3">
              <div className="flex-1 space-y-1">
                <label
                  htmlFor="new-ws-name"
                  className="block text-xs font-medium text-zinc-300"
                >
                  Workspace Name
                </label>
                <input
                  id="new-ws-name"
                  type="text"
                  value={wsName}
                  onChange={(e) => setWsName(e.target.value)}
                  placeholder="e.g. Platform Engineering"
                  required
                  className="w-full rounded-xl border border-white/12 bg-[#0a0a0e] px-3.5 py-2 text-sm text-zinc-100 placeholder:text-zinc-500 focus:border-emerald-500/60 focus:outline-none"
                />
              </div>

              <div className="w-full sm:w-48 space-y-1">
                <label
                  htmlFor="new-ws-plan"
                  className="block text-xs font-medium text-zinc-300"
                >
                  Plan Tier
                </label>
                <select
                  id="new-ws-plan"
                  value={wsPlan}
                  onChange={(e) => setWsPlan(e.target.value as WorkspacePlan)}
                  className="w-full rounded-xl border border-white/12 bg-[#0a0a0e] px-3 py-2 text-sm text-zinc-100 focus:border-emerald-500/60 focus:outline-none"
                >
                  <option value="free">Free (500k tok/mo)</option>
                  <option value="pro">Pro (5M tok/mo)</option>
                  <option value="team">Team (25M tok/mo)</option>
                </select>
              </div>

              <button
                type="submit"
                disabled={isCreatingWs || !wsName.trim()}
                className="flex items-center justify-center gap-1.5 rounded-xl bg-emerald-500 px-4 py-2 text-sm font-semibold text-zinc-950 hover:bg-emerald-400 transition cursor-pointer disabled:opacity-50"
              >
                {isCreatingWs ? (
                  <Loader2 className="w-4 h-4 animate-spin" />
                ) : (
                  <Plus className="w-4 h-4" />
                )}
                <span>Create</span>
              </button>
            </div>

            {wsError && (
              <div className="rounded-lg border border-rose-500/35 bg-rose-500/10 px-3 py-2 text-xs text-rose-200">
                {wsError}
              </div>
            )}
          </form>
        )}

        {/* Workspace Overview & Selector Cards */}
        <section className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
          {workspaces.map((ws) => {
            const selected = ws.id === activeWorkspace?.id;
            const quotaPct =
              ws.monthlyTokenLimit > 0
                ? Math.min(
                    100,
                    Number(
                      ((ws.totalCompiledTokens / ws.monthlyTokenLimit) * 100).toFixed(2)
                    )
                  )
                : 0;

            return (
              <button
                key={ws.id}
                type="button"
                onClick={() => onSelectWorkspace(ws.id)}
                className={`rounded-2xl border p-4 text-left transition cursor-pointer flex flex-col justify-between space-y-4 ${
                  selected
                    ? "border-emerald-500/55 bg-gradient-to-b from-emerald-500/10 to-[#101015] shadow-[0_0_28px_-12px_rgba(16,185,129,0.5)]"
                    : "border-white/10 bg-[#101015] hover:border-white/25 hover:bg-[#13131a]"
                }`}
              >
                <div className="space-y-2.5 w-full">
                  <div className="flex items-start justify-between gap-2">
                    <div className="min-w-0">
                      <div className="flex items-center gap-2">
                        <h3 className="text-sm font-semibold text-zinc-100 truncate">
                          {ws.name}
                        </h3>
                        {selected && (
                          <span className="h-2 w-2 rounded-full bg-emerald-400 shrink-0" />
                        )}
                      </div>
                      <p className="font-mono text-[11px] text-zinc-500 truncate mt-0.5">
                        {ws.id} · /{ws.slug}
                      </p>
                    </div>
                    <span
                      className={`whitespace-nowrap shrink-0 rounded-md border px-2 py-0.5 font-mono text-[10px] font-bold uppercase ${
                        PLAN_BADGE_STYLES[ws.plan]
                      }`}
                    >
                      {ws.plan}
                    </span>
                  </div>

                  {/* Monthly Quota Progress Bar */}
                  <div className="space-y-1">
                    <div className="flex items-center justify-between font-mono text-[10.5px]">
                      <span className="text-zinc-400">Monthly Quota</span>
                      <span className="text-zinc-200 tabular-nums">
                        {ws.totalCompiledTokens.toLocaleString()} /{" "}
                        {ws.monthlyTokenLimit.toLocaleString()}
                      </span>
                    </div>
                    <div className="h-1.5 w-full rounded-full bg-zinc-800/90 overflow-hidden">
                      <div
                        className="h-full rounded-full bg-gradient-to-r from-emerald-500 to-cyan-400 transition-all duration-300"
                        style={{ width: `${Math.max(quotaPct > 0 ? 3 : 0, quotaPct)}%` }}
                      />
                    </div>
                  </div>
                </div>

                {/* Stats Row */}
                <div className="grid grid-cols-3 gap-2 pt-2 border-t border-white/[0.07] w-full font-mono text-[11px]">
                  <div>
                    <span className="text-zinc-500 block text-[9.5px] uppercase">
                      Runs
                    </span>
                    <span className="text-zinc-100 font-semibold tabular-nums">
                      {ws.totalRequests}
                    </span>
                  </div>
                  <div>
                    <span className="text-zinc-500 block text-[9.5px] uppercase">
                      Tok Saved
                    </span>
                    <span className="text-emerald-300 font-semibold tabular-nums">
                      {ws.totalTokensSaved.toLocaleString()}
                    </span>
                  </div>
                  <div>
                    <span className="text-zinc-500 block text-[9.5px] uppercase">
                      $ Saved
                    </span>
                    <span className="text-cyan-300 font-semibold tabular-nums">
                      {formatUsd(ws.estimatedMoneySavedUsd)}
                    </span>
                  </div>
                </div>
              </button>
            );
          })}
        </section>

        {/* Scoped Proxy API Keys Panel */}
        {activeWorkspace && (
          <section className="rounded-2xl border border-white/10 bg-[#101015] p-5 space-y-5">
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="flex items-center gap-2.5">
                <div className="flex h-9 w-9 items-center justify-center rounded-xl border border-emerald-500/35 bg-emerald-500/12 text-emerald-400">
                  <KeyRound className="w-4 h-4" />
                </div>
                <div>
                  <h3 className="text-sm font-semibold text-zinc-100">
                    Scoped Proxy API Keys — {activeWorkspace.name}
                  </h3>
                  <p className="text-xs text-zinc-400">
                    Keys are SHA-256 hashed at rest. Pass via{" "}
                    <code className="font-mono text-zinc-300">
                      Authorization: Bearer ctx_live_...
                    </code>{" "}
                    or{" "}
                    <code className="font-mono text-zinc-300">X-Ctx-Api-Key</code>.
                  </p>
                </div>
              </div>

              <span className="rounded-full border border-white/10 bg-white/[0.04] px-3 py-1 font-mono text-[11px] text-zinc-300">
                {keys.filter((k) => !k.revokedAt).length} active keys
              </span>
            </div>

            {/* One-Time Secret Reveal Banner */}
            {newlyCreatedSecret && (
              <div className="rounded-xl border border-emerald-500/50 bg-emerald-500/12 p-4 space-y-2.5 shadow-[0_0_30px_-12px_rgba(16,185,129,0.55)]">
                <div className="flex items-start justify-between gap-2">
                  <div className="flex items-center gap-2 text-emerald-200">
                    <ShieldCheck className="w-4 h-4 text-emerald-400 shrink-0" />
                    <span className="text-xs font-semibold">
                      API Key Created ({newlyCreatedSecret.keyName}) — Save this key now, it won&apos;t be shown again.
                    </span>
                  </div>
                  <button
                    type="button"
                    onClick={() => setNewlyCreatedSecret(null)}
                    className="text-emerald-300/70 hover:text-emerald-100 cursor-pointer"
                    aria-label="Dismiss secret banner"
                  >
                    <X className="w-4 h-4" />
                  </button>
                </div>

                <div className="flex flex-col sm:flex-row items-stretch sm:items-center gap-2">
                  <code className="flex-1 rounded-lg border border-emerald-500/30 bg-[#070d0a] px-3 py-2 font-mono text-xs text-emerald-200 break-all select-all">
                    {newlyCreatedSecret.secret}
                  </code>
                  <CopyButton text={newlyCreatedSecret.secret} label="Copy Key" />
                </div>
              </div>
            )}

            {/* Create Key Form */}
            <form
              onSubmit={(e) => void handleCreateKeySubmit(e)}
              className="flex flex-col md:flex-row items-stretch md:items-center gap-3 rounded-xl border border-white/[0.08] bg-[#0b0b0f] p-3.5"
            >
              <input
                type="text"
                value={keyName}
                onChange={(e) => setKeyName(e.target.value)}
                placeholder="Key name (e.g. CI PR Bot, Cursor Team Key)"
                className="flex-1 rounded-lg border border-white/12 bg-[#111116] px-3 py-2 text-xs sm:text-sm text-zinc-100 placeholder:text-zinc-500 focus:border-emerald-500/60 focus:outline-none"
              />

              <div className="flex items-center gap-3 px-1">
                <label className="flex items-center gap-1.5 text-xs text-zinc-300 cursor-pointer select-none">
                  <input
                    type="checkbox"
                    checked={scopeCompile}
                    onChange={(e) => setScopeCompile(e.target.checked)}
                    className="accent-emerald-400 rounded cursor-pointer"
                  />
                  <span className="font-mono text-[11px]">compile</span>
                </label>
                <label className="flex items-center gap-1.5 text-xs text-zinc-300 cursor-pointer select-none">
                  <input
                    type="checkbox"
                    checked={scopeRoute}
                    onChange={(e) => setScopeRoute(e.target.checked)}
                    className="accent-emerald-400 rounded cursor-pointer"
                  />
                  <span className="font-mono text-[11px]">route</span>
                </label>
              </div>

              <button
                type="submit"
                disabled={isCreatingKey || !keyName.trim()}
                className="flex items-center justify-center gap-1.5 rounded-lg bg-zinc-100 px-4 py-2 text-xs font-semibold text-zinc-950 hover:bg-white transition cursor-pointer disabled:opacity-45 shrink-0"
              >
                {isCreatingKey ? (
                  <Loader2 className="w-3.5 h-3.5 animate-spin" />
                ) : (
                  <Plus className="w-3.5 h-3.5" />
                )}
                <span>Create API Key</span>
              </button>
            </form>

            {keyError && (
              <div className="rounded-lg border border-rose-500/35 bg-rose-500/10 px-3 py-2 text-xs text-rose-200 flex items-center gap-2">
                <ShieldAlert className="w-4 h-4 text-rose-400 shrink-0" />
                <span>{keyError}</span>
              </div>
            )}

            {/* Keys Table */}
            <div className="overflow-x-auto rounded-xl border border-white/[0.08] bg-[#0b0b0f]">
              <table className="w-full text-left border-collapse">
                <thead>
                  <tr className="border-b border-white/[0.07] bg-black/30 font-mono text-[10.5px] uppercase text-zinc-500">
                    <th className="px-3.5 py-2.5 font-medium">Name</th>
                    <th className="px-3 py-2.5 font-medium">Prefix</th>
                    <th className="px-3 py-2.5 font-medium">Scopes</th>
                    <th className="px-3 py-2.5 font-medium">Created</th>
                    <th className="px-3 py-2.5 font-medium">Last Used</th>
                    <th className="px-3 py-2.5 font-medium">Status</th>
                    <th className="px-3.5 py-2.5 font-medium text-right">Action</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-white/[0.06] text-xs">
                  {keys.length === 0 ? (
                    <tr>
                      <td
                        colSpan={7}
                        className="px-4 py-7 text-center text-zinc-500"
                      >
                        No API keys created in this workspace yet. Create one above to authenticate proxy requests.
                      </td>
                    </tr>
                  ) : (
                    keys.map((k) => {
                      const revoked = Boolean(k.revokedAt);
                      return (
                        <tr
                          key={k.id}
                          className={revoked ? "opacity-55" : "hover:bg-white/[0.02]"}
                        >
                          <td className="px-3.5 py-2.5 font-medium text-zinc-100">
                            {k.name}
                          </td>
                          <td className="px-3 py-2.5 font-mono text-[11px] text-zinc-300">
                            {k.keyPrefix}••••
                          </td>
                          <td className="px-3 py-2.5">
                            <div className="flex flex-wrap gap-1">
                              {k.scopes.map((sc) => (
                                <span
                                  key={sc}
                                  className="rounded border border-white/10 bg-white/[0.05] px-1.5 py-0.5 font-mono text-[10px] text-zinc-300"
                                >
                                  {sc}
                                </span>
                              ))}
                            </div>
                          </td>
                          <td className="px-3 py-2.5 font-mono text-[11px] text-zinc-400 whitespace-nowrap">
                            {formatDate(k.createdAt)}
                          </td>
                          <td className="px-3 py-2.5 font-mono text-[11px] text-zinc-400 whitespace-nowrap">
                            {formatDate(k.lastUsedAt)}
                          </td>
                          <td className="px-3 py-2.5 whitespace-nowrap">
                            {revoked ? (
                              <span className="rounded border border-rose-500/35 bg-rose-500/12 px-2 py-0.5 font-mono text-[10px] font-semibold text-rose-300">
                                Revoked
                              </span>
                            ) : (
                              <span className="rounded border border-emerald-500/35 bg-emerald-500/12 px-2 py-0.5 font-mono text-[10px] font-semibold text-emerald-300">
                                Active
                              </span>
                            )}
                          </td>
                          <td className="px-3.5 py-2.5 text-right whitespace-nowrap">
                            {!revoked && (
                              <button
                                type="button"
                                onClick={() => void handleRevoke(k.id)}
                                disabled={revokingKeyId === k.id}
                                className="inline-flex items-center gap-1 rounded-md border border-rose-500/35 bg-rose-500/10 px-2.5 py-1 text-[11px] font-medium text-rose-200 hover:bg-rose-500/20 transition cursor-pointer disabled:opacity-50"
                              >
                                {revokingKeyId === k.id ? (
                                  <Loader2 className="w-3 h-3 animate-spin" />
                                ) : (
                                  <Trash2 className="w-3 h-3" />
                                )}
                                <span>Revoke</span>
                              </button>
                            )}
                          </td>
                        </tr>
                      );
                    })
                  )}
                </tbody>
              </table>
            </div>
          </section>
        )}

        {/* Proxy Auth & GitHub PR Bot Card */}
        <section className="grid grid-cols-1 lg:grid-cols-2 gap-4">
          {/* Authenticated Proxy cURL */}
          <div className="rounded-2xl border border-cyan-500/25 bg-[#101015] p-5 space-y-3 flex flex-col justify-between">
            <div className="space-y-3">
              <div className="flex items-start justify-between gap-2">
                <div className="flex items-center gap-2.5">
                  <div className="flex h-8 w-8 items-center justify-center rounded-lg border border-cyan-500/35 bg-cyan-500/12 text-cyan-400">
                    <Terminal className="w-4 h-4" />
                  </div>
                  <div>
                    <h3 className="text-sm font-semibold text-zinc-100">
                      Authenticated Proxy Call
                    </h3>
                    <p className="text-xs text-zinc-400">
                      Attributes tokens &amp; FinOps savings directly to the key&apos;s workspace.
                    </p>
                  </div>
                </div>
                <CopyButton text={curlSnippet} label="Copy cURL" />
              </div>

              <pre className="overflow-x-auto rounded-xl border border-white/10 bg-[#07070a] p-3.5 font-mono text-[11px] leading-relaxed text-zinc-200 whitespace-pre">
                <code>{curlSnippet}</code>
              </pre>
            </div>

            <div className="flex items-center gap-4 pt-1 text-[11px] font-mono text-zinc-400">
              <span className="flex items-center gap-1">
                <Layers className="w-3.5 h-3.5 text-emerald-400" />
                AST 3-Tier Compiled
              </span>
              <span className="flex items-center gap-1">
                <Coins className="w-3.5 h-3.5 text-cyan-400" />
                Per-Workspace FinOps
              </span>
            </div>
          </div>

          {/* GitHub PR Blast-Radius Bot Card */}
          <div className="rounded-2xl border border-violet-500/25 bg-[#101015] p-5 space-y-3 flex flex-col justify-between">
            <div className="space-y-3">
              <div className="flex items-start justify-between gap-2">
                <div className="flex items-center gap-2.5">
                  <div className="flex h-8 w-8 items-center justify-center rounded-lg border border-violet-500/35 bg-violet-500/12 text-violet-300">
                    <GitPullRequest className="w-4 h-4" />
                  </div>
                  <div>
                    <h3 className="text-sm font-semibold text-zinc-100">
                      GitHub PR Blast-Radius Bot
                    </h3>
                    <p className="text-xs text-zinc-400">
                      Posts automated risk, cross-file hops &amp; token savings comments via{" "}
                      <code className="font-mono text-violet-200">
                        .github/workflows/ctx-pr-bot.yml
                      </code>
                      .
                    </p>
                  </div>
                </div>
                <CopyButton text={prBotCommand} label="Copy CLI" />
              </div>

              <div className="rounded-xl border border-white/10 bg-[#07070a] p-3.5 font-mono text-[11.5px] text-violet-200 break-all leading-relaxed">
                {prBotCommand}
              </div>
            </div>

            <p className="text-xs text-zinc-400 leading-relaxed">
              Run locally against any diff or enable the included GitHub Action to comment idempotent blast-radius tables on every pull request.
            </p>
          </div>
        </section>
      </div>
    </div>
  );
}
