import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { EventEmitter } from "node:events";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { after, test } from "node:test";
import { changed, checksum, CheckJobs, registerCheckAppTools, result, stoppedBecause, type SpawnCheck } from "./checkApp.js";
import { BEGIN, FORMAT, LIMITS, SAY_FIRST, SKILL } from "./checkAppText.js";
import { handleHook } from "./hookLogic.js";
import { runCheckAppSetup, runSetup, SECRETS } from "./setup.js";

const home = fs.mkdtempSync(path.join(os.tmpdir(), "check-app-"));
process.env.CTX_COMPILE_HOME = path.join(home, "store");
const app = path.join(home, "app");
const git = (...args: string[]) => assert.equal(spawnSync("git", ["-c", "user.name=t", "-c", "user.email=t@example.invalid", ...args], { cwd: app }).status, 0, args.join(" "));
fs.mkdirSync(app);
git("init", "-q");
fs.writeFileSync(path.join(app, "app.py"), "x = 1\n");
git("add", ".");
git("commit", "-qm", "first");
after(() => fs.rmSync(home, { recursive: true, force: true }));

type Result = { content: { text: string }[]; isError?: boolean };
type Person = (html: string) => string | null;
type Java = (args: string[], out: PassThrough, answers: PassThrough, end: (code: number) => void) => void;

/** The tools with a person who sees each page and answers with a form (null: closes it), and a DevBuddy that plays `java`. */
function setup(person: Person, java: Java, opener?: (link: string) => Promise<string | null>) {
  const tools = new Map<string, { text: string; run: (input: Record<string, unknown>) => Promise<Result> }>();
  const pages: string[] = [];
  const links: string[] = [];
  const see: (() => Promise<string>)[] = [];
  const press: ((form: string, what?: string) => Promise<unknown>)[] = [];
  const started: string[][] = [];
  const spawn: SpawnCheck = (args) => {
    started.push(args);
    const child = Object.assign(new EventEmitter(), { stdin: new PassThrough(), stdout: new PassThrough(), stderr: new PassThrough(), pid: undefined });
    const end = (code: number) => {
      child.stdout.end();
      setTimeout(() => child.emit("close", code), 20);
    };
    setTimeout(() => java(args, child.stdout, child.stdin, end), 5);
    return child as never;
  };
  const browser = async (link: string) => {
    links.push(link);
    const origin = new URL(link).origin;
    const first = await fetch(link, { redirect: "manual" });
    const cookie = first.headers.get("set-cookie")!.split(";")[0];
    const at = origin + first.headers.get("location");
    const html = await (await fetch(at, { headers: { cookie } })).text();
    const token = /name="token" value="([0-9a-f]+)"/.exec(html)![1];
    const send = (form: string, what = "answer") =>
      fetch(at + what, { method: "POST", redirect: "manual", headers: { cookie, origin, "content-type": "application/x-www-form-urlencoded" }, body: `token=${token}&${form}` });
    pages.push(html);
    see.push(async () => (await fetch(at, { headers: { cookie } })).text());
    press.push(send);
    const answer = person(html);
    if (answer !== null) setTimeout(() => void send(answer), 5);
    else {
      const tab = new AbortController();
      await fetch(`${at}events`, { headers: { cookie }, signal: tab.signal });
      tab.abort();
    }
    return null;
  };
  const mcp = { tool: (name: string, text: string, _schema: unknown, run: never) => tools.set(name, { text, run }) };
  registerCheckAppTools(mcp as never, new CheckJobs(spawn, opener ?? browser, { closed: 50 }), () => "devbuddy.jar", 3000);
  const call = async (name: string, input: Record<string, unknown>) => (await tools.get(name)!.run(input)).content[0].text;
  return { tools, pages, links, see, press, started, call };
}

const given = (args: string[], name: string) => args[args.indexOf(name) + 1];
/** The checksum that the real DevBuddy makes of the files it was given. */
const sum = (args: string[]) => checksum({ actions: fs.readFileSync(given(args, "--actions"), "utf-8"), rules: fs.readFileSync(given(args, "--rules"), "utf-8") }, args.includes("--start") ? given(args, "--start") : "");
const question = (args: string[], about: object, covers: string[], number = 1, sha = sum(args)) => `DEVBUDDY ASKS ${JSON.stringify({ number, question: "Go on?", yes: "Yes", covers, checksum: sha, about })}\n`;
const COPY = { kind: "copy", commit: "abc1234", files: ["local.cfg"], postgres: false };
const ACTIONS = "actions:\n  - {name: a, request: POST /a}\n  - {name: b, request: POST /b}\n";
const RULES = "rules:\n  - {name: stock, kind: value, table: t, columns: [c]}\n";
const INPUT = { repoPath: app, actions: ACTIONS, rules: RULES };
const ALL = "answer=yes&choice=0&choice=1&choice=2";
const STORIES = [
  { story: "Two people do a at once", stays_true: "nothing of a is lost", first: "a", second: "a", customers: 2 },
  { story: "One person does a and b", stays_true: "a and b fit together", first: "a", second: "b", customers: 1 },
  { story: "Two people do b at once", stays_true: "nothing of b is lost", first: "b", second: "b", customers: 2 },
];
const RESULTS = "a + a (two customers): INCONSISTENT. 10 of 10 runs overlapped.\n    8: inconsistent\na + b (same customer): clean. 60 of 60 runs overlapped.\nb + b (two customers): clean. 60 of 60 runs overlapped.\n";

