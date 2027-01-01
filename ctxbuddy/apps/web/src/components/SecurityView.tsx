import { useCallback, useEffect, useRef, useState, type ReactNode } from "react";
import { ChevronRight, Loader2, RefreshCw } from "lucide-react";
import { API_BASE_URL } from "../api";

type Result = "HOLE PROVEN" | "POSSIBLE" | "SAFE" | "NOT CHECKED" | "DOESN'T APPLY";
type Severity = "high" | "medium" | "low";

interface Finding {
  id: string;
  check: string;
  asvs: string;
  page: string;
  file?: string;
  line?: number;
  result: Result;
  reason: string;
  severity?: Severity;
  cause: string;
  proof?: { as: string; request: string; status: number; answer: string; rightUser?: string };
}
interface Fix {
  ref: string;
  cause: string;
  verdict: "CLOSED" | "STILL OPEN" | "BROKE SOMETHING" | "NOT PROVEN";
  reasons: string[];
  tests: string;
  notes: string[];
  createdAt: string;
  commit: string;
}
interface When {
  createdAt: string;
  commit: string;
}
/** GET /api/security: what SafeBuddy saved. This page only shows it; checks run in Claude or a terminal. */
interface Overview {
  repoPath: string;
  command: string;
  configured: boolean;
  openCommit: string | null;
  attacked: (When & { pages: number }) | null;
  read: When | null;
  findings: Finding[];
  unclear: string[];
  notCovered: string[];
  notes: string[];
  holes: { id: string; state: "open" | "closed" | "accepted"; firstSeen: string; cameBack: number; acceptedBecause?: string }[];
  fixes: Fix[];
  names: Record<string, { topic: string; hole: string }>;
}

const TABS = ["holes", "possible", "unchecked", "passed", "fixes"] as const;
type Tab = (typeof TABS)[number];
const TAB_NAMES: Record<Tab, string> = { holes: "Holes", possible: "Possible", unchecked: "Not checked", passed: "Passed", fixes: "Fixes" };

const RANK: Record<Severity, number> = { high: 0, medium: 1, low: 2 };
const severityOf = (f: Finding): Severity => f.severity ?? "high";
const SEVERITIES: [Severity, string, string][] = [
  ["high", "High risk", "text-rose-400"],
  ["medium", "Medium risk", "text-amber-400"],
  ["low", "Low risk", "text-ink"],
];
const VERDICT: Record<Fix["verdict"], { text: string; style: string }> = {
  CLOSED: { text: "Closed", style: "text-emerald-400" },
  "STILL OPEN": { text: "Still open", style: "text-rose-400" },
  "BROKE SOMETHING": { text: "Broke something", style: "text-rose-400" },
  "NOT PROVEN": { text: "Not proven", style: "text-amber-400" },
};

const plural = (count: number, what: string) => `${count} ${what}${count === 1 ? "" : "s"}`;
const day = (iso: string) => new Date(iso).toLocaleString([], { dateStyle: "medium", timeStyle: "short" });
const capital = (s: string) => s.charAt(0).toUpperCase() + s.slice(1);
const kindOf = (cause: string) => cause.slice(0, cause.indexOf(":"));
/** `routes/orders.js` of `owner-only:routes/orders.js`; causes in the whole app have no place. */
const placeOf = (cause: string) => cause.slice(cause.indexOf(":") + 1).replace(/^(?:app|all)$/, "");

/** SafeBuddy writes names in `backticks`. */
const Words = ({ text }: { text: string }) => <>{text.split("`").map((part, i) => (i % 2 ? <code key={i}>{part}</code> : part))}</>;

function groups<T>(items: T[], key: (item: T) => string): [string, T[]][] {
  const by = new Map<string, T[]>();
  for (const item of items) by.set(key(item), [...(by.get(key(item)) ?? []), item]);
  return [...by];
}

