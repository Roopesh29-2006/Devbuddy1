import { spawn, spawnSync, type ChildProcess } from "node:child_process";
import { createHash, randomBytes } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { parse } from "yaml";
import { z } from "zod";
import { passQuestions, type Question } from "./askPerson.js";
import { BEGIN, FORMAT, LIMITS, SAY_FIRST } from "./checkAppText.js";
import { devbuddyEnv, locateJar } from "./devbuddy.js";
import { openLink, PersonPage, type After, type OpenLink, type Row, type Said, type Shown } from "./personPage.js";
import { raisePriority, realJava } from "./quiet.js";
import { storeDir } from "./store.js";

/**
 * "Check my app": Claude writes what people can do and what must stay true, DevBuddy tries it in a safe copy and judges by
 * code, and the person answers on a page in their browser. Claude gets names, status codes and counts only.
 */

const MAX_STORIES = 5;
/** As DevBuddy counts them for a full check. */
const RUNS = 60;
/** When DevBuddy gave no time for a test. */
const UNKNOWN_SECONDS = 300;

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
  stays_true: string;
  first: string;
  second: string;
  customers: 1 | 2;
}

/** The texts as they were given, not as they may be on the disk later. */
interface Files {
  actions: string;
  rules: string;
  postgres?: string;
}

interface CheckJob {
  id: string;
  kind: "try" | "run";
  repoPath: string;
  dir: string;
  files: Files;
  start: string;
  state: "asking" | "running" | "done" | "not run" | "stopped";
  /** Why nothing was run, in DevBuddy's words. */
  notRun?: string;
  lines: string[];
  stories: { story: Story; chosen: boolean; normal?: boolean }[];
  /** The question about the copy, as it was shown. */
  copy?: Question;
  /** From the yes to the end, for the time on the next page. */
  seconds: number;
}

/** Long lists of fields: only in the saved report. */
const ONLY_SAVED = /^(?: {4}Not watched, a lost change here would not be seen: |Changes every time, so not compared: |Ignored by the rules file: )/;
const fields = (job: CheckJob): string | undefined => job.lines.find((l) => l.startsWith("Fields: "))?.slice("Fields: ".length);
const testName = (s: Story): string => `${s.first} + ${s.second} (${s.customers === 1 ? "same customer" : "two customers"})`;
const ended = (j: CheckJob): boolean => j.state !== "asking" && j.state !== "running";

/** What DevBuddy makes of the same texts: a yes counts only for a question with this checksum. */
export function checksum(files: Files, start: string): string {
  const parts = [start, files.actions, files.rules, files.postgres].map((p) => (p === undefined ? "-" : `${p.replace(/\r\n/g, "\n").length}:${p.replace(/\r\n/g, "\n")}`));
  return createHash("sha256").update(`check 1\n${RUNS}\n${parts.join("\n")}\n`, "utf-8").digest("hex");
}

const minutes = (seconds: number): string => {
  const m = Math.max(1, Math.ceil(seconds / 60));
  return m === 1 ? "1 minute" : `${m} minutes`;
};

/** In the person's words. Never "failed": a no is a fine answer. */
function reason(s: Exclude<Said, { yes: true }>): string {
  switch (s.end) {
    case "no":
      return "Not run: you said no.";
    case "closed":
      return "Not run: the page was closed without an answer.";
    case "no answer":
      return "Not run: there was no answer in 10 minutes.";
    case "nothing chosen":
      return "Not run: no test was chosen.";
    default:
      return `Not run: DevBuddy's page didn't open in your browser (${s.why ?? "not known why"}).`;
  }
}

const COPY = "I test a copy. Your app and your data are not changed.";

/** What the copy is made of, which every yes covers. */
function copyLines(q: Question): string[] {
  const a = q.about ?? {};
  return [
    `Your current code, as it is in git (${a.commit ?? "the last commit"})`,
    ...(a.files?.length ? [`Files that are not in git, copied too: ${a.files.join(", ")}`] : []),
    a.postgres
      ? "The copy can use only a private, empty PostgreSQL server made for it: not your own, no mail, no other program or computer"
      : "The copy can use only its own SQLite database: no database server, no mail, no other program or computer",
  ];
}

const DONE_ONCE = "Done once in the copy: ";
const START = "Start command: ";