const java =
  (o: { covers?: (c: string[]) => string[]; about?: object; seconds?: number; sha?: string; fields?: string } = {}): Java =>
  (args, out, answers, end) => {
    if (args.includes("normal")) return end(0);
    const once = args.includes("try");
    const replies: string[] = [];
    answers.on("data", (d) => {
      const yes = String(d).startsWith(`yes ${replies.push(String(d))} `);
      if (!yes) return end(1);
      if (once) {
        out.write(`Every action alone:\nTakes at most about 30 s: a + a (two customers)\nTakes at most about 30 s: a + b (same customer)\nTakes at most about 30 s: b + b (two customers)\n${o.fields ?? ""}`);
        return end(0);
      }
      if (replies.length === 2) return out.write(RESULTS + (o.fields ?? "")), end(4);
      const pairs = JSON.parse(/^pairs: (.*)$/m.exec(fs.readFileSync(given(args, "--actions"), "utf-8"))![1]) as { first: string; second: string; customers: number }[];
      const covers = [...pairs.map((p) => `Test: ${p.first} + ${p.second} (${p.customers === 1 ? "same customer" : "two customers"}), up to 60 runs`), "Rule: stock", "Start command: x"];
      out.write(question(args, { kind: "tests", seconds: o.seconds ?? 40 }, (o.covers ?? ((c) => c))(covers), 2, o.sha));
    });
    out.write(question(args, once ? COPY : (o.about ?? COPY), ["Start command: x", ...(once ? ["Done once in the copy: a", "Done once in the copy: b"] : [])]));
  };
const jobId = (t: string) => /jobId: (\S+)/.exec(t)![1];

test("try asks on a page that shows what it covers, and each kind of no runs nothing and is never called failed", async () => {
  const yes = setup(() => "answer=yes", java());
  const t = await yes.call("check_app_try", INPUT);
  assert.match(t, /state: done[\s\S]*Every action alone/);
  for (const part of ["May I copy your app and try these actions once?", "Start command: x", "\u2022 a", "\u2022 b", "&quot;a&quot; is the request POST /a", "abc1234", "local.cfg", ">Yes</button>", ">No</button>"]) assert.ok(yes.pages[0].includes(part), part);
  assert.deepEqual(yes.started[0].slice(0, 5), ["-jar", "devbuddy.jar", "consistency", "try", "--ask-lines"]);
  assert.ok(!fs.readdirSync(app).some((f) => f.endsWith(".yml")), "nothing is written into the project");
  const secret = yes.links[0].split("/").pop()!;
  assert.ok(!t.includes(secret) && !t.includes("127.0.0.1"), "Claude never gets the link");
  const all = (dir: string): string => fs.readdirSync(dir, { withFileTypes: true }).map((f) => (f.isDirectory() ? all(path.join(dir, f.name)) : fs.readFileSync(path.join(dir, f.name), "utf-8"))).join("");
  assert.ok(!all(process.env.CTX_COMPILE_HOME!).includes(secret), "no file has the link");

  for (const [s, why] of [
    [setup(() => "answer=no", java()), /Not run: you said no\./],
    [setup(() => null, java()), /Not run: the page was closed without an answer\./],
    [setup(() => null, java(), async () => "no browser"), /Not run: DevBuddy's page didn't open in your browser \(no browser\)\./],
  ] as const) {
    const no = await s.call("check_app_try", INPUT);
    assert.match(no, why);
    assert.match(no, /state: not run/);
    assert.doesNotMatch(no, /fail|Every action alone/i);
  }
});