function Copy({ text, label }: { text: string; label: string }) {
  const [state, setState] = useState<"idle" | "copied" | "failed">("idle");
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(text);
      setState("copied");
    } catch {
      setState("failed");
    }
    window.setTimeout(() => setState("idle"), 2500);
  };
  return (
    <div className="flex items-stretch overflow-hidden rounded-lg border border-line bg-well">
      <code className="min-w-0 flex-1 overflow-x-auto whitespace-pre-wrap break-words px-3 py-2.5 text-[0.8125rem] text-ink">{text}</code>
      <button
        type="button"
        onClick={() => void copy()}
        aria-label={`Copy: ${label}`}
        className="min-h-11 shrink-0 cursor-pointer border-l border-line bg-sheet px-4 text-sm font-semibold text-ink hover:bg-well"
      >
        <span aria-live="polite">{state === "copied" ? "Copied" : state === "failed" ? "Select it" : "Copy"}</span>
      </button>
    </div>
  );
}

/** A row that opens. The browser's own element, so it works with the keyboard and with search in the page. */
function Row({ title, aside, children, open }: { title: ReactNode; aside?: ReactNode; children: ReactNode; open?: boolean }) {
  return (
    <details open={open} className="group border-t border-line first:border-t-0">
      <summary className="flex min-h-14 cursor-pointer list-none items-center gap-3 px-4 py-3 hover:bg-well sm:px-5 [&::-webkit-details-marker]:hidden">
        <ChevronRight aria-hidden className="h-4 w-4 shrink-0 text-ink-2 transition-transform duration-150 ease-out group-open:rotate-90" />
        <div className="flex min-w-0 flex-1 flex-wrap items-baseline justify-between gap-x-6 gap-y-1">
          <div className="min-w-0">{title}</div>
          {aside && <div className="text-sm text-ink-2">{aside}</div>}
        </div>
      </summary>
      <div className="space-y-4 px-4 pb-5 pl-11 sm:pl-12 sm:pr-5">{children}</div>
    </details>
  );
}

/** Findings about one page have the method in front: `GET /orders`. */
const isPage = (f: Finding) => /^[A-Z]+ \//.test(f.page);
const list = "overflow-hidden rounded-lg border border-line bg-sheet";

function Proof({ proof }: { proof: NonNullable<Finding["proof"]> }) {
  return (
    <div className="space-y-2">
      <p className="text-sm text-ink-2">
        {capital(proof.as)} sent <code className="break-all text-ink">{proof.request}</code> and got status {proof.status}
        {proof.answer ? ":" : "."}
      </p>
      {proof.answer && <pre className="max-h-56 overflow-auto whitespace-pre-wrap break-words rounded-lg bg-well p-3 text-[0.8125rem] leading-relaxed text-ink">{proof.answer}</pre>}
      {proof.rightUser && <p className="text-sm text-ink-2">To compare: {proof.rightUser}.</p>}
    </div>
  );
}

function Place({ f }: { f: Finding }) {
  return (
    <>
      <code className="break-all font-semibold text-ink">{f.page}</code>
      {f.file && !f.page.startsWith(f.file) && (
        <code className="ml-2 break-all text-[0.8125rem] text-ink-2">
          {f.file}
          {f.line ? `:${f.line}` : ""}
        </code>
      )}
    </>
  );
}

