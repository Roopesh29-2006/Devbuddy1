import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { parseEvidencePacket, type EvidencePacket } from "@ctx-compile/contract";
import type { ContextCompiler, LoopedCall } from "@ctx-compile/compiler";
import type { AppConfig } from "./appConfig.js";
import { appEnv, stopTree } from "./appRun.js";
import { ensurePerfDir } from "./devbuddy.js";
import { readJsonLines } from "./store.js";

export interface TraceStep {
  name: string;
  /** Project file; absent for a database query. */
  file?: string;
  count: number;
  totalMs: number;
  /** How many ran at the same moment; 1 = one after another. */
  maxActive: number;
}

export interface PageTrace {
  status: number;
  ms: number;
  steps: TraceStep[];
  /** Call counts without times; also covers functions that are not exported. */
  calls: Array<{ name: string; file: string; count: number }>;
}

const HERE = path.dirname(fileURLToPath(import.meta.url));
const NODE_HOOK = path.join(HERE, "traceHook.js");
const PYTHON_HOOK_DIR = path.join(HERE, "..", "python");
const REQUESTS = 3;
const REPEATED = 10;

/** Which of the two trace hooks fits the app; null for other languages. */
export function traceable(cfg: AppConfig): "node" | "python" | null {
  if (!cfg.local || !cfg.command) return null;
  if (/\b(?:python[\d.]*|uvicorn|gunicorn|hypercorn|flask|fastapi)\b/.test(cfg.command)) return "python";
  return fs.existsSync(path.join(cfg.appDir, "package.json")) ? "node" : null;
}

async function answers(url: string, init: RequestInit = {}, timeoutMs = 2000): Promise<Response | null> {
  try {
    const res = await fetch(url, { ...init, signal: AbortSignal.timeout(timeoutMs) });
    await res.arrayBuffer();
    return res;
  } catch {
    return null;
  }
}

/** Starts the app once more with the trace hook and sends a few requests to each GET page. */
export async function tracePages(
  cfg: AppConfig,
  repoPath: string,
  pages: string[],
  runId: string
): Promise<Map<string, PageTrace>> {
  const traces = new Map<string, PageTrace>();
  const paths = pages.filter((p) => p.startsWith("GET ")).map((p) => p.slice(4));
  if (paths.length === 0 || !cfg.command) return traces;
  const health = cfg.baseUrl + cfg.healthPath;
  if (await answers(health)) throw new Error(`port ${cfg.port} is in use, so the traced run was skipped`);

  const dir = ensurePerfDir(repoPath, "traces");
  const out = path.join(dir, `${runId}.jsonl`);
  const env = appEnv(cfg);
  const hook =
    traceable(cfg) === "python"
      ? { PYTHONPATH: [PYTHON_HOOK_DIR, env.PYTHONPATH].filter(Boolean).join(path.delimiter), PYTHONDONTWRITEBYTECODE: "1" }
      : { NODE_OPTIONS: `${env.NODE_OPTIONS ?? ""} --import=${pathToFileURL(NODE_HOOK).href}`.trim() };
  const child = spawn(cfg.command, {
    cwd: cfg.appDir,
    env: {
      ...env,
      ...hook,
      CTX_TRACE_FILE: out,
      CTX_TRACE_ROOT: cfg.appDir,
    },
    shell: true,
    stdio: "ignore",
    windowsHide: true,
    detached: process.platform !== "win32",
  });
  try {
    const until = Date.now() + cfg.readyTimeoutSeconds * 1000;
    while (!(await answers(health))) {
      if (child.exitCode !== null || Date.now() > until) throw new Error("the app did not start for the traced run");
      await new Promise((r) => setTimeout(r, 200));
    }
    for (const [i, page] of paths.entries()) {
      await answers(cfg.baseUrl + page, {}, 30_000); // warm up
      for (let n = 0; n < REQUESTS; n++) {
        await answers(cfg.baseUrl + page, { headers: { "x-ctx-trace": String(i) } }, 30_000);
      }
    }
  } finally {
    await stopTree(child);
  }
  const lines = await readJsonLines<PageTrace & { id: string; note?: string }>(out);
  const reason = lines.find((l) => l.note)?.note;
  if (reason) throw new Error(reason);
  for (const [i, page] of paths.entries()) {
    const mine = lines.filter((l) => l.id === String(i)).sort((a, b) => a.ms - b.ms);
    if (mine.length > 0) traces.set(`GET ${page}`, mine[Math.floor(mine.length / 2)]);
  }
  if (traces.size === 0 && traceable(cfg) === "python") throw new Error("only Flask, Starlette and FastAPI apps can be traced");
  return traces;
}

export interface Cause {
  rule: "repeated-call" | "slow-function" | "loop-in-code";
  text: string;
  symbols: Array<{ file?: string; symbol: string }>;
}

const ms = (n: number) => `${Math.round(n)} ms`;

