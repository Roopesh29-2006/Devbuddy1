import { useCallback, useEffect, useState } from "react";
import { Activity, ClipboardCheck, Loader2, Play, Square } from "lucide-react";
import { API_BASE_URL } from "../api";
import { PerformanceView } from "./PerformanceView";

interface DevBuddyStatus {
  state: "stopped" | "starting" | "running" | "failed";
  jarFound: boolean;
  url: string | null;
  note?: string;
  lastLines: string[];
}

type Tab = "live" | "evidence";

async function call(path: string, method: "GET" | "POST" = "GET"): Promise<DevBuddyStatus> {
  const r = await fetch(`${API_BASE_URL}${path}`, { method, cache: "no-store" });
  const body = await r.json();
  if (!r.ok) throw new Error(body?.error ?? `${r.status}`);
  return body as DevBuddyStatus;
}

/**
 * DevBuddy inside the combined dashboard. "Live dashboard" is DevBuddy's own page (telemetry, request
 * flow, levels, live math, proof cards, report), started and proxied by the local CTX router, with only
 * its chat hidden. "Evidence & proofs" shows the evidence packets from MCP runs and the nightly run.
 */
export function DevBuddyView({ repoPath, backendOnline }: { repoPath: string; backendOnline: boolean }) {
  const [tab, setTab] = useState<Tab>("live");
  const [status, setStatus] = useState<DevBuddyStatus | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const refresh = useCallback(async () => {
    try {
      setStatus(await call("/api/devbuddy/status"));
      setError(null);
    } catch (e) {
      setStatus(null);
      setError((e as Error).message);
    }
  }, []);

  useEffect(() => {
    if (!backendOnline) return;
    void refresh();
    const t = window.setInterval(() => void refresh(), 5000);
    return () => window.clearInterval(t);
  }, [backendOnline, refresh]);

  const act = async (what: "start" | "stop") => {
    setBusy(true);
    try {
      setStatus(await call(`/api/devbuddy/${what}`, "POST"));
      setError(null);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const running = status?.state === "running" && !!status.url;

  return (
    <div className="flex-1 flex flex-col min-h-0 bg-[#09090b]">
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-white/10 px-4 py-2">
        <div role="tablist" aria-label="DevBuddy view" className="inline-flex rounded-xl border border-white/10 bg-[#121218] p-1">
          {([
            ["live", "Live dashboard", Activity],
            ["evidence", "Evidence & proofs", ClipboardCheck],
          ] as const).map(([id, label, Icon]) => (
            <button
              key={id}
              role="tab"
              aria-selected={tab === id}
              onClick={() => setTab(id)}
              className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-semibold cursor-pointer ${
                tab === id ? "bg-sky-400 text-zinc-950" : "text-zinc-400 hover:text-zinc-100"
              }`}
            >
              <Icon className="w-3.5 h-3.5" />
              {label}
            </button>
          ))}
        </div>
        {tab === "live" && backendOnline && (
          <div className="flex items-center gap-2 text-xs">
            <span className="font-mono text-zinc-400">DevBuddy: {status?.state ?? "unknown"}</span>
            {running ? (
              <button
                type="button"
                disabled={busy}
                onClick={() => void act("stop")}
                className="inline-flex items-center gap-1.5 rounded-lg border border-white/15 px-3 py-1.5 text-zinc-200 hover:border-white/30 cursor-pointer disabled:opacity-50"
              >
                <Square className="w-3.5 h-3.5" /> Stop DevBuddy
              </button>
            ) : null}
          </div>
        )}
      </div>

      {tab === "evidence" && <PerformanceView repoPath={repoPath} backendOnline={backendOnline} />}

      {tab === "live" && running && (
        <iframe
          title="DevBuddy live dashboard"
          src={status!.url!}
          allow="clipboard-write"
          className="flex-1 w-full min-h-[calc(100vh-110px)] border-0 bg-white"
        />
      )}

      {tab === "live" && !running && (
        <div className="mx-auto w-full max-w-3xl px-4 py-10 space-y-5">
          <h2 className="text-2xl font-semibold text-zinc-50">DevBuddy live dashboard</h2>
          <p className="text-sm text-zinc-400">
            DevBuddy measures your app on this machine: CPU and RAM every second, live p95 and requests per second, the
            request flow through your code, response time per user level, the live bottleneck math, and PR proof cards.
          </p>

          {!backendOnline ? (
            <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 p-4 text-sm text-amber-100 space-y-2">
              <p>The local CTX server is not running, so DevBuddy can't be started from here. In a terminal in the ctxbuddy folder:</p>
              <pre className="rounded bg-black/40 p-2 font-mono text-xs text-zinc-200">node packages/router/dist/cli.js</pre>
              <p>Past results are under <button type="button" className="underline cursor-pointer" onClick={() => setTab("evidence")}>Evidence &amp; proofs</button>.</p>
            </div>
          ) : (
            <div className="rounded-xl border border-white/10 bg-white/[0.03] p-4 space-y-3">
              {status && !status.jarFound && (
                <p className="text-sm text-amber-200">
                  DevBuddy isn't built yet. In the devbuddy folder next to ctxbuddy:{" "}
                  <code className="text-zinc-200">runner\mvnw.cmd -f runner\pom.xml install</code> then{" "}
                  <code className="text-zinc-200">agent\mvnw.cmd -f agent\pom.xml package</code>.
                </p>
              )}
              <button
                type="button"
                disabled={busy || status?.state === "starting" || (status ? !status.jarFound : false)}
                onClick={() => void act("start")}
                className="inline-flex items-center gap-2 rounded-xl bg-sky-400 px-5 py-2.5 text-sm font-semibold text-zinc-950 hover:bg-sky-300 cursor-pointer disabled:opacity-50"
              >
                {busy || status?.state === "starting" ? <Loader2 className="w-4 h-4 animate-spin" /> : <Play className="w-4 h-4" />}
                Start DevBuddy
              </button>
              {(status?.note || error) && <p className="text-sm text-rose-300">{status?.note ?? error}</p>}
              {status?.lastLines && status.lastLines.length > 0 && status.state === "failed" && (
                <pre className="max-h-48 overflow-auto rounded bg-black/40 p-2 font-mono text-[11px] text-zinc-400">{status.lastLines.join("\n")}</pre>
              )}
            </div>
          )}
        </div>
      )}
    </div>
  );
}