function Holes({ data, findings }: { data: Overview; findings: Finding[] }) {
  const past = new Map(data.holes.map((h) => [h.id, h]));
  const causes = groups(findings, (f) => f.cause)
    .map(([cause, found]) => {
      const holes = [...found].sort((a, b) => RANK[severityOf(a)] - RANK[severityOf(b)]);
      const back = holes.some((h) => (past.get(h.id)?.cameBack ?? 0) > 0);
      // What closed a hole that came back later says nothing about it now.
      const fix = data.fixes.find((x) => x.cause === cause && !(back && x.createdAt < (data.attacked?.createdAt ?? "")));
      return { cause, holes, severity: severityOf(holes[0]), accepted: holes.every((h) => past.get(h.id)?.state === "accepted"), fix, back };
    })
    .sort((a, b) => b.holes.length - a.holes.length);

  if (causes.length === 0) {
    return (
      <div className={`${list} max-w-3xl space-y-1 p-5`}>
        <p className="font-semibold">No hole was proven in this check.</p>
        <p className="text-ink-2">That covers only what was attacked. It does not mean that the app is safe, so look at what was not checked too.</p>
      </div>
    );
  }
  const table = (rows: typeof causes) => (
    <div className={list}>
      {rows.map(({ cause, holes, accepted, fix, back }) => (
          <Row
            key={cause}
            title={
              <span className="flex flex-wrap items-baseline gap-x-3 gap-y-0.5">
                <span className="font-semibold">{data.names[kindOf(cause)]?.hole ?? cause}</span>
                {placeOf(cause) && <code className="break-all text-[0.8125rem] text-ink-2">{placeOf(cause)}</code>}
              </span>
            }
            aside={
              <>
                {back && !accepted && <span className="mr-3 font-semibold text-rose-400">Came back after it was closed</span>}
                {!accepted && fix ? (
                  <span className={`font-semibold ${VERDICT[fix.verdict].style}`}>{fix.verdict === "CLOSED" ? "Fix proven, not merged" : `Last fix: ${VERDICT[fix.verdict].text.toLowerCase()}`}</span>
                ) : (
                  plural(holes.length, isPage(holes[0]) ? "page" : "place")
                )}
              </>
            }
          >
            <ul className="space-y-5">
              {holes.map((h) => {
                const known = past.get(h.id);
                return (
                  <li key={h.id} className="space-y-2">
                    <p>
                      <Place f={h} />
                    </p>
                    <p className="max-w-[75ch]">
                      <Words text={`${capital(h.reason)}.`} />
                    </p>
                    {known?.state === "accepted" && <p className="text-ink-2">Accepted, because: {known.acceptedBecause}</p>}
                    {h.proof && <Proof proof={h.proof} />}
                    <p className="text-[0.8125rem] text-ink-2">
                      Hole {h.id}, ASVS {h.asvs}
                      {known ? `, first seen ${day(known.firstSeen)}` : ""}
                    </p>
                  </li>
                );
              })}
            </ul>
            {!accepted && (
              <div className="max-w-3xl space-y-2 border-t border-line pt-4">
                {fix?.verdict === "CLOSED" ? (
                  <p>
                    The fix on <code>{fix.ref}</code> is proven. Merge it, then check again.
                  </p>
                ) : (
                  <>
                    <p className="text-ink-2">Say this to Claude in the project's folder. It fixes the hole on a new branch, and SafeBuddy repeats the attack.</p>
                    <Copy label="the request for Claude" text={`Use SafeBuddy to fix ${cause} and prove the fix.`} />
                  </>
                )}
              </div>
            )}
          </Row>
      ))}
    </div>
  );
  const accepted = causes.filter((c) => c.accepted);
  return (
    <div className="space-y-7">
      {SEVERITIES.map(([severity, name, style]) => {
        const mine = causes.filter((c) => c.severity === severity && !c.accepted);
        return (
          mine.length > 0 && (
            <section key={severity} className="space-y-2.5">
              <h2 className={`font-semibold ${style}`}>{name}</h2>
              {table(mine)}
            </section>
          )
        );
      })}
      {accepted.length > 0 && (
        <section className="space-y-2.5">
          <h2 className="font-semibold">Still open, accepted by a person</h2>
          {table(accepted)}
        </section>
      )}
    </div>
  );
}

function Possible({ data, findings }: { data: Overview; findings: Finding[] }) {
  const accepted = new Map(data.holes.filter((h) => h.state === "accepted").map((h) => [h.id, h.acceptedBecause]));
  if (findings.length === 0) return <p className="text-ink-2">Nothing is waiting for a decision.</p>;
  return (
    <div className="space-y-3">
      <p className="max-w-[75ch] text-ink-2">Code cannot say whether these are wrong. Have them fixed, or accept them in your own terminal.</p>
      <div className={list}>
        {findings.map((f) => (
          <Row key={f.id} title={<Place f={f} />} aside={accepted.has(f.id) ? "Accepted by a person" : (data.names[f.check]?.topic ?? f.check)}>
            <p className="max-w-[75ch]">
              <Words text={`${capital(f.reason)}.`} />
            </p>
            {f.proof && <Proof proof={f.proof} />}
            {accepted.has(f.id) ? (
              <p className="text-ink-2">Accepted, because: {accepted.get(f.id)}</p>
            ) : (
              <Copy label="the command to accept this" text={`${data.command} accept ${f.id} --because "your reason" "${data.repoPath}"`} />
            )}
          </Row>
        ))}
      </div>
    </div>
  );
}

