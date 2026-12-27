import { spawn, type ChildProcess } from "node:child_process";
import { randomBytes } from "node:crypto";
import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  packetsFromRateReport,
  parseEvidencePacket,
  type EvidencePacket,
} from "@ctx-compile/contract";
import { raisePriority, realJava } from "./quiet.js";

/**
 * Bridge from the CTX MCP server to DevBuddy (Java). DevBuddy does the measuring and the verdicts;
 * this file only starts it as a background job, keeps its progress lines, and reads the evidence
 * packets it leaves in <repo>/.perf/evidence.
 *
 * Secrets: nothing secret is ever put on a command line. DevBuddy reads GOOGLE_API_KEY (if it needs
 * it at all; --prove and `test` do not) from the inherited environment.
 */

export const PERF_DIR = ".perf";
export const EVIDENCE_DIR = path.join(PERF_DIR, "evidence");
export const APPROVAL_FILE = path.join(PERF_DIR, "approval.json");
const MAX_LINES = 400;

/** This CLI. `ctx-compile` is usually not on the PATH, so messages show a command that runs as it is. */
export const CLI_PATH = path.join(path.dirname(fileURLToPath(import.meta.url)), "cli.js");
export const cliCommand = (args: string): string => `node "${CLI_PATH}" ${args}`;

// ---------- jar ----------

/** Where devbuddy-agent.jar is: DEVBUDDY_JAR, else a sibling devbuddy checkout's build output. */
export function locateJar(env: NodeJS.ProcessEnv = process.env, extraCandidates: string[] = []): string | null {
  const here = path.dirname(fileURLToPath(import.meta.url));
  const candidates = [
    env.DEVBUDDY_JAR,
    ...extraCandidates,
    // packages/mcp-server/dist -> repo root -> ../devbuddy
    path.resolve(here, "../../../../devbuddy/agent/target/devbuddy-agent.jar"),
    path.resolve(process.cwd(), "../devbuddy/agent/target/devbuddy-agent.jar"),
    // CTXbuddy as a folder inside the DevBuddy repo
    path.resolve(here, "../../../../agent/target/devbuddy-agent.jar"),
  ].filter((c): c is string => !!c && c.trim() !== "");
  for (const c of candidates) {
    try {
      if (fs.statSync(c).isFile()) return c;
    } catch {
      /* next */
    }
  }
  return null;
}

/** DevBuddy's scanner, which makes the code map prove_fix needs. Built next to the agent jar. */
export function locateRunnerJar(agentJar: string, env: NodeJS.ProcessEnv = process.env): string | null {
  const jar = env.DEVBUDDY_RUNNER_JAR || path.resolve(path.dirname(agentJar), "../../runner/target/devbuddy-runner.jar");
  return fs.existsSync(jar) ? jar : null;
}

/** The scan command that writes the code map with `page` on it. DevBuddy wants the map outside the repo. */
export function scanArgs(runnerJar: string, repoPath: string, page: string, graph: string): string[] {
  return ["-jar", runnerJar, "scan", repoPath, "--graph", graph, "--page", normalizePage(page)];
}

/**
 * Creates <repo>/.perf (and a sub folder) with a .gitignore of "*", so the folder never shows in
 * `git status`: DevBuddy refuses to prove from a folder with uncommitted changes.
 */
export function ensurePerfDir(repoPath: string, sub?: string): string {
  const root = path.join(repoPath, PERF_DIR);
  fs.mkdirSync(sub ? path.join(root, sub) : root, { recursive: true });
  const gi = path.join(root, ".gitignore");
  if (!fs.existsSync(gi)) fs.writeFileSync(gi, "# CTX//COMPILE + DevBuddy run data; never committed\n*\n", "utf-8");
  return sub ? path.join(root, sub) : root;
}

// ---------- approval ----------

export interface Approval {
  /** Pages allowed, like "GET /cart/*" or "*" (method and path; * matches any run of characters). */
  endpoints: string[];
  /** ISO time after which the approval no longer counts. */
  expiresAt: string;
  createdAt?: string;
}

export function normalizePage(page: string): string {
  const t = page.trim().replace(/\s+/g, " ");
  const sp = t.indexOf(" ");
  if (sp < 0) return `GET ${t}`;
  return `${t.slice(0, sp).toUpperCase()} ${t.slice(sp + 1)}`;
}

