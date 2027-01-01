import { spawn, spawnSync, type ChildProcess } from "node:child_process";
import { randomBytes } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { ANSWER_MS, askPerson, automatic, passQuestions, type Answer, type Asker, type Question } from "./askPerson.js";
import { BEGIN, FORMAT, LIMITS } from "./checkAppText.js";
import { devbuddyEnv, locateJar } from "./devbuddy.js";
import { raisePriority, realJava } from "./quiet.js";
import { storeDir } from "./store.js";

/**
 * "Check my app": Claude writes what people can do and what must stay true, DevBuddy tries it in a safe copy and judges by
 * code, and the person answers in Claude Code's question window. Claude gets names, status codes and counts only.
 */

const MAX_STORIES = 5;
/** A question that nobody came for is a no, so no copy waits for ever. */
const WAITS_MS = 30 * 60_000;
const RUN = "Run it";
const SKIP = "Skip";
const NORMAL = "This is normal in my app";

export type SpawnCheck = (args: string[], cwd: string) => Pick<ChildProcess, "stdin" | "stdout" | "stderr" | "on" | "pid">;

const spawnJava: SpawnCheck = (args, cwd) => {
  const child = spawn(realJava(process.env.DEVBUDDY_JAVA || "java"), args, {
    cwd,
    env: devbuddyEnv(process.env),
    stdio: ["pipe", "pipe", "pipe"],
    windowsHide: true,
  });
  raisePriority(child.pid);
  return child;
};

interface Story {
  story: string;
  first: string;
  second: string;
  customers: 1 | 2;
}

interface CheckJob {
  id: string;
  kind: "try" | "run";
  repoPath: string;
  dir: string;
  start: string;
  state: "running" | "done" | "failed";
  lines: string[];
  waiting?: { question: Question; give: (a: Answer) => void };
  stories: { story: Story; answer: string }[];
}

/** Long lists of fields: only in the saved report. */
const ONLY_SAVED = /^(?: {4}Not watched, a lost change here would not be seen: |Changes every time, so not compared: |Ignored by the rules file: )/;
/** DevBuddy's one line for the person about what no rule watches. */
const fields = (job: CheckJob): string | undefined => job.lines.find((l) => l.startsWith("Fields: "))?.slice("Fields: ".length);

const testName = (s: Story): string => `${s.first} + ${s.second} (${s.customers === 1 ? "same customer" : "two customers"})`;
const pairs = (all: Story[]): string => JSON.stringify(all.map(({ first, second, customers }) => ({ first, second, customers })));

export class CheckJobs {
  private jobs = new Map<string, CheckJob>();

  constructor(private readonly spawnFn: SpawnCheck = spawnJava, private readonly waitsMs = WAITS_MS) {}

  get(id: string): CheckJob | undefined {
    return this.jobs.get(id);
  }

  /** Finished tries of a project, in this session. */
  tries(repoPath: string): number {
    return [...this.jobs.values()].filter((j) => j.kind === "try" && j.state === "done" && j.repoPath === repoPath).length;
  }

  busy(): CheckJob | undefined {
    return [...this.jobs.values()].find((j) => j.state === "running");
  }

  /** Writes the files outside the project and starts DevBuddy, which asks before it does anything. */
  start(kind: CheckJob["kind"], jar: string, repoPath: string, files: Record<string, string | undefined>, start: string, stories: CheckJob["stories"] = []): CheckJob {
    const id = `check-${kind}-${new Date().toISOString().replace(/[-:]/g, "").replace(/\..*$/, "")}-${randomBytes(2).toString("hex")}`;
    const dir = path.join(storeDir(), "checks", id);
    fs.mkdirSync(dir, { recursive: true });
    const args = ["-jar", jar, "consistency", kind === "try" ? "try" : "check", "--ask-lines", "--repo", repoPath];
    for (const [name, text] of Object.entries(files)) {
      if (text === undefined) continue;
      fs.writeFileSync(path.join(dir, `${name}.yml`), text, "utf-8");
      args.push(`--${name}`, path.join(dir, `${name}.yml`));
    }
    if (start) args.push("--start", start);
    const job: CheckJob = { id, kind, repoPath, dir, start, state: "running", lines: [], stories };
    this.jobs.set(id, job);
    const line = (l: string) => {
      if (l.trim() && job.lines.length < 2000) job.lines.push(l);
    };
    const end = (state: CheckJob["state"]) => {
      if (job.state !== "running") return;
      job.state = state;
      job.waiting = undefined;
      fs.writeFileSync(path.join(dir, "report.txt"), `${job.lines.join("\n")}\n`, "utf-8");
    };
    try {
      const child = this.spawnFn(args, repoPath);
      passQuestions(child, (question) => this.wait(job, question), line);
      child.stderr?.on("data", (c: Buffer | string) => String(c).split(/\r?\n/).forEach((l) => l.startsWith("consistency: ") && line(l)));
      child.stdin?.on("error", () => undefined); // it ended before the answer came
      child.on("error", (e) => {
        line(`DevBuddy could not start java: ${e.message}`);
        end("failed");
      });
      child.on("close", (code) => end(code === 0 || code === 4 ? "done" : "failed"));
    } catch (e) {
      line(`DevBuddy could not start java: ${(e as Error).message}`);
      end("failed");
    }
    return job;
  }