function Places({ findings, names }: { findings: Finding[]; names: Overview["names"] }) {
  return (
    <ul className="space-y-1.5 text-[0.9375rem]">
      {findings.map((f) => (
        <li key={f.id}>
          <code className="break-all">{f.page}</code> <span className="text-ink-2">{names[f.check]?.topic ?? f.check}</span>
        </li>
      ))}
    </ul>
  );
}

function Unchecked({ data, findings }: { data: Overview; findings: Finding[] }) {
  const reasons = groups(findings, (f) => f.reason).sort((a, b) => b[1].length - a[1].length);
  return (
    <div className="space-y-6">
      {reasons.length > 0 && (
        <div className={list}>
          {reasons.map(([reason, items]) => (
            <Row key={reason} title={<span className="block max-w-[75ch]">{items.length === 1 ? <Place f={items[0]} /> : <Words text={capital(reason)} />}</span>} aside={plural(items.length, "check")}>
              {items.length === 1 ? (
                <p className="max-w-[75ch]">
                  <Words text={`${capital(reason)}.`} />
                </p>
              ) : (
                <Places findings={items} names={data.names} />
              )}
            </Row>
          ))}
        </div>
      )}
      {data.unclear.length > 0 && (
        <section className={`${list} space-y-3 p-5`}>
          <h3 className="font-semibold">Who may use these pages?</h3>
          <p className="max-w-[75ch] text-ink-2">
            The code does not say it, so SafeBuddy cannot prove a hole there. Write it under <code>access</code> in <code>safebuddy.yml</code>.
          </p>
          <ul className="grid gap-x-8 gap-y-1.5 text-[0.9375rem] sm:grid-cols-2">
            {data.unclear.map((page) => (
              <li key={page}>
                <code className="break-all">{page}</code>
              </li>
            ))}
          </ul>
        </section>
      )}
      <section className={`${list} space-y-3 p-5`}>
        <h3 className="font-semibold">SafeBuddy cannot check this yet</h3>
        <ul className="max-w-[75ch] list-disc space-y-1.5 pl-5 text-ink-2">
          {data.notCovered.map((n) => (
            <li key={n}>
              <Words text={capital(n)} />
            </li>
          ))}
        </ul>
      </section>
    </div>
  );
}

