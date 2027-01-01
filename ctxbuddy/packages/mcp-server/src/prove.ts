/**
 * `ctx-compile prove`: does CTXbuddy save tokens on your own project, with your own Claude?
 * The same task runs several times in fresh copies, without and with CTXbuddy, taking turns. Your
 * own check decides whether a result is right, and the numbers are the ones Claude Code reports.
 * The verdict is worked out here, never by an AI.
 */
import { execFile, spawn } from "node:child_process";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { pathToFileURL } from "node:url";
import { promisify } from "node:util";
import { runSetup } from "./setup.js";
import { switchOff, type StartupPart } from "./startup.js";

const run = promisify(execFile);
const TASK_TIMEOUT_MS = 30 * 60_000;
const CHECK_TIMEOUT_MS = 10 * 60_000;

export interface ProveOptions {
  task: string;
  /** A command that ends with 0 when the task was done right. */
  check?: string;
  /** Files of a later commit, copied in just before the check: tests that Claude never saw. */
  hidden?: { commit: string; files: string[] };
  /** Where both copies start. */
  ref: string;
  runs: number;
  claude: string;
  model?: string;
  maxUsd?: number;
  /** Connectors and plugins to switch off in the copy with CTXbuddy. */
  off?: StartupPart[];
  onStep?: (text: string) => void;
}

export interface ProveRun {
  arm: "without" | "with";
  /** Everything sent to the model, over all requests: new, written to the cache, and read from it. */
  sent: number;
  output: number;
  cost: number;
  turns: number;
  seconds: number;
  /** null when there is no check. */
  right: boolean | null;
  failed?: string;
}

export type Verdict = "SAVES TOKENS" | "NO CLEAR DIFFERENCE" | "COSTS MORE" | "WORSE RESULT" | "NOT PROVEN";

export interface Proof {
  verdict: Verdict;
  why: string;
  runs: ProveRun[];
  sent: Compared;
  cost: Compared;
}

export interface Compared {
  without: number;
  with: number;
  /** Share saved, and the range that holds in 95 of 100 such measurements; null with too few runs. */
  saved: number;
  range: [number, number] | null;
}

const mean = (v: number[]) => (v.length ? v.reduce((a, b) => a + b, 0) / v.length : 0);

/** Two-sided 95% points of Student's t for 1 to 30 degrees of freedom. */
const T95 = [12.71, 4.3, 3.18, 2.78, 2.57, 2.45, 2.36, 2.31, 2.26, 2.23, 2.2, 2.18, 2.16, 2.14, 2.13, 2.12, 2.11, 2.1, 2.09, 2.09, 2.08, 2.07, 2.07, 2.06, 2.06, 2.06, 2.05, 2.05, 2.05, 2.04];

export function compare(without: number[], withIt: number[]): Compared {
  const a = mean(without);
  const b = mean(withIt);
  const saved = a > 0 ? (a - b) / a : 0;
  if (without.length < 2 || withIt.length < 2 || a <= 0) return { without: a, with: b, saved, range: null };
  const spread = (v: number[], m: number) => v.reduce((s, x) => s + (x - m) ** 2, 0) / (v.length - 1) / v.length;
  const va = spread(without, a);
  const vb = spread(withIt, b);
  // Welch: both sides may vary by a different amount.
  const df = va + vb === 0 ? 30 : (va + vb) ** 2 / (va ** 2 / (without.length - 1) + vb ** 2 / (withIt.length - 1));
  const half = (T95[Math.min(30, Math.max(1, Math.floor(df))) - 1] * Math.sqrt(va + vb)) / a;
  return { without: a, with: b, saved, range: [saved - half, saved + half] };
}