/** The real request behind each name, because the names are Claude's. */
function requests(files: Files): string[] {
  const all = (parse(files.actions) as { actions?: { name?: unknown; request?: unknown }[] }).actions ?? [];
  return all.map((a) => `"${String(a.name)}" is the request ${String(a.request)}`);
}

function copyPage(q: Question, files: Files): Shown {
  return {
    title: "May I copy your app and try these actions once?",
    lines: [...q.covers.filter((c) => c.startsWith(DONE_ONCE)).map((c) => `\u2022 ${c.slice(DONE_ONCE.length)}`), ...q.covers.filter((c) => c.startsWith(START)), COPY],
    covers: { title: "Your yes covers this and nothing else:", lines: [...requests(files), ...copyLines(q), ...q.covers.filter((c) => !c.startsWith(DONE_ONCE) && !c.startsWith(START))] },
    yes: "Yes",
    no: "No",
  };
}

/** What DevBuddy will say that it runs, besides the tests: the same words as it uses, so that both can be compared. */
function setupLines(files: Files, copy: Question): string[] {
  const rules = parse(files.rules) as { rules?: { name?: unknown }[]; ignore?: unknown[] };
  const next = (parse(files.actions) as { next_page?: unknown }).next_page;
  return [
    ...(rules.rules ?? []).map((r) => `Rule: ${String(r.name).trim()}`),
    ...(rules.ignore ?? []).map((i) => `Not compared, by the rules file: ${String(i)}`),
    ...(next ? [`Page opened after every try: ${String(next)}`] : []),
    ...copy.covers.filter((c) => !c.startsWith(DONE_ONCE)),
  ];
}

const testLine = (s: Story): string => `Test: ${testName(s)}, up to ${RUNS} runs`;
const sameLines = (a: string[], b: string[]): boolean => JSON.stringify([...a].sort()) === JSON.stringify([...b].sort());

/** Everything that DevBuddy's report says about one test. */
function block(lines: string[], test: string): string[] {
  const at = lines.findIndex((l) => l.startsWith(`${test}: `));
  if (at < 0) return [];
  let to = at + 1;
  while (to < lines.length && lines[to].startsWith("    ")) to++;
  return lines.slice(at, to);
}

/** One line for the person. What is not known is never called fine. */
export function result(lines: string[], test: string): { text: string; problem: boolean } {
  const b = block(lines, test);
  const head = b[0]?.slice(test.length + 2) ?? "";
  const runs = /(\d+) of \d+ runs overlapped/.exec(head)?.[1];
  const count = (word: string) => Number(b.map((l) => new RegExp(`^    (\\d+): ${word}`).exec(l)?.[1]).find(Boolean) ?? 0);
  const problem = (what: string, n: number | string) => ({ text: `Problem: ${what} in ${n} of ${runs} tries.`, problem: true });
  if (/^(?:NOT TESTED|.*NOT RELIABLE)/.test(head)) return { text: `Not known. ${head}`, problem: false };
  if (/\bINCONSISTENT\b/.test(head)) return problem("wrong data", count("inconsistent"));
  if (/\bHALF DONE\b/.test(head)) return problem("only half of it was saved", count("refused, but left"));
  const error = /(SERVER ERROR|NO ANSWER) in (\d+) of/.exec(head);
  if (error) return problem(error[1] === "NO ANSWER" ? "the app did not answer" : "a server error", error[2]);
  const apart = /ANSWER THAT NEITHER ORDER GIVES in (\d+) of/.exec(head);
  if (apart) return problem("the two got answers that don't go together", apart[1]);
  const look = /LOOK AT THIS: .* in (\d+) of/.exec(head);
  if (look) return { text: `Look at this: a page that is not normal in ${look[1]} of ${runs} tries. The data was right.`, problem: false };
  if (/^clean\b/.test(head)) return { text: `No problem found in ${runs} tries.`, problem: false };
  if (/^NOTHING WRONG/.test(head)) return { text: `No problem found in what was watched, in ${runs} tries.`, problem: false };
  const hidden = lines.find((l) => l.trim().startsWith(`${test}: HIDDEN`));
  if (hidden) return { text: "Not tested: you called this normal before.", problem: false };
  return { text: head ? `Not known. ${head}` : "Not known: there is no result.", problem: false };
}

