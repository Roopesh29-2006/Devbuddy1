#!/usr/bin/env node
/**
 * Compares the shortened command output of CTXbuddy and rtk on the same commands.
 *
 *   node benchmarks/compare-tools.mjs --rtk <path to rtk executable> [--out file.json]
 *
 * Each command runs three times in the same folder: as it is, as rtk's Claude Code hook rewrites
 * it, and as CTXbuddy's hooks (one before and one after the command) change it. Tokens are counted with one tokenizer. "Kept" is the
 * share of facts from the plain output (failing tests, error positions, matches, file names, changed
 * lines) that can still be read in the shortened one. Where rtk's hook leaves a command alone, its
 * hand-typed form is measured too. Both tools get an empty home folder of their own.
 */
import { execFileSync, spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { countTokens } from "../packages/compiler/dist/tokenizer.js";

const REPO = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const HOOK = path.join(REPO, "packages/mcp-server/dist/hook.js");
const arg = (name) => {
  const i = process.argv.indexOf(`--${name}`);
  return i > 0 ? process.argv[i + 1] : undefined;
};
const rtk = arg("rtk") && path.resolve(arg("rtk"));
if (!rtk || !fs.existsSync(rtk)) {
  console.error("usage: node benchmarks/compare-tools.mjs --rtk <path to rtk executable> [--out file.json]");
  process.exit(1);
}

// ---------- folders with something to show ----------
const work = fs.mkdtempSync(path.join(os.tmpdir(), "ctx-compare-"));
const home = path.join(work, "home");
fs.mkdirSync(home);
const write = (dir, files) => {
  for (const [f, text] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(dir, f)), { recursive: true });
    fs.writeFileSync(path.join(dir, f), text);
  }
  return dir;
};
const list = (n, fn) => Array.from({ length: n }, (_, i) => fn(i + 1));

/** This repository at its last commit, with a few changes on top. */
const repo = path.join(work, "repo");
execFileSync("git", ["clone", "-q", REPO, repo]);
for (const f of ["packages/compiler/src/graph.ts", "packages/router/src/server.ts", "packages/pr-bot/src/index.ts"]) {
  const lines = fs.readFileSync(path.join(repo, f), "utf-8").split("\n");
  for (const at of [20, 90, 160]) if (lines[at]) lines[at] = lines[at].replace(/\r?$/, (end) => ` // edited line ${at}${end}`);
  fs.writeFileSync(path.join(repo, f), lines.join("\n"));
}
write(repo, { "notes/todo.md": "todo\n", "packages/router/src/extra.ts": "export const extra = 1;\n" });

const nodeTests = (failing) =>
  write(path.join(work, failing ? "node-fail" : "node-pass"), {
    "package.json": JSON.stringify({ name: "shop", version: "1.0.0", scripts: { test: "node --test" } }, null, 2),
    "test/cart.test.js": [
      `const test = require("node:test");\nconst assert = require("node:assert");`,
      ...list(60, (i) => `test("cart rule number ${i}", () => {\n  assert.strictEqual(${i} * 2, ${failing && i % 25 === 0 ? i : `${i * 2}`});\n});`),
    ].join("\n"),
  });
const pyTests = (failing) =>
  write(path.join(work, failing ? "py-fail" : "py-pass"), {
    "test_cart.py": list(40, (i) => `def test_cart_rule_${i}():\n    total = ${i} * 2\n    assert total == ${failing && i % 15 === 0 ? i : i * 2}\n`).join("\n"),
  });
const crate = (failing) =>
  write(path.join(work, failing ? "crate-fail" : "crate-pass"), {
    "Cargo.toml": `[package]\nname = "shop"\nversion = "0.1.0"\nedition = "2021"\n`,
    "src/lib.rs": `#[cfg(test)]\nmod tests {\n${list(60, (i) => `    #[test]\n    fn cart_rule_${i}() {\n        assert_eq!(${i} * 2, ${failing && i % 25 === 0 ? i : i * 2});\n    }`).join("\n")}\n}\n`,
  });
