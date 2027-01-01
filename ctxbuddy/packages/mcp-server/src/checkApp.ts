import { spawn, spawnSync, type ChildProcess } from "node:child_process";
import { createHash, randomBytes } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { parse } from "yaml";
import { z } from "zod";
import { passQuestions, type Earlier, type Question } from "./askPerson.js";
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
/** More actions than this come in groups on the page. */
const LONG = 10;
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

interface Suspect {
  suspicion: string;
  why: string;
}
const suspect = (s: Suspect): string => `Claude suspects this, DevBuddy didn't test it: ${s.suspicion} Why not: ${s.why}`;

/** The texts as they were given, not as they may be on the disk later. */
interface Files {
  actions: string;
  rules: string;
  postgres?: string;
}

interface CheckJob {
  id: string;
  kind: "try" | "run" | "setup" | "again";
  repoPath: string;
  dir: string;
  files: Files;
  start: string;
  state: "asking" | "running" | "done" | "not run" | "stopped";
  /** Why nothing was run, in DevBuddy's words. */
  notRun?: string;
  lines: string[];
  stories: { story: Story; chosen: boolean; normal?: boolean }[];
  /** What Claude suspects and DevBuddy can't test, with the reason. */
  suspects: Suspect[];
  /** Offered after the results; each needs a yes of its own. */
  next: Story[];
  /** The check of those, when the person wanted it. */
  then?: CheckJob;
  /** What the person answered on the page of the results. */
  answers: string[];
  /** The question about the copy, as it was shown. */
  copy?: Question;
  /** From the yes to the end, for the time on the next page. */
  seconds: number;
  /** The check that is done again, and what came out next to it. */
  earlier?: Earlier;
  compared: Compared[];
}

/** One test before and after a change. DevBuddy's code chose the word. */
interface Compared {
  test: string;
  word: string;
  problem: boolean;
  before: string;
  now: string;
  notes: string[];
}
const COMPARED = "DEVBUDDY COMPARED ";
/** What comes after it is the ordinary report of the new tries: only in the saved file, because its words know nothing of before. */
const DETAILS = "All details of the new tries";

/** Long lists of fields: only in the saved report. */
const ONLY_SAVED = /^(?: {4}Not watched, a lost change here would not be seen: |Changes every time, so not compared: |Ignored by the rules file: )/;
const fields = (job: CheckJob): string | undefined => job.lines.find((l) => l.startsWith("Fields: "))?.slice("Fields: ".length);
const testName = (s: Story): string => `${s.first} + ${s.second} (${s.customers === 1 ? "same customer" : "two customers"})`;
const finished = (j: CheckJob): boolean => j.state === "done";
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

/** The person's own words for the tests, for the page of a later check. Only words: what runs, DevBuddy saves itself. */
type Words = Record<string, { story: string; stays_true: string }>;
const wordsFile = (repoPath: string): string => path.join(storeDir(), "checks", `stories-${createHash("sha256").update(path.resolve(repoPath).toLowerCase()).digest("hex").slice(0, 16)}.json`);
function wordsOf(repoPath: string): Words {
  try {
    return JSON.parse(fs.readFileSync(wordsFile(repoPath), "utf-8")) as Words;
  } catch {
    return {};
  }
}
function keepWords(repoPath: string, stories: Story[]): void {
  const all = { ...wordsOf(repoPath), ...Object.fromEntries(stories.map((s) => [testName(s), { story: s.story, stays_true: s.stays_true }])) };
  fs.writeFileSync(wordsFile(repoPath), JSON.stringify(all), "utf-8");
}

/** "1 January 2030, 10:00", as the clock of this computer says. */
const when = (iso: string): string => (Number.isNaN(Date.parse(iso)) ? iso : new Date(iso).toLocaleString("en-GB", { day: "numeric", month: "long", year: "numeric", hour: "2-digit", minute: "2-digit" }).replace(" at ", ", "));