export class CheckJobs {
  private jobs = new Map<string, CheckJob>();

  constructor(private readonly spawnFn: SpawnCheck = spawnJava, private readonly open: OpenLink = openLink, private readonly times: { answer?: number; opens?: number; closed?: number } = {}) {}

  get(id: string): CheckJob | undefined {
    return this.jobs.get(id);
  }

  /** Finished tries of a project, in this session. */
  tries(repoPath: string): number {
    return [...this.jobs.values()].filter((j) => j.kind === "try" && j.state === "done" && j.repoPath === repoPath).length;
  }

  busy(): CheckJob | undefined {
    return [...this.jobs.values()].find((j) => !ended(j));
  }

  private job(kind: CheckJob["kind"], repoPath: string, files: Files, start: string, stories: CheckJob["stories"]): CheckJob {
    const id = `check-${kind}-${new Date().toISOString().replace(/[-:]/g, "").replace(/\..*$/, "")}-${randomBytes(2).toString("hex")}`;
    const job: CheckJob = { id, kind, repoPath, dir: path.join(storeDir(), "checks", id), files, start, state: "asking", lines: [], stories, seconds: 0 };
    fs.mkdirSync(job.dir, { recursive: true });
    this.jobs.set(id, job);
    return job;
  }

  /** Every action once. The first page comes as soon as DevBuddy says what it would copy. */
  try(jar: string, repoPath: string, files: Files, start: string): CheckJob {
    const job = this.job("try", repoPath, files, start, []);
    let page: PersonPage | undefined;
    let from = Date.now();
    this.java(jar, job, async (q) => {
      // A rule that one action breaks alone is only named in the report: the person decides at the result.
      if (q.about?.kind !== "copy" || page || q.checksum !== checksum(job.files, job.start)) return false;
      page = await PersonPage.ask(copyPage(q, job.files), this.open, this.times);
      const said = await page.answer();
      if (ended(job)) return false; // DevBuddy stopped while the page waited
      if (!said.yes) {
        job.notRun = reason(said);
        return false;
      }
      from = Date.now();
      job.state = "running";
      job.copy = q;
      page.show({ title: "Thank you. I try the actions in the copy.", lines: ["Another page opens when Claude has the tests ready. You can close this one."] });
      return true;
    }).then(() => {
      job.seconds = (Date.now() - from) / 1000;
      if (job.state === "done") page?.show({ title: "The actions were tried", lines: ["Claude now writes the tests. Another page opens with them. You can close this one."] });
      else if (job.state === "stopped") page?.show({ title: "DevBuddy stopped", lines: ["The actions could not be tried. Claude tells you why. You can close this page."] });
    });
    return job;
  }

  /** The tests: first the page, and only after the yes anything else. */
  run(jar: string, tried: CheckJob, stories: Story[]): CheckJob {
    const job = this.job("run", tried.repoPath, tried.files, tried.start, stories.map((story) => ({ story, chosen: false })));
    void this.tests(jar, job, tried).catch(() => {
      if (!ended(job)) job.state = "stopped";
      job.lines.push("DevBuddy stopped because of a problem of its own.");
    });
    return job;
  }

