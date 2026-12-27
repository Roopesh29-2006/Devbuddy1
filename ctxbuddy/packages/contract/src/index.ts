import { z } from "zod";

/**
 * Evidence packet v1: the contract between DevBuddy (Java, writes it) and CTX//COMPILE (reads it).
 * Keep in step with ../evidence-packet.v1.schema.json and DevBuddy's pinned copy in devbuddy/contract/.
 */
export const VERDICTS = ["PROVEN", "IMPROVED", "NO REAL CHANGE", "WORSE", "BROKE SOMETHING", "NOT COMPARED"] as const;
export type VerdictResult = (typeof VERDICTS)[number];

const level = z
  .object({
    users: z.number().int().optional(),
    ratePerSecond: z.number().optional(),
    requests: z.number().int().optional(),
    p50Ms: z.number().optional(),
    p95Ms: z.number().optional(),
    p99Ms: z.number().optional(),
    avgMs: z.number().optional(),
    errors: z.number().int().optional(),
    errorsByClass: z.record(z.string(), z.number().int()).optional(),
    runId: z.string().optional(),
  })
  .passthrough();

export const evidencePacketSchema = z
  .object({
    schemaVersion: z.literal("1"),
    kind: z.enum(["diagnosis", "proof"]),
    runId: z.string().min(1),
    createdAt: z.string().datetime({ offset: true }),
    producer: z.string().optional(),
    fullSpeed: z.string().optional(),
    repo: z.object({ name: z.string().optional(), commit: z.string().optional(), branch: z.string().optional() }).optional(),
    endpoint: z.object({ method: z.string(), path: z.string() }),
    targetP95Ms: z.number().optional(),
    loadProfile: z
      .object({ levels: z.array(z.number().int()).optional(), secondsPerLevel: z.number().int().optional() })
      .optional(),
    levels: z.array(level).optional(),
    traceSteps: z
      .array(z.object({ name: z.string(), count: z.number().int().optional(), totalMs: z.number().optional() }))
      .optional(),
    suspectedCause: z
      .object({ rule: z.string().optional(), text: z.string().optional(), confirmedByExperiment: z.boolean().optional() })
      .optional(),
    experiments: z
      .array(
        z.object({
          knob: z.string().optional(),
          value: z.union([z.string(), z.number()]).optional(),
          beforeP95Ms: z.number().optional(),
          afterP95Ms: z.number().optional(),
          result: z.string().optional(),
        })
      )
      .optional(),
    relatedSymbols: z.array(z.object({ file: z.string().optional(), symbol: z.string() })).optional(),
    correctness: z
      .object({
        baselineHash: z.string().optional(),
        sampleCount: z.number().int().optional(),
        same: z.boolean().optional(),
        summary: z.string().optional(),
        missingFields: z.array(z.string()).optional(),
        newFields: z.array(z.string()).optional(),
        rowCountChanged: z.array(z.string()).optional(),
        orderChanged: z.array(z.string()).optional(),
        valuesChanged: z.array(z.string()).optional(),
      })
      .optional(),
    tests: z.object({ before: z.string().optional(), after: z.string().optional() }).optional(),
    verdict: z
      .object({
        result: z.enum(VERDICTS),
        ref: z.string().optional(),
        comparedAtUsers: z.number().int().optional(),
        beforeP95Ms: z.number().optional(),
        afterP95Ms: z.number().optional(),
        broke: z.array(z.string()).optional(),
        summary: z.string().optional(),
        lines: z.array(z.string()).optional(),
      })
      .optional(),
    ai: z
      .object({
        model: z.string().optional(),
        tokensIn: z.number().int().optional(),
        tokensOut: z.number().int().optional(),
        costUsd: z.number().optional(),
      })
      .optional(),
  })
  .passthrough();

export type EvidencePacket = z.infer<typeof evidencePacketSchema>;

export type ParseResult = { ok: true; packet: EvidencePacket } | { ok: false; error: string };

/** "[3, 3, 3, 3, 3, 3, 3, 3, 1, 0]" as "[3 (8 times), 1, 0]": one number per row is unreadable for a long answer. */
function shortenRowCounts(text: string): string {
  return text.replace(/\[\d+(?:, \d+){7,}\]/g, (list) => {
    const runs: Array<{ value: string; times: number }> = [];
    for (const value of list.slice(1, -1).split(", ")) {
      const last = runs.at(-1);
      if (last?.value === value) last.times++;
      else runs.push({ value, times: 1 });
    }
    const shown = runs.slice(0, 8).map((r) => (r.times > 1 ? `${r.value} (${r.times} times)` : r.value));
    return `[${shown.join(", ")}${runs.length > 8 ? ", ..." : ""}]`;
  });
}