/** Names of the files that changed since that commit; null when git doesn't know it any more. */
function changedSince(repoPath: string, commit: string): string[] | null {
  if (!/^[0-9a-f]{7,64}$/.test(commit)) return null;
  const git = spawnSync("git", ["-c", "core.quotePath=false", "diff", "--name-only", "--no-ext-diff", commit, "HEAD", "--"], { cwd: repoPath, encoding: "utf-8", windowsHide: true });
  return git.status === 0 ? git.stdout.split("\n").filter(Boolean) : null;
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

/** Why it stopped, in one line for the person. DevBuddy's last words say it. */
export function stoppedBecause(lines: string[]): string {
  const last = (what: RegExp) => [...lines].reverse().find((l) => what.test(l));
  const said = last(/^consistency: /)?.slice("consistency: ".length) ?? last(/^(?:DevBuddy (?:could|stopped)|The files could not|The copy tried)/);
  return said ? said.replace(/\s+/g, " ").trim().replace(/^[a-z]/, (c) => c.toUpperCase()) : "DevBuddy ended without saying why.";
}

interface Listed {
  name: string;
  request: string;
  group: string;
}
const listed = (actions: string): Listed[] =>
  ((parse(actions) as { actions?: Record<string, unknown>[] } | null)?.actions ?? []).map((a) => ({ name: String(a.name), request: String(a.request), group: a.group === undefined || a.group === null ? "" : String(a.group).trim() }));

/** The real request behind each name, because the names are Claude's. */
function requests(files: Files): string[] {
  return listed(files.actions).map((a) => `"${a.name}" is the request ${a.request}`);
}

function copyPage(q: Question, files: Files): Shown {
  const names = q.covers.filter((c) => c.startsWith(DONE_ONCE)).map((c) => c.slice(DONE_ONCE.length));
  const long = names.length > LONG;
  const of = new Map(listed(files.actions).map((a) => [a.name.trim(), a.group || "Other"]));
  const groups = new Map<string, string[]>();
  for (const n of long ? names : []) groups.set(of.get(n.trim()) ?? "Other", [...(groups.get(of.get(n.trim()) ?? "Other") ?? []), n]);
  const covers = [...requests(files), ...copyLines(q), ...q.covers.filter((c) => !c.startsWith(DONE_ONCE))];
  return {
    title: "May I copy your app and try these actions once?",
    lines: [COPY, ...(long ? [`These are ${names.length} actions. Click on a part to see them.`] : names.map((n) => `\u2022 ${n}`))],
    ...(long ? { groups: [...groups].map(([title, lines]) => ({ title: `${title} (${lines.length})`, lines })) } : {}),
    covers: { title: long ? "Your yes covers this and nothing else: click to see all of it" : "Your yes covers this and nothing else:", lines: covers, closed: long },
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
    const job: CheckJob = { id, kind, repoPath, dir: path.join(storeDir(), "checks", id), files, start, state: "asking", lines: [], stories, suspects: [], next: [], answers: [], seconds: 0, compared: [] };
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
      else if (job.state === "stopped") page?.show({ title: "DevBuddy stopped", lines: [`Why: ${stoppedBecause(job.lines)}`, "You can close this page."] });
    });
    return job;
  }

  /** The tests: first the page, and only after the yes anything else. */
  run(jar: string, tried: CheckJob, stories: Story[], suspects: Suspect[] = [], next: Story[] = [], title = "What should I test in your app?", atEnd: () => void = () => undefined): CheckJob {
    const job = this.job("run", tried.repoPath, tried.files, tried.start, stories.map((story) => ({ story, chosen: false })));
    job.suspects = suspects;
    job.next = next;
    const shown: { page?: PersonPage } = {};
    void this.tests(jar, job, tried, title, shown)
      .catch(() => {
        job.lines.push("DevBuddy stopped because of a problem of its own.");
        if (!ended(job)) job.state = "stopped";
        shown.page?.show(this.results(job));
      })
      .finally(atEnd);
    return job;
  }

  /** The person asked for the next tests on the page of the results: a new page, a new yes, a new copy. */
  private more(jar: string, job: CheckJob, tried: CheckJob, page: PersonPage): { text: string; again: boolean } {
    const offer = this.offer(job);
    if (!offer || this.busy()) return { text: "Another check is running. Try again when it has ended.", again: true };
    job.then = this.run(jar, tried, job.next, [], [], "What should I test next in your app?", () => {
      const then = job.then!;
      const text = then.state === "done" ? "The results of the next tests are on their own page." : then.state === "not run" ? `${then.notRun!} ${offer.text}` : `The next tests stopped. ${stoppedBecause(then.lines)}`;
      page.offer({ text, button: then.state === "done" ? "" : offer.button });
    });
    return { text: "Another page opens with the next tests. Nothing runs before you say yes there.", again: false };
  }

  private offer(job: CheckJob): After["more"] {
    const n = job.next.length;
    if (job.state !== "done" || n === 0) return undefined;
    return { text: n === 1 ? "One more good test is left. I ask you again before it runs." : `${n} more good tests are left. I ask you again before they run.`, button: n === 1 ? "Test the next one" : `Test the next ${n}` };
  }

  private async tests(jar: string, job: CheckJob, tried: CheckJob, title: string, shown: { page?: PersonPage }): Promise<void> {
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
        title,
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
    shown.page = page;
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
      return this.longer(job, seconds, covers);
    });
    if (finished(job)) keepWords(job.repoPath, chosen);
    page.onNormal = async (row) => {
      const it = job.stories[row];
      if (!it || !(await this.keep(jar, job, "--test", testName(it.story)))) return null;
      it.normal = true;
      return "You called this normal. It is not tested again, and every later report still names it.";
    };
    const pressed = twice(job);
    page.onQuestion = async (row, yes) => {
      const action = pressed[row - job.stories.length];
      if (action === undefined || (yes && !(await this.keep(jar, job, "--twice", action)))) return null;
      job.answers.push(`Pressing "${action}" two times saves it two times: the person said that this is ${yes ? "right" : "NOT right in their app"}.`);
      this.save(job);
      return yes ? "You said that this is right. I won't ask again." : "You said that this is not right. Claude gets to know it.";
    };
    page.onMore = () => this.more(jar, job, tried, page);
    page.show(this.results(job));
  }

  /** The time was on the page, so a longer one needs another yes. */
  private async longer(job: CheckJob, seconds: number, covers: string[]): Promise<boolean> {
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
  }

  /** All tests of the last check once more, after a fix. DevBuddy saved them itself; nothing of them comes from Claude. */
  again(jar: string, repoPath: string): CheckJob {
    const job = this.job("again", repoPath, { actions: "", rules: "" }, "", []);
    let page: PersonPage | undefined;
    let agreed: Question | undefined;
    let allowed = 0;
    void this.java(jar, job, async (q) => {
      if (q.about?.kind === "copy" && !page && q.about.before) {
        const b = (job.earlier = q.about.before);
        const words = wordsOf(repoPath);
        job.stories = b.tests.map((t) => {
          // the whole name stands for both actions here
          return { story: { story: words[t.name]?.story ?? t.name, stays_true: words[t.name]?.stays_true ?? "", first: t.name, second: "", customers: t.name.endsWith("(same customer)") ? 1 : 2 }, chosen: true };
        });
        const long = q.covers.filter((c) => c.includes(" is the request ")).length > LONG;
        const files = changedSince(repoPath, b.commit);
        allowed = b.seconds;
        page = await PersonPage.ask(
          {
            title: "Check again after your change?",
            lines: [
              `Before: the check of ${when(b.date)}, commit ${b.commit.slice(0, 7)}.`,
              `Now: your current code, commit ${q.about.commit ?? "not known"}.`,
              files === null ? "Which files changed since then is not known: git has no such commit any more." : `Changed since then: ${files.length === 1 ? "1 file" : `${files.length} files`}${files.length ? ` (${files.slice(0, 5).join(", ")}${files.length > 5 ? `, and ${files.length - 5} more, all listed below` : ""})` : ""}.`,
              `I do ${b.tests.length === 1 ? "its one test" : `all ${b.tests.length} tests of that check`} again, with the same actions and the same rules. First I try each action alone.`,
            ],
            items: b.tests.map((t, i) => ({ title: job.stories[i].story.story, lines: [...(job.stories[i].story.stays_true ? [`Must stay true: ${job.stories[i].story.stays_true}`] : []), `Before: ${t.before}`] })),
            after: [`This takes at most about ${minutes(b.seconds)}.`, COPY],
            covers: { closed: long, title: long ? "Your yes covers this and a new copy, nothing else: click to see all of it" : "Your yes covers this and a new copy, nothing else:", lines: [...q.covers, ...copyLines(q), ...(files ?? []).map((f) => `Changed file: ${f}`)] },
            yes: "Yes, check again",
            no: "No",
          },
          this.open,
          this.times
        );
        const said = await page.answer();
        if (ended(job)) return false;
        if (!said.yes) {
          job.notRun = reason(said);
          return false;
        }
        agreed = q;
        job.state = "running";
        page.show({ title: "I am checking again now", lines: [`This takes at most about ${minutes(b.seconds)}. Before and after come here, side by side. You can also close this page: Claude gets them too.`, COPY] });
        return true;
      }
      if (q.about?.kind !== "tests" || !agreed) return false;
      if (q.checksum !== agreed.checksum || !sameLines(q.covers, agreed.covers)) {
        job.notRun = "Not run: something changed after you saw the page, so your yes doesn't count for it.";
        return false;
      }
      const seconds = q.about.seconds ?? Infinity;
      return seconds <= allowed || this.longer(job, seconds, q.covers);
    }).then(() => page?.show(this.sideBySide(job)));
    return job;
  }

  private sideBySide(job: CheckJob): After {
    if (job.state !== "done" || !job.compared.length) return this.results(job);
    const words = new Map(job.stories.map((s) => [s.story.first, s.story.story]));
    return {
      title: "Before and after your change",
      lines: [`Before: the check of ${when(job.earlier!.date)}, commit ${job.earlier!.commit.slice(0, 7)}.`],
      rows: job.compared.map((c) => ({ title: words.get(c.test) ?? c.test, text: c.notes.join(" "), problem: false, compare: { word: c.word, bad: c.problem, before: c.before, now: c.now } })),
      foot: [...(fields(job) ? [fields(job)!] : []), ...job.lines.filter((l) => l.startsWith("Rule left out")), "\"Not found again\" means that none of these tries went wrong, not that none ever can.", "The app itself was not changed."],
    };
  }

  /** A small test setup: the person sees the whole files, and only their yes adds them. Nothing that is there is changed. */
  setup(repoPath: string, files: { path: string; content: string }[], why: string): CheckJob {
    const job = this.job("setup", repoPath, { actions: "", rules: "" }, "", []);
    const add = async () => {
      const page = await PersonPage.ask(
        {
          title: "May I add this small test setup to your app?",
          lines: [why, "Only these new files are added. Nothing that is there is changed, and nothing is committed."],
          files: files.map((f) => ({ name: f.path, text: f.content })),
          yes: "Yes, add them",
          no: "No",
          not: "Not added",
        },
        this.open,
        this.times
      );
      const said = await page.answer();
      if (!said.yes) {
        job.notRun = reason(said).replace(/^Not run/, "Not added");
        this.end(job, "not run");
        return;
      }
      const made: string[] = [];
      try {
        for (const f of files) {
          const at = inside(repoPath, f.path);
          if (at === null) throw new Error("not a new file of the app");
          fs.writeFileSync(at, f.content, { encoding: "utf-8", flag: "wx" });
          made.push(at);
        }
      } catch {
        for (const f of made) fs.rmSync(f);
        job.lines.push("The files could not be added, so nothing was added. Is one of them there already?");
        this.end(job, "stopped");
        page.show({ title: "Nothing was added", lines: [`Why: ${stoppedBecause(job.lines)}`] });
        return;
      }
      const names = files.map((f) => f.path).join(", ");
      job.lines.push(`Added, not committed: ${names}.`, "DevBuddy copies only what is in git. Ask the person whether these files may be committed; without their yes, leave it to them. Then call check_app_try with the new start command.");
      this.end(job, "done");
      page.show({ title: "The files are added", lines: [`Added, not committed: ${names}. DevBuddy copies only what is in git, so they must be committed before the next try. You can close this page.`] });
    };
    void add().catch(() => {
      job.lines.push("DevBuddy stopped because of a problem of its own.");
      if (!ended(job)) this.end(job, "stopped");
    });
    return job;
  }

  private results(job: CheckJob): After {
    if (job.state === "not run") return { title: job.notRun!.split(/[:.] ?/)[0], lines: [job.notRun!] };
    if (job.state === "stopped") return { title: "DevBuddy stopped", lines: ["There is no result.", `Why: ${stoppedBecause(job.lines)}`] };
    const rows: Row[] = job.stories.map(({ story, chosen }) => (chosen ? { title: story.story, ...result(job.lines, testName(story)) } : { title: story.story, text: "Not tested: you didn't tick it.", problem: false }));
    return {
      title: "The results",
      more: this.offer(job),
      lines: [],
      rows: [...rows, ...twice(job).map((a) => ({ title: a, text: "", problem: false, question: "Pressing this twice saves it twice. Is that right in your app?" }))],
      foot: [...(fields(job) ? [fields(job)!] : []), "No problem found means that none of these tries went wrong, not that none ever can.", "The app itself was not changed.", ...job.suspects.map(suspect)],
    };
  }

  /** Only after a click on the page. */
  private keep(jar: string, job: CheckJob, what: "--test" | "--twice", name: string): Promise<boolean> {
    return new Promise((resolve) => {
      try {
        const child = this.spawnFn(["-jar", jar, "consistency", "normal", "--repo", job.repoPath, "--actions", path.join(job.dir, "actions.yml"), "--rules", path.join(job.dir, "rules.yml"), what, name], job.repoPath);
        child.on("error", () => resolve(false));
        child.on("close", (code) => resolve(code === 0));
      } catch {
        resolve(false);
      }
    });
  }

  /** Writes the files outside the project and starts DevBuddy, which asks before it does anything. */
  private java(jar: string, job: CheckJob, ask: (q: Question) => Promise<boolean>): Promise<void> {
    const args = ["-jar", jar, "consistency", job.kind === "run" ? "check" : job.kind, "--ask-lines", "--repo", job.repoPath];
    for (const [name, text] of Object.entries(job.files)) {
      if (text === undefined || job.kind === "again") continue; // that one brings its own
      fs.writeFileSync(path.join(job.dir, `${name}.yml`), text, "utf-8");
      args.push(`--${name}`, path.join(job.dir, `${name}.yml`));
    }
    if (job.start) args.push("--start", job.start);
    const line = (l: string) => {
      if (job.kind === "again" && l.startsWith(COMPARED)) return void job.compared.push(JSON.parse(l.slice(COMPARED.length)) as Compared);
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
    this.save(job);
  }

  private save(job: CheckJob): void {
    fs.writeFileSync(path.join(job.dir, "report.txt"), `${[...job.lines, ...job.answers, ...(job.state === "done" ? job.suspects.map(suspect) : [])].join("\n")}\n`, "utf-8");
  }
}