  private async tests(jar: string, job: CheckJob, tried: CheckJob): Promise<void> {
    const stories = job.stories.map((s) => s.story);
    const times = new Map(tried.lines.flatMap((l) => {
      const m = /^Takes at most about (\d+) s: (.+)$/.exec(l);
      return m ? [[m[2], Number(m[1])] as const] : [];
    }));
    // Twice what was measured with one pair: overlapping requests wait for each other.
    const testing = stories.reduce((sum, s) => sum + 2 * (times.get(testName(s)) ?? UNKNOWN_SECONDS), 0);
    const setup = setupLines(tried.files, tried.copy!);
    const page = await PersonPage.ask(
      {
        title: "What should I test in your app?",
        lines: [],
        choices: stories.map((s) => ({ title: s.story, detail: `Must stay true: ${s.stays_true}` })),
        after: [`This takes at most about ${minutes(testing + tried.seconds)}, less with fewer tests.`, COPY],
        covers: {
          title: `Your yes covers the tests that you ticked and a new copy for them, nothing else. Each test is tried up to ${RUNS} times.`,
          lines: [...stories.map((s, i) => `Test ${i + 1}: ${testName(s)}`), ...requests(tried.files), ...copyLines(tried.copy!), ...setup, ...(fields(tried) ? [fields(tried)!] : [])],
        },
        yes: "Run these tests",
        no: "Don't run",
      },
      this.open,
      this.times
    );
    const said = await page.answer();
    if (!said.yes) {
      job.notRun = reason(said);
      this.end(job, "not run");
      return;
    }
    said.chosen.forEach((i) => (job.stories[i].chosen = true));
    const chosen = said.chosen.map((i) => stories[i]);
    job.state = "running";
    job.files = { ...tried.files, actions: `pairs: ${JSON.stringify(chosen.map(({ first, second, customers }) => ({ first, second, customers })))}\n${tried.files.actions}` };
    page.show({ title: "I am testing now", lines: [`This takes at most about ${minutes(testing + tried.seconds)}. The results come here. You can also close this page: Claude gets them too.`, COPY] });
    const agreed = checksum(job.files, job.start);
    const covers = [...chosen.map(testLine), ...setup];
    await this.java(jar, job, async (q) => {
      const changed = () => {
        job.notRun = "Not run: something changed after you saw the page, so your yes doesn't count for it. Start again with check_app_try.";
        return false;
      };
      if (q.checksum !== agreed) return changed();
      if (q.about?.kind === "copy") {
        const then = tried.copy!;
        return (JSON.stringify(q.about) === JSON.stringify(then.about) && q.question === then.question && sameLines(q.covers, then.covers.filter((c) => !c.startsWith(DONE_ONCE)))) || changed();
      }
      if (q.about?.kind !== "tests") return false;
      if (!sameLines(q.covers, covers)) return changed();
      const seconds = q.about.seconds ?? Infinity;
      if (seconds <= testing) return true;
      // The time was on the page, so a longer one needs another yes.
      job.state = "asking";
      const longer = await PersonPage.ask(
        {
          title: "It takes longer than I told you. Go on?",
          lines: [`The tests you chose take at most about ${Number.isFinite(seconds) ? minutes(seconds) : "a time I don't know"}.`, COPY],
          covers: { title: "Your yes covers this and nothing else:", lines: covers },
          yes: "Yes",
          no: "No",
        },
        this.open,
        this.times
      );
      const more = await longer.answer();
      if (ended(job)) return false;
      job.state = "running";
      if (more.yes) longer.show({ title: "Thank you", lines: ["The results come on the page before this one. You can close this one."] });
      else job.notRun = reason(more);
      return more.yes;
    });
    page.onNormal = async (row) => {
      const it = job.stories[row];
      if (!it || !(await this.keepNormal(jar, job, testName(it.story)))) return null;
      it.normal = true;
      return "You called this normal. It is not tested again, and every later report still names it.";
    };
    page.show(this.results(job));
  }

  private results(job: CheckJob): After {
    if (job.state === "not run") return { title: job.notRun!.split(/[:.] ?/)[0], lines: [job.notRun!] };
    if (job.state === "stopped") return { title: "DevBuddy stopped", lines: ["There is no result. Claude tells you why."] };
    const rows: Row[] = job.stories.map(({ story, chosen }) => (chosen ? { title: story.story, ...result(job.lines, testName(story)) } : { title: story.story, text: "Not tested: you didn't tick it.", problem: false }));
    return {
      title: "The results",
      lines: [],
      rows,
      foot: [...(fields(job) ? [fields(job)!] : []), "No problem found means that none of these tries went wrong, not that none ever can.", "The app itself was not changed."],
    };
  }

  /** Only after a click on the page. */
  private keepNormal(jar: string, job: CheckJob, test: string): Promise<boolean> {
    return new Promise((resolve) => {
      try {
        const child = this.spawnFn(["-jar", jar, "consistency", "normal", "--repo", job.repoPath, "--actions", path.join(job.dir, "actions.yml"), "--rules", path.join(job.dir, "rules.yml"), "--test", test], job.repoPath);
        child.on("error", () => resolve(false));
        child.on("close", (code) => resolve(code === 0));
      } catch {
        resolve(false);
      }
    });
  }

