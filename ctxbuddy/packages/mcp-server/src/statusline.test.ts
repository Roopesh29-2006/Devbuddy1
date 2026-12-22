import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import test, { after } from "node:test";
import { runSetup } from "./setup.js";
import { statusLine, STATUS_PARTS, type StatusInput } from "./statusline.js";
import { recordSaving } from "./store.js";
import { openWindow, recentUsage, spentSince } from "./usage.js";

const dist = path.dirname(fileURLToPath(import.meta.url));
const tmp = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-status-"));
after(() => fs.rm(tmp, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }));

const MINUTE = 60_000;
const HOUR = 60 * MINUTE;
/** Early in the afternoon, so "today" is clear in every time zone. */
const NOW = new Date(2026, 11, 22, 14, 30).getTime();
const clock = (at: number) => new Date(at).toTimeString().slice(0, 5);

/** An answer that costs one dollar for every 50,000 output tokens of Opus 5.5. */
const answer = (id: string, at: number, dollars: number, model = "claude-opus-5-5") =>
  JSON.stringify({ timestamp: new Date(at).toISOString(), requestId: "r", message: { id: `msg_0123456789${id}`, model, usage: { output_tokens: dollars * 50_000 } } });

async function home(name: string, logs: Record<string, string[]>) {
  const dir = path.join(tmp, name);
  process.env.CTX_COMPILE_HOME = path.join(dir, "store");
  for (const [file, rows] of Object.entries(logs)) {
    const full = path.join(dir, ".claude", "projects", file);
    await fs.mkdir(path.dirname(full), { recursive: true });
    await fs.writeFile(full, rows.map((r) => `${r}\n`).join(""));
    await fs.utimes(full, NOW / 1000, NOW / 1000);
  }
  const log = (file: string) => path.join(dir, ".claude", "projects", file);
  const costs = async (timeLimit?: number) => {
    const { requests, complete } = await recentUsage({ home: dir, now: NOW, timeLimit });
    return [requests.map((r) => r[1]), complete];
  };
  return { dir, log, costs };
}

test("logs are read once, and a request counts once with its last numbers", async () => {
  const one = answer("one", NOW - HOUR, 1);
  const { dir, log, costs } = await home("reading", {
    "a/s1.jsonl": ['{"type":"user","message":{"content":"say \\"usage\\" twice"}}', answer("one", NOW - HOUR, 0.1), one],
    "a/s1/subagents/x.jsonl": [answer("two", NOW - 2 * HOUR, 2)],
    "b/copy-of-s1.jsonl": [one, answer("old", NOW - 50 * HOUR, 9), answer("no-one", NOW - HOUR, 9, "<synthetic>")],
  });
  assert.deepEqual(await costs(), [[2, 1], true], "in the order of time");

  // A line that is still being written is read when it is complete.
  const three = answer("three", NOW - 10 * MINUTE, 3);
  await fs.appendFile(log("a/s1.jsonl"), three.slice(0, 60));
  assert.deepEqual(await costs(), [[2, 1], true]);
  await fs.appendFile(log("a/s1.jsonl"), `${three.slice(60)}\n${"x".repeat(100)}\n`);
  assert.deepEqual(await costs(), [[2, 1, 3], true]);

  // Nothing is read a second time.
  const kept = path.join(dir, "store", "cache", "usage.json");
  const before = await fs.stat(kept);
  assert.deepEqual(await costs(), [[2, 1, 3], true]);
  assert.equal((await fs.stat(kept)).mtimeMs, before.mtimeMs);

  await fs.writeFile(log("a/s1.jsonl"), `${answer("new", NOW - MINUTE, 4)}\n`);
  assert.deepEqual(await costs(), [[2, 1, 3, 4], true], "written anew");
  await fs.writeFile(path.join(dir, "store", "prices.json"), '{"claude-opus-5-5":{"input":0,"output":200,"cacheRead":0}}');
  assert.deepEqual(await costs(), [[20, 10, 40], true], "other prices, so all logs again");
  await fs.writeFile(kept, "{damaged");
  assert.deepEqual(await costs(), [[20, 10, 40], true]);
});

test("without time the numbers wait for a later run", async () => {
  const { costs } = await home("slow", { "a/s1.jsonl": [answer("one", NOW - HOUR, 1)] });
  assert.deepEqual(await costs(-1), [[], false]);
  assert.deepEqual(await costs(1000), [[1], true]);
});

test("very long lines do not stop the reader", async () => {
  const { costs } = await home("long", { "a/s1.jsonl": [`{"image":"${"A".repeat(9 * 1024 * 1024)}"}`, answer("one", NOW - HOUR, 1)] });
  assert.deepEqual(await costs(), [[1], true]);
});