/** Actions that one person can do two times in a row and that are saved two times; not those of which the person said that it is right. */
const twice = (job: CheckJob): string[] => job.lines.flatMap((l) => /^Pressed two times: "(.+)" is saved two times \(/.exec(l)?.[1] ?? []);

/** Where a new file of a test setup goes, or null: only new files with a name of ours, inside the app's folder. */
function inside(repoPath: string, file: string): string | null {
  const at = path.resolve(repoPath, file);
  if (path.isAbsolute(file) || !/^devbuddy_[\w-]+\.(?:py|json|ya?ml|sql)$/.test(path.basename(file)) || /(?:^|[\\/])\./.test(file)) return null;
  if (!fs.existsSync(path.dirname(at)) || fs.existsSync(at)) return null;
  const from = path.relative(fs.realpathSync.native(repoPath), fs.realpathSync.native(path.dirname(at)));
  return from.startsWith("..") || path.isAbsolute(from) ? null : at;
}

/** Waits for the end, at most `ms`. */
async function attend(job: CheckJob, ms: number): Promise<void> {
  for (const until = Date.now() + ms; !ended(job) && Date.now() < until; ) await new Promise((r) => setTimeout(r, 100));
}

function view(job: CheckJob): string {
  const out: string[] = [`jobId: ${job.id}`, `state: ${job.state === "asking" ? "DevBuddy's page is open in the person's browser and waits for their answer" : job.state}`];
  if (job.state === "not run") return [...out, job.notRun!, "Tell the person exactly this. Don't ask again unless they want it."].join("\n");
  if (job.kind === "again" && job.state !== "asking") {
    for (const s of job.stories) if (s.story.story !== s.story.first) out.push(`Story "${s.story.story}" = ${s.story.first}`);
    if (job.state === "done") out.push(`Before: the check of ${when(job.earlier!.date)}, commit ${job.earlier!.commit.slice(0, 7)}. Repeat the words of each test exactly, the first one first. Never say that something is fixed, proven or safe: DevBuddy only says what was not found again, in how many tries.`);
  } else if (job.state !== "asking") {
    for (const s of job.stories) out.push(`Story "${s.story.story}" = ${testName(s.story)}: ${s.normal ? "the person called the result normal" : s.chosen ? "chosen" : "NOT TESTED, the person didn't tick it"}`);
  }
  const until = job.kind === "again" ? job.lines.findIndex((l) => l.startsWith(DETAILS)) : -1;
  const lines = until < 0 ? job.lines : job.lines.slice(0, until);
  out.push(...(job.state === "running" ? lines.slice(-4) : ended(job) ? lines.filter((l) => !ONLY_SAVED.test(l)) : []));
  out.push(...job.answers, ...(job.state === "done" ? job.suspects.map(suspect) : []));
  if (job.kind === "setup" && ended(job)) return out.join("\n");
  if (job.state === "stopped" && job.lines.some((l) => l.includes("database outside itself"))) {
    out.push("The app's database is outside its folder, so a copy would use the real one. Offer the person a small test setup, and show it with check_app_setup: it adds new files only, and only after their yes.");
  }
  if (job.state === "done" && job.next.length && !job.then) out.push(`The page of the results offers the person the next ${job.next.length}: ${job.next.map(testName).join("; ")}. They are NOT TESTED. Tell the person about the button. If they use it, call check_app_status with this jobId for the results; never start them yourself.`);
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
      let all: Listed[] = [];
      try {
        all = listed(actions);
      } catch {
        // DevBuddy itself says what is wrong with the text
      }
      if (all.length > LONG && all.some((a) => !a.group)) return text(`There are ${all.length} actions. Give each one a group, one or two plain words for its part of the app, such as group: Notes, so that the person's page stays short.`, true);
      const job = jobs.try(jar, path.resolve(repoPath), { actions: actions.replace(/^---\s*\n/, ""), rules, ...(postgres === undefined ? {} : { postgres }) }, start ?? "");
      await attend(job, waitMs);
      return text(view(job));
    }
  );

  mcp.tool(
    "check_app_setup",
    "Only when the app can't be copied because its database is outside its folder: shows the person the whole files of a small test setup on a page in their browser, and adds them only after their yes. New files only, named devbuddy_something, that make an empty test database inside the app's folder with a little made-up data. Never the address, password or data of a real database. Commits nothing.",
    {
      repoPath,
      why: z.string().min(10).max(300).describe("One or two plain sentences for the person: why the setup is needed and what it does"),
      files: z
        .array(z.object({ path: z.string().max(200).describe("Path in the repository, like app/devbuddy_settings.py"), content: z.string().min(1).max(20_000) }))
        .min(1)
        .max(4),
    },
    async ({ repoPath, why, files }) => {
      const root = path.resolve(repoPath);
      if (!fs.existsSync(path.join(root))) return text("This folder does not exist.", true);
      if (jobs.busy()) return running();
      const clean = files.map((f) => ({ path: f.path.replace(/\\/g, "/"), content: f.content.replace(/\r\n/g, "\n") }));
      if (new Set(clean.map((f) => f.path.toLowerCase())).size < clean.length) return text("Two files have the same path.", true);
      const wrong = clean.find((f) => inside(root, f.path) === null);
      if (wrong) return text(`"${wrong.path}" can't be added: only new files inside the app's folder, in a folder that is there, named like devbuddy_settings.py (py, json, yml or sql).`, true);
      const unseen = clean.find((f) => /[^\P{C}\n\t]/u.test(f.content));
      if (unseen) return text(`"${unseen.path}" has signs that can't be seen on the page, so the person could not say yes to them. Take them out.`, true);
      const job = jobs.setup(root, clean, why.replace(/\s+/g, " ").trim());
      await attend(job, waitMs);
      return text(view(job));
    }
  );

  const story = z.object({
    story: z.string().min(5).max(200).describe("One short plain sentence about two things that happen at the same moment, for a person who knows no code"),
    stays_true: z.string().min(5).max(200).describe('What must stay true, in the same plain words, like "one desk belongs to one person"'),
    first: z.string().describe("Name of an action"),
    second: z.string().describe("Name of an action; the same one is allowed"),
    customers: z.union([z.literal(1), z.literal(2)]).describe("1: one customer does both; 2: two customers"),
  });

  mcp.tool(
    "check_app_run",
    `Third step: shows the person up to ${MAX_STORIES} short stories on a page in their browser, and after their yes tests exactly the ticked ones in a new safe copy. Code decides what is wrong, no AI. Report its result as it is, with everything that was not tested, not watched or hidden.`,
    {
      tryId: z.string().describe("The jobId of the finished check_app_try"),
      stories: z.array(story).min(1).max(MAX_STORIES),
      next: z
        .array(story)
        .max(MAX_STORIES)
        .optional()
        .describe('The stories for the numbers 6 and up of the try, under "Next". The page of the results offers them to the person, who says yes or no to them on a page of their own'),
      not_tested: z
        .array(
          z.object({
            suspicion: z.string().min(5).max(300).describe("What may be wrong, in one plain line, with the file and line of the code"),
            why: z.string().min(10).max(300).describe('Why no action and rule can test it, in one plain line, like "it needs a payment service"'),
          })
        )
        .max(20)
        .describe("Everything you suspect that has no action and rule. What DevBuddy can test doesn't belong here: write the action and the rule instead. Empty when there is nothing"),
    },
    async ({ tryId, stories, next, not_tested }) => {
      const jar = jarFinder();
      if (!jar) return text(NO_JAR, true);
      const tried = jobs.get(tryId);
      if (!tried || tried.kind !== "try" || tried.state !== "done" || !tried.copy) return text("Finish check_app_try first, in this session.", true);
      const tidy = (all: Story[]) => all.map((s) => ({ ...s, story: s.story.replace(/\s+/g, " ").trim(), stays_true: s.stays_true.replace(/\s+/g, " ").trim() }));
      const now = tidy(stories);
      const later = tidy(next ?? []);
      const clean = [...now, ...later];
      if (new Set(clean.map(testName)).size < clean.length) return text("Two stories are the same test.", true);
      const names = new Set(((parse(tried.files.actions) as { actions?: { name?: unknown }[] }).actions ?? []).map((a) => String(a.name)));
      const unknown = clean.flatMap((s) => [s.first, s.second]).find((n) => !names.has(n));
      if (unknown !== undefined) return text(`There is no action with the name "${unknown}".`, true);
      if (jobs.busy()) return running();
      const copies = tried.lines.slice(tried.lines.findIndex((l) => l.startsWith("The same stories in another way")) >>> 0);
      const copy = clean.find((s) => [testName(s), testName({ ...s, first: s.second, second: s.first })].some((n) => copies.some((l) => l.startsWith(`    ${n}: `))));
      if (copy) return text(`"${copy.story}" is the same story as one on the list, in another way. Take the numbered ones from the list "worth a test": each brings another part of the app.`, true);
      const numbered = tried.lines.flatMap((l) => {
        const m = /^ {4}(\d+)\. (.+ \((?:same customer|two customers)\)): /.exec(l);
        return m ? [{ n: Number(m[1]), name: m[2] }] : [];
      });
      const two = numbered.filter((x) => x.n <= MAX_STORIES && x.name.endsWith("(two customers)"));
      if (two.length && now.every((s) => s.customers === 1)) return text(`All your stories are about one customer. At least one must be about two different people: take ${two.map((x) => `"${x.name}"`).join(" or ")} from the list.`, true);
      const left = numbered.filter((x) => x.n > MAX_STORIES);
      const without = left.filter((x) => !clean.some((s) => testName(s) === x.name));
      if (without.length) return text(`Write a story for each of these too, in "next": ${without.map((x) => `"${x.name}"`).join(", ")}. The person is offered them after the results.`, true);
      if (jobs.tries(tried.repoPath) < 2) {
        const first = [
          ...(/^[1-9]\d* important/.test(fields(tried) ?? "") ? [`${fields(tried)} Add rules for the important ones, or put those that don't matter on the ignore list of the rules.`] : []),
          ...tried.lines.filter((l) => /^(?:Only \d+ (?:different )?stor|No test yet for )/.test(l)),
        ];
        if (first.length) return text(`Not yet. ${first.join(" ")} Then call check_app_try again. What is still open after that is shown to the person.`, true);
      }
      const line = (s: string) => s.replace(/\s+/g, " ").trim().replace(/([^.!?])$/, "$1.");
      const job = jobs.run(jar, tried, now, (not_tested ?? []).map((s) => ({ suspicion: line(s.suspicion), why: line(s.why) })), later);
      await attend(job, waitMs);
      return text(view(job));
    }
  );

  mcp.tool(
    "check_app_again",
    `When the person says "check again" after a fix, also in a new chat: repeats all tests of the last finished check of this folder on the new commit, with the same actions and rules, which DevBuddy saved itself. Shows a page with the date and the commit of that check, and needs a new yes and makes a new safe copy. First it tries each action alone, so that a broken button is never taken for a fix. Code compares before and after, no AI. Don't call check_app_begin or check_app_try before it. If you have not said it yet, first say: "${SAY_FIRST}"`,
    { repoPath },
    async ({ repoPath }) => {
      const jar = jarFinder();
      if (!jar) return text(NO_JAR, true);
      const root = path.resolve(repoPath);
      const why = fs.existsSync(root) ? changed(root) : "This folder does not exist.";
      if (why) return text(why, true);
      if (jobs.busy()) return running();
      const job = jobs.again(jar, root);
      await attend(job, waitMs);
      return text(view(job));
    }
  );

  mcp.tool(
    "check_app_status",
    "Progress and result of check_app_try, check_app_run or check_app_again. Waits up to 45 seconds, so call it again instead of sleeping.",
    { jobId: z.string() },
    async ({ jobId }) => {
      const first = jobs.get(jobId);
      if (!first) return text("No such check in this session.", true);
      const job = first.then ?? first;
      await attend(job, waitMs);
      return text(job === first ? view(job) : `The person asked for the next tests on the page of ${first.id}:\n${view(job)}`);
    }
  );
  return jobs;
}