/** Names the likeliest cause from one traced request and the calls the code makes in loops. */
export function findCause(trace: PageTrace | undefined, looped: Array<LoopedCall & { filePath: string }>): Cause | null {
  const at = (name: string) => {
    const l = looped.find((c) => c.name === name.split(".").pop());
    return l ? `, called in the loop at ${l.filePath}:${l.line}` : "";
  };
  if (trace) {
    const heavy = trace.steps
      .filter((s) => s.totalMs >= trace.ms * 0.4)
      // The project's own function first: that is what gets fixed.
      .sort((a, b) => Number(Boolean(b.file)) - Number(Boolean(a.file)) || b.totalMs - a.totalMs);
    const many = heavy.filter((s) => s.count >= REPEATED);
    // Of a function and the shared helper inside it, name the function: it takes about as long and is called less often.
    const repeated = many
      .filter((s) => Boolean(s.file) === Boolean(many[0].file) && s.totalMs >= many[0].totalMs * 0.8)
      .sort((a, b) => a.count - b.count || b.totalMs - a.totalMs)[0];
    if (repeated) {
      const how = repeated.maxActive === 1 ? "one after another" : `up to ${repeated.maxActive} at a time`;
      const time = repeated.maxActive === 1 ? `, ${ms(repeated.totalMs)} of the ${ms(trace.ms)}` : "";
      // A database query has no file; the innermost project function around it is what gets fixed.
      const owner = repeated.file ? repeated : heavy.filter((s) => s.file).sort((a, b) => a.totalMs - b.totalMs)[0];
      const from = owner && owner !== repeated ? `, from ${owner.name} (${owner.file})` : "";
      return {
        rule: "repeated-call",
        text: `${repeated.name}${repeated.file ? ` (${repeated.file})` : ""} ran ${repeated.count} times in one request, ${how}${time}${from}${at(repeated.name)}. Load the data in one call instead.`,
        symbols: owner ? [{ file: owner.file, symbol: owner.name }] : [],
      };
    }
    const counted = looped.flatMap((l) => {
      const c = trace.calls.find((x) => x.name === l.name && x.count >= REPEATED);
      return c ? [{ ...l, count: c.count, file: c.file }] : [];
    })[0];
    if (counted) {
      return {
        rule: "repeated-call",
        text: `${counted.name} (${counted.file}) ran ${counted.count} times in one request, called in the loop at ${counted.filePath}:${counted.line}. The count is measured, its time is not. Load the data in one call instead.`,
        symbols: [{ file: counted.file, symbol: counted.name }],
      };
    }
    // Callers contain the time of what they call, so the shortest heavy step is the closest to the cause.
    const slow = heavy.filter((s) => s.totalMs >= trace.ms * 0.5).sort((a, b) => a.totalMs - b.totalMs)[0];
    if (slow) {
      return {
        rule: "slow-function",
        text: `Most of the time is in ${slow.name}${slow.file ? ` (${slow.file})` : ""}: ${ms(slow.totalMs)} of the ${ms(trace.ms)} of one request${slow.count > 1 ? `, ${slow.count} calls` : ""}.`,
        symbols: slow.file ? [{ file: slow.file, symbol: slow.name }] : [],
      };
    }
  }
  const loop = looped[0];
  if (!loop) return null;
  return {
    rule: "loop-in-code",
    text: `Possible cause, read from the code and not measured: ${loop.call} is called in the loop at ${loop.filePath}:${loop.line}.`,
    symbols: [{ symbol: loop.name }],
  };
}

const MAX_STEPS = 12;

/** Adds the traced steps and the cause to a diagnosis packet; the load-test result stays as DevBuddy wrote it. */
export function addTrace(
  packet: EvidencePacket,
  trace: PageTrace | undefined,
  looped: Array<LoopedCall & { filePath: string }>
): EvidencePacket {
  const worst = Math.max(0, ...(packet.levels ?? []).map((l) => l.p95Ms ?? 0));
  const failed = (packet.levels ?? []).some((l) => (l.errors ?? 0) > 0);
  // The load test's answer is about all pages together; a page within the goal has nothing to fix.
  const fine = packet.targetP95Ms !== undefined && worst > 0 && worst <= packet.targetP95Ms && !failed;
  const cause = fine ? null : findCause(trace, looped);
  const result = packet.suspectedCause?.text;
  // DevBuddy's "Unknown: ..." is only about the load curve; it adds nothing next to a cause.
  const loadLine = result && !result.startsWith("Unknown") ? ` Load test: ${result}` : "";
  return {
    ...packet,
    ...(fine ? { suspectedCause: { rule: "within-goal", text: `Within the goal: p95 at most ${ms(worst)}.` } } : {}),
    ...(trace && trace.steps.length > 0
      ? {
          traceSteps: [...trace.steps]
            .sort((a, b) => b.totalMs - a.totalMs)
            .slice(0, MAX_STEPS)
            .map((s) => ({ name: s.name, count: s.count, totalMs: Number(s.totalMs.toFixed(1)) })),
        }
      : {}),
    ...(cause
      ? { suspectedCause: { rule: cause.rule, text: cause.text + loadLine }, relatedSymbols: cause.symbols }
      : {}),
  };
}

/**
 * After a diagnosis: names the likely cause in each packet. Node and Python pages are traced; for the rest
 * the code is read for calls in loops. Returns why nothing could be traced, if so.
 */
export async function explainPackets(
  compiler: ContextCompiler,
  repoPath: string,
  cfg: AppConfig,
  files: string[],
  runId: string
): Promise<string | undefined> {
  const packets = files.flatMap((f) => {
    const file = path.join(repoPath, f);
    const read = parseEvidencePacket(fs.readFileSync(file, "utf-8"));
    return read.ok ? [{ file, packet: read.packet }] : [];
  });
  let note: string | undefined;
  let traces = new Map<string, PageTrace>();
  if (traceable(cfg)) {
    try {
      traces = await tracePages(cfg, repoPath, packets.map(({ packet: p }) => `${p.endpoint.method} ${p.endpoint.path}`), runId);
    } catch (e) {
      note = `the slow function was not traced: ${(e as Error).message}`;
    }
  }
  for (const { file, packet } of packets) {
    const { method, path: page } = packet.endpoint;
    const looped = await compiler.findLoopedCalls(cfg.appDir, method, page).catch(() => []);
    const next = addTrace(packet, traces.get(`${method} ${page}`), looped);
    fs.writeFileSync(file, `${JSON.stringify(next, null, 2)}\n`, "utf-8");
  }
  return note;
}
