import { useCallback, useEffect, useRef, useState } from "react";
import { CheckCircle2, AlertTriangle, Coins, Loader2, RefreshCw } from "lucide-react";
import { API_BASE_URL } from "../api";
import { PerformanceView } from "./PerformanceView";

interface Tally {
  requests: number;
  newInput: number;
  cachedInput: number;
  output: number;
  cost: number | null;
}
interface SavingRow {
  kind: string;
  runs: number;
  before: number;
  after: number;
}
interface Spent {
  requests: number;
  cost: number;
  /** False when the price of a model is not known. */
  exact: boolean;
}
/** All projects, like the status line. */
interface Recent {
  today: Spent;
  lastHour: Spent;
  window: (Spent & { startedAt: string; endsAt: string }) | null;
  complete: boolean;
}
/** GET /api/savings; the same data as `ctx-compile report`. */
interface Savings {
  recent: Recent | null;
  repoPath: string;
  savings: SavingRow[];
  usage: (Tally & { day: string; model: string })[];
  sessions: { id: string; startedAt: string; title: string; main: Tally; helpers: Tally }[];
  total: Tally;
  helpers: Tally;
  missed: SavingRow[];
  large: { what: string; count: number; tokens: number }[];
  pricesAsOf: string;
  pricesFile: string;
}

/** Checked with the dataviz palette validator on the card colour. */
const MAIN = "#338ced";
const HELPERS = "#e76624";
const PERIODS = [1, 7, 30];
const KIND: Record<string, string> = {
  test: "Test runs",
  build: "Builds and linters",
  install: "Installs",
  git: "git commands",
  github: "GitHub and GitLab",
  json: "JSON answers",
  "git-status": "git status",
  "git-log": "git log",
  mixed: "several commands in one",
  "git-diff": "git diff",
  search: "Searches",
  list: "File lists",
  table: "Container lists",
  logs: "Logs",
  connector: "Connector answers",
  repeat: "Already shown in the chat",
  file: "Files read again",
};

const compact = (v: number) => new Intl.NumberFormat("en-US", { notation: "compact", maximumFractionDigits: 1 }).format(v);
const usd = (v: number | null) => (v === null ? "no price" : `$${v.toFixed(2)}`);
const sum = (rows: SavingRow[], key: "before" | "after" | "runs") => rows.reduce((t, r) => t + r[key], 0);
const plural = (count: number, what: string) => `${compact(count)} ${what}${count === 1 ? "" : "s"}`;
const kindName = (k: string) => KIND[k] ?? k;

function Tile({ label, value, note }: { label: string; value: string; note: string }) {
  return (
    <div className="rounded-2xl border border-zinc-800 bg-sheet p-4">
      <div className="text-xs text-zinc-400">{label}</div>
      <div className="mt-1 text-2xl font-semibold text-zinc-100">{value}</div>
      <div className="mt-1 text-xs text-zinc-500">{note}</div>
    </div>
  );
}

const spent = (s: Spent) => `$${s.cost.toFixed(2)}${s.exact ? "" : "+"}`;
const clock = (iso: string) => new Date(iso).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });

/** What every project costs right now; a plan's limit is counted in the 5-hour windows. */
function RecentTiles({ recent }: { recent: Recent }) {
  const requests = (s: Spent) => (recent.complete ? plural(s.requests, "request") : "still reading older logs");
  const w = recent.window;
  return (
    <div className="grid gap-3 sm:grid-cols-3">
      <Tile label="Today, all projects" value={spent(recent.today)} note={requests(recent.today)} />
      <Tile label="Last hour, all projects" value={spent(recent.lastHour)} note={requests(recent.lastHour)} />
      <Tile
        label="This 5-hour window"
        value={w ? spent(w) : "none open"}
        note={w ? `${clock(w.startedAt)} to ${clock(w.endsAt)}, ${requests(w)}` : "starts with the next request"}
      />
    </div>
  );
}

