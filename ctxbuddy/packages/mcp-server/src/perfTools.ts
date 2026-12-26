import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { ContextCompiler } from "@ctx-compile/compiler";
import type { EvidencePacket } from "@ctx-compile/contract";
import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { appCommand, configForRun, readAppConfig, type AppConfig } from "./appConfig.js";
import {
  addNote,
  askToApprove,
  checkApproval,
  CLI_PATH,
  diagnoseArgs,
  ensurePerfDir,
  JobManager,
  locateJar,
  locateRunnerJar,
  normalizePage,
  packetWarnings,
  proveArgs,
  readEvidence,
  scanArgs,
  sustainArgs,
  writeDiagnosisPackets,
  type Job,
} from "./devbuddy.js";
import { copyAt, proofBase } from "./proofBase.js";
import { waitForQuiet } from "./quiet.js";
import { storeDir } from "./store.js";
import { explainPackets } from "./traceRun.js";

type Text = { content: { type: "text"; text: string }[]; isError?: boolean };
const text = (t: string, isError = false): Text => ({ content: [{ type: "text", text: t }], ...(isError ? { isError } : {}) });

const NO_JAR =
  "DevBuddy is not built. Set DEVBUDDY_JAR to devbuddy-agent.jar, or build it next to this repo: " +
  "`runner/mvnw -f runner/pom.xml install && agent/mvnw -f agent/pom.xml package` in ../devbuddy.";

/** The parts of a packet a reader needs; the file in .perf/evidence has all of it. */
export function shortPacket(p: EvidencePacket) {
  const load = (l: NonNullable<EvidencePacket["levels"]>[number]) =>
    `${l.users !== undefined ? `${l.users} users` : `${l.ratePerSecond}/s`}: p95 ${l.p95Ms} ms${l.errors ? `, ${l.errors} of ${l.requests} failed` : ""}`;
  const { schemaVersion: _v, runId: _r, producer: _p, repo: _repo, createdAt: _c, endpoint, levels, ...rest } = p;
  return { page: `${endpoint.method} ${endpoint.path}`, ...(levels ? { load: levels.map(load) } : {}), ...rest };
}

export function jobView(job: Job, tail = 12) {
  return {
    jobId: job.id,
    kind: job.kind,
    label: job.label,
    state: job.state,
    startedAt: job.startedAt,
    endedAt: job.endedAt,
    exitCode: job.exitCode,
    note: job.note,
    // DevBuddy marks proof progress with "Proof: "; keep those plus the tail.
    progress: job.lines.filter((l) => l.startsWith("Proof: ")).slice(-15),
    lastLines: job.lines.slice(-tail),
    evidence: job.evidence,
  };
}

/** One code map per project, kept outside it: DevBuddy refuses a map inside the scanned folder. */
export function graphFile(repoPath: string): string {
  const id = createHash("sha1").update(path.resolve(repoPath).toLowerCase()).digest("hex").slice(0, 16);
  const dir = path.join(storeDir(), "graphs");
  fs.mkdirSync(dir, { recursive: true });
  return path.join(dir, `${id}.rl`);
}

/** Why DevBuddy would refuse to prove from this folder, naming the files; null when it is clean. */
export function uncommitted(repoPath: string): string | null {
  const git = spawnSync("git", ["status", "--porcelain"], { cwd: repoPath, encoding: "utf-8", windowsHide: true });
  if (git.status !== 0) return "prove_fix compares two commits, so the project must be a git repository with the fix on a branch.";
  const files = git.stdout.split("\n").filter(Boolean).map((l) => l.slice(3));
  if (files.length === 0) return null;
  const more = files.length > 5 ? ` and ${files.length - 5} more` : "";
  return (
    `The folder has uncommitted changes (${files.slice(0, 5).join(", ")}${more}). prove_fix compares two commits, ` +
    "so these changes would not be tested: commit or stash them first."
  );
}