function Passed({ data, findings, without }: { data: Overview; findings: Finding[]; without: Finding[] }) {
  const rows: [string, Finding[]][] = groups(findings, (f) => data.names[f.check]?.topic ?? f.check);
  if (without.length > 0) rows.push(["Doesn't apply", without]);
  if (rows.length === 0) return <p className="text-ink-2">Nothing yet.</p>;
  return (
    <div className={list}>
      {rows.map(([topic, items]) => (
        <Row key={topic} title={<span className="font-semibold">{topic}</span>} aside={plural(items.length, "check")}>
          <table className="w-full text-[0.9375rem]">
            <caption className="sr-only">{topic}: results</caption>
            <tbody>
              {items.map((f) => (
                <tr key={f.id} className="border-t border-line align-top first:border-t-0 max-sm:block max-sm:py-2">
                  <th scope="row" className="py-2 pr-6 text-left font-normal max-sm:block max-sm:py-0 sm:w-2/5">
                    <code className="break-all">{f.page}</code>
                  </th>
                  <td className="py-2 text-ink-2 max-sm:block max-sm:py-0">{f.result === "SAFE" ? "" : `${data.names[f.check]?.topic ?? f.check}: `}
                    {f.result === "SAFE" ? capital(f.reason) : f.reason}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </Row>
      ))}
    </div>
  );
}

function Fixes({ data }: { data: Overview }) {
  if (data.fixes.length === 0) return <p className="max-w-[75ch] text-ink-2">No fix was tested yet. When Claude fixes a hole, SafeBuddy repeats the attack on the old and the new version, and the result appears here.</p>;
  return (
    <div className={list}>
      {data.fixes.map((f) => (
        <Row
          key={f.createdAt + f.ref}
          title={
            <span className="flex flex-wrap items-baseline gap-x-3 gap-y-1">
              <span className={`w-36 font-semibold ${VERDICT[f.verdict].style}`}>{VERDICT[f.verdict].text}</span>
              <span>{data.names[kindOf(f.cause)]?.hole ?? f.cause}</span>
            </span>
          }
          aside={<code className="break-all">{f.ref}</code>}
        >
          <ul className="max-w-[75ch] list-disc space-y-1.5 pl-5">
            {f.reasons.map((r) => (
              <li key={r}>{capital(r)}</li>
            ))}
          </ul>
          {f.notes.map((note) => (
            <p key={note} className="max-w-[75ch] whitespace-pre-wrap text-ink-2">
              {note}
            </p>
          ))}
          <p className="text-[0.9375rem] text-ink-2">
            Project tests: {f.tests}. Tested {day(f.createdAt)}, version <code>{f.commit.slice(0, 7)}</code>, cause <code className="break-all">{f.cause}</code>.
          </p>
        </Row>
      ))}
    </div>
  );
}

function Start({ data }: { data: Overview }) {
  const step = "space-y-2";
  return (
    <ol className="max-w-3xl space-y-7">
      <li className={step}>
        <h3 className="font-semibold">Look for keys and old libraries</h3>
        <p className="text-ink-2">This only reads the code. It starts nothing and needs no settings.</p>
        <Copy label="the command for keys and libraries" text={`${data.command} code "${data.repoPath}"`} />
      </li>
      {!data.configured && (
        <li className={step}>
          <h3 className="font-semibold">Add safebuddy.yml</h3>
          <p className="text-ink-2">To attack a copy of the app, SafeBuddy needs test users and a test database. Claude can write the file from your code.</p>
          <Copy label="the request for Claude" text="Write a safebuddy.yml for this project, with test users and a test database. The format is in docs/SAFEBUDDY.md of CTXbuddy." />
        </li>
      )}
      <li className={step}>
        <h3 className="font-semibold">Allow the attacks</h3>
        <p className="text-ink-2">Only you can do this, in your own terminal. It shows what will run and asks for your yes.</p>
        <Copy label="the command to allow attacks" text={`${data.command} approve "${data.repoPath}"`} />
      </li>
      <li className={step}>
        <h3 className="font-semibold">Ask Claude</h3>
        <Copy label="the request for Claude" text="Use SafeBuddy on this project." />
      </li>
    </ol>
  );
}

export function SecurityView({ repoPath }: { repoPath: string }) {
  const [data, setData] = useState<Overview | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [tab, setTab] = useState<Tab>("holes");
  const latest = useRef(0);

  const load = useCallback(async () => {
    const req = ++latest.current;
    setLoading(true);
    try {
      const res = await fetch(`${API_BASE_URL}/api/security${repoPath ? `?${new URLSearchParams({ repoPath })}` : ""}`, { cache: "no-store" });
      const body = (await res.json()) as Overview & { error?: string };
      if (req !== latest.current) return;
      setData(res.ok ? body : null);
      setError(res.ok ? null : (body.error ?? res.statusText));
    } catch {
      if (req !== latest.current) return;
      setData(null);
      setError("The local server is not running.");
    } finally {
      if (req === latest.current) setLoading(false);
    }
  }, [repoPath]);

  useEffect(() => {
    void load();
    // A check runs in Claude or a terminal; its result is here when the person comes back.
    const onFocus = () => void load();
    window.addEventListener("focus", onFocus);
    return () => window.removeEventListener("focus", onFocus);
  }, [load]);

  const accepted = new Set(data?.holes.filter((h) => h.state === "accepted").map((h) => h.id));
  const by = (result: Result) => data?.findings.filter((f) => f.result === result) ?? [];
  const holes = by("HOLE PROVEN");
  const shown: Record<Tab, Finding[]> = { holes, possible: by("POSSIBLE"), unchecked: by("NOT CHECKED"), passed: by("SAFE"), fixes: [] };
  const count = (t: Tab) => (t === "fixes" ? (data?.fixes.length ?? 0) : shown[t].filter((f) => t === "passed" || t === "unchecked" || !accepted.has(f.id)).length);
  const last = data?.read ?? data?.attacked;
  const older = data?.attacked && data.openCommit && data.attacked.commit !== data.openCommit;

  return (
    <main className="mx-auto w-full max-w-[1440px] flex-1 space-y-6 px-3 pb-16 pt-6 sm:px-[clamp(20px,4vw,56px)]">
      <div className="flex items-start justify-between gap-4">
        <div className="min-w-0 space-y-1">
          <h1 className="ctx-title">SafeBuddy</h1>
          <p className="break-words text-ink-2">{data ? data.repoPath : "Attacks a copy of your app on this computer, and proves each fix."}</p>
          {data?.attacked && (
            <p className="text-ink-2">
              Last attacked {day(data.attacked.createdAt)}, version <code>{data.attacked.commit.slice(0, 7)}</code>, {plural(data.attacked.pages, "page")}.
              {data.read && ` Keys and libraries were looked at again ${day(data.read.createdAt)}.`}
            </p>
          )}
        </div>
        <button type="button" onClick={() => void load()} aria-label="Load the results again" className="ctx-button-quiet min-w-11 shrink-0 justify-center !px-3">
          {loading ? <Loader2 className="h-4 w-4 animate-spin" /> : <RefreshCw className="h-4 w-4" />}
        </button>
      </div>

      {error && (
        <div role="alert" className="max-w-3xl space-y-3 rounded-lg border border-amber-500 bg-sheet p-5">
          <p className="font-semibold">{error}</p>
          <p className="text-ink-2">These results stay on your computer, so this page needs CTXbuddy's own server. In the ctxbuddy folder, run:</p>
          <Copy label="the command for the dashboard" text={'node packages/mcp-server/dist/cli.js dashboard "C:\\path\\to\\your-project"'} />
        </div>
      )}

      {data && !last && <Start data={data} />}

      {data && last && (
        <>
          {older && (
            <p className="max-w-[90ch] rounded-lg border border-amber-500 bg-sheet px-4 py-3">
              The project is now at version <code>{data.openCommit!.slice(0, 7)}</code>, so these results are of an older one. Ask Claude to use SafeBuddy again.
            </p>
          )}
          {!data.attacked && (
            <p className="max-w-[90ch] rounded-lg border border-amber-500 bg-sheet px-4 py-3">Only the code was looked at, for keys and old libraries. The app itself was never attacked.</p>
          )}
          <div role="tablist" aria-label="Results" className="flex flex-wrap gap-2">
            {TABS.map((t) => (
              <button
                key={t}
                type="button"
                role="tab"
                id={`tab-${t}`}
                aria-selected={tab === t}
                aria-controls="security-results"
                onClick={() => setTab(t)}
                className={`flex min-h-11 cursor-pointer items-baseline gap-2 rounded-lg border px-4 py-2 ${tab === t ? "border-ink bg-ink text-zinc-950" : "border-line bg-sheet text-ink hover:border-ink"}`}
              >
                <span className="font-semibold tabular-nums">{count(t)}</span>
                {TAB_NAMES[t]}
              </button>
            ))}
          </div>
          <div role="tabpanel" id="security-results" aria-labelledby={`tab-${tab}`}>
            {tab === "holes" && <Holes data={data} findings={holes} />}
            {tab === "possible" && <Possible data={data} findings={shown.possible} />}
            {tab === "unchecked" && <Unchecked data={data} findings={shown.unchecked} />}
            {tab === "passed" && <Passed data={data} findings={shown.passed} without={by("DOESN'T APPLY")} />}
            {tab === "fixes" && <Fixes data={data} />}
          </div>
          {data.notes.length > 0 && (
            <ul className="max-w-[90ch] space-y-1 text-[0.9375rem] text-ink-2">
              {data.notes.map((note) => (
                <li key={note}>
                  <Words text={note} />
                </li>
              ))}
            </ul>
          )}
        </>
      )}
    </main>
  );
}
