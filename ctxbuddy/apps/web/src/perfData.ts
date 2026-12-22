/**
 * Performance mode data: evidence packets (contract v1, see packages/contract). Three sources:
 *  - local: the router server reads <repo>/.perf/evidence (GET /api/perf/evidence)
 *  - cloud: the nightly run commits packets to the `perf-results` branch; read from raw GitHub,
 *           so the Vercel dashboard works while the laptop is off
 *  - demo:  built-in examples, clearly labelled
 * The web app keeps its own light copy of the packet type to stay free of zod; the router and
 * the nightly job validate packets against the real schema before they get here.
 */
import { API_BASE_URL } from "./api";

export type Verdict = "PROVEN" | "IMPROVED" | "NO REAL CHANGE" | "WORSE" | "BROKE SOMETHING" | "NOT COMPARED";

export interface PerfLevel {
  users?: number;
  ratePerSecond?: number;
  requests?: number;
  p50Ms?: number;
  p95Ms?: number;
  p99Ms?: number;
  errors?: number;
  errorsByClass?: Record<string, number>;
}

export interface PerfPacket {
  schemaVersion: "1";
  kind: "diagnosis" | "proof";
  runId: string;
  createdAt: string;
  producer?: string;
  repo?: { name?: string; commit?: string; branch?: string };
  endpoint: { method: string; path: string };
  targetP95Ms?: number;
  levels?: PerfLevel[];
  traceSteps?: { name: string; count?: number; totalMs?: number }[];
  suspectedCause?: { rule?: string; text?: string; confirmedByExperiment?: boolean };
  relatedSymbols?: { file?: string; symbol: string }[];
  correctness?: {
    same?: boolean;
    summary?: string;
    sampleCount?: number;
    missingFields?: string[];
    newFields?: string[];
    rowCountChanged?: string[];
    orderChanged?: string[];
    valuesChanged?: string[];
  };
  tests?: { before?: string; after?: string };
  verdict?: {
    result: Verdict;
    ref?: string;
    comparedAtUsers?: number;
    beforeP95Ms?: number;
    afterP95Ms?: number;
    broke?: string[];
    summary?: string;
    lines?: string[];
  };
}

export type PerfSource = "local" | "cloud" | "demo";

export interface PerfLoadResult {
  source: PerfSource;
  packets: PerfPacket[];
  note?: string;
}

export const PERF_RESULTS_URL: string = (
  (import.meta.env.VITE_PERF_RESULTS_URL as string | undefined) ||
  "https://raw.githubusercontent.com/mukeshs464/CTXbuddy/perf-results"
).replace(/\/+$/, "");

function isPacket(v: unknown): v is PerfPacket {
  const p = v as PerfPacket;
  return (
    !!p && p.schemaVersion === "1" && (p.kind === "diagnosis" || p.kind === "proof") &&
    typeof p.runId === "string" && typeof p.createdAt === "string" &&
    typeof p.endpoint?.method === "string" && typeof p.endpoint?.path === "string"
  );
}

async function getJson(url: string, timeoutMs = 10000): Promise<unknown> {
  const c = new AbortController();
  const t = window.setTimeout(() => c.abort(), timeoutMs);
  try {
    const r = await fetch(url, { signal: c.signal, cache: "no-store" });
    if (!r.ok) throw new Error(`${r.status} ${r.statusText}`);
    return await r.json();
  } finally {
    window.clearTimeout(t);
  }
}

export async function loadLocal(repoPath?: string): Promise<PerfLoadResult> {
  const q = repoPath ? `?repoPath=${encodeURIComponent(repoPath)}` : "";
  const body = (await getJson(`${API_BASE_URL}/api/perf/evidence${q}`)) as { packets?: unknown[]; skipped?: unknown[] };
  const packets = (body.packets ?? []).filter(isPacket);
  const skipped = body.skipped?.length ?? 0;
  return { source: "local", packets, note: skipped ? `${skipped} file(s) failed validation and are not shown` : undefined };
}

/** perf-results branch layout: index.json = { "packets": ["evidence/<file>.json", ...] } (newest last or any order). */
export async function loadCloud(baseUrl = PERF_RESULTS_URL): Promise<PerfLoadResult> {
  const index = (await getJson(`${baseUrl}/index.json`)) as { packets?: unknown };
  const files = Array.isArray(index.packets) ? index.packets.filter((f): f is string => typeof f === "string") : [];
  const safe = files.filter((f) => /^[A-Za-z0-9._\/-]+\.json$/.test(f) && !f.includes("..")).slice(-200);
  const results = await Promise.allSettled(safe.map((f) => getJson(`${baseUrl}/${f}`)));
  const packets = results.flatMap((r) => (r.status === "fulfilled" && isPacket(r.value) ? [r.value] : []));
  const failed = results.length - packets.length;
  return { source: "cloud", packets: sortNewest(packets), note: failed ? `${failed} packet(s) could not be read` : undefined };
}

export function sortNewest(ps: PerfPacket[]): PerfPacket[] {
  return [...ps].sort((a, b) => b.createdAt.localeCompare(a.createdAt));
}

// ---------- derived views ----------

export const pageOf = (p: PerfPacket) => `${p.endpoint.method} ${p.endpoint.path}`;

