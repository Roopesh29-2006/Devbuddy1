import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { EventEmitter } from "node:events";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { after, beforeEach, test } from "node:test";
import { automatic, noteMode } from "./askPerson.js";
import { changed, CheckJobs, registerCheckAppTools, type SpawnCheck } from "./checkApp.js";
import { BEGIN, FORMAT, LIMITS, SKILL } from "./checkAppText.js";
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
type Form = { message: string; requestedSchema: { properties: Record<string, { enum: string[]; title: string }> } };

/** The tools with a person who answers as `person` says, and a DevBuddy that plays `java`. */
function setup(person: (form: Form) => unknown, java: (args: string[], out: PassThrough, answers: PassThrough, end: (code: number) => void) => void) {
  const tools = new Map<string, { text: string; run: (input: Record<string, unknown>) => Promise<Result> }>();
  const asked: Form[] = [];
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
  const mcp = {
    server: {
      getClientCapabilities: () => ({ elicitation: {} }),
      elicitInput: async (form: Form) => (asked.push(form), person(form)),
    },
    tool: (name: string, text: string, _schema: unknown, run: never) => tools.set(name, { text, run }),
  };
  registerCheckAppTools(mcp as never, new CheckJobs(spawn), () => "devbuddy.jar", 3000);
  const call = async (name: string, input: Record<string, unknown>, mode = "default") => {
    noteMode(mode);
    const r = await tools.get(name)!.run(input);
    return r.content[0].text;
  };
  return { tools, asked, started, call };
}

const question = (covers: string[], number = 1) => `DEVBUDDY ASKS ${JSON.stringify({ number, question: "Go on?", yes: "Yes, run exactly this", covers, checksum: "c".repeat(64) })}\n`;
const ACTIONS = "actions:\n  - {name: a, request: POST /a}\n  - {name: b, request: POST /b}\n";
const say = (answer: string) => ({ action: "accept", content: { answer } });
const YES = say("Yes, run exactly this");
beforeEach(() => fs.rmSync(path.join(home, "store", "claude-mode.json"), { force: true }));

const tryJava = (_: string[], out: PassThrough, answers: PassThrough, end: (code: number) => void) => {
  out.write(question(["Start command: x"]));
  answers.once("data", (d) => {
    const yes = String(d).startsWith("yes 1 ");
    out.write(yes ? "Every action alone:\n" : "nothing was made\n");
    end(yes ? 0 : 1);
  });
};

test("try asks in the window, and a no runs nothing", async () => {
  const no = setup(() => say("No"), tryJava);
  const t = await no.call("check_app_try", { repoPath: app, actions: ACTIONS, rules: "rules: []" });
  assert.equal(no.asked.length, 1);
  assert.match(no.asked[0].message, /- Start command: x/);
  assert.match(t, /state: failed/);
  assert.match(t, /Not run: you said no\./);
  assert.doesNotMatch(t, /Every action alone/);
  const yes = setup(() => YES, tryJava);
  assert.match(await yes.call("check_app_try", { repoPath: app, actions: ACTIONS, rules: "rules: []" }), /state: done[\s\S]*Every action alone/);
  assert.deepEqual(yes.started[0].slice(0, 5), ["-jar", "devbuddy.jar", "consistency", "try", "--ask-lines"]);
  assert.ok(!fs.readdirSync(app).some((f) => f.endsWith(".yml")), "nothing is written into the project");
});

test("an automatic mode starts nothing and says how to go on", async () => {
  const s = setup(() => YES, tryJava);
  for (const mode of ["auto", "acceptEdits", "bypassPermissions", "dontAsk", "plan"]) {
    const t = await s.call("check_app_try", { repoPath: app, actions: ACTIONS, rules: "r" }, mode);
    assert.match(t, /Turn auto mode off with Shift\+Tab, then ask again/, mode);
  }
  assert.deepEqual([s.started, s.asked], [[], []]);
});

test("a question that comes later waits while the mode is automatic, and is asked afterwards", async () => {
  const s = setup(() => YES, (_, out, answers, end) => {
    out.write(question(["one"]));
    answers.on("data", (d) => {
      if (String(d).startsWith("yes 1 ")) setTimeout(() => out.write(question(["two"], 2)), 3300);
      else {
        out.write(`second: ${d}`);
        end(0);
      }
    });
  });
  const id = /jobId: (\S+)/.exec(await s.call("check_app_try", { repoPath: app, actions: ACTIONS, rules: "r" }))![1];
  assert.match(await s.call("check_app_try", { repoPath: app, actions: ACTIONS, rules: "r" }), /Another check is running/);
  await new Promise((r) => setTimeout(r, 500));
  assert.match(await s.call("check_app_status", { jobId: id }, "auto"), /waiting for the person[\s\S]*NOT ASKED YET: Turn auto mode off/);
  assert.equal(s.asked.length, 1);
  assert.match(await s.call("check_app_status", { jobId: id }), /state: done[\s\S]*second: yes 2 /);
  assert.equal(s.asked.length, 2);
});