function globToRegex(glob: string): RegExp {
  const esc = glob.replace(/[.+?^${}()|[\]\\]/g, "\\$&").replace(/\*/g, ".*");
  return new RegExp(`^${esc}$`);
}

export function pageMatches(pattern: string, page: string): boolean {
  const p = pattern.trim();
  if (p === "*") return true;
  return globToRegex(normalizePage(p)).test(normalizePage(page));
}

export async function readApproval(repoPath: string): Promise<Approval | null> {
  try {
    const raw = JSON.parse(await fsp.readFile(path.join(repoPath, APPROVAL_FILE), "utf-8"));
    if (!Array.isArray(raw?.endpoints) || typeof raw?.expiresAt !== "string") return null;
    return { endpoints: raw.endpoints.map(String), expiresAt: raw.expiresAt, createdAt: raw.createdAt };
  } catch {
    return null;
  }
}

export async function writeApproval(repoPath: string, endpoints: string[], hours: number, now = new Date()): Promise<Approval> {
  if (endpoints.length === 0) throw new Error("name at least one endpoint, like \"GET /cart/*\" or \"*\"");
  if (!(hours > 0 && hours <= 72)) throw new Error("hours must be more than 0 and at most 72");
  const a: Approval = {
    endpoints,
    expiresAt: new Date(now.getTime() + hours * 3600_000).toISOString(),
    createdAt: now.toISOString(),
  };
  ensurePerfDir(repoPath);
  await fsp.writeFile(path.join(repoPath, APPROVAL_FILE), JSON.stringify(a, null, 2) + "\n", "utf-8");
  return a;
}

/** What a person has to run. `approve` replaces the old list, so the command names every endpoint. */
export function askToApprove(repoPath: string, endpoints: string[]): string {
  const list = endpoints.some((e) => e.trim() === "*") ? ["*"] : [...new Set(endpoints)];
  const args = list.map((e) => `--endpoint "${e}"`).join(" ");
  return `Load runs need a person's go-ahead: ask them to run \`${cliCommand(`approve --repo "${path.resolve(repoPath)}" ${args} --hours 8`)}\`.`;
}

/** Null when allowed; otherwise the reason and the command that allows it, safe to show. */
export async function checkApproval(repoPath: string, pages: string[], now = new Date()): Promise<string | null> {
  const a = await readApproval(repoPath);
  if (!a) {
    return `No approval found at ${APPROVAL_FILE}. ${askToApprove(repoPath, pages.length ? pages : ["*"])}`;
  }
  if (Date.parse(a.expiresAt) <= now.getTime()) {
    return `The approval in ${APPROVAL_FILE} expired at ${a.expiresAt}. ${askToApprove(repoPath, [...a.endpoints, ...pages.filter((p) => !a.endpoints.some((e) => pageMatches(e, p)))])}`;
  }
  for (const p of pages) {
    if (!a.endpoints.some((e) => pageMatches(e, p))) {
      return `"${normalizePage(p)}" is not in the approved endpoints (${a.endpoints.join(", ")}). ${askToApprove(repoPath, [...a.endpoints, ...pages])}`;
    }
  }
  return null;
}

// ---------- command lines ----------

export interface DiagnoseInput {
  repoPath: string;
  /** devbuddy.yml, relative to repoPath or absolute. */
  configPath: string;
}

export interface ProveInput {
  repoPath: string;
  ref: string;
  page: string;
  graph: string;
  baseUrl: string;
  appStart: string;
  appReadyPath?: string;
  /** Wait for this text in the app's log before using it (e.g. a "data seeded" line). */
  appReadyLog?: string;
  appReadyTimeoutS?: number;
  testCmd?: string;
  targetP95Ms?: number;
  /** A JSON request body file for the page (POST/PUT), relative to repoPath or absolute. */
  bodyFile?: string;
}

const REF = /^[A-Za-z0-9._\/-]{1,200}$/;
/** A branch or commit name that git cannot read as an option. */
export const isSafeRef = (ref: string): boolean => REF.test(ref) && !ref.startsWith("-");

