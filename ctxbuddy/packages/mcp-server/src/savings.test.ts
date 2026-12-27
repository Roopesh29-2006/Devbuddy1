import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { after, before, test } from "node:test";
import { audit, formatAudit, formatParts, totals } from "./audit.js";
import { handleHook } from "./hookLogic.js";
import { compare, fromCommit, judge, prove, readAnswer, type ProveRun } from "./prove.js";
import { advise, Startup, switchBackOn, switchedOff, switchOff, type StartupPart } from "./startup.js";

let tmp: string;
before(async () => {
  tmp = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-savings-"));
  process.env.CTX_COMPILE_HOME = path.join(tmp, "store");
});
after(async () => {
  delete process.env.CTX_COMPILE_HOME;
  await fs.rm(tmp, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
});

const code = Array.from({ length: 40 }, (_, i) => `export const value${i} = computeTheValue(${i}) + offsetOf(${i});`);
const updated = (out: unknown) => (out as { hookSpecificOutput?: { updatedToolOutput?: unknown } } | null)?.hookSpecificOutput?.updatedToolOutput;
const bash = (session_id: string, command: string, stdout: string, more = {}) =>
  handleHook({ hook_event_name: "PostToolUse", cwd: tmp, session_id, tool_name: "Bash", tool_input: { command }, tool_response: { stdout, stderr: "" }, ...more });

test("text a chat already shows is left out, and comes back when Claude asks again", async () => {
  const text = code.join("\n");
  assert.equal(updated(await bash("s1", "cat a.ts", text)), undefined);
  const second = updated(await bash("s1", "sed -n 1,40p a.ts", text)) as { stdout: string; stderr: string };
  assert.match(second.stdout, /38 lines left out here; this chat already shows them, unchanged, in the result of: cat a\.ts/);
  assert.equal(second.stderr, "");
  assert.equal(updated(await bash("s1", "sed -n 1,40p a.ts", text)), undefined, "the second time Claude gets all of it");
  assert.equal(updated(await bash("s2", "cat a.ts", text)), undefined, "another chat has not seen it");
  assert.equal(updated(await bash("s1", "cat a.ts", text, { agent_id: "helper" })), undefined, "a helper agent has not seen it");
});

test("after /compact nothing counts as shown", async () => {
  const text = code.join("\n");
  await bash("s3", "cat a.ts", text);
  await handleHook({ hook_event_name: "SessionStart", source: "resume", session_id: "s3", cwd: tmp });
  assert.ok(updated(await bash("s3", "cat ./a.ts", text)));
  await handleHook({ hook_event_name: "SessionStart", source: "compact", session_id: "s3", cwd: tmp });
  assert.equal(updated(await bash("s3", "cat a.ts | head -99", text)), undefined);
});

test("a failing test that fails again is never called a repeat", async () => {
  const text = ["not ok 1 - adds", ...code.map((l) => `    ${l}`)].join("\n");
  await bash("s4", "npm test", text);
  const again = updated(await bash("s4", "npm test", text)) as { stdout: string } | undefined;
  assert.doesNotMatch(again?.stdout ?? "", /already shows/);
});

test("a file read again after an edit shows the changed part, with its own line numbers", async () => {
  const read = (lines: string[]) =>
    handleHook({
      hook_event_name: "PostToolUse", cwd: tmp, session_id: "s5", tool_name: "Read", tool_input: { file_path: "/p/a.ts" },
      tool_response: { type: "text", file: { filePath: "/p/a.ts", content: lines.join("\n"), numLines: lines.length, startLine: 1, totalLines: lines.length } },
    });
  assert.equal(await read(code), null);
  const changed = [...code];
  changed[30] = "export const value30 = 0;";
  const out = await read(changed);
  const { file } = updated(out) as { file: { content: string; startLine: number; numLines: number; totalLines: number } };
  const lines = file.content.split("\n");
  assert.equal(lines[31 - file.startLine], changed[30]);
  assert.equal(file.numLines, lines.length);
  assert.ok(lines.length < 15);
  assert.equal(file.totalLines, 40);
  assert.match((out as { hookSpecificOutput: { additionalContext: string } }).hookSpecificOutput.additionalContext, /lines 1-\d+ .*are left out/);
  assert.equal(await read(changed), null, "asked again: all of it");
});

test("search results and a connector's JSON keep their shape", async () => {
  const content = Array.from({ length: 40 }, (_, i) => `src\\deep\\folder\\file.ts:${i + 1}:const path${i} = "C:\\\\x";`).join("\n");
  const grep = updated(await handleHook({ hook_event_name: "PostToolUse", cwd: tmp, session_id: "s6", tool_name: "Grep", tool_input: { pattern: "path" }, tool_response: { mode: "content", numFiles: 1, content } })) as { mode: string; content: string };
  assert.equal(grep.mode, "content");
  assert.ok(grep.content.length < content.length * 0.8);
  assert.match(grep.content, /const path39 = "C:\\\\x";/);
  const rows = Array.from({ length: 30 }, (_, id) => ({ id, name: `row ${id}`, on: true }));
  const json = JSON.stringify({ rows }, null, 4);
  const mcp = updated(await handleHook({ hook_event_name: "PostToolUse", cwd: tmp, session_id: "s6", tool_name: "mcp__db__list", tool_input: {}, tool_response: [{ type: "text", text: json }] })) as Array<{ type: string; text: string }>;
  assert.equal(mcp[0].type, "text");
  assert.ok(mcp[0].text.length < json.length * 0.8);
  assert.deepEqual(JSON.parse(mcp[0].text), { rows });
  assert.equal(await handleHook({ hook_event_name: "PostToolUse", cwd: tmp, session_id: "s6", tool_name: "mcp__db__picture", tool_response: [{ type: "image", data: "x" }] }), null);
});

const names = (server: string, count: number, prefix = "tool") => Array.from({ length: count }, (_, i) => `mcp__${server}__${prefix}_${i}`);
const count = (text: string) => Math.ceil(text.length / 4);

test("what is never used, or there twice, is named; what is needed stays", () => {
  const s = new Startup(count);
  s.read({ type: "prompt_snapshot", systemPrompt: ["You are Claude Code."], tools: [{ name: "Bash", description: "d" }, { name: "PowerShell", description: "d" }, { name: "Workflow", description: "d".repeat(900) }] });
  const uuid = "0a73953a-087f-4b2b-bf2a-90fb5cc853de";
  s.read({ type: "deferred_tools_delta", addedLines: [...names(uuid, 12, "deploy"), ...names("plugin_vercel_vercel", 12, "deploy"), ...names("claude_ai_Gmail", 3, "mail"), ...names("ctx-compile", 5), ...names("ccd_session", 2)] });
  s.read({ type: "mcp_instructions_delta", addedNames: [uuid], addedBlocks: ['## x\nThis connector is named "Vercel", whatever.'] });
  s.read({ type: "skill_listing", content: "- vercel:deploy: Deploys.\n- docs:write: Writes.\n- init: Starts." });
  const uses = new Map([["tool:Bash", 9], ["server:claude_ai_Gmail", 1]]);
  const by = Object.fromEntries(advise(s.list(), uses).map((p) => [p.id, p]));
  assert.equal(by[`server:${uuid}`].name, "Vercel");
  assert.equal(by[`server:${uuid}`].advice, "off");
  assert.match(by[`server:${uuid}`].why, /the same tools as vercel/);
  const oneUsed = Object.fromEntries(advise(s.list(), new Map([[`server:${uuid}`, 2]])).map((p) => [p.id, p.advice]));
  assert.deepEqual([oneUsed[`server:${uuid}`], oneUsed["plugin:vercel"]], ["keep", "off"], "the copy in use stays, even if it costs more");
  assert.equal(by["plugin:docs"].advice, "off");
  assert.equal(by["server:claude_ai_Gmail"].advice, "keep");
  assert.equal(by["server:ctx-compile"].advice, "keep");
  assert.equal(by.app.advice, "keep");
  assert.equal(by["tool:PowerShell"].advice, "off-too");
  assert.equal(by["tool:Bash"].advice, "keep");
  assert.equal(by["tool:Workflow"].advice, "off-too");
});

test("switching off changes only this project's local settings, and undo brings them back", async () => {
  const root = path.join(tmp, "slim");
  const file = path.join(root, ".claude", "settings.local.json");
  await fs.mkdir(path.dirname(file), { recursive: true });
  const own = { permissions: { allow: ["Bash(ls:*)"], deny: ["Read(.env)"] }, enabledPlugins: { "mine@x": false } };
  await fs.writeFile(file, JSON.stringify(own));
  const part = (id: string, tools = 2): StartupPart => ({ id, kind: "connector", name: id, tokens: 1, tools });
  const parts = [part("server:gmail"), part("plugin:docs"), part("tool:Workflow")];
  await switchOff(root, parts, path.join(tmp, "nohome"), 100_000);
  await switchOff(root, parts, path.join(tmp, "nohome"), 60_000);
  const now = JSON.parse(await fs.readFile(file, "utf-8"));
  assert.deepEqual(now.permissions.deny, ["Read(.env)", "mcp__gmail__*", "mcp__plugin_docs_*", "Workflow"]);
  assert.deepEqual(now.deniedMcpServers, [{ serverName: "gmail" }]);
  assert.deepEqual(now.enabledPlugins, { "mine@x": false, "docs@inline": false });
  assert.equal((await switchedOff(root))?.first, 100_000, "the size from before the first time");
  assert.equal(await switchBackOn(root), true);
  assert.deepEqual(JSON.parse(await fs.readFile(file, "utf-8")), own);
  assert.equal(await switchBackOn(root), false);
  await fs.writeFile(file, "{ broken");
  await assert.rejects(switchOff(root, parts, tmp), /not valid JSON/);
  assert.equal(await fs.readFile(file, "utf-8"), "{ broken");
});

test("the audit replays a chat: exact totals, and what would have been left out of each request", async () => {
  const root = path.join(tmp, "audited");
  const home = path.join(tmp, "home");
  const dir = path.join(home, ".claude", "projects", path.resolve(root).replace(/[^a-zA-Z0-9]/g, "-"));
  await fs.mkdir(dir, { recursive: true });
  const at = (minute: number) => new Date(Date.now() - 86_400_000 + minute * 60_000).toISOString();
  const answer = (id: string, minute: number, usage: object, content: unknown[]) => ({ type: "assistant", uuid: `${id}-${Math.random()}`, timestamp: at(minute), message: { id, role: "assistant", model: "claude-opus-5-6", usage: { output_tokens: 10, ...usage }, content } });
  const result = (id: string, text: string) => ({ type: "user", uuid: `r-${id}`, message: { role: "user", content: [{ type: "tool_result", tool_use_id: id, content: text }] } });
  const cat = (id: string, command: string) => ({ type: "tool_use", id, name: "Bash", input: { command } });
  const text = code.join("\n");
  const lines = [
    { attachment: { type: "deferred_tools_delta", addedLines: names("claude_ai_Gmail", 400) } },
    { type: "api-request-blob", message: { role: "system", content: [{ type: "text", text: "x ".repeat(50_000) }] } },
    { type: "user", uuid: "u", message: { role: "user", content: "Look at a.ts" } },
    answer("m1", 0, { cache_creation_input_tokens: 40_000 }, [cat("t1", "cat a.ts")]),
    { attachment: { type: "prompt_snapshot", systemPrompt: ["word ".repeat(20_000)], tools: [{ name: "Bash", description: "Runs a command", schema: {} }] } },
    result("t1", text),
    // The same request is logged once for each of its blocks.
    answer("m2", 1, { cache_read_input_tokens: 40_000, cache_creation_input_tokens: 1_000 }, [{ type: "text", text: "Once more." }]),
    answer("m2", 1, { cache_read_input_tokens: 40_000, cache_creation_input_tokens: 1_000 }, [cat("t2", "sed -n 1,40p a.ts")]),
    result("t2", text),
    answer("m3", 200, { cache_creation_input_tokens: 42_000 }, [{ type: "text", text: "Done." }]),
  ];
  await fs.writeFile(path.join(dir, "chat.jsonl"), lines.map((l) => JSON.stringify(l)).join("\n"));
  const data = await audit(root, 7, { home });
  const t = totals(data.chats);
  assert.equal(t.requests, 3);
  assert.equal(t.sent, 123_000);
  assert.equal(data.newestFirst, 40_000);
  assert.ok(data.scale >= 1 && data.scale <= 1.5);
  const gmail = data.parts.find((p) => p.name === "Gmail")!;
  assert.equal(gmail.advice, "off");
  assert.ok(Math.abs(t.removed.startup - gmail.tokens * data.scale * 3) < t.removed.startup * 0.05);
  assert.ok(t.removed.repeats > 500, "the second look at a.ts is sent once, with the third request");
  assert.equal(t.rebuilds.idle, 1);
  assert.ok((t.savedCost ?? 0) > 0 && t.savedCost! < t.cost!);
  assert.ok(Math.abs(t.made.startup + t.made.loaded + t.made.results + t.made.other - t.sent) < 1);
  assert.match(formatAudit(data), /123,000 tokens, 41,000 for each request/);
  assert.match(formatParts(data), /Gmail/);
  assert.match(formatAudit(await audit(path.join(tmp, "nothing"), 7, { home })), /No Claude Code chats/);
});

const runs = (arm: ProveRun["arm"], sent: number[], right: boolean | null = true): ProveRun[] => sent.map((s) => ({ arm, sent: s, output: 1, cost: s / 1e6, turns: 3, seconds: 9, right }));

test("the verdict needs a difference bigger than the noise, and never excuses a worse result", () => {
  assert.equal(judge([...runs("without", [100, 104, 98]), ...runs("with", [70, 74, 69])]).verdict, "SAVES TOKENS");
  assert.equal(judge([...runs("without", [100, 160, 60]), ...runs("with", [80, 130, 50])]).verdict, "NO CLEAR DIFFERENCE");
  assert.equal(judge([...runs("without", [100, 101, 99]), ...runs("with", [120, 121, 119])]).verdict, "COSTS MORE");
  assert.equal(judge([...runs("without", [100, 101, 99]), ...runs("with", [50, 51]), ...runs("with", [20], false)]).verdict, "WORSE RESULT");
  assert.equal(judge([...runs("without", [100]), ...runs("with", [50])]).verdict, "NOT PROVEN");
  assert.equal(judge([...runs("without", [100, 90], false), ...runs("with", [50, 40])]).verdict, "NOT PROVEN");
  const c = compare([100, 104, 98], [70, 74, 69]);
  assert.ok(c.range![0] > 0.2 && c.range![1] < 0.38 && c.saved > c.range![0] && c.saved < c.range![1]);
});

test("the numbers of Claude Code's answer include its helper agents", () => {
  const json = JSON.stringify({ type: "result", num_turns: 4, duration_ms: 9000, total_cost_usd: 0.5, usage: { input_tokens: 1 }, modelUsage: { a: { inputTokens: 1, cacheReadInputTokens: 10, cacheCreationInputTokens: 100, outputTokens: 5 }, b: { inputTokens: 1000, outputTokens: 7 } } });
  assert.deepEqual(readAnswer(json), { sent: 1111, output: 12, cost: 0.5, turns: 4, seconds: 9 });
  assert.match(readAnswer("Not logged in").failed!, /Not logged in/);
});

test("prove runs the task in copies, hides the tests, and leaves the project alone", async () => {
  const repo = path.join(tmp, "repo with space");
  await fs.mkdir(path.join(repo, "test"), { recursive: true });
  const git = (...args: string[]) => execFileSync("git", ["-C", repo, "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "core.autocrlf=false", "-c", "core.safecrlf=false", ...args], { encoding: "utf-8" });
  git("init", "-q", "-b", "main");
  await fs.writeFile(path.join(repo, "sum.mjs"), "export const add = (a, b) => a - b;\n");
  git("add", "-A");
  git("commit", "-qm", "Start");
  await fs.writeFile(path.join(repo, "sum.mjs"), "export const add = (a, b) => a + b;\n");
  await fs.writeFile(path.join(repo, "test", "sum.test.mjs"), 'import { add } from "../sum.mjs";\nif (add(2, 3) !== 5) process.exit(1);\n');
  git("add", "-A");
  git("commit", "-qm", "Fix add");
  // A stand-in for Claude: reports whether it could see the tests, uses fewer tokens with CTXbuddy, and does the work.
  const fake = path.join(tmp, "fake.mjs");
  await fs.writeFile(fake, `import fs from "node:fs"; let task = ""; for await (const c of process.stdin) task += c;
const ctx = fs.existsSync(".mcp.json"); if (fs.existsSync("test") || task.trim() !== "Fix add") process.exit(3);
fs.writeFileSync("sum.mjs", "export const add = (a, b) => a + b;\\n");
console.log(JSON.stringify({ type: "result", num_turns: 2, duration_ms: 5, total_cost_usd: ctx ? 0.1 : 0.2, usage: { input_tokens: ctx ? 700 : 1000, output_tokens: 1 } }));`);
  const claude = path.join(tmp, process.platform === "win32" ? "claude.cmd" : "claude");
  await fs.writeFile(claude, process.platform === "win32" ? `@"${process.execPath}" "${fake}" %*\r\n` : `#!/bin/sh\nexec "${process.execPath}" "${fake}" "$@"\n`, { mode: 0o755 });
  const from = await fromCommit(repo, "HEAD");
  assert.deepEqual(from.hidden?.files, ["test/sum.test.mjs"]);
  const head = git("rev-parse", "HEAD");
  const proof = await prove(repo, { ...from, check: "node test/sum.test.mjs", runs: 2, claude });
  assert.deepEqual(proof.runs.map((r) => r.arm), ["without", "with", "with", "without"]);
  assert.ok(proof.runs.every((r) => r.right), JSON.stringify(proof.runs));
  assert.equal(proof.verdict, "SAVES TOKENS");
  assert.equal(proof.sent.saved.toFixed(2), "0.30");
  assert.equal(git("status", "--porcelain"), "");
  assert.equal(git("rev-parse", "HEAD"), head);
  await assert.rejects(fromCommit(repo, "HEAD~1"), /./);
});