const types = write(path.join(work, "types"), {
  "package.json": `{"name":"types","version":"1.0.0"}`,
  "tsconfig.json": `{"compilerOptions":{"strict":true,"noEmit":true,"types":[]},"include":["src"]}`,
  ...Object.fromEntries(
    list(5, (f) => [
      `src/services/orderService${f}.ts`,
      `interface Order { id: number }\nexport const order: Order = { id: 1 };\n${list(8, (i) => `export const v${i} = order.field${f}x${i};`).join("\n")}\n`,
    ])
  ),
});
fs.cpSync(path.join(REPO, "node_modules/typescript"), path.join(types, "node_modules/typescript"), { recursive: true });
write(types, {
  "node_modules/.bin/tsc": `#!/bin/sh\nexec node "$(dirname "$0")/../typescript/bin/tsc" "$@"\n`,
  "node_modules/.bin/tsc.cmd": `@node "%~dp0\\..\\typescript\\bin\\tsc" %*\r\n`,
});
const logs = write(path.join(work, "logs"), {
  "server.log": list(400, (i) =>
    i % 130 === 0
      ? `2026-12-21T10:00:${String(i % 60).padStart(2, "0")}Z ERROR payment ${i} failed: card declined`
      : `2026-12-21T10:00:${String(i % 60).padStart(2, "0")}Z INFO GET /health 200 in 1 ms`
  ).join("\n"),
});

// ---------- commands and the facts that must survive ----------
const matches = (re, pick = (m) => [m[0]]) => (raw) => Array.from(raw.matchAll(re), pick);
const baseNames = (raw) => raw.split(/\r?\n/).map((l) => [path.posix.basename(l.trim())]).filter(([n]) => n);
const has = (text, parts) => parts.every((p) => text.includes(p));
/** All parts of a fact on one line. */
const onOneLine = (text, parts) => text.split(/\r?\n/).some((l) => has(l, parts));