export function diagnoseArgs(jar: string, input: DiagnoseInput, reportDir: string): string[] {
  const cfg = path.resolve(input.repoPath, input.configPath);
  // No --i-own-this-host: DevBuddy then keeps load on this machine (its loopback rule).
  return ["-jar", jar, "test", "--config", cfg, "--report-dir", reportDir];
}

export interface SustainInput {
  repoPath: string;
  configPath: string;
  page: string;
  users: number;
  targetP95Ms?: number;
}

/** DevBuddy starts the app itself, warms it up and sends what `users` people would send. */
export function sustainArgs(jar: string, input: SustainInput): string[] {
  const args = [
    "-jar", jar, "sustain",
    "--config", path.resolve(input.repoPath, input.configPath),
    "--page", normalizePage(input.page),
    "--users", String(input.users),
  ];
  if (input.targetP95Ms !== undefined) args.push("--target-p95-ms", String(Math.round(input.targetP95Ms)));
  return args;
}

export function proveArgs(jar: string, input: ProveInput): string[] {
  if (!isSafeRef(input.ref)) throw new Error("ref must be a branch or commit name, like fix/batch-query");
  const args = [
    "-jar", jar, "chat",
    "--prove", input.ref,
    "--page", normalizePage(input.page),
    "--graph", path.resolve(input.repoPath, input.graph),
    "--base-url", input.baseUrl,
    "--app-start", input.appStart,
  ];
  if (input.appReadyPath) args.push("--app-ready-path", input.appReadyPath);
  if (input.appReadyLog) args.push("--app-ready-log", input.appReadyLog);
  if (input.appReadyTimeoutS) args.push("--app-ready-timeout-s", String(input.appReadyTimeoutS));
  if (input.testCmd) args.push("--test-cmd", input.testCmd);
  if (input.targetP95Ms !== undefined) args.push("--target-p95-ms", String(Math.round(input.targetP95Ms)));
  if (input.bodyFile) args.push("--body-file", path.resolve(input.repoPath, input.bodyFile));
  return args;
}

// ---------- jobs ----------

export type JobKind = "diagnose" | "prove_fix" | "sustain" | "security_check" | "prove_security_fix";
export type JobState = "running" | "done" | "failed";

export interface Job {
  id: string;
  kind: JobKind;
  repoPath: string;
  label: string;
  state: JobState;
  startedAt: string;
  endedAt?: string;
  exitCode?: number | null;
  lines: string[];
  /** Packets this job wrote (paths relative to repoPath). */
  evidence: string[];
  note?: string;
}

export interface SpawnLike {
  (cmd: string, args: string[], opts: { cwd: string; env: NodeJS.ProcessEnv }): ChildProcess;
}

const defaultSpawn: SpawnLike = (cmd, args, opts) => {
  const child = spawn(realJava(cmd), args, { cwd: opts.cwd, env: opts.env, stdio: ["ignore", "pipe", "pipe"], windowsHide: true });
  raisePriority(child.pid);
  return child;
};

export function addNote(job: Job, note: string): void {
  job.note = job.note ? `${job.note}; ${note}` : note;
}

export class JobManager {
  private jobs = new Map<string, Job>();

  constructor(
    private readonly spawnFn: SpawnLike = defaultSpawn,
    private readonly javaCmd: string = process.env.DEVBUDDY_JAVA || "java",
    private readonly now: () => Date = () => new Date(),
    /** Runs before each load test; a warning it returns is kept in the job's note. */
    private readonly beforeLoad: (say: (line: string) => void) => Promise<string | null> = async () => null
  ) {}

  get(id: string): Job | undefined {
    return this.jobs.get(id);
  }

  list(): Job[] {
    return [...this.jobs.values()].sort((a, b) => b.startedAt.localeCompare(a.startedAt));
  }

  private newId(kind: JobKind): string {
    const t = this.now().toISOString().replace(/[-:]/g, "").replace(/\..*$/, "");
    return `${kind}-${t}-${randomBytes(2).toString("hex")}`;
  }