  /** Writes the files outside the project and starts DevBuddy, which asks before it does anything. */
  private java(jar: string, job: CheckJob, ask: (q: Question) => Promise<boolean>): Promise<void> {
    const args = ["-jar", jar, "consistency", job.kind === "try" ? "try" : "check", "--ask-lines", "--repo", job.repoPath];
    for (const [name, text] of Object.entries(job.files)) {
      if (text === undefined) continue;
      fs.writeFileSync(path.join(job.dir, `${name}.yml`), text, "utf-8");
      args.push(`--${name}`, path.join(job.dir, `${name}.yml`));
    }
    if (job.start) args.push("--start", job.start);
    const line = (l: string) => {
      if (l.trim() && job.lines.length < 2000) job.lines.push(l);
    };
    return new Promise((resolve) => {
      const end = (state: CheckJob["state"]) => {
        if (!ended(job)) this.end(job, job.notRun ? "not run" : state);
        resolve();
      };
      try {
        const child = this.spawnFn(args, job.repoPath);
        passQuestions(child, ask, line);
        child.stderr?.on("data", (c: Buffer | string) => String(c).split(/\r?\n/).forEach((l) => l.startsWith("consistency: ") && line(l)));
        child.stdin?.on("error", () => undefined); // it ended before the answer came
        child.on("error", (e) => {
          line(`DevBuddy could not start java: ${e.message}`);
          end("stopped");
        });
        child.on("close", (code) => end(code === 0 || code === 4 ? "done" : "stopped"));
      } catch (e) {
        line(`DevBuddy could not start java: ${(e as Error).message}`);
        end("stopped");
      }
    });
  }

  private end(job: CheckJob, state: CheckJob["state"]): void {
    job.state = state;
    if (state === "not run") job.lines = [job.notRun!];
    fs.writeFileSync(path.join(job.dir, "report.txt"), `${job.lines.join("\n")}\n`, "utf-8");
  }
}

/** Waits for the end, at most `ms`. */
async function attend(job: CheckJob, ms: number): Promise<void> {
  for (const until = Date.now() + ms; !ended(job) && Date.now() < until; ) await new Promise((r) => setTimeout(r, 100));
}