test("the person ticks the stories; only those run, one yes covers the new copy too, and the page shows each result", async () => {
  const s = setup((html) => (html.includes("What should I test") ? "answer=yes&choice=0&choice=1" : "answer=yes"), java());
  const tryId = jobId(await s.call("check_app_try", INPUT));
  const t = await s.call("check_app_run", { tryId, stories: STORIES });
  assert.equal(s.pages.length, 2, "no third question");
  for (const part of [...STORIES.flatMap((x) => [x.story, `Must stay true: ${x.stays_true}`]), "I test a copy. Your app and your data are not changed.", "This takes at most about", "Rule: stock", "Run these tests", "Don&#39;t run"]) assert.ok(s.pages[1].includes(part), part);
  assert.doesNotMatch(s.pages[1], /This is normal/);
  const text = fs.readFileSync(given(s.started[1], "--actions"), "utf-8");
  assert.ok(text.startsWith('pairs: [{"first":"a","second":"a","customers":2},{"first":"a","second":"b","customers":1}]\nactions:'), text);
  assert.match(t, /state: done[\s\S]*"Two people do b at once".*NOT TESTED, the person didn't tick it/);
  assert.ok(t.includes(LIMITS) && t.includes("INCONSISTENT"));
  const now = await s.see[1]();
  for (const part of ["Problem: wrong data in 8 of 10 tries.", "No problem found in 60 tries.", "Not tested: you didn&#39;t tick it."]) assert.ok(now.includes(part), part);
  assert.equal((now.match(/This is normal in my app/g) ?? []).length, 1);
  await s.press[1]("row=0", "normal");
  assert.deepEqual([s.started[2][3], given(s.started[2], "--test")], ["normal", "a + a (two customers)"]);
  assert.match(await s.see[1](), /You called this normal/);
  assert.match(await s.call("check_app_run", { tryId: "other", stories: STORIES }), /Finish check_app_try first/);
});

test("page 1 says first that it is a copy, and the start command is in the small part", async () => {
  const s = setup(() => "answer=yes", java());
  await s.call("check_app_try", INPUT);
  const at = (part: string) => (assert.ok(s.pages[0].includes(part), part), s.pages[0].indexOf(part));
  assert.ok(at("May I copy your app") < at("I test a copy. Your app and your data are not changed."));
  assert.ok(at("I test a copy.") < at("\u2022 a"));
  assert.ok(at(">No</button>") < at('<div class="small">') && at('<div class="small">') < at("Start command: x"));
});

const listedAs = (...names: string[]) => `Worth a test, different parts of the app first (x):\n${names.map((n, i) => `${i === 5 ? "Next, offered to the person after the results, NOT TESTED yet:\n" : ""}    ${i + 1}. ${n}: both change t (stock)\n`).join("")}`;
const until = async (what: () => boolean) => {
  for (let i = 0; i < 300 && !what(); i++) await new Promise((r) => setTimeout(r, 10));
  assert.ok(what(), "it did not come");
};

test("a useful story about two different people must be among the stories", async () => {
  const s = setup((html) => (html.includes("What should I test") ? ALL : "answer=yes"), java({ fields: listedAs("a + b (same customer)", "b + b (two customers)") }));
  const tryId = jobId(await s.call("check_app_try", INPUT));
  const own = STORIES.map((x) => ({ ...x, customers: 1 }));
  assert.match(await s.call("check_app_run", { tryId, stories: own }), /At least one must be about two different people: take "b \+ b \(two customers\)" from the list/);
  assert.equal(s.pages.length, 1);
  assert.match(await s.call("check_app_run", { tryId, stories: STORIES }), /state: done/);
  const none = setup((html) => (html.includes("What should I test") ? ALL : "answer=yes"), java({ fields: listedAs("a + b (same customer)") }));
  assert.match(await none.call("check_app_run", { tryId: jobId(await none.call("check_app_try", INPUT)), stories: own }), /state: done/, "no such story, no refusal");
});

test("when DevBuddy stops, the page itself says why in one line", async () => {
  const stops = (when: "try" | "run"): Java => (args, out, answers, end) => {
    if (args.includes("try") !== (when === "try")) return java()(args, out, answers, end);
    out.write(question(args, COPY, ["Start command: x", ...(when === "try" ? ["Done once in the copy: a", "Done once in the copy: b"] : [])]));
    answers.once("data", () => (out.write("Made a temporary copy.\nconsistency: the copy's address\n"), out.write("consistency: the copy could not be started <again>\n"), end(1)));
  };
  const first = setup(() => "answer=yes", stops("try"));
  assert.match(await first.call("check_app_try", INPUT), /state: stopped/);
  assert.match(await first.see[0](), /DevBuddy stopped<\/h1><p>Why: The copy could not be started &lt;again&gt;<\/p>/);
  const second = setup((html) => (html.includes("What should I test") ? ALL : "answer=yes"), stops("run"));
  assert.match(await second.call("check_app_run", { tryId: jobId(await second.call("check_app_try", INPUT)), stories: STORIES }), /state: stopped/);
  assert.match(await second.see[1](), /There is no result\.<\/p><p>Why: The copy could not be started/);
  assert.equal(stoppedBecause(["DevBuddy could not start java: x"]), "DevBuddy could not start java: x");
  assert.equal(stoppedBecause([]), "DevBuddy ended without saying why.");
  for (const page of [await first.see[0](), await second.see[1]()]) assert.doesNotMatch(page, /Claude tells you why/);
});

test("more than ten actions come in closed groups with their numbers, and everything that the yes covers is one click away", async () => {
  const many = (n: number, group: (i: number) => string) => `actions:\n${Array.from({ length: n }, (_, i) => `  - {name: act ${i}, request: POST /p${i}${group(i)}}\n`).join("")}`;
  const plays = (n: number): Java => (args, out, answers, end) => {
    out.write(question(args, COPY, ["Start command: x", ...Array.from({ length: n }, (_, i) => `Done once in the copy: act ${i}`)]));
    answers.once("data", () => end(0));
  };
  const long = setup(() => "answer=yes", plays(12));
  const some = many(12, (i) => (i < 7 ? ", group: Notes" : i < 11 ? ", group: My account" : ""));
  assert.match(await long.call("check_app_try", { ...INPUT, actions: some }), /There are 12 actions\. Give each one a group/);
  assert.equal(long.pages.length, 0);
  await long.call("check_app_try", { ...INPUT, actions: many(12, (i) => (i < 7 ? ", group: Notes" : ", group: My account")) });
  const page = long.pages[0];
  const part = (title: string) => page.slice(page.indexOf(`<summary>${title}</summary>`), page.indexOf("</details>", page.indexOf(`<summary>${title}</summary>`)));
  assert.equal((part("Notes (7)").match(/<li>/g) ?? []).length, 7);
  assert.equal((part("My account (5)").match(/<li>/g) ?? []).length, 5);
  const covers = part("Your yes covers this and nothing else: click to see all of it");
  for (let i = 0; i < 12; i++) assert.ok(covers.includes(`&quot;act ${i}&quot; is the request POST /p${i}<`), `act ${i}`);
  for (const x of ["Start command: x", "abc1234", "local.cfg"]) assert.ok(covers.includes(x), x);
  assert.ok(!page.includes("\u2022 act") && page.includes("These are 12 actions."));
  const short = setup(() => "answer=yes", plays(10));
  await short.call("check_app_try", { ...INPUT, actions: many(10, () => "") });
  assert.ok(!short.pages[0].includes("<details>") && short.pages[0].includes("\u2022 act 9"));
});

test("the next stories are offered after the results, and run only after a new yes", async () => {
  const actions = `actions:\n${["a", "b", "c", "d"].map((n) => `  - {name: ${n}, request: POST /${n}}\n`).join("")}`;
  const names = ["a + a (two customers)", "a + b (same customer)", "b + b (two customers)", "a + b (two customers)", "a + a (same customer)", "c + c (same customer)", "c + d (two customers)"];
  const next = [
    { story: "One person does c two times", stays_true: "c is saved once", first: "c", second: "c", customers: 1 },
    { story: "Two people do c and d", stays_true: "c and d fit together", first: "c", second: "d", customers: 2 },
  ];
  let answer: string | null = "answer=no";
  const s = setup((html) => (html.includes("What should I test next") ? answer : html.includes("What should I test") ? ALL : "answer=yes"), java({ fields: listedAs(...names) }));
  const tryId = jobId(await s.call("check_app_try", { ...INPUT, actions }));
  assert.match(await s.call("check_app_run", { tryId, stories: STORIES }), /Write a story for each of these too, in "next": "c \+ c \(same customer\)", "c \+ d \(two customers\)"/);
  const t = await s.call("check_app_run", { tryId, stories: STORIES, next });
  assert.match(t, /state: done[\s\S]*offers the person the next 2: c \+ c \(same customer\); c \+ d \(two customers\)\. They are NOT TESTED/);
  const id = jobId(t);
  assert.match(await s.see[1](), /2 more good tests are left\. I ask you again before they run\.[\s\S]*Test the next 2/);
  assert.deepEqual([s.pages.length, s.started.length], [2, 2], "nothing starts by itself");

  await s.press[1]("", "more");
  await s.press[1]("", "more");
  assert.match(await s.call("check_app_status", { jobId: id }), /The person asked for the next tests[\s\S]*Not run: you said no\./);
  assert.deepEqual([s.pages.length, s.started.length], [3, 2], "one page, and a no runs nothing");
  for (const x of [...next.flatMap((n) => [n.story, n.stays_true]), "Test 1: c + c (same customer)", "Run these tests"]) assert.ok(s.pages[2].includes(x), x);
  assert.ok(!s.pages[2].includes(STORIES[0].story));
  assert.match(await s.see[1](), /Not run: you said no\. 2 more good tests are left[\s\S]*Test the next 2/, "the person may change their mind");

  answer = "answer=yes&choice=1";
  await s.press[1]("", "more");
  await until(() => s.started.length === 3);
  const then = await s.call("check_app_status", { jobId: id });
  assert.match(then, /state: done[\s\S]*"One person does c two times".*NOT TESTED, the person didn't tick it/);
  assert.ok(fs.readFileSync(given(s.started[2], "--actions"), "utf-8").startsWith('pairs: [{"first":"c","second":"d","customers":2}]\n'), "only what was ticked");
  assert.match(await s.see[1](), /The results of the next tests are on their own page\./);
  assert.doesNotMatch(await s.see[1](), /Test the next 2/);
});

test("near-copies are refused as a story, and too few stories come back once", async () => {
  const fields = "Only 2 different stories. For more, correct what failed\nNo test yet for \"one name\": write an action\nThe same stories in another way, NOT TESTED:\n    a + a (two customers): both change t (other)\n";
  const s = setup((html) => (html.includes("What should I test") ? ALL : "answer=yes"), java({ fields }));
  const again = async () => jobId(await s.call("check_app_try", INPUT));
  const tryId = await again();
  assert.match(await s.call("check_app_run", { tryId, stories: STORIES }), /"Two people do a at once" is the same story as one on the list/);
  const other = STORIES.slice(1);
  assert.match(await s.call("check_app_run", { tryId, stories: other }), /^Not yet\. Only 2 different stories\..*No test yet for "one name"/);
  assert.match(await s.call("check_app_run", { tryId: await again(), stories: other }), /state: done/, "only once");
});

test("what Claude suspects and DevBuddy can't test is in the report with its reason", async () => {
  const s = setup((html) => (html.includes("What should I test") ? ALL : "answer=yes"), java());
  const t = await s.call("check_app_run", { tryId: jobId(await s.call("check_app_try", INPUT)), stories: STORIES, not_tested: [{ suspicion: "a late\n message counts again (app.py:3)", why: "it needs a mail server" }] });
  const line = "Claude suspects this, DevBuddy didn't test it: a late message counts again (app.py:3). Why not: it needs a mail server.";
  assert.ok(t.includes(line), t);
  assert.ok(fs.readFileSync(/Full report.*: (.+report\.txt)/.exec(t)![1], "utf-8").includes(line));
  assert.ok((await s.see[1]()).includes("Why not: it needs a mail server."));
});

test("saved two times is a question with two buttons, asked once, and no problem", async () => {
  const fields = 'Pressed two times: "a" is saved two times (t), also without any overlap. A question for the person, not a bug\nPressed two times: "b" is saved two times. You said that this is right\n';
  for (const answer of ["yes", "no"]) {
    const s = setup((html) => (html.includes("What should I test") ? ALL : "answer=yes"), java({ fields }));
    const t = await s.call("check_app_run", { tryId: jobId(await s.call("check_app_try", INPUT)), stories: STORIES });
    const now = await s.see[1]();
    assert.equal(now.split("Pressing this twice saves it twice. Is that right in your app?").length, 2, "one question, for a only");
    assert.equal(now.split("This is normal in my app").length, 2, "the question is no problem");
    await s.press[1](`row=3&answer=${answer}`, "question");
    await s.press[1](`row=3&answer=${answer === "yes" ? "no" : "yes"}`, "question");
    await s.press[1]("row=0&answer=yes", "question");
    assert.equal(s.started.length, answer === "yes" ? 3 : 2);
    if (answer === "yes") assert.deepEqual([s.started[2][3], given(s.started[2], "--twice")], ["normal", "a"]);
    assert.match(await s.see[1](), answer === "yes" ? /You said that this is right/ : /You said that this is not right/);
    assert.match(await s.call("check_app_status", { jobId: jobId(t) }), answer === "yes" ? /the person said that this is right/ : /the person said that this is NOT right in their app/);
  }
});

test("a test setup is shown whole and added only after a yes", async () => {
  const files = [{ path: "devbuddy_settings.py", content: "from app import *\n\tDB = '<inside>'\n" }];
  const input = { repoPath: app, why: "Your database is outside the folder, so I need an empty one.", files };
  const at = path.join(app, "devbuddy_settings.py");
  for (const [answer, why] of [["answer=no", /Not added: you said no\./], [null, /Not added: the page was closed without an answer\./]] as const) {
    const no = setup(() => answer, java());
    assert.match(await no.call("check_app_setup", input), why);
    assert.ok(!fs.existsSync(at));
    assert.ok(no.pages[0].includes("<pre>from app import *\n\tDB = &#39;&lt;inside&gt;&#39;\n</pre>") && no.pages[0].includes("devbuddy_settings.py"), no.pages[0]);
  }
  const yes = setup(() => "answer=yes", java());
  const bad = async (file: object) => assert.match(await yes.call("check_app_setup", { ...input, files: [{ ...files[0], ...file }] }), /can't be (?:added|seen)/, JSON.stringify(file));
  for (const p of ["app.py", "settings.py", "../devbuddy_a.py", "x/../../devbuddy_a.py", ".git/devbuddy_a.py", path.join(home, "devbuddy_a.py"), "no-folder/devbuddy_a.py", "devbuddy_a.env", "devbuddy.yml"]) await bad({ path: p });
  for (const content of ["a\u202Eb", "a\u200Bb", "a\u0000b", "a\rb"]) await bad({ content });
  assert.equal(yes.pages.length, 0);
  const t = await yes.call("check_app_setup", input);
  assert.match(t, /state: done[\s\S]*Added, not committed: devbuddy_settings\.py[\s\S]*Ask the person whether these files may be committed/);
  assert.equal(fs.readFileSync(at, "utf-8"), files[0].content);
  await bad({});
  fs.rmSync(at);
  assert.deepEqual(yes.started, [], "DevBuddy itself was not started");
});

test("a database outside the folder leads to the offer of a test setup", async () => {
  const s = setup(() => "answer=yes", (args, out, answers, end) => {
    out.write(question(args, COPY, ["Start command: x"]));
    answers.once("data", () => (out.write("The copy tried to open a database outside itself (x)\n"), end(1)));
  });
  assert.match(await s.call("check_app_try", INPUT), /state: stopped[\s\S]*Offer the person a small test setup, and show it with check_app_setup/);
});

test("a no on the page of the tests starts nothing", async () => {
  for (const [answer, why] of [["answer=no", /Not run: you said no\./], ["answer=yes", /Not run: no test was chosen\./], [null, /Not run: the page was closed/]] as const) {
    const s = setup((html) => (html.includes("What should I test") ? answer : "answer=yes"), java());
    const t = await s.call("check_app_run", { tryId: jobId(await s.call("check_app_try", INPUT)), stories: STORIES });
    assert.match(t, why);
    assert.doesNotMatch(t, /fail/i);
    assert.equal(s.started.length, 1, "DevBuddy was not started");
  }
});

test("the yes counts only for exactly what the page showed", async () => {
  const run = async (o: Parameters<typeof java>[0]) => {
    const s = setup((html) => (html.includes("What should I test") ? ALL : "answer=yes"), java(o));
    return { s, t: await s.call("check_app_run", { tryId: jobId(await s.call("check_app_try", INPUT)), stories: STORIES }) };
  };
  for (const [name, o] of Object.entries({
    "another test": { covers: (c: string[]) => [...c, "Test: b + a (two customers), up to 60 runs"] },
    "another rule": { covers: (c: string[]) => c.map((l) => l.replace("stock", "other")) },
    "another commit": { about: { ...COPY, commit: "fff" } },
    "another local file": { about: { ...COPY, files: [] } },
    "other files on the disk": { sha: "0".repeat(64) },
  })) {
    const { t } = await run(o);
    assert.match(t, /Not run: something changed after you saw the page/, name);
    assert.doesNotMatch(t, /INCONSISTENT/, name);
  }
  const longer = await run({ seconds: 3000 });
  assert.equal(longer.s.pages.length, 3);
  assert.match(longer.s.pages[2], /It takes longer than I told you[\s\S]*50 minutes/);
  assert.match(longer.t, /state: done/);
});

test("each result is one honest line", () => {
  const T = "a + a (two customers)";
  const line = (head: string, ...more: string[]) => result([`${T}: ${head}`, ...more], T);
  assert.deepEqual(line("INCONSISTENT. HALF DONE. 10 of 60 runs overlapped.", "    7: inconsistent", "    2: refused, but left a half-done state"), { text: "Problem: wrong data in 7 of 10 tries.", problem: true });
  assert.deepEqual(line("HALF DONE. 10 of 60 runs overlapped.", "    2: refused, but left a half-done state"), { text: "Problem: only half of it was saved in 2 of 10 tries.", problem: true });
  assert.equal(line("SERVER ERROR in 4 of 60 runs. 60 of 60 runs overlapped.").text, "Problem: a server error in 4 of 60 tries.");
  assert.equal(line("LOOK AT THIS: a page that neither order gives in 60 of 60 runs. 60 of 60 runs overlapped.").problem, false);
  assert.match(line("NOTHING WRONG IN WHAT WAS WATCHED, 2 columns not watched. 60 of 60 runs overlapped.").text, /^No problem found in what was watched, in 60 tries/);
  for (const head of ["NOT TESTED: no run overlapped. 0 of 60 runs overlapped.", "NOT PROVEN SAFE. 60 of 60 runs overlapped.", "NOT RELIABLE: x. 60 of 60 runs overlapped."]) assert.match(line(head).text, /^Not known/, head);
  assert.match(result([`${T}: HIDDEN, because you said this is normal`], T).text, /you called this normal before/);
  assert.match(result([], T).text, /^Not known/);
});

test("begin and try stop at changes that are not in git", async () => {
  const s = setup(() => "answer=yes", java());
  assert.match(await s.call("check_app_begin", { repoPath: app }), /Supported now: Flask or Django/);
  fs.writeFileSync(path.join(app, "new.py"), "");
  assert.match(await s.call("check_app_begin", { repoPath: app }), /STOP HERE: There are changes that are not in git \(new\.py\)/);
  assert.match(await s.call("check_app_try", { repoPath: app, actions: ACTIONS, rules: "r" }), /not in git/);
  fs.rmSync(path.join(app, "new.py"));
  assert.equal(s.started.length, 0);
});

test("important fields that no rule watches come back to Claude once, then the person sees the line; the lists are only saved", async () => {
  const fields = "    Not watched, a lost change here would not be seen: t (secret_list)\nChanges every time, so not compared: t (at).\nFields: 2 important fields not watched: quantity, status. 46 technical fields left out.\n";
  const s = setup((html) => (html.includes("What should I test") ? ALL : "answer=yes"), java({ fields }));
  const again = async () => jobId(await s.call("check_app_try", INPUT));
  assert.match(await s.call("check_app_run", { tryId: await again(), stories: STORIES }), /^Not yet\. 2 important fields not watched: quantity, status\..*call check_app_try again/);
  assert.equal(s.pages.length, 1, "the person is not asked about tests yet");
  const t = await s.call("check_app_run", { tryId: await again(), stories: STORIES });
  assert.match(s.pages[2], /2 important fields not watched: quantity, status\. 46 technical fields left out\./);
  assert.match(t, /Fields: 2 important fields not watched/);
  assert.doesNotMatch(t, /secret_list|Changes every time/);
  const saved = fs.readFileSync(/Full report.*: (.+report\.txt)/.exec(t)![1], "utf-8");
  assert.match(saved, /t \(secret_list\)[\s\S]*Changes every time/);
});

test("git's refusal of another user's folder is named as that, and DevBuddy's own files don't count", () => {
  const sub = path.join(app, "my app");
  fs.mkdirSync(path.join(sub, ".claude"), { recursive: true });
  fs.writeFileSync(path.join(sub, "b.py"), "");
  git("add", ".");
  git("commit", "-qm", "second");
  for (const f of ["my app/.claude/settings.local.json", "my app/.mcp.json", "CLAUDE.md", "devbuddy.yml"]) fs.writeFileSync(path.join(app, f), "{}");
  assert.equal(changed(sub), null);
  fs.writeFileSync(path.join(sub, "c.py"), "");
  assert.match(changed(sub)!, /\(my app\/c\.py\)/);
  assert.match(changed(app)!, /my app/);
  for (const f of ["my app/.claude", "my app/.mcp.json", "my app/c.py", "CLAUDE.md", "devbuddy.yml"]) fs.rmSync(path.join(app, f), { recursive: true });
  process.env.GIT_TEST_ASSUME_DIFFERENT_OWNER = "1";
  try {
    assert.match(changed(app)!, /another user of this computer owns it.*safe\.directory/);
  } finally {
    delete process.env.GIT_TEST_ASSUME_DIFFERENT_OWNER;
  }
  assert.match(changed(home)!, /not in a git repository/);
});

/** A DevBuddy that does the last check again. */
const againJava =
  (o: { covers?: string[]; sha?: string; seconds?: number; commit?: string; stop?: string } = {}): Java =>
  (args, out, answers, end) => {
    if (!args.includes("again")) return java()(args, out, answers, end);
    if (o.stop) return out.write(`consistency: ${o.stop}\n`), end(1);
    const covers = ["Test: a + a (two customers), up to 60 runs", "Test: b + b (two customers), up to 60 runs", "\"a\" is the request POST /a", "Rule: stock"];
    const before = {
      date: "2030-01-01T10:00:00+01:00",
      commit: o.commit ?? spawnSync("git", ["rev-parse", "HEAD~1"], { cwd: app, encoding: "utf-8" }).stdout.trim(),
      seconds: 100,
      tests: [{ name: "a + a (two customers)", before: "Problem: wrong data in 8 of 10 tries.", runs: 60 }, { name: "b + b (two customers)", before: "No problem found in 60 tries.", runs: 60 }],
    };
    let n = 0;
    answers.on("data", (d) => {
      if (!String(d).startsWith(`yes ${++n} `)) return end(1);
      if (n === 1) return out.write(question(args, { kind: "tests", seconds: o.seconds ?? 40 }, o.covers ?? covers, 2, o.sha ?? "same"));
      const two = [
        { test: "b + b (two customers)", word: "This got worse after your change", problem: true, before: "No problem found in 60 tries.", now: "Problem: a server error in 4 of 10 tries.", notes: [] },
        { test: "a + a (two customers)", word: "This action stopped working", problem: true, before: "Problem: wrong data in 8 of 10 tries.", now: "Not tried at the same moment.", notes: ["\"a\" doesn't work any more: <b>status 500</b>."] },
      ];
      for (const c of two) out.write(`${c.word}: ${c.test}\n    Before: ${c.before}\n    Now: ${c.now}\nDEVBUDDY COMPARED ${JSON.stringify(c)}\n`);
      out.write("Fields: 1 more looks technical.\nAll details of the new tries, which don't know what was before:\nb + b (two customers): NOT PROVEN SAFE\n");
      end(4);
    });
    out.write(question(args, { ...COPY, before }, covers, 1, "same"));
  };

test("check again: one page with the date, both commits, the changed files and all stories; then before and after side by side, the worst first", async () => {
  const s = setup((html) => (html.includes("What should I test") ? ALL : "answer=yes"), againJava());
  await s.call("check_app_run", { tryId: jobId(await s.call("check_app_try", INPUT)), stories: STORIES });
  fs.writeFileSync(path.join(app, "changed <now>.py".replace(/[<>]/g, "")), "x = 2\n");
  git("add", ".");
  git("commit", "-qm", "a fix");
  const t = await s.call("check_app_again", { repoPath: app });
  const page = s.pages.at(-1)!;
  for (const part of ["1 January 2030", "changed now.py", "1 file", "abc1234", "all 2 tests", "Two people do a at once", "Two people do b at once", "Before: Problem: wrong data in 8 of 10 tries.", "Rule: stock", "POST /a", "2 minutes", "First I try each action alone"]) assert.ok(page.includes(part), part);
  assert.ok(!page.includes("checkbox"), "one yes is for all of them, none can be left out");
  assert.deepEqual(s.started.at(-1), ["-jar", "devbuddy.jar", "consistency", "again", "--ask-lines", "--repo", app], "no actions, rules or stories come from Claude");
  assert.match(t, /state: done[\s\S]*Story "Two people do a at once" = a \+ a[\s\S]*This got worse after your change: b \+ b[\s\S]*This action stopped working: a \+ a/);
  assert.doesNotMatch(t, /DEVBUDDY COMPARED|NOT PROVEN SAFE|Not found again: /);
  const end = await s.see.at(-1)!();
  assert.ok(end.indexOf("This got worse after your change") > 0 && end.indexOf("This got worse after your change") < end.indexOf("This action stopped working"));
  for (const part of ["<i>Before</i>No problem found in 60 tries.", "<i>Now</i>Problem: a server error in 4 of 10 tries.", "&lt;b&gt;status 500&lt;/b&gt;"]) assert.ok(end.includes(part), part);
  assert.doesNotMatch(end.replace(/<style[\s\S]*?<\/style>/, ""), /\b(?:fixed|proven|safe)\b|This is normal/i);
  assert.match(fs.readFileSync(/Full report[^:]*: (.+)$/m.exec(t)![1], "utf-8"), /NOT PROVEN SAFE/, "the details are in the saved report");
});

test("check again: a no, a changed plan or no check before runs nothing", async () => {
  const no = setup(() => "answer=no", againJava());
  assert.match(await no.call("check_app_again", { repoPath: app }), /state: not run\nNot run: you said no\./);
  for (const o of [{ covers: ["Test: a + a (two customers), up to 60 runs"] }, { sha: "other" }]) {
    const t = await setup(() => "answer=yes", againJava(o)).call("check_app_again", { repoPath: app });
    assert.match(t, /Not run: something changed after you saw the page/);
    assert.doesNotMatch(t, /This got worse/);
  }
  const long = setup((html) => (html.includes("longer than I told you") ? "answer=no" : "answer=yes"), againJava({ seconds: 500 }));
  assert.match(await long.call("check_app_again", { repoPath: app }), /Not run: you said no\./);
  const none = setup(() => "answer=yes", againJava({ stop: "nothing was committed since the last check (abc1234)" }));
  const t = await none.call("check_app_again", { repoPath: app });
  assert.match(t, /state: stopped[\s\S]*nothing was committed since the last check/);
  assert.equal(none.pages.length, 0);
  const lost = setup(() => "answer=no", againJava({ commit: "f".repeat(40) }));
  await lost.call("check_app_again", { repoPath: app });
  assert.match(lost.pages[0], /Which files changed since then is not known/);
});

test("the texts ask every question of both kinds", () => {
  for (const q of ["What can run out?", "pressed two times", "two people change the same thing?", "always add up?", "stops halfway?", "arrives late?", "isn't theirs?", "slow with more data?", "Claude suspects this, DevBuddy didn't test it", "needs an action and a rule", "STUCK AT THE START", "adds them only after their yes", "enough for only one of them", "button for the next ones, with a new yes", "AFTER A FIX", "never call a problem fixed, proven or safe"]) assert.ok(BEGIN.includes(q), q);
});

test("the texts name no app that was tested and no known bug, and don't promise a person", () => {
  const s = setup(() => "answer=yes", java());
  const all = [BEGIN, FORMAT, LIMITS, SKILL, ...[...s.tools.values()].map((t) => t.text)].join("\n");
  for (const word of ["oscar", "ctfd", "dribdat", "wger", "bakery", "pretalx", "goreal", "flaskbb", "cart", "checkout", "voucher", "coupon", "shop", "\\border\\b", "\\bbuy", "purchase", "last one", "last item", "twice", "lost item", "t-shirt", "ticket"]) {
    assert.doesNotMatch(all, new RegExp(word, "i"), word);
  }
  assert.ok(SKILL.includes(SAY_FIRST) && s.tools.get("check_app_begin")!.text.includes(SAY_FIRST));
  assert.ok(FORMAT.includes("@example.com") && !/example\.invalid/.test(all), "some apps refuse example.invalid");
  assert.match(all, /never say that only a person can say yes/);
  for (const m of all.matchAll(/only (?:a|the) person can/g)) assert.match(all.slice(Math.max(0, m.index - 30), m.index), /never (?:say|claim) that $/);
});

test("Claude's file tools can't write the files of a check or what is normal", async () => {
  const store = process.env.CTX_COMPILE_HOME!;
  const ask = async (tool_name: string, file: string, key = "file_path") =>
    (await handleHook({ hook_event_name: "PreToolUse", tool_name, cwd: app, tool_input: { [key]: file } }))?.hookSpecificOutput.permissionDecision;
  for (const tool of ["Write", "Edit", "MultiEdit"]) {
    assert.equal(await ask(tool, path.join(store, "x", "..", "Checks", "a.yml")), process.platform === "win32" ? "deny" : undefined);
    assert.equal(await ask(tool, path.relative(app, path.join(store, "checks", "a.yml"))), "deny", "relative");
    assert.equal(await ask(tool, path.join(store, "checks", "check-try-1", "actions.yml")), "deny");
    assert.equal(await ask(tool, path.join(home, "data", "checks", "0123456789abcdef", "remembered.json")), "deny");
    assert.equal(await ask(tool, path.join(home, "data", "checks", "0123456789abcdef", "last.json")), "deny", "what a fix is compared with");
    assert.equal(await ask(tool, path.join(app, "app.py")), undefined);
  }
  assert.equal(await ask("NotebookEdit", path.join(store, "checks", "a.ipynb"), "notebook_path"), "deny");
});

test("the hook never shortens a check_app result, not even one it has seen before, and shortens others", async () => {
  const line = (i: number) => `    test ${i}: NOT TESTED, a field that no rule watches, and words to make it long enough`;
  const long = Array.from({ length: 200 }, (_, i) => line(i)).join("\n");
  const json = JSON.stringify(Array.from({ length: 60 }, (_, i) => ({ id: i, name: `row ${i}`, empty: null })), null, 2);
  const after = (tool_name: string, text: string) =>
    handleHook({ hook_event_name: "PostToolUse", cwd: app, session_id: "check-app", tool_name, tool_input: { jobId: "x" }, tool_response: [{ type: "text", text }] });
  for (const tool of ["check_app_begin", "check_app_try", "check_app_run", "check_app_again", "check_app_status"]) {
    for (const name of [`mcp__ctx-compile__${tool}`, `mcp__plugin_devbuddy__${tool}`]) {
      for (const text of [long, long, json]) assert.equal(await after(name, text), null, name);
    }
  }
  assert.ok(await after("mcp__db__list", json), "another connector is still shortened");
  await after("mcp__db__rows", long);
  assert.ok(await after("mcp__db__again", long), "what the chat already shows is still left out");
  assert.equal(await after("mcp__ctx-compile__check_app_status", long), null, "also when another tool showed the same lines");
});

test("the blocks come before everything else the hook does", async () => {
  const deny = async (tool_input: Record<string, unknown>, tool_name = "Bash") =>
    (await handleHook({ hook_event_name: "PreToolUse", tool_name, cwd: app, session_id: "s", tool_input }))?.hookSpecificOutput.permissionDecision;
  const start = "java -jar devbuddy-agent.jar consistency check --repo .";
  for (const shell of ["Bash", "PowerShell"]) {
    assert.equal(await deny({ command: start }, shell), "deny");
    assert.equal(await deny({ command: start, run_in_background: true }, shell), "deny", "in the background too");
    assert.equal(await deny({ command: `npm test && ${start}` }, shell), "deny", "also behind a command that is shortened");
  }
  assert.equal(await deny({ command: "java -jar devbuddy-agent.jar consistency again" }), "deny");
  assert.equal(await deny({ command: "rm x/checks/0123456789abcdef/last.json" }), "deny");
  assert.equal(await deny({ command: "npm test" }), undefined);
});

test("setup --check-app adds only what is needed, keeps the rest, and leaves git clean", async () => {
  fs.mkdirSync(path.join(app, ".claude"), { recursive: true });
  fs.writeFileSync(path.join(app, ".claude", "settings.local.json"), '{"permissions":{"allow":["Read"],"deny":["Read(x)"]}}');
  const made = await runCheckAppSetup(app);
  assert.deepEqual(made.map((c) => c.action), ["created", "updated", "created"]);
  assert.ok((await runCheckAppSetup(app)).every((c) => c.action === "unchanged"));
  assert.equal(spawnSync("git", ["status", "--porcelain"], { cwd: app, encoding: "utf-8" }).stdout, "");
  const read = () => JSON.parse(fs.readFileSync(path.join(app, ".claude", "settings.local.json"), "utf-8"));
  assert.deepEqual(read().permissions, { allow: ["Read"], deny: ["Read(x)", ...SECRETS] });
  const matcher = new RegExp(`^(?:${read().hooks.PreToolUse[0].matcher})$`);
  for (const t of ["Write", "Edit", "Bash", "PowerShell"]) assert.match(t, matcher);
  assert.doesNotMatch("mcp__ctx-compile__check_app_run", matcher, "no check of the mode any more");
  assert.match(fs.readFileSync(path.join(app, ".claude/skills/check-my-app/SKILL.md"), "utf-8"), /^---\nname: check-my-app\n/);
  assert.ok(!fs.existsSync(path.join(app, "CLAUDE.md")));
  await runSetup(app, { statusLine: false, panel: false, home });
  assert.equal(read().hooks.PreToolUse.length, 1);
  for (const t of ["Bash", "PowerShell", "Read", "Grep", "Glob", "mcp__db__list"]) assert.match(t, new RegExp(`^(?:${read().hooks.PostToolUse[0].matcher})$`));
  assert.equal(read().hooks.SessionStart[0].matcher, "compact|clear");
  assert.match(read().hooks.PreToolUse[0].matcher, /NotebookEdit/, "the ordinary setup doesn't switch it off");
});