export function worstP95(p: PerfPacket): number | undefined {
  const xs = (p.levels ?? []).map((l) => l.p95Ms).filter((x): x is number => typeof x === "number");
  return xs.length ? Math.max(...xs) : undefined;
}

export type Severity = "over" | "near" | "ok" | "unknown";

export function severity(p: PerfPacket): Severity {
  const w = worstP95(p);
  if (w === undefined || p.targetP95Ms === undefined) return "unknown";
  if (w > p.targetP95Ms) return "over";
  if (w > p.targetP95Ms * 0.8) return "near";
  return "ok";
}

export interface EndpointRow {
  page: string;
  diagnosis?: PerfPacket;
  proof?: PerfPacket;
}

/** One row per endpoint with its newest diagnosis and newest proof. Packets must be newest first. */
export function endpointRows(packets: PerfPacket[]): EndpointRow[] {
  const rows = new Map<string, EndpointRow>();
  for (const p of packets) {
    const k = pageOf(p);
    const row = rows.get(k) ?? { page: k };
    if (p.kind === "diagnosis" && !row.diagnosis) row.diagnosis = p;
    if (p.kind === "proof" && !row.proof) row.proof = p;
    rows.set(k, row);
  }
  const rank: Record<Severity, number> = { over: 0, near: 1, unknown: 2, ok: 3 };
  return [...rows.values()].sort((a, b) => {
    const sa = a.diagnosis ? rank[severity(a.diagnosis)] : 2;
    const sb = b.diagnosis ? rank[severity(b.diagnosis)] : 2;
    return sa - sb || a.page.localeCompare(b.page);
  });
}

/** Share of requests that failed across all levels, or undefined when unknown. */
export function failureShare(p: PerfPacket): number | undefined {
  let req = 0;
  let err = 0;
  for (const l of p.levels ?? []) {
    req += l.requests ?? 0;
    err += l.errors ?? 0;
  }
  return req > 0 ? err / req : undefined;
}

/** What went wrong in the answers, as short lines (for BROKE SOMETHING). */
export function correctnessLines(p: PerfPacket): string[] {
  const c = p.correctness;
  if (!c) return [];
  const out: string[] = [];
  const add = (label: string, xs?: string[]) => {
    if (xs && xs.length) out.push(`${label}: ${xs.slice(0, 6).join(", ")}${xs.length > 6 ? ` (+${xs.length - 6})` : ""}`);
  };
  add("Row counts changed", c.rowCountChanged);
  add("Order changed", c.orderChanged);
  add("Values changed", c.valuesChanged);
  add("Fields missing", c.missingFields);
  add("New fields", c.newFields);
  return out;
}

// ---------- demo data ----------

/**
 * The two proofs below use the only numbers measured on DevBuddy's own demo app (PRODUCT_CONTEXT.md).
 * The BROKE SOMETHING card is an example of the verdict's shape and carries no latency numbers.
 */
export const DEMO_PACKETS: PerfPacket[] = [
  {
    schemaVersion: "1", kind: "proof", runId: "demo-proof-checkout", createdAt: "2026-12-10T02:10:00Z",
    producer: "demo", repo: { name: "quickcart-demo", branch: "fix/batch-query" },
    endpoint: { method: "POST", path: "/checkout" }, targetP95Ms: 500,
    correctness: { same: true, sampleCount: 3, summary: "Answers match the baseline (values, row counts, order)" },
    tests: { before: "4/4 passed", after: "4/4 passed" },
    verdict: {
      result: "PROVEN", ref: "fix/batch-query", comparedAtUsers: 100, beforeP95Ms: 1082, afterP95Ms: 142,
      lines: ["p95 at 100 users: 1,082 ms -> 142 ms", "Tests 4/4 before and after", "Answers unchanged"],
    },
  },
  {
    schemaVersion: "1", kind: "diagnosis", runId: "demo-diag", createdAt: "2026-12-10T02:00:00Z",
    producer: "demo", repo: { name: "quickcart-demo" }, endpoint: { method: "POST", path: "/checkout" }, targetP95Ms: 500,
    levels: [{ users: 100, p95Ms: 1082 }],
    traceSteps: [{ name: "CartItemRepository.findById", count: 50 }],
    suspectedCause: { rule: "N+1", text: "One query per cart line (findById x50)", confirmedByExperiment: true },
    relatedSymbols: [{ file: "src/main/java/demo/CheckoutService.java", symbol: "CheckoutService.checkout" }],
  },
  {
    schemaVersion: "1", kind: "proof", runId: "demo-proof-broke", createdAt: "2026-12-10T02:20:00Z",
    producer: "demo (example of the verdict, not a measurement)", repo: { name: "quickcart-demo", branch: "fix/eager-join-dup" },
    endpoint: { method: "GET", path: "/orders/{id}" },
    correctness: { same: false, sampleCount: 3, rowCountChanged: ["lines"], valuesChanged: ["total"] },
    tests: { before: "passed", after: "passed" },
    verdict: {
      result: "BROKE SOMETHING", ref: "fix/eager-join-dup", broke: ["answers differ from the baseline"],
      lines: ["Faster, but the JOIN FETCH duplicated order lines", "Not safe to merge"],
    },
  },
];