  /** Runs our own work as a job and returns at once. `work` says each line of progress and returns the files it wrote. */
  run(kind: JobKind, repoPath: string, label: string, work: (say: (line: string) => void) => Promise<string[]>): Job {
    const job: Job = { id: this.newId(kind), kind, repoPath, label, state: "running", startedAt: this.now().toISOString(), lines: [], evidence: [] };
    this.jobs.set(job.id, job);
    const say = (line: string) => {
      job.lines.push(line);
      if (job.lines.length > MAX_LINES) job.lines.shift();
    };
    void work(say)
      .then((files) => {
        job.evidence.push(...files);
        job.state = "done";
      })
      .catch((e: Error) => {
        addNote(job, e.message);
        job.state = "failed";
      })
      .finally(() => {
        job.endedAt = this.now().toISOString();
      });
    return job;
  }

  /** Starts DevBuddy and returns at once; `after` runs when the process ends (before the job is marked done). */
  start(
    kind: JobKind,
    repoPath: string,
    label: string,
    args: string[],
    after?: (job: Job) => Promise<void>,
    /** A first java command that must succeed, such as making the code map. */
    prepare?: string[],
    /** Another folder to run in, with what removes it when the job ends, however it ends. */
    copy?: { cwd: string; remove: () => void }
  ): Job {
    const evidenceDir = ensurePerfDir(repoPath, "evidence");
    const job: Job = {
      id: this.newId(kind),
      kind,
      repoPath,
      label,
      state: "running",
      startedAt: this.now().toISOString(),
      lines: [],
      evidence: [],
    };
    this.jobs.set(job.id, job);
    const before = new Set(safeList(evidenceDir));

    const env = { ...devbuddyEnv(process.env), DEVBUDDY_EVIDENCE_DIR: evidenceDir };
    const push = (chunk: Buffer | string) => {
      for (const l of String(chunk).split(/\r?\n/)) {
        if (l.trim() === "") continue;
        job.lines.push(l);
        if (job.lines.length > MAX_LINES) job.lines.splice(0, job.lines.length - MAX_LINES);
      }
    };
    const run = (command: string[], closed: (code: number | null) => void) => {
      let child: ChildProcess;
      try {
        child = this.spawnFn(this.javaCmd, command, { cwd: copy?.cwd ?? repoPath, env });
      } catch (e) {
        copy?.remove();
        job.state = "failed";
        job.note = `could not start java: ${(e as Error).message}`;
        job.endedAt = this.now().toISOString();
        return;
      }
      child.stdout?.on("data", push);
      child.stderr?.on("data", push);
      child.on("error", (e) => {
        job.note = `could not start java: ${e.message}`;
      });
      child.on("close", closed);
    };
    const finish = async (code: number | null) => {
      job.exitCode = code;
      try {
        if (after) await after(job);
      } catch (e) {
        addNote(job, `after-run step failed: ${(e as Error).message}`);
      }
      for (const f of safeList(evidenceDir)) {
        if (!before.has(f)) {
          const rel = path.join(EVIDENCE_DIR, f);
          if (!job.evidence.includes(rel)) job.evidence.push(rel);
        }
      }
      copy?.remove();
      job.state = job.note?.startsWith("could not start") ? "failed" : finishedState(kind, code);
      job.endedAt = this.now().toISOString();
    };
    const load = async () => {
      const warning = await this.beforeLoad(push).catch(() => null);
      if (warning) addNote(job, warning);
      run(args, finish);
    };
    if (!prepare) void load();
    else {
      run(prepare, (code) => {
        if (code === 0) return void load();
        copy?.remove();
        job.note ??= "DevBuddy could not make the code map; see lastLines";
        job.exitCode = code;
        job.state = "failed";
        job.endedAt = this.now().toISOString();
      });
    }
    return job;
  }
}

/**
 * The environment DevBuddy gets. Drops git's counted config variables (GIT_CONFIG_COUNT with
 * GIT_CONFIG_KEY_n / GIT_CONFIG_VALUE_n, set by some CI and cloud runners): DevBuddy hides every
 * variable whose name contains "KEY" from its child processes but keeps the count, and git then
 * refuses to run ("missing config key GIT_CONFIG_KEY_0"), so proofs fail with "not in a git
 * repository". DevBuddy only runs local git commands (worktree, status), which need none of them.
 */
