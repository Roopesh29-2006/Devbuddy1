import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  Activity,
  AlertTriangle,
  CheckCircle2,
  Cloud,
  FlaskConical,
  Gauge,
  HardDrive,
  Loader2,
  RefreshCw,
  XCircle,
} from "lucide-react";
import {
  correctnessLines,
  DEMO_PACKETS,
  endpointRows,
  failureShare,
  loadCloud,
  loadLocal,
  pageOf,
  PERF_RESULTS_URL,
  severity,
  sortNewest,
  worstP95,
  type PerfLoadResult,
  type PerfPacket,
  type PerfSource,
  type Severity,
  type Verdict,
} from "../perfData";

interface PerformanceViewProps {
  repoPath: string;
  backendOnline: boolean;
  /** Show only this project's own runs: no nightly or demo results. */
  localOnly?: boolean;
}

const fmtMs = (v?: number) => (v === undefined ? "—" : `${Math.round(v).toLocaleString()} ms`);

const VERDICT_STYLE: Record<Verdict, string> = {
  PROVEN: "border-emerald-500/40 bg-emerald-500/15 text-emerald-300",
  IMPROVED: "border-amber-500/40 bg-amber-500/12 text-amber-200",
  "NO REAL CHANGE": "border-zinc-600 bg-zinc-800 text-zinc-300",
  WORSE: "border-rose-500/40 bg-rose-500/15 text-rose-300",
  "BROKE SOMETHING": "border-rose-500/50 bg-rose-500/20 text-rose-200",
  "NOT COMPARED": "border-zinc-600 bg-zinc-800 text-zinc-400",
};

const SEVERITY_STYLE: Record<Severity, { label: string; cls: string }> = {
  over: { label: "Over budget", cls: "text-rose-300 bg-rose-500/15 border-rose-500/40" },
  near: { label: "Near budget", cls: "text-amber-200 bg-amber-500/12 border-amber-500/40" },
  ok: { label: "Within budget", cls: "text-emerald-300 bg-emerald-500/15 border-emerald-500/40" },
  unknown: { label: "No budget", cls: "text-zinc-400 bg-zinc-800 border-zinc-700" },
};