function SavingTable({ rows }: { rows: SavingRow[] }) {
  return (
    <table className="w-full text-sm">
      <thead className="text-xs text-zinc-500">
        <tr>
          <th className="py-1 text-left font-normal">Output</th>
          <th className="py-1 text-right font-normal">Runs</th>
          <th className="py-1 text-right font-normal">Tokens</th>
          <th className="py-1 text-right font-normal">Less</th>
        </tr>
      </thead>
      <tbody className="tabular-nums text-zinc-300">
        {rows.map((r) => (
          <tr key={r.kind} className="border-t border-zinc-800/70">
            <td className="py-1.5">{kindName(r.kind)}</td>
            <td className="py-1.5 text-right">{r.runs}</td>
            <td className="py-1.5 text-right">
              {compact(r.before)} → {compact(r.after)}
            </td>
            <td className="py-1.5 text-right">{Math.round((1 - r.after / r.before) * 100)}%</td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

function CostByChat({ sessions }: { sessions: Savings["sessions"] }) {
  const rows = sessions.slice(0, 8);
  const cost = (t: Tally) => t.cost ?? 0;
  const max = Math.max(0.0001, ...rows.map((s) => cost(s.main) + cost(s.helpers)));
  return (
    <table className="w-full table-fixed text-sm">
      <thead className="text-xs text-zinc-500">
        <tr>
          <th className="w-[34%] py-1 text-left font-normal">Chat</th>
          <th className="py-1 text-left font-normal">
            <span className="inline-flex flex-wrap gap-x-3">
              {([["Main chat", MAIN], ["Helper agents", HELPERS]] as const).map(([name, color]) => (
                <span key={name} className="inline-flex items-center gap-1.5">
                  <span className="h-2 w-2 shrink-0 rounded-sm" style={{ background: color }} />
                  {name}
                </span>
              ))}
            </span>
          </th>
          <th className="w-20 py-1 text-right font-normal">Main</th>
          <th className="w-20 py-1 text-right font-normal">Helpers</th>
        </tr>
      </thead>
      <tbody className="text-zinc-300">
        {rows.map((s) => {
          const detail = (name: string, t: Tally) =>
            `${name}: ${usd(t.cost)}, ${plural(t.requests, "request")}, ${compact(t.newInput)} new input, ${compact(t.cachedInput)} cached, ${compact(t.output)} output`;
          return (
            <tr key={s.id} className="border-t border-zinc-800/70" title={`${detail("Main chat", s.main)}\n${detail("Helper agents", s.helpers)}`}>
              <td className="py-1.5 pr-3">
                <div className="truncate">{s.title || s.id.slice(0, 8)}</div>
                <div className="text-xs text-zinc-500">{new Date(s.startedAt).toLocaleString([], { dateStyle: "medium", timeStyle: "short" })}</div>
              </td>
              <td className="py-1.5 pr-3">
                <div className="flex h-3 gap-0.5">
                  {([[s.main, MAIN], [s.helpers, HELPERS]] as const).map(
                    ([t, color]) =>
                      cost(t) > 0 && <div key={color} className="min-w-[2px] rounded-r" style={{ width: `${(cost(t) / max) * 100}%`, background: color }} />
                  )}
                </div>
              </td>
              <td className="py-1.5 text-right tabular-nums">{usd(s.main.cost)}</td>
              <td className="py-1.5 text-right tabular-nums">{s.helpers.requests ? usd(s.helpers.cost) : "—"}</td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

interface Part {
  id: string;
  name: string;
  kind: string;
  tokens: number;
  advice: "off" | "off-too" | "keep";
  why: string;
}
/** GET /api/audit; the same data as `ctx-compile audit`. */
interface Audit {
  root: string;
  parts: Part[];
  newestFirst: number;
  /** Real tokens for each counted one. */
  scale: number;
  total: {
    requests: number;
    sent: number;
    made: { startup: number; loaded: number; results: number; other: number };
    removed: { startup: number; startupMore: number; rules: number; repeats: number };
  };
}

function ShareTable({ rows, all }: { rows: [string, number][]; all: number }) {
  return (
    <table className="w-full table-fixed text-sm">
      <tbody className="text-zinc-300">
        {rows.map(([name, tokens]) => (
          <tr key={name} className="border-t border-zinc-800/70 first:border-0">
            <td className="w-[46%] py-1.5 pr-3">{name}</td>
            <td className="py-1.5 pr-3">
              <div className="h-3 min-w-[2px] rounded-r" style={{ width: `${(100 * tokens) / all}%`, background: MAIN }} />
            </td>
            <td className="w-16 py-1.5 text-right tabular-nums">{compact(tokens)}</td>
            <td className="w-16 py-1.5 text-right tabular-nums">{((100 * tokens) / all).toFixed(1)}%</td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

/** Where the tokens of the last 30 days went, and what this project could switch off. */
function AuditPanel({ repoPath }: { repoPath: string }) {
  const [data, setData] = useState<Audit | null>(null);
  const [state, setState] = useState<"loading" | "ready" | "error">("loading");

  useEffect(() => {
    const stop = new AbortController();
    setState("loading");
    fetch(`${API_BASE_URL}/api/audit?${new URLSearchParams({ days: "30", ...(repoPath ? { repoPath } : {}) })}`, { cache: "no-store", signal: stop.signal })
      .then(async (res) => {
        if (!res.ok) throw new Error(res.statusText);
        setData((await res.json()) as Audit);
        setState("ready");
      })
      .catch(() => stop.signal.aborted || setState("error"));
    return () => stop.abort();
  }, [repoPath]);

  if (state === "loading") {
    return (
      <div className={`${card} flex items-center gap-2 text-sm text-zinc-400`}>
        <Loader2 className="h-4 w-4 animate-spin" /> Reading the chats of the last 30 days. This takes a few seconds.
      </div>
    );
  }
  if (state === "error" || !data) return <div className={`${card} text-sm text-zinc-400`}>The audit could not be read. Run <code>ctx-compile audit</code> in a terminal to see why.</div>;
  if (data.total.requests === 0) return null;
  const { made, removed, sent } = data.total;
  const off = data.parts.filter((p) => p.advice === "off");
  const offTokens = off.reduce((t, p) => t + p.tokens, 0) * data.scale;
  return (
    <div className="grid gap-3 lg:grid-cols-2">
      <div className={card}>
        <h3 className="text-sm font-semibold text-zinc-200">Where {compact(sent)} tokens went, last 30 days</h3>
        <ShareTable
          all={sent}
          rows={[
            ["Start-up text, sent with every request", made.startup],
            ["Skills and tools loaded on the way", made.loaded],
            ["Results of commands and files", made.results],
            ["Talk, code written, thinking", made.other],
          ]}
        />
        <h3 className="pt-2 text-sm font-semibold text-zinc-200">What CTXbuddy would have taken out</h3>
        <ShareTable
          all={sent}
          rows={[
            ["Connectors and plugins never used here", removed.startup],
            ["Claude's own extras never used here", removed.startupMore],
            ["Noise in command output", removed.rules],
            ["Text the chat already showed", Math.max(0, removed.repeats)],
          ]}
        />
        <p className="text-xs text-zinc-500">If Claude had made the same steps. The size of each request is exact; how it splits up is estimated.</p>
      </div>
      <div className={card}>
        <h3 className="flex items-center gap-1.5 text-sm font-semibold text-zinc-200">
          {off.length ? <AlertTriangle className="h-4 w-4 text-amber-400" /> : <CheckCircle2 className="h-4 w-4 text-emerald-400" />}
          {off.length ? `${compact(offTokens)} unused tokens in every request` : "No unused connectors or plugins"}
        </h3>
        {off.length > 0 && (
          <>
            <table className="w-full text-sm">
              <tbody className="text-zinc-300">
                {off.slice(0, 8).map((p) => (
                  <tr key={p.id} className="border-t border-zinc-800/70 first:border-0">
                    <td className="py-1.5 pr-3">
                      {p.name} <span className="text-zinc-500">{p.kind}</span>
                    </td>
                    <td className="py-1.5 pr-3 text-zinc-500">{p.why}</td>
                    <td className="py-1.5 text-right tabular-nums">{compact(p.tokens * data.scale)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            {off.length > 8 && <p className="text-xs text-zinc-500">and {off.length - 8} smaller ones</p>}
            <p className="text-sm text-zinc-400">To switch them off in this project only:</p>
            <code className="block break-words rounded-lg bg-zinc-900/60 p-2 text-xs text-zinc-200">ctx-compile slim "{data.root}" --apply</code>
            <p className="text-xs text-zinc-500">Take it back with --undo. Keep some on with --keep "Gmail,Vercel".</p>
          </>
        )}
        <p className="text-xs text-zinc-500">The newest chat started with {data.newestFirst.toLocaleString("en-US")} tokens.</p>
      </div>
    </div>
  );
}

const card = "rounded-2xl border border-zinc-800 bg-sheet p-4 space-y-3";

function SavingsPanel({ repoPath }: { repoPath: string }) {
  const [days, setDays] = useState(7);
  const [data, setData] = useState<Savings | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const latest = useRef(0);

  const load = useCallback(async () => {
    const req = ++latest.current;
    setLoading(true);
    try {
      const q = new URLSearchParams({ days: String(days), ...(repoPath ? { repoPath } : {}) });
      const res = await fetch(`${API_BASE_URL}/api/savings?${q}`, { cache: "no-store" });
      const body = (await res.json()) as Savings & { error?: string };
      if (req !== latest.current) return;
      setData(res.ok ? body : null);
      setError(res.ok ? null : body.error ?? res.statusText);
    } catch {
      if (req !== latest.current) return;
      setData(null);
      setError("The local server is not running.");
    } finally {
      if (req === latest.current) setLoading(false);
    }
  }, [days, repoPath]);

  useEffect(() => void load(), [load]);

  const before = data ? sum(data.savings, "before") : 0;
  const removed = data ? before - sum(data.savings, "after") : 0;
  const missed = data ? sum(data.missed, "before") - sum(data.missed, "after") : 0;

  return (
    <section className="mx-auto w-full max-w-[1440px] px-3 sm:px-[clamp(20px,4vw,56px)] pt-6 space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div className="min-w-0">
          <div className="flex items-center gap-2">
            <Coins className="w-5 h-5 text-ink-2" />
            <h2 className="text-xl font-semibold tracking-tight text-zinc-100">Tokens and cost</h2>
          </div>
          <p className="mt-1 truncate text-sm text-zinc-400">{data?.repoPath ?? "From Claude Code's own logs on this computer."}</p>
        </div>
        <div className="flex items-center gap-2">
          <div role="group" aria-label="Period" className="inline-flex rounded-xl border border-zinc-800 bg-zinc-900/60 p-0.5">
            {PERIODS.map((d) => (
              <button
                key={d}
                type="button"
                aria-pressed={days === d}
                onClick={() => setDays(d)}
                className={`rounded-lg px-3 py-1.5 text-xs font-medium cursor-pointer ${days === d ? "bg-zinc-800 text-zinc-100" : "text-zinc-400 hover:text-zinc-200"}`}
              >
                {d === 1 ? "24 hours" : `${d} days`}
              </button>
            ))}
          </div>
          <button type="button" onClick={() => void load()} aria-label="Reload savings" className="rounded-lg border border-zinc-800 p-2 text-zinc-400 hover:text-zinc-100 cursor-pointer">
            {loading ? <Loader2 className="w-4 h-4 animate-spin" /> : <RefreshCw className="w-4 h-4" />}
          </button>
        </div>
      </div>

      {error && (
        <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 p-3 text-sm text-amber-100">
          {error} In your project folder, run <code className="text-zinc-100">node &lt;ctxbuddy&gt;/packages/mcp-server/dist/cli.js dashboard</code>.
        </div>
      )}

      {data && (
        <>
          <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
            <Tile label="Cost at API list prices" value={usd(data.total.cost)} note={`${plural(data.sessions.length, "chat")}, ${plural(data.total.requests, "request")}`} />
            <Tile label="Of which helper agents" value={usd(data.helpers.cost)} note={plural(data.helpers.requests, "request")} />
            <Tile label="Output tokens removed" value={compact(removed)} note={before ? `${Math.round((removed / before) * 100)}% less, ${plural(sum(data.savings, "runs"), "output")}` : "nothing shortened yet"} />
            <Tile label="Could still be removed" value={compact(missed)} note={missed ? `${plural(sum(data.missed, "runs"), "output")} not shortened` : "no output was missed"} />
          </div>

          {data.recent && <RecentTiles recent={data.recent} />}

          <AuditPanel repoPath={repoPath} />

          {data.sessions.length > 0 ? (
            <div className={card}>
              <h3 className="text-sm font-semibold text-zinc-200">Cost by chat</h3>
              <CostByChat sessions={data.sessions} />
              <p className="break-words text-xs text-zinc-500">
                API list prices of {data.pricesAsOf}; a Claude plan is billed differently. Your own prices: {data.pricesFile}
              </p>
            </div>
          ) : (
            <div className={`${card} text-sm text-zinc-400`}>No Claude Code chats in this folder in this period.</div>
          )}

          <div className="grid gap-3 lg:grid-cols-3">
            <div className={card}>
              <h3 className="text-sm font-semibold text-zinc-200">Shortened</h3>
              {data.savings.length ? <SavingTable rows={data.savings} /> : <p className="text-sm text-zinc-500">Nothing yet. Runs after `setup` appear here.</p>}
            </div>
            <div className={card}>
              <h3 className="flex items-center gap-1.5 text-sm font-semibold text-zinc-200">
                {data.missed.length ? <AlertTriangle className="w-4 h-4 text-amber-400" /> : <CheckCircle2 className="w-4 h-4 text-emerald-400" />}
                Not shortened
              </h3>
              {data.missed.length ? <SavingTable rows={data.missed} /> : <p className="text-sm text-zinc-500">Every output that could be shortened was.</p>}
            </div>
            <div className={card}>
              <h3 className="text-sm font-semibold text-zinc-200">Largest results read in full</h3>
              {data.large.length ? (
                <table className="w-full text-sm">
                  <tbody className="tabular-nums text-zinc-300">
                    {data.large.map((l) => (
                      <tr key={l.what} className="border-t border-zinc-800/70 first:border-0">
                        <td className="max-w-0 w-full truncate py-1.5 pr-2" title={l.what}>{l.what}</td>
                        <td className="whitespace-nowrap py-1.5 text-right text-zinc-500">×{l.count}</td>
                        <td className="whitespace-nowrap py-1.5 pl-3 text-right">{compact(l.tokens)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              ) : (
                <p className="text-sm text-zinc-500">None.</p>
              )}
            </div>
          </div>
        </>
      )}
    </section>
  );
}

/** One project: what the AI work cost, and how fast the app is. */
export function ProjectView({ repoPath, backendOnline }: { repoPath: string; backendOnline: boolean }) {
  return (
    <div className="flex-1 bg-ground">
      <SavingsPanel repoPath={repoPath} />
      <PerformanceView repoPath={repoPath} backendOnline={backendOnline} localOnly />
    </div>
  );
}