const CASES = [
  { name: "git status", dir: repo, cmd: "git status", facts: matches(/(?:modified:\s+|^\t)(\S+)$/gm, (m) => [path.posix.basename(m[1].replace(/\/$/, ""))]) },
  { name: "git log", dir: repo, cmd: "git log -15", facts: matches(/^commit (\w{7})[^]*?\n\n {4}(.*)$/gm, (m) => [m[1], m[2].slice(0, 40)]) },
  { name: "git diff", dir: repo, cmd: "git diff", facts: matches(/^[+-](?![+-]{2} )(.*\S.*)$/gm, (m) => [m[1].trim()]) },
  { name: "git show, a large commit", dir: repo, cmd: "git show c8a0e54", facts: matches(/^[+-](?![+-]{2} )(.*\S.*)$/gm, (m) => [m[1].trim()]) },
  { name: "ls -la", dir: repo, cmd: "ls -la packages/compiler/src", facts: matches(/^-.*\s(\S+)$/gm, (m) => [m[1]]) },
  { name: "ls -R", dir: repo, cmd: "ls -R packages", facts: matches(/^(\S+\.\w+)$/gm, (m) => [m[1]]) },
  { name: "find", dir: repo, cmd: `find packages -name "*.ts"`, facts: baseNames },
  { name: "grep, many matches", dir: repo, cmd: "grep -rn tokenBudget packages", facts: matches(/^([^:\n]+):(\d+):(.*)$/gm, (m) => [m[2], m[3].trim()]), check: onOneLine },
  { name: "a search and a file view in one script", dir: repo, cmd: "grep -rn tokenBudget packages | head -40; sed -n 1,30p packages/compiler/src/gitGraph.ts", facts: (raw) => [...matches(/^([^:\n]+):(\d+):(.*)$/gm, (m) => [m[2], m[3].trim()])(raw), ...matches(/^(?!packages\/).*\S.*$/gm, (m) => [m[0]])(raw)], check: onOneLine },
  { name: "cat a source file", dir: repo, cmd: "cat packages/compiler/src/graph.ts", facts: matches(/^.*\S.*$/gm, (m) => [m[0].trim()]) },
  { name: "cat a log file", dir: logs, cmd: "cat server.log", facts: matches(/ERROR (.*)$/gm, (m) => [m[1]]) },
  { name: "npm test, all pass", dir: nodeTests(false), cmd: "npm test", manual: "rtk test npm test", facts: matches(/^(?:# |ℹ )pass (\d+)$/gm, (m) => [m[1]]) },
  { name: "npm test, 2 of 60 fail", dir: nodeTests(true), cmd: "npm test", manual: "rtk test npm test", facts: () => [["cart rule number 25"], ["cart rule number 50"], ["50 !== 25"], ["100 !== 50"], ["cart.test.js:76"], ["cart.test.js:151"]] },
  { name: "npm test with tail and cat", dir: path.join(work, "node-fail"), cmd: "npm test 2>&1 | tail -80; cat package.json", facts: () => [["cart rule number 25"], ["cart rule number 50"], ["50 !== 25"], ["100 !== 50"], [`"test"`]] },
  { name: "tsc, 40 errors", dir: types, cmd: "npx tsc --noEmit", facts: matches(/\((\d+),\d+\): error (TS\d+): .*?'(field\w+)'/g, (m) => [m[1], m[2], m[3]]), check: (t, [line, code, field]) => onOneLine(t, [line, field]) && t.includes(code) },
  { name: "pytest, all pass", dir: pyTests(false), cmd: "python -m pytest -v", facts: () => [["40 passed"]] },
  { name: "pytest, 2 of 40 fail", dir: pyTests(true), cmd: "python -m pytest", facts: () => [["test_cart_rule_15"], ["test_cart_rule_30"], ["assert 30 == 15"], ["assert 60 == 30"], ["2 failed"]] },
  { name: "cargo test, all pass", dir: crate(false), cmd: "cargo test", facts: () => [["60 passed"]] },
  { name: "cargo test, 2 of 60 fail", dir: crate(true), cmd: "cargo test", facts: () => [["cart_rule_25"], ["cart_rule_50"], ["left: 50"], ["left: 100"], ["src\\lib.rs:101", "src/lib.rs:101"], ["58 passed"], ["2 failed"]], check: (t, parts) => parts.some((p) => t.includes(p)) },
  { name: "pip list", dir: logs, cmd: "pip list", facts: (raw) => raw.split(/\r?\n/).slice(2).map((l) => l.trim().split(/\s+/)).filter((p) => p.length === 2) },
];

const env = {
  ...process.env,
  HOME: home,
  USERPROFILE: home,
  LOCALAPPDATA: path.join(home, "local"),
  RTK_TELEMETRY_DISABLED: "1",
  // Rust keeps its compiler in the real home folder.
  RUSTUP_HOME: process.env.RUSTUP_HOME ?? path.join(os.homedir(), ".rustup"),
  CARGO_HOME: process.env.CARGO_HOME ?? path.join(os.homedir(), ".cargo"),
  PATH: `${path.dirname(rtk)}${path.delimiter}${process.env.PATH}`,
};
const bash = process.platform === "win32" ? path.join(process.env.ProgramFiles ?? "C:\\Program Files", "Git", "bin", "bash.exe") : "bash";
const start = (file, args, cwd, input = "") =>
  new Promise((resolve, reject) => {
    const child = spawn(file, args, { cwd, env, windowsHide: true });
    const chunks = [];
    child.stdout.on("data", (d) => chunks.push(d));
    child.on("error", reject);
    child.on("close", (code) => resolve({ text: Buffer.concat(chunks).toString("utf-8"), code }));
    child.stdin.end(input);
  });
const run = (cmd, cwd) => start(bash, ["-c", `{ ${cmd}\n} 2>&1`], cwd);
const hook = async (file, args, event) => {
  const { text } = await start(file, args, work, JSON.stringify({ tool_name: "Bash", ...event }));
  return text.trim() ? JSON.parse(text).hookSpecificOutput : undefined;
};
/** rtk says this now and then because its hook is not in ~/.claude/settings.json here; with rtk installed it would not. */
const RTK_NOTICE = /^\[rtk\] \/!\\ No hook installed.*\r?\n/gm;
/** What Claude reads when it runs `command` with the tool's hooks installed. */
const withRtk = async (command, cwd) => {
  const h = await hook(rtk, ["hook", "claude"], { hook_event_name: "PreToolUse", cwd, tool_input: { command } });
  const next = h?.updatedInput?.command;
  const r = await run(next ?? command, cwd);
  return { ...r, text: r.text.replace(RTK_NOTICE, ""), touched: Boolean(next) };
};
const withCtx = async (command, cwd) => {
  const ours = (event) => hook(process.execPath, [HOOK], { cwd, ...event });
  const next = (await ours({ hook_event_name: "PreToolUse", tool_input: { command } }))?.updatedInput?.command;
  const r = await run(next ?? command, cwd);
  if (r.code !== 0) return { ...r, touched: Boolean(next) }; // Claude Code calls the second hook only after a success
  const after = await ours({ hook_event_name: "PostToolUse", tool_input: { command: next ?? command }, tool_response: { stdout: r.text, stderr: "" } });
  return { ...r, text: after?.updatedToolOutput?.stdout ?? r.text, touched: Boolean(next || after) };
};

async function compare(c) {
  const raw = await run(c.cmd, c.dir);
  const facts = c.facts(raw.text);
  const measure = (r) => ({
    touched: r.touched ?? true,
    tokens: countTokens(r.text),
    kept: facts.filter((f) => (c.check ?? has)(r.text, f)).length,
    sameExitCode: r.code === raw.code,
    text: r.text,
  });
  const row = {
    name: c.name,
    command: c.cmd,
    facts: facts.length,
    raw: measure(raw),
    rtk: measure(await withRtk(c.cmd, c.dir)),
    ctx: measure(await withCtx(c.cmd, c.dir)),
  };
  if (!row.rtk.touched && c.manual) row.rtkManual = measure(await run(c.manual, c.dir));
  return row;
}

const rows = [];
const waiting = CASES.map((c, i) => ({ c, i }));
await Promise.all(
  list(4, async () => {
    for (let next = waiting.shift(); next; next = waiting.shift()) rows[next.i] = await compare(next.c);
  })
);

const cell = (m, facts) => `${m.touched ? m.tokens : `${m.tokens} (left alone)`}, ${m.kept}/${facts}${m.sameExitCode ? "" : ", exit code differs"}`;
console.log("| Command | Plain | rtk | CTXbuddy |\n|---|---:|---:|---:|");
for (const r of rows) {
  const manual = r.rtkManual ? `; as \`rtk test\`: ${cell(r.rtkManual, r.facts)}` : "";
  console.log(`| ${r.name} | ${r.raw.tokens}, ${r.raw.kept}/${r.facts} | ${cell(r.rtk, r.facts)}${manual} | ${cell(r.ctx, r.facts)} |`);
}

// Times are taken in turns, after everything else has finished, including CTXbuddy's background counting.
const ways = { plain: run, rtk: withRtk, ctx: withCtx };
const times = { plain: [], rtk: [], ctx: [] };
for (let i = 0; i < 11; i++) {
  for (const [name, way] of Object.entries(ways)) {
    await new Promise((r) => setTimeout(r, 600));
    const from = performance.now();
    await way("git status", repo);
    times[name].push(performance.now() - from);
  }
}
const time = Object.fromEntries(Object.entries(times).map(([k, t]) => [k, Math.round(t.sort((a, b) => a - b)[5])]));
console.log(`\ngit status, hooks included: plain ${time.plain} ms, rtk ${time.rtk} ms, CTXbuddy ${time.ctx} ms`);
if (arg("out")) fs.writeFileSync(arg("out"), JSON.stringify({ at: new Date().toISOString(), rows, time }, null, 1));
await new Promise((r) => setTimeout(r, 2000)); // the last background count
fs.rmSync(work, { recursive: true, force: true });