test("the person chooses the stories; only those run, and the others are named", async () => {
  const stories = [
    { story: "Two people do a at once", first: "a", second: "a", customers: 2 },
    { story: "One person does a and b", first: "a", second: "b", customers: 1 },
    { story: "Two people do b at once", first: "b", second: "b", customers: 2 },
  ];
  let choice: unknown = { action: "accept", content: { story1: "Run it", story2: "This is normal in my app", story3: "Skip" } };
  const s = setup(
    (form) => (form.requestedSchema.properties.story1 ? choice : YES),
    (args, out, answers, end) => {
      if (args.includes("try")) return tryJava(args, out, answers, end);
      out.write(question(["Test: a + a (two customers), up to 60 runs"]));
      answers.once("data", () => (out.write("a + a (two customers): clean.\n"), end(0)));
    }
  );
  const tryId = /jobId: (\S+)/.exec(await s.call("check_app_try", { repoPath: app, actions: ACTIONS, rules: "r" }))![1];
  const t = await s.call("check_app_run", { tryId, stories });
  const form = s.asked[1].requestedSchema.properties;
  assert.deepEqual(form.story2.enum, ["Run it", "Skip", "This is normal in my app"]);
  assert.match(s.asked[2].message, /a \+ a \(two customers\), up to 60 runs: Two people do a at once/);
  const file = s.started[1][s.started[1].indexOf("--actions") + 1];
  const text = fs.readFileSync(file, "utf-8");
  assert.ok(text.startsWith('pairs: [{"first":"a","second":"a","customers":2}]\nnormal: [{"first":"a","second":"b","customers":1}]\nactions:'), text);
  assert.match(t, /"Two people do b at once".*NOT TESTED, the person skipped it/);
  assert.match(t, /"One person does a and b".*HIDDEN, the person called it normal/);
  assert.match(t, /clean\./);
  assert.ok(t.includes(LIMITS));

  const before = s.started.length;
  for (choice of [{ action: "decline" }, { action: "cancel" }, { action: "accept", content: {} }, { action: "accept", content: { story1: "Skip", story2: "This is normal in my app", story3: "Skip" } }]) {
    assert.match(await s.call("check_app_run", { tryId, stories }), /nothing was run|Nothing was run/);
  }
  assert.equal(s.started.length, before);
  assert.match(await s.call("check_app_run", { tryId: "other", stories }), /Finish check_app_try first/);
});

test("begin and try stop at changes that are not in git", async () => {
  const s = setup(() => YES, tryJava);
  assert.match(await s.call("check_app_begin", { repoPath: app }), /Supported now: Flask or Django/);
  fs.writeFileSync(path.join(app, "new.py"), "");
  assert.match(await s.call("check_app_begin", { repoPath: app }), /STOP HERE: There are changes that are not in git \(new\.py\)/);
  assert.match(await s.call("check_app_try", { repoPath: app, actions: ACTIONS, rules: "r" }), /not in git/);
  fs.rmSync(path.join(app, "new.py"));
  assert.equal(s.started.length, 0);
});