/** Code decides, on the runs whose result was right. */
export function judge(runs: ProveRun[]): Proof {
  const of = (arm: ProveRun["arm"]) => runs.filter((r) => r.arm === arm);
  const ended = (arm: ProveRun["arm"]) => of(arm).filter((r) => !r.failed);
  const right = (arm: ProveRun["arm"]) => ended(arm).filter((r) => r.right !== false);
  const [without, withIt] = [right("without"), right("with")];
  const sent = compare(without.map((r) => r.sent), withIt.map((r) => r.sent));
  const cost = compare(without.map((r) => r.cost), withIt.map((r) => r.cost));
  const done = (verdict: Verdict, why: string): Proof => ({ verdict, why, runs, sent, cost });
  const share = (arm: ProveRun["arm"]) => (of(arm).length ? right(arm).length / of(arm).length : 0);

  if (runs.length === 0) return done("NOT PROVEN", "Nothing ran.");
  if (without.length === 0) return done("NOT PROVEN", "No run without CTXbuddy ended with a right result, so there is nothing to compare with.");
  if (share("with") < share("without")) {
    return done("WORSE RESULT", `Right results: ${without.length} of ${of("without").length} without CTXbuddy, ${withIt.length} of ${of("with").length} with it. Fewer tokens do not make up for that.`);
  }
  if (!sent.range) return done("NOT PROVEN", "At least two right results on each side are needed; use --runs 3 or more.");
  const [low, high] = sent.range;
  const change = (v: number) => `${Math.abs(v * 100).toFixed(0)}% ${v < 0 ? "more" : "fewer"}`;
  const within = change(low) === change(high) ? `${change(low)} tokens` : `between ${change(low)} and ${change(high)} tokens`;
  if (low > 0) return done("SAVES TOKENS", `The result is as good with ${within}.`);
  if (high < 0) return done("COSTS MORE", `The result is the same with ${within}.`);
  return done("NO CLEAR DIFFERENCE", `The runs differ too much from each other: it could be ${within}. More runs make this narrower.`);
}

interface ClaudeAnswer {
  is_error?: boolean;
  result?: string;
  num_turns?: number;
  duration_ms?: number;
  total_cost_usd?: number;
  usage?: Record<string, unknown>;
  modelUsage?: Record<string, { inputTokens?: number; outputTokens?: number; cacheReadInputTokens?: number; cacheCreationInputTokens?: number }>;
}

/** The numbers of `claude -p --output-format json`; helper agents are part of `modelUsage`. */
export function readAnswer(text: string): Omit<ProveRun, "arm" | "right"> {
  const start = text.lastIndexOf('{"type":"result"');
  let a: ClaudeAnswer;
  try {
    a = JSON.parse(text.slice(start < 0 ? text.indexOf("{") : start)) as ClaudeAnswer;
  } catch {
    return { sent: 0, output: 0, cost: 0, turns: 0, seconds: 0, failed: text.trim().slice(0, 200) || "claude gave no answer" };
  }
  const models = Object.values(a.modelUsage ?? {});
  const u = (a.usage ?? {}) as Record<string, number>;
  const all = models.length
    ? models.map((m) => [(m.inputTokens ?? 0) + (m.cacheReadInputTokens ?? 0) + (m.cacheCreationInputTokens ?? 0), m.outputTokens ?? 0])
    : [[(u.input_tokens ?? 0) + (u.cache_read_input_tokens ?? 0) + (u.cache_creation_input_tokens ?? 0), u.output_tokens ?? 0]];
  const sum = (i: number) => all.reduce((n, m) => n + m[i], 0);
  return {
    sent: sum(0),
    output: sum(1),
    cost: a.total_cost_usd ?? 0,
    turns: a.num_turns ?? 0,
    seconds: Math.round((a.duration_ms ?? 0) / 1000),
    ...(a.is_error ? { failed: (a.result ?? "claude reported an error").slice(0, 200) } : {}),
  };
}

const git = async (dir: string, ...args: string[]) => (await run("git", ["-C", dir, ...args], { maxBuffer: 1 << 26 })).stdout;

/** A commit whose tests can check the work: the copy starts before it, and Claude does not see it. */
export async function fromCommit(repo: string, commit: string): Promise<Pick<ProveOptions, "task" | "hidden" | "ref">> {
  const sha = (await git(repo, "rev-parse", "--verify", `${commit}^{commit}`)).trim();
  const parent = (await git(repo, "rev-parse", "--verify", `${sha}^`)).trim();
  const files = (await git(repo, "show", "--format=", "--name-only", "--diff-filter=AM", sha)).split("\n").filter((f) => /(?:^|\/)(?:tests?|__tests__|spec)\/|[._-](?:test|spec)\.|(?:^|\/)test_|Tests?\.\w+$/.test(f));
  if (files.length === 0) throw new Error(`${commit} changes no test, so nothing could check the result. Choose a commit with tests, or give --task and --check.`);
  return { task: (await git(repo, "log", "-1", "--format=%B", sha)).trim(), hidden: { commit: sha, files }, ref: parent };
}