/** sustain, diagnose, prove_fix, job_status, read_evidence. Long runs are background jobs so editors don't time out. */
export function registerPerfTools(
  server: McpServer,
  jobs = new JobManager(undefined, undefined, undefined, waitForQuiet),
  jarFinder = () => locateJar(),
  compiler = new ContextCompiler()
): JobManager {
  server.tool(
    "sustain",
    "Can one page sustain N users? Use it for questions like \"can the orders page handle 10000 users?\". DevBuddy builds and starts the app from devbuddy.yml on this machine, warms it up, sends the requests that many people make (one click every 10 seconds each) at a fixed rate, measures twice, and answers CAN, CANNOT or NOT KNOWN with the likely cause. Measured by code, no AI: report its answer and reason as they are, and never turn NOT KNOWN into a yes or no. GET pages only, never pages that call a real payment or e-mail service. Background job of 2 to 5 minutes; poll job_status. Needs an approval covering the page.",
    {
      repoPath: z.string().describe("Absolute path to the app's repository"),
      endpoint: z.string().describe('The page with a real address, like "GET /orders/7"'),
      users: z.number().int().min(1).max(1_000_000_000).describe("How many people use the app at the same time"),
      targetP95Ms: z.number().positive().max(60_000).optional().describe("The slowest 5% must answer within this; default: from the config"),
      configPath: z.string().default("devbuddy.yml").describe("DevBuddy config, relative to repoPath"),
    },
    async ({ repoPath, endpoint, users, targetP95Ms, configPath }) => {
      const jar = jarFinder();
      if (!jar) return text(NO_JAR, true);
      const page = normalizePage(endpoint);
      if (!page.startsWith("GET ")) return text(`${page} may create or change data on every request, so only GET pages can be tested this way.`, true);
      if (/[{}<>]|\/:/.test(page)) return text(`Give a real address instead of ${page}, for example with an id that exists.`, true);
      const refusal = await checkApproval(repoPath, [page]);
      if (refusal) return text(refusal, true);
      try {
        readAppConfig(path.resolve(repoPath, configPath)); // a missing file is said at once, not by the job
      } catch (e) {
        return text((e as Error).message, true);
      }
      const args = sustainArgs(jar, { repoPath, configPath, page, users, targetP95Ms });
      const job = jobs.start("sustain", repoPath, `${page} with ${users} users`, args);
      return text(JSON.stringify({ jobId: job.id, state: job.state, poll: "job_status" }));
    }
  );

  server.tool(
    "diagnose",
    "Run DevBuddy's deterministic load test (no AI) on the app described by devbuddy.yml, on this machine only. Set `users` to choose how many simulated users it steps up to. Starts a background job and returns its jobId; poll job_status. Writes one evidence packet per endpoint to .perf/evidence, with the likely cause: on Node and Python (3.12+, Flask or FastAPI) it traces a few requests and names the function that ran too often or too long. Needs an approval in .perf/approval.json.",
    {
      repoPath: z.string().describe("Absolute path to the app's repository (where .perf/ lives)"),
      configPath: z.string().default("devbuddy.yml").describe("DevBuddy config, relative to repoPath"),
      users: z
        .number()
        .int()
        .min(1)
        .max(10000)
        .optional()
        .describe("Step up to this many simulated users (load.targetUsers); default: the config's value"),
    },
    async ({ repoPath, configPath, users }) => {
      const jar = jarFinder();
      if (!jar) return text(NO_JAR, true);
      const refusal = await diagnoseApproval(repoPath);
      if (refusal) return text(refusal, true);
      const runId = `diag-${new Date().toISOString().replace(/[-:]/g, "").replace(/\..*$/, "")}`;
      const reportDir = ensurePerfDir(repoPath, path.join("reports", runId));
      let cfg: AppConfig;
      const runConfig = path.join(ensurePerfDir(repoPath, "configs"), `${runId}.yml`);
      try {
        cfg = readAppConfig(path.resolve(repoPath, configPath));
        fs.writeFileSync(runConfig, configForRun(cfg.file, CLI_PATH, users), "utf-8");
      } catch (e) {
        return text((e as Error).message, true);
      }
      const label = `diagnose ${configPath}${users !== undefined ? ` up to ${users} users` : ""}`;
      const args = diagnoseArgs(jar, { repoPath, configPath: runConfig }, reportDir);
      const job = jobs.start("diagnose", repoPath, label, args, async (j) => {
        if (j.exitCode !== 0) return;
        const files = await writeDiagnosisPackets(repoPath, reportDir, runId);
        j.evidence.push(...files);
        j.lines.push("Looking for the cause: a few traced requests and the code behind each page.");
        const note = await explainPackets(compiler, repoPath, cfg, files, runId);
        if (note) addNote(j, note);
      });
      return text(JSON.stringify({ jobId: job.id, state: job.state, poll: "job_status" }));
    }
  );

  server.tool(
    "prove_fix",
    "Prove a fix with DevBuddy (steps through 10, 25, 50 and 100 users; DevBuddy's --prove has no option to change that yet): builds the before and after (git ref) in separate worktrees, runs the tests and the same step-up load on both, compares responses (values, row counts, order) and returns a code-computed verdict: PROVEN, IMPROVED, NO REAL CHANGE, WORSE or BROKE SOMETHING. The rest is read from devbuddy.yml, so repoPath, endpoint and ref are enough. It compares with the open commit or, when the fix itself is open, the commit where it left the main branch, so there is no need to switch branches. The code map and the packages of each copy are made automatically. Background job; poll job_status. Needs an approval covering the endpoint and a folder without uncommitted changes.",
    {
      repoPath: z.string().describe("Absolute path to the app's repository"),
      endpoint: z.string().describe('The page to prove, like "POST /checkout"'),
      ref: z.string().describe("Branch or commit with the fix, like fix/batch-query"),
      base: z.string().optional().describe("Branch or commit to compare with; only needed when the default is not the version you want"),
      configPath: z.string().default("devbuddy.yml").describe("DevBuddy config, relative to repoPath"),
      graph: z.string().optional().describe("DevBuddy code graph (.rl); default: made for this run"),
      baseUrl: z.string().optional().describe("Where the app answers; default: localhost and the config's port"),
      appStart: z.string().optional().describe("Command that starts the app in each copy; default: from the config"),
      appReadyPath: z.string().optional().describe("Health path to wait for; default: from the config"),
      appReadyLog: z
        .string()
        .optional()
        .describe("Text in the app's log that means it is really ready (use it when the app answers before its data is loaded)"),
      testCmd: z.string().optional().describe("Test command run before and after; default: from the config"),
      targetP95Ms: z.number().positive().optional().describe("p95 goal in ms; default: from the config"),
      body: z.string().optional().describe('JSON request body for POST/PUT pages, like {"cartId":1}'),
    },
    async (input) => {
      const jar = jarFinder();
      if (!jar) return text(NO_JAR, true);
      let cfg: AppConfig | null = null;
      try {
        cfg = readAppConfig(path.resolve(input.repoPath, input.configPath));
      } catch (e) {
        if (!input.baseUrl || !input.appStart) return text((e as Error).message, true);
      }
      // The app may live in a sub folder of the repo; the copies are of the whole repo.
      const sub = cfg ? path.relative(path.resolve(input.repoPath), cfg.appDir).replace(/\\/g, "/") : "";
      const page = normalizePage(input.endpoint);
      const baseUrl = input.baseUrl ?? cfg!.baseUrl;
      if (!/^https?:\/\/(localhost|127\.0\.0\.1|\[::1\])(:\d+)?(\/|$)/.test(baseUrl)) {
        return text("baseUrl must be on this machine (localhost / 127.0.0.1); DevBuddy only sends load to loopback.", true);
      }
      const refusal = await checkApproval(input.repoPath, [input.endpoint]);
      if (refusal) return text(refusal, true);
      let bodyFile = cfg?.bodies[page];
      if (input.body !== undefined) {
        try {
          JSON.parse(input.body);
        } catch {
          return text("body must be valid JSON", true);
        }
        bodyFile = path.join(ensurePerfDir(input.repoPath, "bodies"), `${Date.now()}.json`);
        fs.writeFileSync(bodyFile, input.body, "utf-8");
      }
      let args: string[];
      let prepare: string[] | undefined;
      let before: ReturnType<typeof proofBase>;
      let copy: ReturnType<typeof copyAt> | undefined;
      try {
        const dirty = input.graph ? null : uncommitted(input.repoPath);
        if (dirty) return text(dirty, true);
        const runner = input.graph ? null : locateRunnerJar(jar);
        if (!input.graph && !runner) return text(NO_JAR.replace("devbuddy-agent.jar", "devbuddy-agent.jar (and DEVBUDDY_RUNNER_JAR)"), true);
        const graph = input.graph ?? graphFile(input.repoPath);
        prepare = runner ? scanArgs(runner, path.resolve(input.repoPath), page, graph) : undefined;
        args = proveArgs(jar, {
          repoPath: input.repoPath,
          ref: input.ref,
          page,
          graph,
          baseUrl,
          appStart: input.appStart ?? appCommand(CLI_PATH, "start-app", cfg!.file, sub),
          appReadyPath: input.appReadyPath ?? (input.appStart ? undefined : cfg?.healthPath),
          appReadyLog: input.appReadyLog ?? (input.appStart ? undefined : cfg?.logLine),
          // A copy first installs its packages, so give it longer than the config does.
          appReadyTimeoutS: input.appStart || !cfg ? undefined : Math.max(cfg.readyTimeoutSeconds, 300),
          testCmd: input.testCmd ?? (cfg?.testCommand ? appCommand(CLI_PATH, "test-app", cfg.file, sub) : undefined),
          targetP95Ms: input.targetP95Ms ?? cfg?.targetP95Ms,
          bodyFile,
        });
        before = proofBase(input.repoPath, input.ref, input.base);
        if (before) copy = copyAt(input.repoPath, before.commit);
      } catch (e) {
        return text((e as Error).message, true);
      }
      const job = jobs.start("prove_fix", input.repoPath, `prove ${page} @ ${input.ref}`, args, undefined, prepare, copy);
      return text(JSON.stringify({ jobId: job.id, state: job.state, before: before?.label ?? "the open commit", poll: "job_status" }));
    }
  );

  server.tool(
    "job_status",
    "Progress of a sustain / diagnose / prove_fix job. Waits up to `wait` seconds for it to end, so call it again rather than sleeping. When done, includes the evidence. Without jobId, lists recent jobs.",
    {
      jobId: z.string().optional(),
      tail: z.number().int().min(0).max(200).optional().describe("How many last output lines to include (default: 3 while running, 12 at the end)"),
      wait: z.number().int().min(0).max(50).optional().describe("Seconds to wait for the end (default 45)"),
    },
    async ({ jobId, tail, wait }) => {
      if (!jobId) return text(JSON.stringify(jobs.list().map((j) => jobView(j, 0))));
      const job = jobs.get(jobId);
      if (!job) return text(`No job ${jobId} in this server session.`, true);
      const until = Date.now() + (wait ?? 45) * 1000;
      while (job.state === "running" && Date.now() < until) await new Promise((r) => setTimeout(r, 250));
      const running = job.state === "running";
      const view: Record<string, unknown> = jobView(job, tail ?? (running ? 3 : 12));
      if (job.state !== "running" && job.evidence.length) {
        const { entries } = await readEvidence(job.repoPath);
        const mine = entries.filter((e) => job.evidence.includes(e.file)).map((e) => e.packet);
        view.packets = mine.map(shortPacket);
        const warnings = mine.flatMap((p) => packetWarnings(p).map((w) => `${p.endpoint.method} ${p.endpoint.path}: ${w}`));
        if (warnings.length) view.warnings = warnings;
      }
      return text(JSON.stringify(view));
    }
  );

  server.tool(
    "read_evidence",
    "Latest evidence packets (diagnoses and proofs) in <repoPath>/.perf/evidence, newest first, optionally for one endpoint pattern like \"GET /cart/*\".",
    {
      repoPath: z.string(),
      endpoint: z.string().optional(),
      limit: z.number().int().min(1).max(50).optional(),
    },
    async ({ repoPath, endpoint, limit }) => {
      const { entries, skipped } = await readEvidence(repoPath, endpoint);
      return text(
        JSON.stringify({
          count: entries.length,
          packets: entries.slice(0, limit ?? 10).map((e) => ({ file: e.file, createdAt: e.packet.createdAt, ...shortPacket(e.packet) })),
          ...(skipped.length > 0 ? { skipped } : {}),
        })
      );
    }
  );

  return jobs;
}

/** A diagnosis tests every page in the config, so the approval must cover all of them ("*"). */
async function diagnoseApproval(repoPath: string): Promise<string | null> {
  const r = await checkApproval(repoPath, ["*"]);
  if (r && r.includes("is not in the approved endpoints")) {
    return `diagnose load-tests every page in the config, so the approval must include "*". ${askToApprove(repoPath, ["*"])}`;
  }
  return r;
}
