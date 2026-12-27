import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { after, before, test } from "node:test";
import { fileURLToPath } from "node:url";
import { RUNGS } from "@ctx-compile/compiler/steps";
import { handleHook } from "./hookLogic.js";
import { loadPrices, requestCost } from "./prices.js";
import { claudeLogDir, formatReport, formatWindows, readReport, readWindows } from "./report.js";
import { isWrappable } from "./runCommand.js";
import { runSetup } from "./setup.js";
import { removeWhenCounted } from "./testFolder.js";
import { wrapCommand } from "./wrapScript.js";

let tmp: string;
const dist = path.dirname(fileURLToPath(import.meta.url));

before(async () => {
  tmp = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-claude-"));
  process.env.CTX_COMPILE_HOME = path.join(tmp, "home");
});
after(() => removeWhenCounted(tmp));

async function folder(name: string, files: Record<string, string> = {}): Promise<string> {
  const dir = path.join(tmp, name);
  await fs.mkdir(dir, { recursive: true });
  for (const [f, text] of Object.entries(files)) {
    await fs.mkdir(path.dirname(path.join(dir, f)), { recursive: true });
    await fs.writeFile(path.join(dir, f), text);
  }
  return dir;
}

test("only plain test, build and lint commands are wrapped", () => {
  for (const ok of ["npm test", "npm run build", "npx tsc --noEmit", "./mvnw -q test", "npm test 2>&1"]) {
    assert.ok(isWrappable(ok), ok);
  }
  for (const no of ["rm -rf x", "npm test; rm -rf x", "npm test && rm x", "npm test | cat", "npm test $(x)", "npm test\nrm x", "npm run dev", "npx vitest --watch", "npx tsc -w", "npm install x", 'npm test -- "a"']) {
    assert.ok(!isWrappable(no), no);
  }
  assert.match(wrapCommand('cd "/c/my app" && npm test 2>&1') ?? "", /^cd "\/c\/my app" && node ".*cli\.js" run -- npm test$/);
});

test("only the test command inside a longer script is rewritten", () => {
  const short = (s: string) => wrapCommand(s)?.replace(/node "[^"]+cli\.js"/g, "CTX") ?? null;
  const changed: Array<[string, string]> = [
    ["npm install express 2>&1 | tail -5; npm test 2>&1 | tail -80; cat package.json", "npm install express 2>&1 | tail -5; CTX run --tail 80 -- npm test | tail -80; cat package.json"],
    ['cd "/c/my app"\necho "--- $(date)"; npm test 2>&1; echo "exit $?"', 'cd "/c/my app"\necho "--- $(date)"; CTX run -- npm test; echo "exit $?"'],
    ["cat > a.js <<'E'\nnpm test\nit's (\nE\nnpm run build && npm test", "cat > a.js <<'E'\nnpm test\nit's (\nE\nCTX run -- npm run build && CTX run -- npm test"],
    ["[ -e a ] && { echo no; exit 1; }\nnpm test # run", "[ -e a ] && { echo no; exit 1; }\nnpm test # run"],
    ["npm test; rm -rf x", "CTX run -- npm test; rm -rf x"],
  ];
  for (const [input, want] of changed) assert.equal(short(input) ?? input, want);

  for (const same of [
    "npm test > out.txt 2>&1; grep fail out.txt", // goes to a file
    'npm test 2>&1 | grep -E "^# fail"', // read by another program
    "npm test 2>&1 | tail -5", // already short
    "npm test | tail -50 | grep x",
    "npm test &",
    "{ npm test; } > out.txt",
    "for i in 1 2; do\nnpm test\ndone | grep x",
    "if true; then npm test; fi",
    "exec > log.txt\nnpm test",
    "npm() { echo; }\nnpm test",
    'echo "npm test; npm test"',
    "bash -c 'cd x && npm test'",
    "X=`date`; npm test",
    "cat <<E\nnpm test", // unfinished here-document
    "echo 'open; npm test",
    "npm test $(x)",
    "npm run dev",
  ]) {
    assert.equal(wrapCommand(same), null, same);
  }
  assert.equal(wrapCommand("npm test; npm run build", "PowerShell"), null);
  assert.match(wrapCommand("npm test", "PowerShell") ?? "", /run -- npm test$/);
});