  /** Until a tool call comes that can show the question. */
  private wait(job: CheckJob, question: Question): Promise<Answer> {
    return new Promise((resolve) => {
      const give = (a: Answer) => {
        clearTimeout(late);
        job.waiting = undefined;
        resolve(a);
      };
      const late = setTimeout(() => give({ yes: false, why: "nobody answered the question, which counts as a no" }), this.waitsMs);
      late.unref?.();
      job.waiting = { question, give };
    });
  }
}

/** Shows what waits for the person, and waits for the end at most `ms`, not counting the person's time. */
export async function attend(server: Asker, job: CheckJob, mode: string | null, ms: number): Promise<string | null> {
  let until = Date.now() + ms;
  while (job.state === "running" && Date.now() < until) {
    const w = job.waiting;
    if (w) {
      if (mode) return mode; // nothing is answered: the question stays for the next call
      const from = Date.now();
      const words = new Map(job.stories.map((s) => [testName(s.story), s.story.story]));
      const covers = w.question.covers.map((c) => {
        const story = words.get(/^Test: (.*), up to \d+ runs$/.exec(c)?.[1] ?? "");
        return story ? `${c}: ${story}` : c;
      });
      w.give(await askPerson(server, { ...w.question, covers }, null, ANSWER_MS));
      until += Date.now() - from;
    }
    await new Promise((r) => setTimeout(r, 100));
  }
  return null;
}

function view(job: CheckJob, mode: string | null): string {
  const out: string[] = [`jobId: ${job.id}`, `state: ${job.waiting ? "waiting for the person" : job.state}`];
  if (mode) out.push(`NOT ASKED YET: ${mode}`);
  for (const s of job.stories) out.push(`Story "${s.story.story}" = ${testName(s.story)}: ${s.answer === RUN ? "chosen" : s.answer === SKIP ? "NOT TESTED, the person skipped it" : "HIDDEN, the person called it normal"}`);
  out.push(...(job.state === "running" ? job.lines.slice(-4) : job.lines.filter((l) => !ONLY_SAVED.test(l))));
  if (job.state !== "running") out.push(`Full report, with every field that was not watched: ${path.join(job.dir, "report.txt")}`);
  if (job.state === "running") out.push(mode ? "Tell the person this, and call check_app_status after they changed it." : "Call check_app_status with this jobId until the state is done or failed.");
  else out.push(LIMITS);
  return out.join("\n");
}

/** What the person wants with each story; null when there was no clear answer. */
async function choose(server: Asker, stories: Story[], notWatched: string): Promise<string[] | null> {
  const properties: Record<string, unknown> = {};
  stories.forEach((s, i) => {
    properties[`story${i + 1}`] = { type: "string", title: `${i + 1}. ${s.story}`, description: testName(s), enum: [RUN, SKIP, NORMAL], default: SKIP };
  });
  try {
    const r = await server.elicitInput(
      {
        mode: "form",
        message: "What should DevBuddy test? This only chooses. Before anything runs you are asked again." + (notWatched ? `\n\n${notWatched}` : ""),
        requestedSchema: { type: "object", properties: properties as Record<string, never>, required: Object.keys(properties) },
      },
      { timeout: ANSWER_MS }
    );
    if (r.action !== "accept") return null;
    return stories.map((_, i) => String(r.content?.[`story${i + 1}`])).map((a) => (a === RUN || a === NORMAL ? a : SKIP));
  } catch {
    return null;
  }
}