function shortenAll<T>(value: T): T {
  if (typeof value === "string") return shortenRowCounts(value) as T;
  if (Array.isArray(value)) return value.map(shortenAll) as T;
  if (value && typeof value === "object") {
    return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, shortenAll(v)])) as T;
  }
  return value;
}

/** Parses and validates one packet (a JSON string or an already-parsed object). */
export function parseEvidencePacket(input: string | unknown): ParseResult {
  let value: unknown = input;
  if (typeof input === "string") {
    try {
      value = JSON.parse(input);
    } catch (e) {
      return { ok: false, error: `not JSON: ${(e as Error).message}` };
    }
  }
  const r = evidencePacketSchema.safeParse(value);
  if (r.success) return { ok: true, packet: shortenAll(r.data) };
  return {
    ok: false,
    error: r.error.issues.map((i) => `${i.path.join(".") || "(root)"}: ${i.message}`).join("; "),
  };
}

/**
 * Names CTX should seed PageRank with: related symbols first, then trace step names
 * (e.g. "CartItemRepository.findById" -> "findById"), most repeated first.
 */
export function seedSymbols(p: EvidencePacket): string[] {
  const out: string[] = [];
  const add = (s: string | undefined) => {
    const t = s?.trim();
    if (t && !out.includes(t)) out.push(t);
  };
  for (const s of p.relatedSymbols ?? []) add(s.symbol);
  const steps = [...(p.traceSteps ?? [])].sort((a, b) => (b.count ?? 0) - (a.count ?? 0));
  for (const s of steps) {
    add(s.name);
    const last = s.name.split(/[.#:]/).pop();
    if (last && last !== s.name) add(last);
  }
  return out;
}

/** The task line CTX compiles for, built from a packet. */
export function taskFromPacket(p: EvidencePacket): string {
  const ep = `${p.endpoint.method} ${p.endpoint.path}`;
  const top = (p.levels ?? []).slice().sort((a, b) => load(b) - load(a))[0];
  const parts = [`Make ${ep} faster without changing its responses.`];
  if (top?.p95Ms !== undefined) {
    const at = top.users !== undefined ? `${top.users} users` : `${top.ratePerSecond} requests/s`;
    parts.push(`p95 is ${Math.round(top.p95Ms)} ms at ${at}`);
  }
  if (p.targetP95Ms !== undefined) parts.push(`target ${p.targetP95Ms} ms`);
  if (p.suspectedCause?.text) parts.push(`suspected cause: ${p.suspectedCause.text}`);
  const repeated = (p.traceSteps ?? []).filter((s) => (s.count ?? 0) > 1).map((s) => `${s.count} x ${s.name}`);
  if (repeated.length) parts.push(`repeated calls per request: ${repeated.slice(0, 3).join(", ")}`);
  return parts.join("; ") + ".";
}

const load = (l: { users?: number; ratePerSecond?: number }) => l.users ?? l.ratePerSecond ?? 0;

/** The heaviest level's p95 (the number the dashboard ranks endpoints by). */
export function worstP95(p: EvidencePacket): number | undefined {
  const top = (p.levels ?? []).slice().sort((a, b) => load(b) - load(a))[0];
  return top?.p95Ms;
}

/**
 * Turns DevBuddy's `devbuddy test --report-dir` report.json (rate step-up over all pages) into one
 * diagnosis packet per page. Only measured numbers are copied; nothing is estimated.
 */
export function packetsFromRateReport(report: any, opts: { runId: string; createdAt: string; repo?: EvidencePacket["repo"] }): EvidencePacket[] {
  const levels: any[] = report?.measured?.levels ?? [];
  const goal = typeof report?.target?.goalP95Ms === "number" ? report.target.goalP95Ms : undefined;
  const pages: string[] = report?.pagesTested ?? [];
  const out: EvidencePacket[] = [];
  for (const page of pages) {
    const sp = page.indexOf(" ");
    const method = sp > 0 ? page.slice(0, sp) : "GET";
    const path = sp > 0 ? page.slice(sp + 1) : page;
    const pl = levels.flatMap((lv) => {
      const pr = (lv.pages ?? []).find((x: any) => x.page === page);
      if (!pr) return [];
      return [{ ratePerSecond: lv.offeredPerSecond, requests: pr.requests, errors: pr.errors, p95Ms: pr.p95Ms }];
    });
    const packet = {
      schemaVersion: "1" as const,
      kind: "diagnosis" as const,
      runId: opts.runId,
      createdAt: opts.createdAt,
      producer: "devbuddy test",
      fullSpeed: typeof report?.fullSpeed === "string" ? report.fullSpeed : undefined,
      repo: opts.repo,
      endpoint: { method, path },
      targetP95Ms: goal,
      levels: pl,
      suspectedCause: report?.verdict?.text ? { text: String(report.verdict.text) } : undefined,
    };
    const r = parseEvidencePacket(packet);
    if (r.ok) out.push(r.packet);
  }
  return out;
}

export * from "./security.js";