test("PreToolUse keeps the other fields and never decides about permission", async () => {
  const out = await handleHook({
    hook_event_name: "PreToolUse",
    tool_input: { command: "npm test", description: "Run tests", timeout: 5 },
  });
  const h = out?.hookSpecificOutput as Record<string, Record<string, unknown>>;
  assert.equal(h.updatedInput.description, "Run tests");
  assert.equal(h.updatedInput.timeout, 5);
  assert.ok(!("permissionDecision" in h));
  assert.equal(await handleHook({ hook_event_name: "PreToolUse", tool_input: { command: "npm test", run_in_background: true } }), null);
});

test("PostToolUse shortens stdout only, keeps the full text on disk, and records the saving", async () => {
  const cwd = await folder("post");
  const after = async (command: string, stdout: string) => {
    const out = await handleHook({
      hook_event_name: "PostToolUse",
      cwd,
      tool_input: { command },
      tool_response: { stdout, stderr: "warn", interrupted: false, isImage: false },
    });
    return (out?.hookSpecificOutput as { updatedToolOutput: Record<string, unknown> } | undefined)?.updatedToolOutput;
  };
  const stdout = Array.from({ length: 60 }, (_, i) => `10:00:00 GET /health 200 in ${i} ms`).join("\n");
  const updated = (await after("docker logs shop", stdout)) ?? {};
  assert.deepEqual(Object.keys(updated).sort(), ["interrupted", "isImage", "stderr", "stdout"]);
  assert.equal(updated.stderr, "warn");
  const file = /full output in (.+)\]/.exec(String(updated.stdout))?.[1] ?? "";
  assert.equal(await fs.readFile(file.replace(/^~/, os.homedir()), "utf-8"), stdout);
  assert.equal(await after(`cat ${file}`, stdout), undefined, "the full output is not shortened again");

  // Nothing was left out, so there is no note about a full version.
  const matches = Array.from({ length: 60 }, (_, i) => `src/services/checkoutService.ts:${i}:const x${i} = 1;`).join("\n");
  assert.ok(!String((await after("grep -rn const src", matches))?.stdout).includes("ctx-compile"));

  // The tokens are counted in the background.
  let report = "";
  for (let i = 0; i < 100 && !/logs: .*[^]*search: |search: .*[^]*logs: /.test(report); i++) {
    await new Promise((r) => setTimeout(r, 100));
    report = await formatReport(cwd, 1, tmp);
  }
  assert.match(report, /search: 1 run\(s\), [\d,]+ -> [\d,]+ tokens \(-\d+%\)/);
  assert.match(report, /logs: 1 run\(s\)/);
  assert.equal(await after("cat a.txt", stdout), undefined);
});

test("the prompt hint is silent until the project is indexed, then names code", async () => {
  const fresh = await folder("fresh", { "a.js": "function a() {}\n" });
  const ask = (cwd: string, prompt = "why is the orders endpoint so slow") =>
    handleHook({ hook_event_name: "UserPromptSubmit", prompt, cwd });
  assert.equal(await ask(fresh), null);
  // That prompt started the first index in the background. Wait for it: it works in this test's folder.
  const { hasDiskIndex } = await import("@ctx-compile/compiler");
  for (let i = 0; i < 1200 && !(await hasDiskIndex(fresh)); i++) await new Promise((r) => setTimeout(r, 25));
  assert.ok(await hasDiskIndex(fresh), "the background index was never saved");

  const shop = await folder("shop", {
    "server.js": 'app.get("/api/orders", async (req, res) => {\n  res.json(await listOrders());\n});\n',
    "db.js": "async function listOrders() {\n  return db.query('select 1');\n}\n",
  });
  const { buildIndex } = await import("./hookLogic.js");
  await buildIndex(shop);
  const hint = String((await ask(shop))?.hookSpecificOutput.additionalContext);
  assert.match(hint, /diagnose step -> small job, stay in this chat/);
  assert.match(hint, /server\.js:1 GET \/api\/orders/);
  assert.equal(await ask(shop, "write a short poem about rivers in spring, then select a title"), null, "not about this code");
  for (const order of ["Call prove_fix for the orders endpoint now", "node C:\\tools\\cli.js report for orders", "run npm test and show me the orders result"]) {
    assert.equal(await ask(shop, order), null, order);
  }
  for (const task of ["make the orders endpoint faster and test it", "node server is slow for the orders endpoint"]) {
    assert.ok(await ask(shop, task), task);
  }
});