test("windows of five hours open on the hour of the first request", () => {
  const at = (h: number, m = 0) => NOW - 24 * HOUR + h * HOUR + m * MINUTE;
  const hour = Math.floor(at(0) / HOUR) * HOUR;
  assert.equal(openWindow([], NOW), null);
  assert.equal(openWindow([[at(0), 1], [at(4), 1]], at(4, 20)), hour);
  assert.equal(openWindow([[at(0), 1], [at(4), 1]], hour + 5 * HOUR), null, "closed");
  assert.equal(openWindow([[at(0), 1], [at(6), 1]], at(7)), hour + 6 * HOUR);
  assert.deepEqual(spentSince([[1, 1], [2, null], [3, 2]], 2), { requests: 2, cost: 2, exact: false });
});

const FULL: StatusInput = {
  model: { id: "claude-opus-5-5", display_name: "Opus 5.5" },
  effort: { level: "high" },
  cost: { total_cost_usd: 1.234 },
  context_window: { context_window_size: 200_000, used_percentage: 42, current_usage: { input_tokens: 4, cache_creation_input_tokens: 4000, cache_read_input_tokens: 80_000 } },
  rate_limits: { five_hour: { used_percentage: 30, resets_at: (NOW + 2.5 * HOUR) / 1000 }, seven_day: { used_percentage: 61, resets_at: (NOW + 50 * HOUR) / 1000 } },
};

test("the line has model, context, cost, limits and savings, and fits the window", async () => {
  const { dir } = await home("line", { "a/s1.jsonl": [answer("one", NOW - 2 * HOUR, 5), answer("two", NOW - 3 * HOUR, 1.5), answer("three", NOW - 10 * MINUTE, 2)] });
  const at = (ms: number) => new Date(ms).toISOString();
  await recordSaving({ at: at(NOW - 20 * HOUR), cwd: "x", kind: "test", before: 90_000, after: 0 });
  await recordSaving({ at: at(NOW - HOUR), cwd: "x", kind: "test", before: 13_000, after: 600 });
  const line = (input: StatusInput, options = {}) => statusLine(input, { home: dir, now: NOW, colour: false, ...options });
  const resets = clock(NOW + 2.5 * HOUR);
  assert.equal(
    await line(FULL),
    `Opus 5.5 high | context 84k (42%) | chat $1.23 | 5h $7.00, 30% used, resets ${resets} | week 61% | today $8.50 | last hour $2.00 | saved 12k`
  );
  assert.equal(await line(FULL, { columns: 80 }), `Opus 5.5 high | context 84k (42%) | chat $1.23 | 5h 30%, resets ${resets}`);
  assert.equal(await line(FULL, { columns: 10 }), "Opus 5.5 high | context 84k (42%)".split(" | ")[0]);
  assert.equal(await line(FULL, { show: ["week", "model"] }), "week 61% | Opus 5.5 high");
  assert.match(await line(FULL, { show: ["weather"] }), /no part "weather"; there are model, context, /);

  // Without a plan: the window from the logs, and only what is known.
  const hour = Math.floor((NOW - 3 * HOUR) / HOUR) * HOUR;
  assert.equal(await line({ model: { id: "m" }, fast_mode: true }, { show: STATUS_PARTS.slice(0, 5) }), `m fast | 5h $8.50, resets ${clock(hour + 5 * HOUR)}`);
  assert.equal(await line({ context_window: { used_percentage: null }, rate_limits: { five_hour: { used_percentage: 99, resets_at: (NOW - HOUR) / 1000 } } }, { show: ["context", "window"] }), `5h $8.50, resets ${clock(hour + 5 * HOUR)}`, "a limit from before the reset is old");
  assert.equal(await line({ rate_limits: { five_hour: "?" }, model: 3 } as unknown as StatusInput, { show: ["model", "week", "today"] }), "today $8.50");
});

test("colours say how full something is, and a pace that breaks the limit is announced", async () => {
  const { dir } = await home("pace", {});
  const window = (used: number, left: number, colour = false) =>
    statusLine({ rate_limits: { five_hour: { used_percentage: used, resets_at: (NOW + left) / 1000 } } }, { home: dir, now: NOW, colour, show: ["window"] });
  // 60% after two hours is 100% after 3 h 20 min.
  assert.equal(await window(60, 3 * HOUR), `5h 60% used, full about ${clock(NOW + 80 * MINUTE)}, resets ${clock(NOW + 3 * HOUR)}`);
  assert.equal(await window(60, 1 * HOUR), `5h 60% used, resets ${clock(NOW + HOUR)}`);
  assert.equal(await window(9, 4.9 * HOUR), `5h 9% used, resets ${clock(NOW + 4.9 * HOUR)}`, "too early to tell");
  assert.match(await window(100, HOUR), /^5h 100% used, full, resets /);
  const context = (used_percentage: number) => statusLine({ context_window: { used_percentage } }, { home: dir, now: NOW, show: ["context"] });
  assert.deepEqual([await context(49), await context(50), await context(80)], ["context \u001b[32m49%\u001b[0m", "context \u001b[33m50%\u001b[0m", "context \u001b[31m80%\u001b[0m"]);
  const week = await statusLine({ rate_limits: { seven_day: { used_percentage: 80, resets_at: (NOW + 50 * HOUR) / 1000 } } }, { home: dir, now: NOW, colour: false, show: ["week"] });
  assert.equal(week, `week 80%, resets Thu ${clock(NOW + 50 * HOUR)}`);
});