test("important fields that no rule watches come back to Claude once, then the person sees the line; the lists are only saved", async () => {
  const s = setup(
    (form) => (form.requestedSchema.properties.story1 ? { action: "accept", content: { story1: "Run it" } } : YES),
    (args, out, answers, end) => {
      out.write(question(["x"]));
      answers.once("data", () => {
        if (args.includes("check")) out.write("a + a (two customers): clean.\n    Not watched, a lost change here would not be seen: t (secret_list)\nChanges every time, so not compared: t (at).\nIgnored by the rules file: none.\n");
        out.write("Fields: 2 important fields not watched: quantity, status. 46 technical fields left out.\n");
        end(0);
      });
    }
  );
  const stories = [{ story: "Two people do a at once", first: "a", second: "a", customers: 2 }];
  const again = async () => /jobId: (\S+)/.exec(await s.call("check_app_try", { repoPath: app, actions: ACTIONS, rules: "r" }))![1];
  assert.match(await s.call("check_app_run", { tryId: await again(), stories }), /^Not yet\. 2 important fields not watched: quantity, status\..*call check_app_try again/);
  assert.equal(s.asked.length, 1, "the person is not asked about tests yet");
  const t = await s.call("check_app_run", { tryId: await again(), stories });
  assert.match(s.asked[2].message, /2 important fields not watched: quantity, status\. 46 technical fields left out\./);
  assert.match(t, /Fields: 2 important fields not watched/);
  assert.doesNotMatch(t, /secret_list|Changes every time|Ignored by/);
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

test("the texts ask every question of both kinds", () => {
  for (const q of ["What can run out?", "pressed two times", "two people change the same thing?", "always add up?", "stops halfway?", "arrives late?", "isn't theirs?", "slow with more data?", "Claude suspects this, DevBuddy didn't test it"]) assert.ok(BEGIN.includes(q), q);
});

test("the texts name no app that was tested and no known bug, and don't promise a person", () => {
  const s = setup(() => YES, tryJava);
  const all = [BEGIN, FORMAT, LIMITS, SKILL, ...[...s.tools.values()].map((t) => t.text)].join("\n");
  for (const word of ["oscar", "ctfd", "dribdat", "wger", "bakery", "pretalx", "goreal", "flaskbb", "cart", "checkout", "voucher", "coupon", "shop", "\\border\\b", "\\bbuy", "purchase", "last one", "last item", "twice", "lost item", "t-shirt", "ticket"]) {
    assert.doesNotMatch(all, new RegExp(word, "i"), word);
  }
  assert.match(all, /never say that only a person can say yes/);
  for (const m of all.matchAll(/only (?:a|the) person can/g)) assert.match(all.slice(Math.max(0, m.index - 30), m.index), /never (?:say|claim) that $/);
});

test("Claude's file tools can't write the mode, the files of a check or what is normal", async () => {
  const store = process.env.CTX_COMPILE_HOME!;
  const ask = async (tool_name: string, file: string, key = "file_path") =>
    (await handleHook({ hook_event_name: "PreToolUse", tool_name, cwd: app, permission_mode: "default", tool_input: { [key]: file } }))?.hookSpecificOutput.permissionDecision;
  for (const tool of ["Write", "Edit", "MultiEdit"]) {
    assert.equal(await ask(tool, path.join(store, "claude-mode.json")), "deny", tool);
    assert.equal(await ask(tool, path.join(store, "x", "..", "Claude-Mode.json")), process.platform === "win32" ? "deny" : undefined);
    assert.equal(await ask(tool, path.relative(app, path.join(store, "claude-mode.json"))), "deny", "relative");
    assert.equal(await ask(tool, path.join(store, "checks", "check-try-1", "actions.yml")), "deny");
    assert.equal(await ask(tool, path.join(home, "data", "checks", "0123456789abcdef", "remembered.json")), "deny");
    assert.equal(await ask(tool, path.join(app, "app.py")), undefined);
  }
  assert.equal(await ask("NotebookEdit", path.join(store, "claude-mode.json"), "notebook_path"), "deny");
  assert.match(automatic()!, /hook did not run/, "none of these calls is a note of the mode");
});

test("the hook never shortens a check_app result, not even one it has seen before, and shortens others", async () => {
  const line = (i: number) => `    test ${i}: NOT TESTED, a field that no rule watches, and words to make it long enough`;
  const long = Array.from({ length: 200 }, (_, i) => line(i)).join("\n");
  const json = JSON.stringify(Array.from({ length: 60 }, (_, i) => ({ id: i, name: `row ${i}`, empty: null })), null, 2);
  const after = (tool_name: string, text: string) =>
    handleHook({ hook_event_name: "PostToolUse", cwd: app, session_id: "check-app", tool_name, tool_input: { jobId: "x" }, tool_response: [{ type: "text", text }] });
  for (const tool of ["check_app_begin", "check_app_try", "check_app_run", "check_app_status"]) {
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
    (await handleHook({ hook_event_name: "PreToolUse", tool_name, cwd: app, session_id: "s", permission_mode: "default", tool_input }))?.hookSpecificOutput.permissionDecision;
  const start = "java -jar devbuddy-agent.jar consistency check --repo .";
  for (const shell of ["Bash", "PowerShell"]) {
    assert.equal(await deny({ command: start }, shell), "deny");
    assert.equal(await deny({ command: start, run_in_background: true }, shell), "deny", "in the background too");
    assert.equal(await deny({ command: `npm test && ${start}` }, shell), "deny", "also behind a command that is shortened");
  }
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
  for (const t of ["Write", "Edit", "Bash", "PowerShell", "mcp__ctx-compile__check_app_run"]) assert.match(t, matcher);
  assert.match(fs.readFileSync(path.join(app, ".claude/skills/check-my-app/SKILL.md"), "utf-8"), /^---\nname: check-my-app\n/);
  assert.ok(!fs.existsSync(path.join(app, "CLAUDE.md")));
  await runSetup(app, { statusLine: false, panel: false, home });
  assert.equal(read().hooks.PreToolUse.length, 1);
  for (const t of ["Bash", "PowerShell", "Read", "Grep", "Glob", "mcp__db__list"]) assert.match(t, new RegExp(`^(?:${read().hooks.PostToolUse[0].matcher})$`));
  assert.equal(read().hooks.SessionStart[0].matcher, "compact|clear");
  assert.match(read().hooks.PreToolUse[0].matcher, /check_app/, "the ordinary setup doesn't switch it off");
});