function VerdictBadge({ v }: { v: Verdict }) {
  const Icon = v === "PROVEN" ? CheckCircle2 : v === "BROKE SOMETHING" || v === "WORSE" ? XCircle : AlertTriangle;
  return (
    <span className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-0.5 font-mono text-[11px] font-semibold ${VERDICT_STYLE[v]}`}>
      <Icon className="w-3.5 h-3.5" />
      {v}
    </span>
  );
}

function FailureWarning({ p }: { p: PerfPacket }) {
  const f = failureShare(p);
  if (f === undefined || f <= 0.5) return null;
  return (
    <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 p-2 text-xs text-amber-100">
      {Math.round(f * 100)}% of requests failed, so these latencies measure errors, not the page. Check the request body, auth and sample ids.
    </div>
  );
}

function ProofCard({ p }: { p: PerfPacket }) {
  const v = p.verdict;
  const broke = correctnessLines(p);
  const speedup =
    v?.beforeP95Ms && v?.afterP95Ms && v.afterP95Ms > 0 ? `${(v.beforeP95Ms / v.afterP95Ms).toFixed(1)}x faster p95` : null;
  return (
    <article className="rounded-2xl border border-zinc-800 bg-[#0f0f12] p-4 space-y-3">
      <header className="flex flex-wrap items-center justify-between gap-2">
        <div className="min-w-0">
          <div className="font-mono text-sm text-zinc-100 truncate">{pageOf(p)}</div>
          <div className="text-[11px] text-zinc-500">
            {v?.ref ?? p.repo?.branch ?? "—"} · {new Date(p.createdAt).toLocaleString()}
            {p.producer?.startsWith("demo") ? " · demo" : ""}
          </div>
        </div>
        {v && <VerdictBadge v={v.result} />}
      </header>

      {(v?.beforeP95Ms !== undefined || v?.afterP95Ms !== undefined) && (
        <div className="grid grid-cols-3 gap-2 text-center">
          <div className="rounded-lg bg-zinc-900/70 p-2">
            <div className="text-[10px] uppercase tracking-wide text-zinc-500">Before p95</div>
            <div className="font-mono text-zinc-200">{fmtMs(v?.beforeP95Ms)}</div>
          </div>
          <div className="rounded-lg bg-zinc-900/70 p-2">
            <div className="text-[10px] uppercase tracking-wide text-zinc-500">After p95</div>
            <div className="font-mono text-emerald-300">{fmtMs(v?.afterP95Ms)}</div>
          </div>
          <div className="rounded-lg bg-zinc-900/70 p-2">
            <div className="text-[10px] uppercase tracking-wide text-zinc-500">At users</div>
            <div className="font-mono text-zinc-200">{v?.comparedAtUsers ?? "—"}</div>
          </div>
        </div>
      )}
      <FailureWarning p={p} />
      {speedup && <div className="text-xs text-emerald-300">{speedup}</div>}

      <dl className="grid grid-cols-2 gap-x-3 gap-y-1 text-xs">
        <dt className="text-zinc-500">Tests</dt>
        <dd className="text-zinc-300">{p.tests ? `${p.tests.before ?? "—"} → ${p.tests.after ?? "—"}` : "—"}</dd>
        <dt className="text-zinc-500">Answers</dt>
        <dd className={p.correctness?.same === false ? "text-rose-300" : "text-zinc-300"}>
          {p.correctness?.same === false ? "differ from baseline" : p.correctness?.same ? "match baseline" : "—"}
          {p.correctness?.sampleCount ? ` (${p.correctness.sampleCount} requests)` : ""}
        </dd>
      </dl>

      {broke.length > 0 && (
        <ul className="rounded-lg border border-rose-500/30 bg-rose-500/10 p-2 text-xs text-rose-200 space-y-0.5">
          {broke.map((l) => (
            <li key={l}>{l}</li>
          ))}
        </ul>
      )}
      {v?.lines && v.lines.length > 0 && (
        <ul className="text-xs text-zinc-400 list-disc pl-4 space-y-0.5">
          {v.lines.slice(0, 6).map((l) => (
            <li key={l}>{l}</li>
          ))}
        </ul>
      )}
    </article>
  );
}

function DiagnosisDetail({ p }: { p: PerfPacket }) {
  const steps = [...(p.traceSteps ?? [])].sort((a, b) => (b.count ?? 0) - (a.count ?? 0)).slice(0, 8);
  const maxCount = Math.max(1, ...steps.map((s) => s.count ?? 0));
  return (
    <div className="space-y-3">
      <FailureWarning p={p} />
      {p.suspectedCause?.text && (
        <p className="text-sm text-zinc-300">
          <span className="font-semibold text-zinc-100">{p.suspectedCause.rule ? `${p.suspectedCause.rule}: ` : ""}</span>
          {p.suspectedCause.text}
          {p.suspectedCause.confirmedByExperiment && <span className="ml-2 text-[11px] text-emerald-300">confirmed by experiment</span>}
        </p>
      )}
      {(p.levels?.length ?? 0) > 0 && (
        <table className="w-full text-xs font-mono">
          <thead className="text-zinc-500">
            <tr>
              <th className="text-left font-normal">Load</th>
              <th className="text-right font-normal">p50</th>
              <th className="text-right font-normal">p95</th>
              <th className="text-right font-normal">p99</th>
              <th className="text-right font-normal">Errors</th>
            </tr>
          </thead>
          <tbody className="text-zinc-300">
            {p.levels!.map((l, i) => (
              <tr key={i} className="border-t border-zinc-800/70">
                <td>{l.users !== undefined ? `${l.users} users` : l.ratePerSecond !== undefined ? `${l.ratePerSecond}/s` : "—"}</td>
                <td className="text-right">{fmtMs(l.p50Ms)}</td>
                <td className={`text-right ${p.targetP95Ms && (l.p95Ms ?? 0) > p.targetP95Ms ? "text-rose-300" : ""}`}>{fmtMs(l.p95Ms)}</td>
                <td className="text-right">{fmtMs(l.p99Ms)}</td>
                <td className="text-right">{l.errors ?? "—"}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {steps.length > 0 && (
        <div className="space-y-1">
          <div className="text-[11px] uppercase tracking-wide text-zinc-500">Request flow (calls per request)</div>
          {steps.map((s) => (
            <div key={s.name} className="flex items-center gap-2 text-xs">
              <div className="w-56 truncate font-mono text-zinc-300" title={s.name}>{s.name}</div>
              <div className="flex-1 h-2 rounded bg-zinc-800">
                <div className="h-2 rounded bg-amber-400/70" style={{ width: `${((s.count ?? 0) / maxCount) * 100}%` }} />
              </div>
              <div className="w-14 text-right font-mono text-zinc-400">×{s.count ?? "?"}</div>
            </div>
          ))}
        </div>
      )}
      {(p.relatedSymbols?.length ?? 0) > 0 && (
        <div className="text-xs text-zinc-400">
          CTX seeds: {p.relatedSymbols!.map((s) => <code key={s.symbol} className="mr-2 text-zinc-200">{s.symbol}</code>)}
        </div>
      )}
    </div>
  );
}

export function PerformanceView({ repoPath, backendOnline, localOnly = false }: PerformanceViewProps) {
  const [source, setSourceState] = useState<PerfSource>(backendOnline || localOnly ? "local" : "cloud");
  // Until the person picks a source, a local server that isn't reachable falls back to Cloud.
  const picked = useRef(localOnly);
  const [fallbackNote, setFallbackNote] = useState<string | null>(null);
  const setSource = (s: PerfSource) => {
    picked.current = true;
    setFallbackNote(null);
    setSourceState(s);
  };
  const [data, setData] = useState<PerfLoadResult | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [selected, setSelected] = useState<string | null>(null);

  const latest = useRef(0);

  const load = useCallback(async () => {
    const req = ++latest.current;
    setLoading(true);
    setError(null);
    try {
      const r =
        source === "demo"
          ? { source, packets: sortNewest(DEMO_PACKETS), note: "Demo data: the PROVEN numbers are the measured quickcart run; the BROKE SOMETHING card is an example." }
          : source === "local"
            ? await loadLocal(repoPath || undefined)
            : await loadCloud();
      if (req !== latest.current) return; // a newer source was picked meanwhile
      if (source === "local" && r.packets.length === 0 && !picked.current) {
        setFallbackNote("No local runs yet, so this shows the nightly cloud results. Local fills in after diagnose or prove_fix runs.");
        setSourceState("cloud");
        return;
      }
      setData(r);
    } catch (e) {
      if (req !== latest.current) return;
      if (source === "local" && !picked.current) {
        setFallbackNote("The local CTX server isn't running, so this shows the nightly cloud results.");
        setSourceState("cloud");
        return;
      }
      setData(null);
      setError(
        source === "local"
          ? `Could not reach the local router (${(e as Error).message}). Start it with \`npm run dev\`${localOnly ? "" : ", or switch to Cloud"}.`
          : `Could not read ${PERF_RESULTS_URL}/index.json (${(e as Error).message}). The nightly run creates it on the perf-results branch.`
      );
    } finally {
      if (req === latest.current) setLoading(false);
    }
  }, [source, repoPath]);

  useEffect(() => {
    void load();
  }, [load]);

  const rows = useMemo(() => endpointRows(data?.packets ?? []), [data]);
  const proofs = useMemo(() => (data?.packets ?? []).filter((p) => p.kind === "proof"), [data]);
  const current = rows.find((r) => r.page === selected) ?? rows[0];

  const SOURCES: { id: PerfSource; label: string; icon: typeof Cloud }[] = [
    { id: "local", label: "Local", icon: HardDrive },
    { id: "cloud", label: "Cloud (nightly)", icon: Cloud },
    { id: "demo", label: "Demo", icon: FlaskConical },
  ];

  return (
    <div data-scroll-container="true" className="flex-1 overflow-y-auto bg-[#09090b]">
      <div className="mx-auto max-w-6xl px-4 sm:px-6 py-6 space-y-5">
        <div className="flex flex-wrap items-end justify-between gap-3">
          <div>
            <div className="flex items-center gap-2">
              <Gauge className="w-5 h-5 text-emerald-400" />
              <h2 className="text-xl font-semibold tracking-tight text-zinc-100">Performance</h2>
            </div>
            <p className="mt-1 text-sm text-zinc-400">
              Diagnose → compile → fix → prove. Every number here comes from a DevBuddy evidence packet; verdicts are computed by code.
            </p>
          </div>
          <div className="flex items-center gap-2">
            {!localOnly && <div role="tablist" aria-label="Data source" className="inline-flex rounded-xl border border-zinc-800 bg-zinc-900/60 p-0.5">
              {SOURCES.map(({ id, label, icon: Icon }) => (
                <button
                  key={id}
                  role="tab"
                  aria-selected={source === id}
                  onClick={() => setSource(id)}
                  className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium ${
                    source === id ? "bg-zinc-800 text-zinc-100" : "text-zinc-400 hover:text-zinc-200"
                  }`}
                >
                  <Icon className="w-3.5 h-3.5" />
                  {label}
                </button>
              ))}
            </div>}
            <button
              onClick={() => void load()}
              aria-label="Reload"
              className="rounded-lg border border-zinc-800 p-2 text-zinc-400 hover:text-zinc-100"
            >
              {loading ? <Loader2 className="w-4 h-4 animate-spin" /> : <RefreshCw className="w-4 h-4" />}
            </button>
          </div>
        </div>

        {error && <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 p-3 text-sm text-amber-100">{error}</div>}
        {fallbackNote && <div className="text-xs text-zinc-400">{fallbackNote}</div>}
        {data?.note && <div className="text-xs text-zinc-500">{data.note}</div>}

        {data && rows.length === 0 && !error && (
          <div className="rounded-2xl border border-zinc-800 bg-[#0f0f12] p-6 text-sm text-zinc-400 space-y-2">
            <p>No evidence packets yet.</p>
            <p>
              From your agent: approve with <code className="text-zinc-200">ctx-compile approve --endpoint "*" --hours 8</code>, then call the{" "}
              <code className="text-zinc-200">diagnose</code> and <code className="text-zinc-200">prove_fix</code> MCP tools.
            </p>
          </div>
        )}

        {rows.length > 0 && (
          <section className="grid gap-4 lg:grid-cols-[minmax(0,1.1fr)_minmax(0,1fr)]">
            <div className="rounded-2xl border border-zinc-800 bg-[#0f0f12] overflow-hidden">
              <div className="flex items-center gap-2 border-b border-zinc-800 px-4 py-2.5 text-sm text-zinc-200">
                <Activity className="w-4 h-4 text-emerald-400" /> Endpoints
              </div>
              <table className="w-full text-sm">
                <thead className="text-[11px] uppercase tracking-wide text-zinc-500">
                  <tr>
                    <th className="px-4 py-2 text-left font-normal">Endpoint</th>
                    <th className="px-2 py-2 text-left font-normal">Status</th>
                    <th className="px-2 py-2 text-right font-normal">Worst p95</th>
                    <th className="px-4 py-2 text-right font-normal">Last proof</th>
                  </tr>
                </thead>
                <tbody>
                  {rows.map((r) => {
                    const sev = r.diagnosis ? severity(r.diagnosis) : "unknown";
                    const active = current?.page === r.page;
                    return (
                      <tr
                        key={r.page}
                        onClick={() => setSelected(r.page)}
                        className={`cursor-pointer border-t border-zinc-800/70 ${active ? "bg-zinc-800/50" : "hover:bg-zinc-900"}`}
                      >
                        <td className="px-4 py-2 font-mono text-zinc-200">{r.page}</td>
                        <td className="px-2 py-2">
                          <span className={`rounded-full border px-2 py-0.5 text-[11px] ${SEVERITY_STYLE[sev].cls}`}>{SEVERITY_STYLE[sev].label}</span>
                        </td>
                        <td className="px-2 py-2 text-right font-mono text-zinc-300">{fmtMs(r.diagnosis ? worstP95(r.diagnosis) : undefined)}</td>
                        <td className="px-4 py-2 text-right">{r.proof?.verdict ? <VerdictBadge v={r.proof.verdict.result} /> : <span className="text-zinc-600">—</span>}</td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>

            <div className="rounded-2xl border border-zinc-800 bg-[#0f0f12] p-4 space-y-3">
              <div className="font-mono text-sm text-zinc-100">{current?.page}</div>
              {current?.diagnosis ? (
                <DiagnosisDetail p={current.diagnosis} />
              ) : (
                <p className="text-sm text-zinc-500">No diagnosis for this endpoint yet.</p>
              )}
            </div>
          </section>
        )}

        {proofs.length > 0 && (
          <section className="space-y-3">
            <h3 className="text-sm font-semibold text-zinc-200">Proof cards</h3>
            <div className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
              {proofs.map((p) => (
                <ProofCard key={`${p.runId}-${pageOf(p)}`} p={p} />
              ))}
            </div>
          </section>
        )}
      </div>
    </div>
  );
}