/** A copy without the project's later history, where the answer could be looked up. */
async function makeCopy(repo: string, dir: string, ref: string): Promise<void> {
  await fs.mkdir(dir, { recursive: true });
  await run("git", ["init", "-q", dir]);
  const sha = (await git(repo, "rev-parse", "--verify", `${ref}^{commit}`)).trim();
  await git(dir, "config", "core.longpaths", "true");
  // One commit only; by its number, because no branch may point at it.
  await git(dir, "fetch", "-q", "--depth", "1", "--upload-pack", "git -c uploadpack.allowAnySHA1InWant=true upload-pack", pathToFileURL(path.resolve(repo)).href, sha);
  await git(dir, "checkout", "-q", "-b", "main", "FETCH_HEAD");
}

/** Installed libraries are not in Git; both copies use the ones of the project. */
async function linkLibraries(repo: string, dir: string): Promise<void> {
  for (const name of ["node_modules", ".venv", "vendor"]) {
    const from = path.join(repo, name);
    if (!(await fs.stat(from).catch(() => null))?.isDirectory() || (await fs.stat(path.join(dir, name)).catch(() => null))) continue;
    await fs.symlink(from, path.join(dir, name), "junction");
    await fs.appendFile(path.join(dir, ".git", "info", "exclude"), `${name}\n`);
  }
}

function shell(command: string, cwd: string, timeout: number): Promise<boolean> {
  return new Promise((resolve) => {
    const p = spawn(command, { cwd, shell: true, stdio: "ignore", windowsHide: true, timeout });
    p.on("error", () => resolve(false));
    p.on("close", (code) => resolve(code === 0));
  });
}

/** Installed through npm on Windows, Claude Code is a .cmd file, which only a shell can start. */
async function findClaude(name: string): Promise<{ file: string; shell: boolean }> {
  if (process.platform !== "win32") return { file: name, shell: false };
  const found = /[\\/]/.test(name) ? [name] : (await run("where.exe", [name]).catch(() => ({ stdout: "" }))).stdout.split(/\r?\n/).filter(Boolean);
  const file = found.find((f) => /\.exe$/i.test(f)) ?? found.find((f) => /\.(?:cmd|bat)$/i.test(f)) ?? name;
  return { file, shell: /\.(?:cmd|bat)$/i.test(file) };
}

async function askClaude(o: ProveOptions, cwd: string, settings: string): Promise<string> {
  const { file, shell } = await findClaude(o.claude);
  const args = ["-p", "--output-format", "json", "--permission-mode", "acceptEdits", "--allowedTools", "Bash,PowerShell,Read,Edit,Write,Glob,Grep,mcp__ctx-compile", "--settings", settings];
  if (o.model) args.push("--model", o.model);
  if (o.maxUsd) args.push("--max-budget-usd", String(o.maxUsd));
  const quoted = (a: string) => `"${a.replace(/"/g, "")}"`;
  return new Promise((resolve) => {
    const p = spawn(shell ? quoted(file) : file, shell ? args.map(quoted) : args, { cwd, shell, stdio: ["pipe", "pipe", "pipe"], windowsHide: true, timeout: TASK_TIMEOUT_MS });
    let out = "";
    let err = "";
    p.stdout.on("data", (d) => (out += d));
    p.stderr.on("data", (d) => (err += d));
    p.stdin.on("error", () => undefined);
    p.on("error", (e) => resolve(`could not start ${o.claude}: ${e.message}`));
    p.on("close", () => resolve(out || err));
    // Through its input, so that no shell reads the task.
    p.stdin.end(o.task);
  });
}