function view(job: CheckJob): string {
  const out: string[] = [`jobId: ${job.id}`, `state: ${job.state === "asking" ? "DevBuddy's page is open in the person's browser and waits for their answer" : job.state}`];
  if (job.state === "not run") return [...out, job.notRun!, "Tell the person exactly this. Don't ask again unless they want it."].join("\n");
  if (job.state !== "asking") {
    for (const s of job.stories) out.push(`Story "${s.story.story}" = ${testName(s.story)}: ${s.normal ? "the person called the result normal" : s.chosen ? "chosen" : "NOT TESTED, the person didn't tick it"}`);
  }
  out.push(...(job.state === "running" ? job.lines.slice(-4) : ended(job) ? job.lines.filter((l) => !ONLY_SAVED.test(l)) : []));
  if (ended(job)) out.push(`Full report, with every field that was not watched: ${path.join(job.dir, "report.txt")}`, LIMITS);
  else out.push("Call check_app_status with this jobId until it is done. Don't answer for the person, and don't look for the page.");
  return out.join("\n");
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
  const repoPath = z.string().describe("Absolute path to the app's repository");
  const running = () => text(`Another check is not finished: ${jobs.busy()!.id}. Call check_app_status.`, true);

  mcp.tool(
    "check_app_begin",
    `First step of "check my app": finds wrong data that appears only when people act at the same moment, on a safe local copy. Before you call it, say to the person: "${SAY_FIRST}" Returns which apps are supported, what to tell the person before reading any code, and how to write the actions and rules. Changes nothing.`,
    { repoPath },
    async ({ repoPath }) => {
      if (!jarFinder()) return text(NO_JAR, true);
      const why = fs.existsSync(repoPath) ? changed(path.resolve(repoPath)) : "This folder does not exist.";
      return text([BEGIN, ...(why ? [`STOP HERE: ${why}`] : []), LIMITS, FORMAT].join("\n\n"), why !== null);
    }
  );

  mcp.tool(
    "check_app_try",
    `Second step: DevBuddy asks the person on a page in their browser, makes a safe copy, starts the app there and does every action once, alone. If you have not said it yet, first say: "${SAY_FIRST}" Returns which actions work, which tables each one reads and writes, and which pairs are worth a test, the worst harm first. Correct an action that didn't work and call it again; DevBuddy counts and allows three corrections for each. Names, status codes and counts only.`,
    {
      repoPath,
      actions: z.string().max(50_000).describe("The actions as YAML, as check_app_begin describes; without pairs. The person reads their names"),
      rules: z.string().max(50_000).describe("The rules as YAML"),
      postgres: z.string().max(10_000).optional().describe("For an app with PostgreSQL: env and commands as YAML"),
      start: z.string().max(500).optional().describe("The start command, when it isn't the usual one"),
    },
    async ({ repoPath, actions, rules, postgres, start }) => {
      const jar = jarFinder();
      if (!jar) return text(NO_JAR, true);
      if (/^["']?(pairs|normal)["']?\s*:/m.test(actions)) return text("Leave pairs and normal out of the actions: the person chooses the tests in the next step.", true);
      const why = changed(path.resolve(repoPath));
      if (why) return text(why, true);
      if (jobs.busy()) return running();
      const job = jobs.try(jar, path.resolve(repoPath), { actions: actions.replace(/^---\s*\n/, ""), rules, ...(postgres === undefined ? {} : { postgres }) }, start ?? "");
      await attend(job, waitMs);
      return text(view(job));
    }
  );

  mcp.tool(
    "check_app_run",
    `Third step: shows the person up to ${MAX_STORIES} short stories on a page in their browser, and after their yes tests exactly the ticked ones in a new safe copy. Code decides what is wrong, no AI. Report its result as it is, with everything that was not tested, not watched or hidden.`,
    {
      tryId: z.string().describe("The jobId of the finished check_app_try"),
      stories: z
        .array(
          z.object({
            story: z.string().min(5).max(200).describe("One short plain sentence about two things that happen at the same moment, for a person who knows no code"),
            stays_true: z.string().min(5).max(200).describe('What must stay true, in the same plain words, like "one desk belongs to one person"'),
            first: z.string().describe("Name of an action"),
            second: z.string().describe("Name of an action; the same one is allowed"),
            customers: z.union([z.literal(1), z.literal(2)]).describe("1: one customer does both; 2: two customers"),
          })
        )
        .min(1)
        .max(MAX_STORIES),
    },
    async ({ tryId, stories }) => {
      const jar = jarFinder();
      if (!jar) return text(NO_JAR, true);
      const tried = jobs.get(tryId);
      if (!tried || tried.kind !== "try" || tried.state !== "done" || !tried.copy) return text("Finish check_app_try first, in this session.", true);
      const clean = stories.map((s) => ({ ...s, story: s.story.replace(/\s+/g, " ").trim(), stays_true: s.stays_true.replace(/\s+/g, " ").trim() }));
      if (new Set(clean.map(testName)).size < clean.length) return text("Two stories are the same test.", true);
      const names = new Set(((parse(tried.files.actions) as { actions?: { name?: unknown }[] }).actions ?? []).map((a) => String(a.name)));
      const unknown = clean.flatMap((s) => [s.first, s.second]).find((n) => !names.has(n));
      if (unknown !== undefined) return text(`There is no action with the name "${unknown}".`, true);
      if (jobs.busy()) return running();
      const important = /^[1-9]\d* important/.test(fields(tried) ?? "");
      if (important && jobs.tries(tried.repoPath) < 2) {
        return text(`Not yet. ${fields(tried)} Add rules for the important ones, or put those that don't matter on the ignore list of the rules, and call check_app_try again. What is still not watched after that is shown to the person.`, true);
      }
      const job = jobs.run(jar, tried, clean);
      await attend(job, waitMs);
      return text(view(job));
    }
  );

  mcp.tool(
    "check_app_status",
    "Progress and result of check_app_try or check_app_run. Waits up to 45 seconds, so call it again instead of sleeping.",
    { jobId: z.string() },
    async ({ jobId }) => {
      const job = jobs.get(jobId);
      if (!job) return text("No such check in this session.", true);
      await attend(job, waitMs);
      return text(view(job));
    }
  );
  return jobs;
}