/** Files that set up Claude Code or DevBuddy, in the app's folder or at the top of the repository: no code of the app. */
const SETUP = /^(?:\.mcp\.json|CLAUDE\.md|devbuddy\.yml|\.claude\/.*|\.perf\/.*)$/;

/** Why DevBuddy would refuse this folder; null when it may go on. Names only. */
export function changed(repoPath: string): string | null {
  const git = (...args: string[]) => spawnSync("git", ["-c", "core.quotePath=false", ...args], { cwd: repoPath, encoding: "utf-8", windowsHide: true });
  const top = git("rev-parse", "--show-toplevel");
  if (top.error) return "git could not be run. Is it installed?";
  if (top.status !== 0) {
    if (!/safe\.directory/.test(top.stderr)) return "This folder is not in a git repository, and DevBuddy makes its safe copy from git.";
    return `git refuses this folder, because another user of this computer owns it. If the person trusts it, they can run this themselves, don't run it for them: git config --global --add safe.directory "${repoPath.replace(/\\/g, "/")}"`;
  }
  const root = top.stdout.trim();
  const prefix = git("rev-parse", "--show-prefix").stdout.trim();
  const status = git("status", "--porcelain");
  if (status.status !== 0) return "git could not say what has changed in this folder.";
  const files = status.stdout
    .split("\n")
    .filter(Boolean)
    .map((l) => ({ added: l.startsWith("?? "), name: l.slice(3).replace(/^"|"$/g, "") }))
    .filter(({ added, name }) => !(added && name.endsWith("/") && fs.existsSync(path.join(root, name, "pyvenv.cfg"))))
    .filter(({ name }) => name.includes(" -> ") || !(SETUP.test(name) || (name.startsWith(prefix) && SETUP.test(name.slice(prefix.length)))))
    .map(({ name }) => name);
  if (files.length === 0) return null;
  return `There are changes that are not in git (${files.slice(0, 5).join(", ")}${files.length > 5 ? ` and ${files.length - 5} more` : ""}). The person must commit or stash them first; don't do it yourself.`;
}

type Text = { content: { type: "text"; text: string }[]; isError?: boolean };
const text = (t: string, isError = false): Text => ({ content: [{ type: "text", text: t }], ...(isError ? { isError } : {}) });
const NO_JAR = "DevBuddy is not built: devbuddy-agent.jar was not found.";