export async function prove(repo: string, o: ProveOptions): Promise<Proof> {
  const root = path.resolve(repo);
  const work = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-prove-"));
  const runs: ProveRun[] = [];
  const settings = path.join(work, "settings.json");
  await fs.writeFile(settings, JSON.stringify({ enableAllProjectMcpServers: true }));
  try {
    for (let i = 0; i < o.runs * 2; i++) {
      // without, with, with, without, ...: what changes over time hits both sides alike.
      const arm = [0, 3].includes(i % 4) ? "without" : "with";
      const dir = path.join(work, `${i}`);
      await makeCopy(root, dir, o.ref);
      await linkLibraries(root, dir);
      if (arm === "with") {
        await runSetup(dir, { dryRun: false, hooks: true, statusLine: false, panel: false });
        if (o.off?.length) await switchOff(dir, o.off, os.homedir());
        await git(dir, "add", "-A");
        await git(dir, "-c", "user.name=prove", "-c", "user.email=prove@localhost", "commit", "-q", "--allow-empty", "-m", "Set up CTXbuddy");
      }
      o.onStep?.(`run ${i + 1} of ${o.runs * 2}, ${arm} CTXbuddy`);
      const result = readAnswer(await askClaude(o, dir, settings));
      if (result.failed && runs.length === 0 && result.sent === 0) throw new Error(`Claude could not start the task: ${result.failed}`);
      if (o.hidden) {
        for (const f of o.hidden.files) {
          await fs.mkdir(path.dirname(path.join(dir, f)), { recursive: true });
          await fs.writeFile(path.join(dir, f), (await run("git", ["-C", root, "show", `${o.hidden.commit}:${f}`], { encoding: "buffer", maxBuffer: 1 << 26 })).stdout);
        }
      }
      const right = o.check ? await shell(o.check, dir, CHECK_TIMEOUT_MS) : null;
      runs.push({ arm, ...result, right });
      o.onStep?.(`  ${result.sent.toLocaleString("en-US")} tokens sent, $${result.cost.toFixed(3)}, ${result.turns} turns, result ${right === null ? "not checked" : right ? "right" : "wrong"}`);
    }
    return judge(runs);
  } finally {
    await removeCopies(work);
  }
}

/** The links go first, so that nothing behind them can be deleted. */
async function removeCopies(work: string): Promise<void> {
  for (const copy of await fs.readdir(work).catch(() => [] as string[])) {
    for (const name of ["node_modules", ".venv", "vendor"]) {
      const link = path.join(work, copy, name);
      if ((await fs.lstat(link).catch(() => null))?.isSymbolicLink()) await fs.unlink(link);
    }
  }
  await fs.rm(work, { recursive: true, force: true, maxRetries: 5, retryDelay: 300 }).catch(() => undefined);
}

export function formatProof(p: Proof): string {
  const n = (v: number) => Math.round(v).toLocaleString("en-US");
  const share = (v: number, digits: number) => `${Math.abs(v * 100).toFixed(digits)}% ${v < 0 ? "more" : "less"}`;
  const row = (name: string, c: Compared, show: (v: number) => string) =>
    `  ${name.padEnd(22)} ${show(c.without).padStart(12)} ${show(c.with).padStart(12)}   ${share(c.saved, 1)}${c.range ? ` (${share(c.range[0], 0)} to ${share(c.range[1], 0)})` : ""}`;
  const right = (arm: ProveRun["arm"]) => {
    const all = p.runs.filter((r) => r.arm === arm);
    return `${all.filter((r) => !r.failed && r.right !== false).length} of ${all.length}`;
  };
  const checked = p.runs.some((r) => r.right !== null);
  return [
    `${p.verdict}: ${p.why}`,
    "",
    `  ${"Average per run".padEnd(22)} ${"without".padStart(12)} ${"with".padStart(12)}`,
    row("Tokens sent", p.sent, n),
    row("Cost, list prices", p.cost, (v) => `$${v.toFixed(3)}`),
    `  ${(checked ? "Right results" : "Finished (no check)").padEnd(22)} ${right("without").padStart(12)} ${right("with").padStart(12)}`,
    "",
    "The numbers come from Claude Code's own answer. In brackets: the range that holds in 95 of 100 such measurements.",
  ].join("\n");
}