test("a model without a known price is marked", async () => {
  const { dir } = await home("unknown", { "a/s1.jsonl": [answer("one", NOW - HOUR, 5), answer("two", NOW - HOUR, 5, "claude-next")] });
  assert.equal(await statusLine({}, { home: dir, now: NOW, colour: false, show: ["today"] }), "today $5.00+");
});

test("setup adds the line once and never replaces another one", async () => {
  const { dir } = await home("setup", {});
  const project = async (name: string, files: Record<string, unknown> = {}) => {
    const root = path.join(dir, name);
    await fs.mkdir(path.join(root, ".claude"), { recursive: true });
    for (const [f, json] of Object.entries(files)) await fs.writeFile(path.join(root, ".claude", f), JSON.stringify(json));
    return root;
  };
  const lineOf = async (root: string) => JSON.parse(await fs.readFile(path.join(root, ".claude", "settings.local.json"), "utf-8")).statusLine;
  const plain = await project("plain");
  await runSetup(plain, { home: dir });
  const { type, command } = await lineOf(plain);
  assert.equal(type, "command");
  assert.match(command, /^node "[^"\\]+\/dist\/cli\.js" statusline$/);

  // What the user added stays; an old path is renewed.
  const settings = path.join(plain, ".claude", "settings.local.json");
  await fs.writeFile(settings, JSON.stringify({ statusLine: { type, command: 'node "/old/mcp-server/dist/cli.js" statusline --show model,today', padding: 1 } }));
  await runSetup(plain, { home: dir });
  assert.deepEqual(await lineOf(plain), { type, command: `${command} --show model,today`, padding: 1 });

  const mine = { type: "command", command: "my-line" };
  const own = await project("own", { "settings.local.json": { statusLine: mine } });
  await runSetup(own, { home: dir });
  assert.deepEqual(await lineOf(own), mine);
  const shared = await project("shared", { "settings.json": { statusLine: mine } });
  await runSetup(shared, { home: dir });
  assert.equal(await lineOf(shared), undefined);

  // Leaving it out takes ours away, and nothing else.
  const without = await project("without");
  await runSetup(without, { home: dir, statusLine: false });
  assert.equal(await lineOf(without), undefined);
  await runSetup(without, { home: dir });
  assert.notEqual(await lineOf(without), undefined);
  await runSetup(without, { home: dir, statusLine: false });
  assert.equal(await lineOf(without), undefined);
  const settingsOf = (root: string) => fs.readFile(path.join(root, ".claude", "settings.local.json"), "utf-8").catch(() => null);
  assert.match((await settingsOf(without)) ?? "", /hook\.js/, "the hooks stay");
  const bare = await project("bare");
  await runSetup(bare, { home: dir, statusLine: false, hooks: false });
  assert.equal(await settingsOf(bare), null, "no file for nothing");

  // One of the user's own, added later in their own settings, is no longer hidden by ours.
  const later = await project("later");
  await runSetup(later, { home: dir });
  await project(".", { "settings.json": { statusLine: mine } });
  const action = async () => (await runSetup(later, { home: dir })).find((c) => c.file === ".claude/settings.local.json")?.action;
  assert.equal(await action(), "updated");
  assert.equal(await lineOf(later), undefined);
  assert.equal(await action(), "unchanged");
});

test("the process prints one line and ends well, whatever it gets", async () => {
  const { dir } = await home("process", {});
  const run = (input: string, env = {}, args = ["--show", "model,context"]) => {
    const r = spawnSync(process.execPath, [path.join(dist, "cli.js"), "statusline", ...args], {
      input,
      encoding: "utf-8",
      env: { ...process.env, HOME: dir, USERPROFILE: dir, ...env },
    });
    assert.deepEqual([r.status, r.stderr], [0, ""]);
    return r.stdout;
  };
  assert.equal(run(JSON.stringify(FULL), { NO_COLOR: "1" }), "Opus 5.5 high | context 84k (42%)\n");
  assert.equal(run(JSON.stringify(FULL), { NO_COLOR: "1", COLUMNS: "34" }), "Opus 5.5 high | context 42%\n");
  for (const bad of ["", "nonsense", "null", "[]", '"x"']) assert.equal(run(bad), "\n");
  assert.match(run("{}", {}, ["--shwo", "model"]), /only "--show" with parts is known; there are model,context,/);
});