export function registerCheckAppTools(mcp: McpServer, jobs = new CheckJobs(), jarFinder: () => string | null = () => locateJar(), waitMs = 45_000): CheckJobs {
  const server = mcp.server as unknown as Asker;
  const repoPath = z.string().describe("Absolute path to the app's repository");

  mcp.tool(
    "check_app_begin",
    "First step of \"check my app\": finds wrong data that appears only when people act at the same moment, on a safe local copy. Returns which apps are supported, what to tell the person before reading any code, and how to write the actions and rules. Changes nothing.",
    { repoPath },
    async ({ repoPath }) => {
      if (!jarFinder()) return text(NO_JAR, true);
      const why = fs.existsSync(repoPath) ? changed(path.resolve(repoPath)) : "This folder does not exist.";
      return text([BEGIN, ...(why ? [`STOP HERE: ${why}`] : []), LIMITS, FORMAT].join("\n\n"), why !== null);
    }
  );

  mcp.tool(
    "check_app_try",
    "Second step: DevBuddy asks the person, makes a safe copy, starts the app there and does every action once, alone. Returns which actions work, which tables each one reads and writes, and which pairs are worth a test, the worst harm first. Correct an action that failed and call it again; DevBuddy counts and allows three corrections for each. Names, status codes and counts only.",
    {
      repoPath,
      actions: z.string().max(50_000).describe("The actions as YAML, as check_app_begin describes; without pairs"),
      rules: z.string().max(50_000).describe("The rules as YAML"),
      postgres: z.string().max(10_000).optional().describe("For an app with PostgreSQL: env and commands as YAML"),
      start: z.string().max(500).optional().describe("The start command, when it isn't the usual one"),
    },
    async ({ repoPath, actions, rules, postgres, start }) => {
      const mode = automatic();
      const jar = jarFinder();
      if (!jar) return text(NO_JAR, true);
      if (mode) return text(`Nothing was started. ${mode}`, true);
      if (/^(pairs|normal)\s*:/m.test(actions)) return text("Leave pairs and normal out of the actions: the person chooses them in the next step.", true);
      const why = changed(path.resolve(repoPath));
      if (why) return text(why, true);
      if (jobs.busy()) return text(`Another check is running: ${jobs.busy()!.id}. Call check_app_status.`, true);
      const job = jobs.start("try", jar, path.resolve(repoPath), { actions: actions.replace(/^---\s*\n/, ""), rules, postgres }, start ?? "");
      return text(view(job, await attend(server, job, mode, waitMs)));
    }
  );

  mcp.tool(
    "check_app_run",
    `Third step: shows the person up to ${MAX_STORIES} short stories, each with "${RUN}", "${SKIP}" or "${NORMAL}", and then tests exactly the chosen ones in a new safe copy, after the person's yes. Code decides what is wrong, no AI. Report its result as it is, with everything that was not tested, not watched or hidden.`,
    {
      tryId: z.string().describe("The jobId of the finished check_app_try"),
      stories: z
        .array(
          z.object({
            story: z.string().min(5).max(140).describe("One short plain sentence about two things that happen at the same moment"),
            first: z.string().describe("Name of an action"),
            second: z.string().describe("Name of an action; the same one is allowed"),
            customers: z.union([z.literal(1), z.literal(2)]).describe("1: one customer does both; 2: two customers"),
          })
        )
        .min(1)
        .max(MAX_STORIES),
    },
    async ({ tryId, stories }) => {
      const mode = automatic();
      const jar = jarFinder();
      if (!jar) return text(NO_JAR, true);
      if (mode) return text(`Nothing was started. ${mode}`, true);
      const tried = jobs.get(tryId);
      if (!tried || tried.kind !== "try" || tried.state !== "done") return text("Finish check_app_try first, in this session.", true);
      const clean = stories.map((s) => ({ ...s, story: s.story.replace(/\s+/g, " ").trim() }));
      if (new Set(clean.map(testName)).size < clean.length) return text("Two stories are the same test.", true);
      if (jobs.busy()) return text(`Another check is running: ${jobs.busy()!.id}. Call check_app_status.`, true);
      if (!server.getClientCapabilities()?.elicitation) return text("This program can't show a question window, so nobody can choose, and nothing was run.", true);
      const important = /^[1-9]\d* important/.test(fields(tried) ?? "");
      if (important && jobs.tries(tried.repoPath) < 2) {
        return text(`Not yet. ${fields(tried)} Add rules for the important ones, or put those that don't matter on the ignore list of the rules, and call check_app_try again. What is still not watched after that is shown to the person.`, true);
      }
      const answers = await choose(server, clean, fields(tried) ?? "");
      if (!answers) return text("The person closed the question or nobody answered, which counts as a no. Nothing was run.");
      const of = (a: string) => clean.filter((_, i) => answers[i] === a);
      if (of(RUN).length === 0) return text("The person chose no test, so nothing was run, and nothing was remembered as normal.");
      const read = (name: string) => (fs.existsSync(path.join(tried.dir, name)) ? fs.readFileSync(path.join(tried.dir, name), "utf-8") : undefined);
      const actions = `pairs: ${pairs(of(RUN))}\n${of(NORMAL).length ? `normal: ${pairs(of(NORMAL))}\n` : ""}${read("actions.yml")}`;
      const job = jobs.start("run", jar, tried.repoPath, { actions, rules: read("rules.yml"), postgres: read("postgres.yml") }, tried.start, clean.map((story, i) => ({ story, answer: answers[i] })));
      return text(view(job, await attend(server, job, null, waitMs)));
    }
  );

  mcp.tool(
    "check_app_status",
    "Progress and result of check_app_try or check_app_run. Shows the person the question that waits for them, if there is one. Waits up to 45 seconds, so call it again instead of sleeping.",
    { jobId: z.string() },
    async ({ jobId }) => {
      const mode = automatic();
      const job = jobs.get(jobId);
      if (!job) return text("No such check in this session.", true);
      return text(view(job, await attend(server, job, mode, waitMs)));
    }
  );
  return jobs;
}