export function devbuddyEnv(env: NodeJS.ProcessEnv): NodeJS.ProcessEnv {
  const out: NodeJS.ProcessEnv = {};
  for (const [k, v] of Object.entries(env)) {
    if (/^GIT_CONFIG_(COUNT|KEY_\d+|VALUE_\d+)$/i.test(k)) continue;
    out[k] = v;
  }
  return out;
}

/**
 * DevBuddy's exit codes: `test` and `sustain` 0 = the test ran (whatever the answer); `chat --prove` 0 = PROVEN,
 * 7 = ran but not PROVEN (that is still a finished proof, with a packet). Anything else = failed.
 */
export function finishedState(kind: JobKind, code: number | null): JobState {
  if (code === 0) return "done";
  if (kind === "prove_fix" && code === 7) return "done";
  return "failed";
}

function safeList(dir: string): string[] {
  try {
    return fs.readdirSync(dir).filter((f) => f.endsWith(".json"));
  } catch {
    return [];
  }
}

/** After `devbuddy test`: turn report.json into one diagnosis packet per page in .perf/evidence. */
export async function writeDiagnosisPackets(repoPath: string, reportDir: string, runId: string, now = new Date()): Promise<string[]> {
  const raw = await fsp.readFile(path.join(reportDir, "report.json"), "utf-8");
  const packets = packetsFromRateReport(JSON.parse(raw), { runId, createdAt: now.toISOString() });
  const dir = ensurePerfDir(repoPath, "evidence");
  const out: string[] = [];
  for (const p of packets) {
    const name = `${runId}-${slug(`${p.endpoint.method} ${p.endpoint.path}`)}.json`;
    await fsp.writeFile(path.join(dir, name), JSON.stringify(p, null, 2) + "\n", "utf-8");
    out.push(path.join(EVIDENCE_DIR, name));
  }
  return out;
}

export function slug(s: string): string {
  return s.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 80) || "endpoint";
}

// ---------- reading evidence ----------

export interface EvidenceEntry {
  file: string;
  packet: EvidencePacket;
}

/** Valid packets in <repo>/.perf/evidence, newest first; invalid files are listed in `skipped`. */
export async function readEvidence(
  repoPath: string,
  endpoint?: string
): Promise<{ entries: EvidenceEntry[]; skipped: { file: string; error: string }[] }> {
  const dir = path.join(repoPath, EVIDENCE_DIR);
  const entries: EvidenceEntry[] = [];
  const skipped: { file: string; error: string }[] = [];
  for (const f of safeList(dir)) {
    const rel = path.join(EVIDENCE_DIR, f);
    let text: string;
    try {
      text = await fsp.readFile(path.join(dir, f), "utf-8");
    } catch (e) {
      skipped.push({ file: rel, error: (e as Error).message });
      continue;
    }
    const r = parseEvidencePacket(text);
    if (!r.ok) {
      skipped.push({ file: rel, error: r.error });
      continue;
    }
    if (endpoint && !pageMatches(endpoint, `${r.packet.endpoint.method} ${r.packet.endpoint.path}`)) continue;
    entries.push({ file: rel, packet: r.packet });
  }
  entries.sort((a, b) => b.packet.createdAt.localeCompare(a.packet.createdAt));
  return { entries, skipped };
}

/**
 * Plain warnings about a packet that make its numbers meaningless, e.g. most requests failed
 * (a missing request body gives 4xx answers that are fast and all "the same").
 */
export function packetWarnings(p: EvidencePacket): string[] {
  const out: string[] = [];
  let req = 0;
  let err = 0;
  for (const l of p.levels ?? []) {
    req += l.requests ?? 0;
    err += l.errors ?? 0;
  }
  if (req > 0 && err / req > 0.5) {
    const cls = Object.entries(
      (p.levels ?? []).reduce<Record<string, number>>((acc, l) => {
        for (const [k, v] of Object.entries(l.errorsByClass ?? {})) acc[k] = (acc[k] ?? 0) + v;
        return acc;
      }, {})
    )
      .map(([k, v]) => `${v} ${k}`)
      .join(", ");
    out.push(
      `${Math.round((err / req) * 100)}% of requests failed${cls ? ` (${cls})` : ""}; the latency numbers measure errors, not the page. ` +
        "Check the request body (prove_fix `body`), auth and sample ids, then run again."
    );
  }
  return out;
}