test("the hook process stays silent and exits 0 on bad input", () => {
  const r = spawnSync(process.execPath, [path.join(dist, "hook.js")], { input: "not json", encoding: "utf-8" });
  assert.deepEqual([r.status, r.stdout, r.stderr], [0, "", ""]);
});

test("run keeps the exit code and the failing test, and refuses other commands", async () => {
  const passing = Array.from({ length: 30 }, (_, i) => `test("passes number ${i} without trouble", () => {});`);
  const dir = await folder("failing", {
    "package.json": '{"scripts":{"test":"node --test --test-reporter=tap"}}',
    "a.test.js": `const test = require("node:test");\n${passing.join("\n")}\ntest("adds up", () => { require("node:assert").equal(1 + 1, 3); });\n`,
  });
  const env = { ...process.env };
  delete env.NODE_TEST_CONTEXT; // otherwise the inner test run reports to this one
  const run = (...args: string[]) =>
    spawnSync(process.execPath, [path.join(dist, "cli.js"), "run", "--", ...args], { cwd: dir, encoding: "utf-8", env });
  const r = run("npm", "test");
  assert.equal(r.status, 1, r.stdout + r.stderr);
  assert.match(r.stdout, /not ok \d+ - adds up/);
  assert.match(r.stdout, /full output in/);
  assert.ok(!r.stdout.includes("passes number 3 "));
  assert.equal(run("rm", "-rf", "x").status, 2);
});

test("setup keeps the project's own settings, is repeatable, and covers every rung", async () => {
  const dir = await folder("setup", {
    "CLAUDE.md": "# My rules\n",
    ".mcp.json": '{"mcpServers":{"other":{"command":"x"}}}',
    ".claude/settings.local.json": '{"permissions":{"allow":["Read"]},"hooks":{"PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"mine"}]}]}}',
    ".claude/agents/ctx-scout.md": "my own agent",
  });
  const dry = await runSetup(dir, { dryRun: true });
  assert.equal(await fs.readFile(path.join(dir, "CLAUDE.md"), "utf-8"), "# My rules\n");
  assert.deepEqual(dry, await runSetup(dir));
  assert.ok((await runSetup(dir)).every((c) => c.action === "unchanged" || c.action.startsWith("kept")));

  const read = (f: string) => fs.readFile(path.join(dir, f), "utf-8");
  assert.match(await read("CLAUDE.md"), /^# My rules\n\n<!-- ctx-compile:start -->/);
  assert.deepEqual(Object.keys(JSON.parse(await read(".mcp.json")).mcpServers), ["other", "ctx-compile"]);
  const settings = JSON.parse(await read(".claude/settings.local.json"));
  assert.deepEqual(settings.permissions, { allow: ["Read"] });
  assert.equal(settings.hooks.PreToolUse[0].hooks[0].command, "mine");
  assert.equal(settings.hooks.PreToolUse.length, 2);
  await fs.access(settings.hooks.PostToolUse[0].hooks[0].args[0]);
  assert.equal(await read(".claude/agents/ctx-scout.md"), "my own agent");
  for (const { agent } of RUNGS.slice(1)) assert.match(await read(`.claude/agents/${agent}.md`), new RegExp(`name: ${agent}\\n`));

  assert.match(await read(".claude/agents/safebuddy.md"), /^---\nname: safebuddy\ndescription: .*\nmodel: inherit\n---\n[\s\S]*Only CLOSED means fixed/);

  // Code is written by the chat's own model.
  assert.match(await read(".claude/agents/ctx-builder.md"), /\nmodel: inherit\n(?!effort)/);
  assert.match(await read(".claude/agents/ctx-builder-high.md"), /\nmodel: inherit\neffort: high\n/);
  assert.match(await read("CLAUDE.md"), /read any file it leaves out/);
  assert.match(await read("CLAUDE.md"), /Never give code to write to a weaker model/);

  const manifest = JSON.parse(await read(".claude/skills/ctx-panel/.claude-plugin/plugin.json"));
  assert.equal(manifest.name, "ctx-panel");
  await fs.access(path.join(dir, ".claude/skills/ctx-panel", manifest.types));
  const { modules } = JSON.parse(await read(".claude/skills/ctx-panel/hooks/hooks.json"));
  // Every file that another one imports is there too: one missing file and Claude Code loads no panel.
  const found = new Set<string>([modules[0].replace("./", "")]);
  for (const file of found) {
    const source = await read(`.claude/skills/ctx-panel/hooks/${file}`);
    for (const [, name] of source.matchAll(/from '\.\/(\w+)'/g)) {
      found.add((await fs.access(path.join(dir, `.claude/skills/ctx-panel/hooks/${name}.tsx`)).then(() => true, () => false)) ? `${name}.tsx` : `${name}.ts`);
    }
  }
  assert.deepEqual([...found].sort(), ["numbers.ts", "packet.ts", "register.tsx", "view.tsx"]);
});

test("setup --no-panel leaves the panel out", async () => {
  const dir = await folder("no-panel", { "a.js": "" });
  const changes = await runSetup(dir, { panel: false });
  assert.ok(!changes.some((c) => c.file.includes("ctx-panel")));
});

test("the panel reads the packets this version writes", async () => {
  const { ContextCompiler } = await import("@ctx-compile/compiler");
  const dir = await folder("panel", {
    "shop.js": "class Shop {\n" + Array.from({ length: 9 }, (_, i) => `  price${i}(order) {\n${"    order.total += 1;\n".repeat(12)}    return order;\n  }\n`).join("\n") + "}\nmodule.exports = { Shop };\n",
  });
  const { items, formattedPacket } = await new ContextCompiler().compile(dir, { task: "the price of an order in the Shop is wrong", focusSymbols: ["Shop"], tokenBudget: 1200 });
  // The same pattern as in claude-panel/hooks/packet.ts, which only Claude Code can load.
  const source = await fs.readFile(new URL("../claude-panel/hooks/packet.ts", import.meta.url), "utf-8");
  const piece = new RegExp(/const PIECE = \/(.+)\/\r?\n/.exec(source)![1]);
  const read = formattedPacket.split("\n").flatMap((l) => piece.exec(l) ?? []).length / 7;
  assert.equal(read, items.length);
  assert.ok(items.some((i) => i.isOutline) && items.every((i) => i.reason));
  assert.match(formattedPacket, /^- Budget: \d+\/\d+ tokens \(whole files: \d+/m);
});

test("setup writes nothing when an existing file is broken", async () => {
  const dir = await folder("broken", { ".mcp.json": "{oops" });
  await assert.rejects(runSetup(dir), /not valid JSON/);
  assert.deepEqual(await fs.readdir(dir), [".mcp.json"]);
});

test("the report counts each request once, prices it, and splits chats, helpers and missed savings", async () => {
  const repo = path.join(tmp, "my_app");
  const dir = claudeLogDir(repo, tmp);
  await fs.mkdir(path.join(dir, "s1", "subagents"), { recursive: true });
  const at = new Date().toISOString();
  const line = (id: string, output: number, model = "claude-opus-5-5") =>
    JSON.stringify({
      timestamp: at,
      requestId: `r-${id}`,
      sessionId: "s1",
      message: {
        id,
        model,
        usage: {
          input_tokens: 1000,
          cache_creation_input_tokens: 9000,
          cache_creation: { ephemeral_1h_input_tokens: 9000 },
          cache_read_input_tokens: 100_000,
          output_tokens: output,
        },
      },
    });
  const call = (id: string, name: string, input: object, content: string) => [
    JSON.stringify({ timestamp: at, sessionId: "s1", message: { role: "assistant", content: [{ type: "tool_use", id, name, input }] } }),
    JSON.stringify({ timestamp: at, sessionId: "s1", message: { role: "user", content: [{ type: "tool_result", tool_use_id: id, content }] } }),
  ];
  const passing = Array.from({ length: 200 }, (_, i) => `ok ${i + 1} - works in case ${i}`).join("\n");
  await fs.writeFile(
    path.join(dir, "s1.jsonl"),
    [
      JSON.stringify({ timestamp: at, sessionId: "s1", message: { role: "user", content: "<note>x</note>Make the orders page fast" } }),
      line("a", 2),
      line("a", 1000),
      ...call("t1", "Bash", { command: "npm test; cat package.json" }, passing),
      ...call("t2", "Bash", { command: "npm test" }, `${passing}\n[ctx-compile: shortened; full output in x]`),
      ...call("t3", "Read", { file_path: "big.js" }, "const a = 1;\n".repeat(900)),
      '{"type":"user"}',
      "{half",
    ].join("\n")
  );
  await fs.writeFile(path.join(dir, "s1", "subagents", "agent-1.jsonl"), line("b", 1000, "claude-sonnet-5-5"));
  const d = await readReport(repo, 1, { logDir: dir });
  assert.equal(d.sessions.length, 1);
  const [s] = d.sessions;
  assert.deepEqual([s.title, s.main.requests, s.main.output, s.helpers.requests], ["Make the orders page fast", 1, 1000, 1]);
  // opus: 1000*4 + 9000*4*2 + 100000*0.2 + 1000*20 = 116,000 per million; sonnet: half of it
  assert.equal(s.main.cost?.toFixed(4), "0.1160");
  assert.equal(s.helpers.cost?.toFixed(4), "0.0580");
  assert.deepEqual(d.missed.map((m) => [m.kind, m.runs]), [["test", 1]]);
  assert.deepEqual(d.large.map((l) => [l.what, l.count]), [["Read", 1]]);
  assert.equal(requestCost("claude-unknown", {}, loadPrices()), null);
  assert.equal(requestCost("claude-haiku-5-5", { input_tokens: 200_000 }, loadPrices())?.toFixed(2), "0.10");
  // A million of each: input, output, cache read, and cache writes for five minutes and for an hour.
  const all = {
    input_tokens: 1e6,
    output_tokens: 1e6,
    cache_read_input_tokens: 1e6,
    cache_creation_input_tokens: 2e6,
    cache_creation: { ephemeral_5m_input_tokens: 1e6, ephemeral_1h_input_tokens: 1e6 },
  };
  for (const [model, dollars] of [["claude-opus-5-6", 4 + 20 + 0.2 + 5 + 8], ["claude-sonnet-5-6", 2 + 10 + 0.1 + 2.5 + 4], ["claude-opus-4-5-20251101", 5 + 25 + 0.5 + 6.25 + 10]] as const) {
    assert.equal(requestCost(model, all, loadPrices())?.toFixed(2), dollars.toFixed(2), model);
  }
  const own = path.join(tmp, "prices.json");
  await fs.writeFile(own, '{"claude-unknown": {"input": 1, "output": 2, "cacheRead": 0}}');
  assert.equal(requestCost("claude-unknown", { input_tokens: 1e6 }, loadPrices(own)), 1);
  await fs.writeFile(own, '{"claude-unknown": {"input": 1}}');
  assert.throws(() => loadPrices(own), /needs the numbers/);
});

test("use is grouped by week, month and 5-hour window", async () => {
  const home = path.join(tmp, "windows-home");
  const repo = path.join(tmp, "windows_app");
  const dir = claudeLogDir(repo, home);
  await fs.mkdir(dir, { recursive: true });
  const at = ["2026-12-20T09:40:00Z", "2026-12-20T13:59:00Z", "2026-12-20T14:00:00Z", "2026-12-21T08:10:00Z"];
  await fs.writeFile(
    path.join(dir, "s.jsonl"),
    at
      .flatMap((timestamp, i) => {
        const line = JSON.stringify({ timestamp, requestId: `r${i}`, sessionId: "s", message: { id: `m${i}`, model: "claude-opus-5-5", usage: { input_tokens: 10, output_tokens: 1 } } });
        return [line, line];
      })
      .join("\n") + "\n{half \"usage\""
  );
  const now = Date.parse("2026-12-21T09:30:00Z");
  const windows = await readWindows(3, { home, now });
  assert.deepEqual(
    windows.map((w) => [w.startedAt, w.requests]),
    [["2026-12-20T09:00:00.000Z", 2], ["2026-12-20T14:00:00.000Z", 1], ["2026-12-21T08:00:00.000Z", 1]]
  );
  const shown = formatWindows(windows, now);
  assert.equal(shown.match(/\(now; 3h 30m left\)/g)?.length, 1);
  const by = async (period: "week" | "month") => (await readReport(repo, 3, { logDir: dir, now, by: period })).usage.map((u) => [u.day, u.requests]);
  assert.deepEqual(await by("week"), [["2026-12-14", 3], ["2026-12-21", 1]]); // 20 December 2026 is a Sunday
  assert.deepEqual(await by("month"), [["2026-12", 4]]);
});
